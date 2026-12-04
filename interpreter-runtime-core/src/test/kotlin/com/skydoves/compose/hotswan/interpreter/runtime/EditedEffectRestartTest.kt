/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * A `LaunchedEffect`/`DisposableEffect` whose block body this reload changed must be re-run, and
 * nothing else may be.
 *
 * `LaunchedEffect(key1, block)` is `remember(key1) { LaunchedEffectImpl(applyContext, block) }`, so
 * an edit to the block alone leaves the key unchanged: Compose hands back the impl built at first
 * composition, whose coroutine has long since completed. The edit is installed and reported applied
 * but could never run until the app restarts.
 *
 * Restart is `onForgotten()` then `onRemembered()`: the impls' own `RememberObserver` lifecycle, so
 * the old job or disposal is released before the new one starts and no slot is ever written. The
 * trigger is the narrowest true statement available (this block class was pushed in this reload
 * with a changed body), so an untouched effect, or one whose enclosing file merely changed, is never
 * touched.
 *
 * Every fake here is local on purpose. The default `test` classpath is Compose-free (see the
 * module's build script), and identification is by the `RememberObserver` contract rather than an
 * `androidx.compose.runtime.` package prefix, so it can be proven without squatting Compose's
 * package (which would leak onto the `composeTest` classpath, where the real classes live).
 */
class EditedEffectRestartTest {

  // ── fakes: the exact shapes `EffectRestarter` identifies ────────────────

  /** Compose's `androidx.compose.runtime.RememberObserver`, by contract and simple name. */
  interface RememberObserver {
    fun onRemembered()
    fun onForgotten()
  }

  /** The block a `LaunchedEffect` holds. Its class name is what marks it as edited. */
  class EditedBlock

  /** A block from a different effect, untouched by this push. */
  class UntouchedBlock

  /** Mirrors `LaunchedEffectImpl`: private ctor-held block + a lifecycle that records its calls. */
  open class LaunchedEffectImpl(private val parentCoroutineContext: Any, private val task: Any) : RememberObserver {
    val calls = ArrayList<String>()
    override fun onRemembered() { calls += "remembered" }
    override fun onForgotten() { calls += "forgotten" }
  }

  /** Mirrors `DisposableEffectImpl`: one ctor-held effect lambda. */
  class DisposableEffectImpl(private val effect: Any) : RememberObserver {
    val calls = ArrayList<String>()
    override fun onRemembered() { calls += "remembered" }
    override fun onForgotten() { calls += "forgotten" }
  }

  /**
   * A user class that happens to carry the exact simple name and both lifecycle method names, but
   * implements no `RememberObserver`. Nested so the name really does collide: a lookalike with a
   * different name would prove nothing, since the name check alone would already reject it.
   */
  object NotAnObserver {
    class LaunchedEffectImpl(private val task: Any) {
      var touched = false
      fun onRemembered() { touched = true }
      fun onForgotten() { touched = true }
    }
  }

  /**
   * A restart that cannot complete (the honesty path). Nested in a container so its simple name is
   * still `LaunchedEffectImpl`, which is what the identification matches on.
   */
  object Throwing {
    class LaunchedEffectImpl(private val task: Any) : RememberObserver {
      var forgotten = false
      override fun onForgotten() { forgotten = true }
      override fun onRemembered(): Unit = throw IllegalStateException("scope is dead")
    }
  }

  /**
   * Impls that carry the field Compose nulls in `onForgotten` (`LaunchedEffectImpl.job`,
   * `DisposableEffectImpl.onDispose`), set directly by the test to say whether Compose still remembers them.
   */
  object Remembering {
    class LaunchedEffectImpl(private val task: Any, var job: Any?) : RememberObserver {
      val calls = ArrayList<String>()
      override fun onRemembered() { calls += "remembered" }
      override fun onForgotten() { calls += "forgotten" }
    }

    class DisposableEffectImpl(private val effect: Any, var onDispose: Any?) : RememberObserver {
      val calls = ArrayList<String>()
      override fun onRemembered() { calls += "remembered" }
      override fun onForgotten() { calls += "forgotten" }
    }
  }

  // ── harness ─────────────────────────────────────────────────────────────

  private fun internalNameOf(cls: Class<*>): String = cls.name.replace('.', '/')

  /** One composition whose groups each carry the given slot values: the shape `SlotPreservation.snapshot` returns. */
  private fun snapshotOf(vararg groups: List<Any?>): SlotPreservation.Snapshot =
    SlotPreservation.Snapshot(
      listOf(
        SlotPreservation.CompositionSnapshot(
          composition = Any(),
          groups = groups.mapIndexed { i, data ->
            SlotPreservation.GroupSlots(
              key = i,
              sourceInfo = null,
              node = null,
              keyPath = listOf(i),
              data = data,
              nonEmptySlotCount = data.count { it != null },
              compositionGroup = null,
            )
          },
        ),
      ),
    )

  private val editedOnly = setOf(internalNameOf(EditedBlock::class.java))

  // ── the edited effect must actually re-run ──────────────────────────────

  @Test
  fun `a LaunchedEffect whose block this push edited is re-run`() {
    val impl = LaunchedEffectImpl(parentCoroutineContext = "ctx", task = EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(null, impl, "unrelated")), editedOnly)

    assertEquals("the edit is installed; without this it could never run", 1, result.restarted.size)
    assertTrue("and it must be attributable in the log: ${result.restarted}", result.restarted.single().contains("EditedBlock"))
    assertEquals(
      "onForgotten releases the old job BEFORE onRemembered starts the new one — the impls' own contract",
      listOf("forgotten", "remembered"),
      impl.calls,
    )
    assertTrue(result.failed.isEmpty())
  }

  @Test
  fun `a DisposableEffect whose block this push edited is re-run`() {
    val impl = DisposableEffectImpl(effect = EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), editedOnly)

    assertEquals(1, result.restarted.size)
    assertEquals(
      "dispose then re-run: exactly one dispose per effect, which is what DisposableEffect documents",
      listOf("forgotten", "remembered"),
      impl.calls,
    )
  }

  // ── precision: re-running an effect is not free, so nothing else may be ─

  @Test
  fun `an effect this push did not edit is left alone`() {
    val edited = LaunchedEffectImpl("ctx", EditedBlock())
    val untouched = LaunchedEffectImpl("ctx", UntouchedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(edited), listOf(untouched)), editedOnly)

    assertEquals(1, result.restarted.size)
    assertEquals(
      "an analytics call / network request in an untouched effect must not be fired by someone else's edit",
      emptyList<String>(),
      untouched.calls,
    )
  }

  @Test
  fun `an effect reachable from two groups is restarted exactly once`() {
    // A slot walk can surface the same instance more than once; a second onRemembered would cancel
    // the coroutine it had just started.
    val impl = LaunchedEffectImpl("ctx", EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl), listOf(impl, impl)), editedOnly)

    assertEquals(1, result.restarted.size)
    assertEquals(listOf("forgotten", "remembered"), impl.calls)
  }

  @Test
  fun `a lookalike that is not a RememberObserver is never invoked`() {
    val lookalike = NotAnObserver.LaunchedEffectImpl(EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(lookalike)), editedOnly)

    assertTrue("the name collides exactly, so only the contract can reject it: name alone must never be enough to call into user code", result.isEmpty)
    assertEquals(false, lookalike.touched)
  }

  @Test
  fun `an effect holding no edited block is left alone even in an edited push`() {
    val impl = LaunchedEffectImpl("ctx", UntouchedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), editedOnly)

    assertTrue(result.isEmpty)
    assertEquals(emptyList<String>(), impl.calls)
  }

  // ── honesty: a restart that could not happen must say so ────────────────

  @Test
  fun `a restart that throws is reported as failed, never as restarted`() {
    val impl = Throwing.LaunchedEffectImpl(EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), editedOnly)

    assertEquals("silently counting this as done is the defect, one layer quieter", emptyList<String>(), result.restarted)
    assertEquals(1, result.failed.size)
    assertTrue(result.failed.single().contains("EditedBlock"))
    assertEquals(true, impl.forgotten)
  }

  // ── inert when it has nothing to act on ─────────────────────────────────

  // ── the carrier path: the only shape that occurs on Android ────────────

  /** An `InterpretedClass` for [internalName], the way the swap path builds one. */
  private fun interpretedClass(internalName: String): InterpretedClass {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V11, Opcodes.ACC_FINAL, internalName, null, "kotlin/jvm/internal/Lambda", arrayOf("kotlin/jvm/functions/Function2"))
    cw.visitEnd()
    val node = ClassNode().also { ClassReader(cw.toByteArray()).accept(it, 0) }
    return InterpretedClass(node)
  }

  @Test
  fun `an effect whose block is an interpreter CARRIER is restarted`() {
    // The device case: `HotswanClassTransformTask` strips every lambda class from the install-time
    // DEX, so an interpreted `NEW Foo$bar$1` can never yield an ART instance of that class. It
    // yields an InterpreterInstance, and matching `javaClass.name` against the pushed class names
    // would match nothing, leaving the restart silently inert.
    val internalName = "com/example/ScreenKt\$Banner\$1\$1"
    val carrier = InterpreterInstance(interpretedClass(internalName))
    val impl = LaunchedEffectImpl(parentCoroutineContext = "ctx", task = carrier)

    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(internalName))

    assertEquals("the carrier stands for the edited block class: $result", 1, result.restarted.size)
    assertTrue(result.restarted.single().contains("com.example.ScreenKt"))
    assertEquals(listOf("forgotten", "remembered"), impl.calls)
  }

  @Test
  fun `a carrier for an UNEDITED class is left alone`() {
    val carrier = InterpreterInstance(interpretedClass("com/example/ScreenKt\$Other\$1"))
    val impl = LaunchedEffectImpl("ctx", carrier)

    val result = EffectRestarter.restartEditedEffects(
      snapshotOf(listOf(impl)),
      setOf("com/example/ScreenKt\$Banner\$1\$1"),
    )

    assertTrue(result.isEmpty)
    assertEquals(emptyList<String>(), impl.calls)
  }

  // ── the remember-order holder: an effect wrapped inside a slot value ──

  /** Stands in for Compose's `LinkRememberObserverHolder`: a slot value that wraps the observer. */
  class RememberObserverHolder(@JvmField val wrapped: Any)

  @Test
  fun `an effect wrapped in a remember-order holder is found and restarted`() {
    // Compose's link-buffer slot table stores a RememberObserver inside a holder, so testing each
    // `CompositionGroup.data` value directly would never match a running effect.
    val internalName = "com/example/ScreenKt\$Banner\$1\$1"
    val impl = LaunchedEffectImpl("ctx", InterpreterInstance(interpretedClass(internalName)))
    val holder = RememberObserverHolder(impl)

    val result = EffectRestarter.restartEditedEffects(
      snapshotOf(listOf(holder)),
      setOf(internalName),
      holderPackage = holder.javaClass.name.substringBefore("EditedEffectRestartTest"),
    )

    assertEquals("the impl is one level inside the slot value: $result", 1, result.restarted.size)
    assertEquals(listOf("forgotten", "remembered"), impl.calls)
  }

  @Test
  fun `a holder OUTSIDE the trusted package is never opened`() {
    // The unwrap must not wander into user objects on a 10k-group walk.
    val internalName = "com/example/ScreenKt\$Banner\$1\$1"
    val impl = LaunchedEffectImpl("ctx", InterpreterInstance(interpretedClass(internalName)))
    val holder = RememberObserverHolder(impl)

    val result = EffectRestarter.restartEditedEffects(
      snapshotOf(listOf(holder)),
      setOf(internalName),
      holderPackage = "androidx.compose.runtime.",
    )

    assertTrue("a user object must stay closed: $result", result.isEmpty)
    assertEquals(emptyList<String>(), impl.calls)
  }

  @Test
  fun `no snapshot and no edited class are both inert`() {
    val impl = LaunchedEffectImpl("ctx", EditedBlock())
    assertTrue(EffectRestarter.restartEditedEffects(null, editedOnly).isEmpty)
    assertTrue(EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), emptySet()).isEmpty)
    assertEquals(emptyList<String>(), impl.calls)
  }

  // ── after a scoped group replace: only what Compose still remembers ─────────────────────────

  /**
   * A scoped replace re-creates the groups it names, effects in them included, and leaves the rest. Run after that
   * recompose, the restart must re-run an edited effect that survived and leave alone one Compose forgot with its
   * group, whose replacement already runs the new body.
   */
  @Test
  fun `after a scoped replace a surviving edited effect is restarted and a forgotten one is left alone`() {
    val survived = Remembering.LaunchedEffectImpl(EditedBlock(), job = "active")
    val replaced = Remembering.LaunchedEffectImpl(EditedBlock(), job = null)
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(survived), listOf(replaced)), editedOnly, onlyLive = true)

    assertEquals(1, result.restarted.size)
    assertEquals(listOf("forgotten", "remembered"), survived.calls)
    assertTrue("the replaced group's impl must not be started a second time", replaced.calls.isEmpty())
    assertEquals(1, result.forgotten)
    assertTrue(result.failed.isEmpty())
  }

  @Test
  fun `a forgotten DisposableEffect is left alone after a scoped replace`() {
    val survived = Remembering.DisposableEffectImpl(EditedBlock(), onDispose = "result")
    val replaced = Remembering.DisposableEffectImpl(EditedBlock(), onDispose = null)
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(survived, replaced)), editedOnly, onlyLive = true)

    assertEquals(listOf("forgotten", "remembered"), survived.calls)
    assertTrue(replaced.calls.isEmpty())
    assertEquals(1, result.forgotten)
  }

  @Test
  fun `an impl whose remembered state cannot be read is reported, not restarted`() {
    // The ordinary fake carries no `job` field: the restart cannot tell, so it says so instead of risking a double start.
    val impl = LaunchedEffectImpl("ctx", EditedBlock())
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), editedOnly, onlyLive = true)

    assertTrue(impl.calls.isEmpty())
    assertEquals(1, result.failed.size)
    assertTrue(result.failed.single(), result.failed.single().contains("could not tell"))
  }

  /** A reload that recomposes in place restarts its edited effects after that recompose (`hotswan.effectRestartAfterRecompose`). */
  @Test
  fun `the restart after the recompose is on unless turned off`() {
    val before = System.getProperty("hotswan.effectRestartAfterRecompose")
    try {
      System.clearProperty("hotswan.effectRestartAfterRecompose")
      assertTrue(HotSwanV2Server.effectRestartAfterRecomposeEnabled())
      System.setProperty("hotswan.effectRestartAfterRecompose", "false")
      assertFalse(HotSwanV2Server.effectRestartAfterRecomposeEnabled())
    } finally {
      if (before == null) System.clearProperty("hotswan.effectRestartAfterRecompose") else System.setProperty("hotswan.effectRestartAfterRecompose", before)
    }
  }

  @Test
  fun `without onlyLive the eager restart ignores the remembered state, as before`() {
    val forgotten = Remembering.LaunchedEffectImpl(EditedBlock(), job = null)
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(forgotten)), editedOnly)

    assertEquals(1, result.restarted.size)
    assertEquals(0, result.forgotten)
  }

  // ── a block built with other captures than the class it now runs ─────────────────────────────

  private val probeName = "com/example/ScreenKt\$Probe\$1"

  /**
   * One version of an effect block class: its final (captured) fields, each with the generic signature kotlinc writes
   * for it in [signatures] (by name), and a marker its body returns.
   */
  private fun blockVersion(
    captures: List<Pair<String, String>>,
    marker: String,
    spills: List<String> = emptyList(),
    signatures: Map<String, String> = emptyMap(),
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_FINAL, probeName, null, "kotlin/jvm/internal/Lambda", arrayOf("kotlin/jvm/functions/Function2"))
    for ((name, desc) in captures) {
      cw.visitField(Opcodes.ACC_FINAL or Opcodes.ACC_SYNTHETIC, name, desc, signatures[name], null).visitEnd()
    }
    cw.visitField(0, "label", "I", null, null).visitEnd()
    for (name in spills) cw.visitField(Opcodes.ACC_PRIVATE, name, "Ljava/lang/Object;", null, null).visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "invoke", "()Ljava/lang/Object;", null, null)
    mv.visitCode()
    mv.visitLdcInsn(marker)
    mv.visitInsn(Opcodes.ARETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private val stringState = "\$probe\$delegate" to "Landroidx/compose/runtime/MutableState;"
  private val intState = "\$probe\$delegate" to "Landroidx/compose/runtime/MutableIntState;"

  /** A block built from the first class version, held by a `LaunchedEffect`, then the class swapped to each of [later] as a reload does. */
  private fun heldAcrossSwap(v1: ByteArray, vararg later: ByteArray): Remembering.LaunchedEffectImpl {
    val classTable = ClassTable()
    val ic = classTable.installNewFromBytecode(v1)
    val impl = Remembering.LaunchedEffectImpl(InterpreterInstance(ic), job = "active")
    for (v in later) classTable.swapExistingFromBytecode(v)
    return impl
  }

  /**
   * The crash this guards: with `mutableStateOf("abc")` edited to `mutableIntStateOf(7)`, relaunching the block built
   * with the `MutableState` makes the new body read it as an `IntState`.
   */
  @Test
  fun `an edited effect whose block captures changed is held back, not restarted`() {
    val impl = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))

    assertTrue("relaunching it runs the new body on the old captures: ${impl.calls}", impl.calls.isEmpty())
    assertTrue(result.restarted.isEmpty())
    val held = result.captureChanged.single()
    assertTrue(held.label, held.label.contains("-\$probe\$delegate:Landroidx/compose/runtime/MutableState;"))
    assertTrue(held.label, held.label.contains("+\$probe\$delegate:Landroidx/compose/runtime/MutableIntState;"))
    assertTrue("held back is not 'nothing matched'", !result.isEmpty)
  }

  @Test
  fun `an added capture holds the effect back too`() {
    val other = "\$other" to "Ljava/lang/String;"
    val impl = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(stringState, other), "v2"))
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))

    assertTrue(impl.calls.isEmpty())
    assertTrue(result.captureChanged.single().label.contains("+\$other:Ljava/lang/String;"))
  }

  @Test
  fun `a body-only edit is still restarted, and so is one that only adds a suspension point`() {
    val bodyOnly = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(stringState), "v2"))
    val r1 = EffectRestarter.restartEditedEffects(snapshotOf(listOf(bodyOnly)), setOf(probeName))
    assertEquals(listOf("forgotten", "remembered"), bodyOnly.calls)
    assertTrue(r1.captureChanged.isEmpty())

    // A spill field is written by the body, not by the constructor: the held block needs none of them.
    val spilled = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(stringState), "v2", spills = listOf("L\$0")))
    val r2 = EffectRestarter.restartEditedEffects(snapshotOf(listOf(spilled)), setOf(probeName))
    assertEquals(listOf("forgotten", "remembered"), spilled.calls)
    assertTrue(r2.captureChanged.isEmpty())
  }

  /** The block was built by the first version; the latest swap changing only the body does not make it fit. */
  @Test
  fun `a body-only edit after a capture change still holds the old block back`() {
    val impl = heldAcrossSwap(
      blockVersion(listOf(stringState), "v1"),
      blockVersion(listOf(intState), "v2"),
      blockVersion(listOf(intState), "v3"),
    )
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))

    assertTrue(impl.calls.isEmpty())
    assertEquals(1, result.captureChanged.size)
  }

  @Test
  fun `after the recompose, Compose re-created the held effects it forgot and kept the others`() {
    val keyChanged = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    val keyKept = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    val held = EffectRestarter.restartEditedEffects(snapshotOf(listOf(keyChanged, keyKept)), setOf(probeName)).captureChanged
    assertEquals(2, held.size)

    keyChanged.job = null
    val after = EffectRestarter.afterRecompose(held)

    assertEquals(listOf(keyKept), after.kept.map { it.impl })
    assertEquals(1, after.forgotten)
    assertTrue(after.unknown.isEmpty())
  }

  @Test
  fun `a held effect whose remembered state cannot be read is neither kept nor forgotten`() {
    // `LaunchedEffectImpl` without a `job` field: no Compose build may be read as "kept because its key did not change".
    val unreadable = LaunchedEffectImpl("ctx", EditedBlock())
    val after = EffectRestarter.afterRecompose(listOf(EffectRestarter.HeldEffect(unreadable, "unreadable")))

    assertEquals(listOf<Any>(unreadable), after.unknown.map { it.impl })
    assertTrue(after.kept.isEmpty())
    assertEquals(0, after.forgotten)
  }

  /**
   * `mutableStateOf("abc")` edited to `mutableStateOf(7)` keeps the descriptor `MutableState` and changes only the
   * signature, and the new getter would cast the old `String`.
   */
  @Test
  fun `a capture whose generic type argument changed is held back`() {
    val string = mapOf(stringState.first to "Landroidx/compose/runtime/MutableState<Ljava/lang/String;>;")
    val integer = mapOf(stringState.first to "Landroidx/compose/runtime/MutableState<Ljava/lang/Integer;>;")
    val impl = heldAcrossSwap(
      blockVersion(listOf(stringState), "v1", signatures = string),
      blockVersion(listOf(stringState), "v2", signatures = integer),
    )
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))

    assertTrue(impl.calls.isEmpty())
    val label = result.captureChanged.single().label
    assertTrue(label, label.contains("<Ljava/lang/String;>") && label.contains("+") && label.contains("<Ljava/lang/Integer;>"))
  }

  /** The new body reads fields by name, so a block holding one field more than it needs still fits. */
  @Test
  fun `a removed capture still restarts`() {
    val tag = "\$tag" to "Ljava/lang/String;"
    val impl = heldAcrossSwap(blockVersion(listOf(stringState, tag), "v1"), blockVersion(listOf(stringState), "v2"))
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))

    assertEquals(listOf("forgotten", "remembered"), impl.calls)
    assertTrue(result.captureChanged.isEmpty())
  }

  /** An effect block kept in the APK: the check reads its fields off the ART class itself. */
  class ArtBlock(
    @JvmField val names: MutableList<String>,
    @JvmField val byId: Map<String, List<Int>>,
    @JvmField val any: List<*>,
    @JvmField val plain: String,
  ) {
    @JvmField var label: Int = 0
  }

  private val artName = internalNameOf(ArtBlock::class.java)

  private fun artBlock() = ArtBlock(mutableListOf("a"), mapOf("k" to listOf(1)), listOf(1), "p")

  /** [ArtBlock]'s layout as the ClassTable would hold it: read from its class file, signatures included. */
  private fun artLayoutFromBytes(): Set<String> {
    val bytes = javaClass.classLoader.getResourceAsStream("$artName.class")!!.use { it.readBytes() }
    return InterpretedClass.finalFieldLayoutOf(ClassNode().also { ClassReader(bytes).accept(it, 0) })
  }

  @Test
  fun `an ART block's reflected layout is the one its class file declares`() {
    val fromBytes = artLayoutFromBytes()
    assertTrue("generic fields carry their signature: $fromBytes", fromBytes.any { it.startsWith("names:Ljava/util/List;:") })
    assertEquals(fromBytes, EffectRestarter.artFinalFieldLayout(ArtBlock::class.java))
  }

  @Test
  fun `an ART block whose class now declares other captures is held back, one that fits restarts`() {
    val fits = Remembering.LaunchedEffectImpl(artBlock(), job = "active")
    val r1 = EffectRestarter.restartEditedEffects(snapshotOf(listOf(fits)), setOf(artName), currentLayout = { artLayoutFromBytes() })
    assertEquals(listOf("forgotten", "remembered"), fits.calls)
    assertTrue(r1.captureChanged.isEmpty())

    val drifted = Remembering.LaunchedEffectImpl(artBlock(), job = "active")
    val now = artLayoutFromBytes() + "\$extra:Ljava/lang/String;"
    val r2 = EffectRestarter.restartEditedEffects(snapshotOf(listOf(drifted)), setOf(artName), currentLayout = { now })
    assertTrue(drifted.calls.isEmpty())
    assertTrue(r2.captureChanged.single().label.contains("+\$extra:Ljava/lang/String;"))
  }

  @Test
  fun `after a scoped replace a held effect Compose kept is reported, one it forgot is counted forgotten`() {
    val kept = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    val forgotten = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    forgotten.job = null
    val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(kept), listOf(forgotten)), setOf(probeName), onlyLive = true)

    assertTrue(kept.calls.isEmpty())
    assertTrue(forgotten.calls.isEmpty())
    assertEquals(listOf(kept), result.captureChanged.map { it.impl })
    assertEquals(1, result.forgotten)
  }

  @Test
  fun `with the capture check off the held block is restarted`() {
    val impl = heldAcrossSwap(blockVersion(listOf(stringState), "v1"), blockVersion(listOf(intState), "v2"))
    val prior = System.getProperty("hotswan.effectCaptureCheck")
    System.setProperty("hotswan.effectCaptureCheck", "false")
    try {
      val result = EffectRestarter.restartEditedEffects(snapshotOf(listOf(impl)), setOf(probeName))
      assertEquals(listOf("forgotten", "remembered"), impl.calls)
      assertTrue(result.captureChanged.isEmpty())
    } finally {
      if (prior == null) System.clearProperty("hotswan.effectCaptureCheck") else System.setProperty("hotswan.effectCaptureCheck", prior)
    }
  }
}
