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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A value composable can ride a reload delta: the producer half, checked on the emitted artifact and then
 * executed.
 *
 * A `@Composable val` (or any value-returning `@Composable`) is adapted through the `consultValue` prologue
 * and records an [AdaptedBaseline] through `ReloadableAdapterInjector.valueBaselineOf`, so
 * `DeltaInstallEntryInjector` has a body to carry for it. Without it, the all-or-nothing refusal policy
 * would empty the whole entry for any changed file containing one, and the reload would fall back to the
 * full leg.
 *
 * "The entry names the value declaration" is necessary but not sufficient: the installed block is a deep
 * copy of a body the composable's own prologue also runs, so an installed body that is never invoked, or
 * whose result is discarded, renders identically to the compiled fallback. The decisive test is a
 * cross-install (one composable's extracted block published at a different composable's funKey), which is
 * the delta topology and the only arrangement in which "the extracted body ran" is observable.
 *
 * The three return shapes matter: the block ABI is `(..., Composer, Int) -> Any?`, so a `Boolean` and an
 * `@JvmInline value class` result must survive boxing on the way out and the prologue's `r[0] as T` cast
 * on the way back in; a reference type would hide both.
 *
 * The runtime side ("`consultValue` reads the same `blocks` map that `commitBlock` writes, and the arity
 * 0..6 cast shapes match") lives in a module this one cannot compile against, so
 * `the shipped runtime's value band is what the producer assumes` re-derives it from `hotswan-ios`' own
 * source text and fails when either side drifts.
 */
class RealComposeValueDeltaBaselineTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Source-signature contracts, written by hand so the test cannot agree with a wrong key derivation. */
  private val priceAContract = "demo.priceA(kotlin.Int)"
  private val priceBContract = "demo.priceB(kotlin.Int)"
  private val flagAContract = "demo.flagA(kotlin.Int)"
  private val flagBContract = "demo.flagB(kotlin.Int)"
  private val pxAContract = "demo.pxA(kotlin.Int)"
  private val pxBContract = "demo.pxB(kotlin.Int)"
  private val accentContract = "demo.<get-Accent>()"
  private val accentAltContract = "demo.<get-AccentAlt>()"
  private val unitContract = "demo.UnitSubject(kotlin.Int)"

  /**
   * Pairs of value composables at three return shapes plus a `@Composable val` getter pair, each pair
   * differing only in the value it computes, so publishing one's extracted block at the other's key is a
   * faithful stand-in for "the developer edited this body and a delta delivered it".
   */
  private val fixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import androidx.compose.runtime.tooling.CompositionData
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import kotlin.coroutines.EmptyCoroutineContext

    @JvmInline value class Px(val raw: Int)

    object Sink { @JvmField var last: String = "" }

    // ── the three return shapes, in matched pairs ────────────────────────────────────────────────────
    @Composable fun priceA(seed: Int): String {
      val s = remember { mutableStateOf(seed) }
      return "A" + s.value
    }

    @Composable fun priceB(seed: Int): String {
      val s = remember { mutableStateOf(seed) }
      return "B" + (s.value * 2)
    }

    // A PRIMITIVE result: it must box on the way out of the `Any?` block ABI and unbox at the prologue cast.
    @Composable fun flagA(seed: Int): Boolean {
      val s = remember { mutableStateOf(seed) }
      return s.value > 100
    }

    @Composable fun flagB(seed: Int): Boolean {
      val s = remember { mutableStateOf(seed) }
      return s.value > 0
    }

    // An INLINE VALUE CLASS result — the same boxing question with the harder answer.
    @Composable fun pxA(seed: Int): Px {
      val s = remember { mutableStateOf(seed) }
      return Px(s.value)
    }

    @Composable fun pxB(seed: Int): Px {
      val s = remember { mutableStateOf(seed) }
      return Px(s.value + 900)
    }

    // A `@Composable val` getter — arity 0, the subject shape `<get-Accent>()` names.
    val Accent: Int @Composable get() {
      val s = remember { mutableStateOf(1) }
      return s.value
    }

    val AccentAlt: Int @Composable get() {
      val s = remember { mutableStateOf(7) }
      return s.value * 3
    }

    // A Unit composable, so the entry under test carries BOTH shapes at once.
    @Composable fun UnitSubject(seed: Int) {
      val s = remember { mutableStateOf(seed) }
      Sink.last = Sink.last + "|U" + s.value
    }

    @Composable fun Caller(seed: Int) {
      val p = priceA(seed)
      val f = flagA(seed)
      val x = pxA(seed)
      val a = Accent
      Sink.last = p + "|" + f + "|" + x.raw + "|" + a
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    // A headless REAL-Compose composition, in the FIXTURE because only the fixture compiles against the
    // real `androidx.compose.runtime`; the test drives it reflectively through the child class loader.
    object Harness {
      @JvmField var data: CompositionData? = null
      @JvmField val rendered: ArrayList<String> = ArrayList()
      @JvmField val pumpLog: ArrayList<String> = ArrayList()

      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent {
          data = currentComposer.compositionData
          Caller(3)
        }
        rendered.add(Sink.last)
      }

      /**
       * Publish the block currently installed at [from] ALSO at [to] — a delta arriving at a key the
       * running image already consults. No settle: a hand-driven `ControlledComposition` honours only the
       * FIRST state-driven recomposition cycle (a second `recordModificationsOf` for an already-recomposed
       * scope answers `recompose() == false`), so a test that pumped once per shape would measure the
       * harness rather than the bodies.
       */
      fun plant(from: Int, to: Int) {
        val block = HotSwanBlocks.installed[from] ?: error("nothing installed at " + from)
        HotSwanBlocks.installBlock(to, block)
      }

      /** [plant], then the one live settle this composition is good for. */
      fun crossInstall(from: Int, to: Int) {
        plant(from, to)
        repeat(3) { pump() }
        rendered.add(Sink.last)
      }

      /** Tear the composition down and compose a FRESH one, which consults every installed key on entry. */
      fun restart() {
        dispose()
        start()
      }

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        val had = pending.size
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        val did = c.recompose()
        if (did) c.applyChanges()
        pumpLog.add("pending=" + had + " recomposed=" + did)
      }

      fun dispose() {
        handle?.dispose()
        handle = null
        composition?.dispose()
        composition = null
      }
    }
  """

  private fun compile(tag: String, decls: List<String>): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("valuedelta-$tag"),
      moduleName = "valuedelta$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      // Semicolon-separated: the CLI comma-splits a raw `-P` value before the plugin sees it.
      hotswanPluginOptions = listOf(
        "reloadAdapterBlanket=true",
        "deltaInstallDecls=${decls.joinToString(";")}",
      ),
      // The fixture inlines `remember` from the shipped (JVM-11) Compose runtime.
      jvmTarget = "11",
    )

  @Test fun `a value composable and a Composable val getter are CARRIED and keep the entry non-empty`() {
    val decls = listOf(priceAContract, accentContract, unitContract)
    val r = compile("carry", decls)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // Anti-vacuity: the two value declarations must really have gone through the value adapter, or this
    // test is about the Unit shell wearing a different name.
    for (name in listOf("demo.priceA", "demo.<get-Accent>")) {
      assertTrue(
        "`$name` must be adapted by the VALUE prologue or this test proves nothing; log:\n" +
          r.pluginLog.filter { "adapter for" in it }.joinToString("\n"),
        r.pluginLog.any { "VALUE-prologue adapter for `$name`" in it },
      )
    }
    // The refusal for a missing value baseline must be absent, not merely outnumbered.
    assertFalse(
      "no requested declaration may still be refused as a VALUE composable with no baseline; log:\n" +
        r.pluginLog.filter { "reload delta cannot carry" in it }.joinToString("\n"),
      r.pluginLog.any { "reload delta cannot carry" in it },
    )
    val calls = installNativeCallsOf(entryMethodOf(r))
    assertEquals(
      "the entry must install exactly the three named declarations; got $calls",
      listOf(
        InstallCall(priceAContract.hashCode(), 1, true),
        InstallCall(accentContract.hashCode(), 0, true),
        InstallCall(unitContract.hashCode(), 1, true),
      ).sortedBy { it.funKey },
      calls.sortedBy { it.funKey },
    )
    assertEquals("running the entry must install all three", 3, invokeEntry(r))
  }

  @Test fun `the extracted value body RUNS — cross-installed at another key it changes what renders`() {
    // Only the B-side declarations are carried, so the blocks the entry installs are the ones whose bodies
    // differ from what `Caller` renders. Nothing is installed at an A key by the entry itself.
    val decls = listOf(priceBContract, flagBContract, pxBContract, accentAltContract)
    val r = compile("run", decls)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    val loader = RealComposeK2Compiler.classLoaderFor(r)
    assertEquals("running the entry must install all four", 4, invokeEntry(r, loader))

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    assertEquals(
      "arrange: the COMPILED bodies must render first — priceA/flagA/pxA/Accent over seed 3",
      "A3|false|3|1",
      renderedOf(harness, instance).last(),
    )

    // ── (a) Live: one install into a running composition, the one settle this harness is good for. It
    //        proves the whole chain (generation bump, the caller's scope recomposes, the prologue
    //        re-consults, the extracted body runs) with nothing torn down.
    val cross = harness.getMethod("crossInstall", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    cross.invoke(instance, priceBContract.hashCode(), priceAContract.hashCode())
    assertEquals(
      "the extracted `priceB` body must run at `priceA`'s key in a LIVE composition — a reference return " +
        "through the `Any?` block ABI. rendered = ${renderedOf(harness, instance)}, " +
        "pumps = ${pumpsOf(harness, instance)}",
      "B6|false|3|1",
      renderedOf(harness, instance).last(),
    )

    // ── (b) The remaining three shapes, each planted and then read off a fresh composition. A different
    //        proof, not a weaker one: every prologue consults on first composition too, and this is the
    //        only arrangement that can exercise more than one shape without measuring the harness's
    //        one-recomposition budget instead of the bodies.
    val plant = harness.getMethod("plant", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    plant.invoke(instance, flagBContract.hashCode(), flagAContract.hashCode())
    plant.invoke(instance, pxBContract.hashCode(), pxAContract.hashCode())
    plant.invoke(instance, accentAltContract.hashCode(), accentContract.hashCode())
    harness.getMethod("restart").invoke(instance)
    assertEquals(
      "every extracted body must run at its cross-installed key: a PRIMITIVE (`Boolean`) and an " +
        "@JvmInline VALUE CLASS (`Px`) must survive boxing out of the `Any?` block ABI and the " +
        "prologue's `r[0] as T` cast back, and a zero-arity `@Composable val` getter must run at all. " +
        "rendered = ${renderedOf(harness, instance)}",
      "B6|true|903|21",
      renderedOf(harness, instance).last(),
    )
    harness.getMethod("dispose").invoke(instance)
  }

  @Test fun `the shipped runtime's value band and cast shapes are what the producer assumes`() {
    val blocks = runtimeSource("HotSwanBlocks.kt")
    val native = runtimeSource("HotSwanNativeBlocks.kt")

    // (1) One registry: `consultValue` reads the map `commitBlock` (`installNative`'s tail) writes.
    val consult = section(blocks, "fun consultValue(")
    assertTrue(
      "`consultValue` must read the shared `blocks` snapshot, or a natively installed body is invisible " +
        "to a value composable",
      "blocks.load()[key]" in consult,
    )
    assertTrue(
      "`commitBlock` must be what `installNative` publishes through",
      "commitBlock(key, contained" in section(blocks, "fun installNative("),
    )
    assertTrue(
      "`commitBlock` must write the same `blocks` reference `consultValue` reads",
      "blocks.compareAndSet" in section(blocks, "fun commitBlock(") ||
        "blocks.store" in section(blocks, "fun commitBlock("),
    )

    // (2) The cast shapes agree, arity by arity, over the whole value band, and the band's ceiling is the
    //     constant this compiler refuses above. A mismatch here is a ClassCastException at first render.
    val contained = section(native, "fun containedNativeBlock(")
    for (n in 0..DeltaInstallEntryInjector.MAX_CONSULT_PARAMS) {
      val shape = "(" + (List(n) { "Any?" } + listOf("Composer", "Int")).joinToString(", ") + ") -> Any?"
      assertTrue(
        "`consultValue` must cast an installed block of arity $n to `$shape`",
        "block as $shape" in consult,
      )
      assertTrue(
        "`containedNativeBlock` must PRODUCE the same `$shape` for arity $n, or the two ends disagree " +
          "about the wrapper the delta ships",
        "block as $shape" in contained,
      )
    }
    // (3) ...and the band really ends there, which is what makes the producer's refusal load-bearing:
    //     above it `consultValue` answers `null` and the compiled body runs.
    val beyond = DeltaInstallEntryInjector.MAX_CONSULT_PARAMS + 1
    val beyondShape = "(" + (List(beyond) { "Any?" } + listOf("Composer", "Int")).joinToString(", ") + ") -> Any?"
    assertFalse(
      "`consultValue` must NOT cast arity $beyond — if it grew one, `MAX_CONSULT_PARAMS` is now stale and " +
        "the compiler is refusing declarations the runtime could carry",
      "block as $beyondShape" in consult,
    )
    assertTrue(
      "`consultValue`'s out-of-band arm must fall back to the compiled body rather than crash",
      "else -> return null" in consult,
    )
    // (4) A contained failure must be distinguishable from a legitimately-null value, or a delta body that
    //     throws would be handed to the caller as its result.
    assertTrue(
      "`consultValue` must translate the containment sentinel into `absent`",
      "ContainedFailure" in consult,
    )
    assertTrue(
      "`containedNativeBlock`'s boundary must be what produces that sentinel",
      "ContainedFailure" in section(native, "fun contain("),
    )
  }

  // ── Helpers ────────────────────────────────────────────────────────────────────────────────────────

  private fun renderedOf(harness: Class<*>, instance: Any): List<String> {
    @Suppress("UNCHECKED_CAST")
    return harness.getField("rendered").get(instance) as List<String>
  }

  private fun pumpsOf(harness: Class<*>, instance: Any): List<String> {
    @Suppress("UNCHECKED_CAST")
    return harness.getField("pumpLog").get(instance) as List<String>
  }

  /**
   * The shipped iOS runtime's source, by file name. Read as text on purpose: `interpreter-compiler` is a
   * JVM-only module and `interpreter-runtime-compose` is a KMP one it cannot depend on, so the only way to
   * keep the two halves of this contract in step is to make one read the other and fail when they drift.
   */
  private fun runtimeSource(fileName: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(
        dir,
        "hotswan-ios/interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/hotswan/" +
          "reload/$fileName",
      )
      if (candidate.isFile) return candidate.readText()
      dir = dir.parentFile
    }
    throw AssertionError("could not locate $fileName from ${System.getProperty("user.dir")}")
  }

  /**
   * The text of one function, from its signature to the next member function declared at the object's own
   * indentation. Crude on purpose (a Kotlin parser here would be a second implementation to keep correct)
   * and verified non-empty, so a renamed function fails loudly instead of matching the empty string.
   *
   * `androidx.compose.runtime.` is stripped: `consultValue` spells the composer fully qualified and
   * `containedNativeBlock` spells it bare, and a pin that an import could defeat is a pin about imports.
   * Everything else is compared verbatim.
   */
  private fun section(text: String, signature: String): String {
    val start = text.indexOf(signature)
    assertTrue("`$signature` is no longer present in the shipped runtime source", start >= 0)
    val rest = text.substring(start + signature.length)
    val next = Regex("\\n {4}(?:private |internal |public )?(?:inline )?fun ").find(rest)
    val body = rest.substring(0, next?.range?.first ?: rest.length)
    assertTrue("`$signature`'s body read back empty", body.length > 40)
    return body.replace("androidx.compose.runtime.", "")
  }

  private fun entryMethodOf(r: RealComposeK2Compiler.Result): MethodNode {
    val internalName = r.emittedClassInternalNames().firstOrNull {
      it.startsWith("com/skydoves/compose/hotswan/reload/delta/")
    }
    assertNotNull(
      "no class was emitted into the delta package. Emitted: ${r.emittedClassInternalNames()}",
      internalName,
    )
    val node = ClassNode().also {
      ClassReader(requireNotNull(r.bytesOf(internalName!!))).accept(it, ClassReader.SKIP_FRAMES)
    }
    return requireNotNull(node.methods.firstOrNull { it.name == "hotswanInstallDeltaV1" }) {
      "`$internalName` carries no entry method; it has ${node.methods.map { m -> m.name }}"
    }
  }

  private data class InstallCall(val funKey: Int, val valueParamCount: Int, val gated: Boolean)

  private fun installNativeCallsOf(m: MethodNode): List<InstallCall> {
    val out = mutableListOf<InstallCall>()
    val insns = m.instructions.toArray()
    for ((i, insn) in insns.withIndex()) {
      if (insn !is MethodInsnNode) continue
      if (insn.owner != "com/skydoves/compose/hotswan/reload/HotSwanBlocks" || insn.name != "installNative") {
        continue
      }
      val consts = mutableListOf<Int>()
      var j = i - 1
      while (j >= 0 && consts.size < 3) {
        constantOf(insns[j])?.let { consts += it }
        j--
      }
      require(consts.size == 3) { "could not read installNative's constants at instruction $i" }
      out += InstallCall(funKey = consts[2], valueParamCount = consts[1], gated = consts[0] != 0)
    }
    return out
  }

  private fun constantOf(insn: AbstractInsnNode): Int? = when {
    insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
    insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
    insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    else -> null
  }

  private fun invokeEntry(
    r: RealComposeK2Compiler.Result,
    loader: ClassLoader = RealComposeK2Compiler.classLoaderFor(r),
  ): Int {
    val internalName = requireNotNull(
      r.emittedClassInternalNames().firstOrNull { it.startsWith("com/skydoves/compose/hotswan/reload/delta/") },
    ) { "no delta entry class emitted" }
    val entryClass = loader.loadClass(internalName.replace('/', '.'))
    val method = entryClass.getDeclaredMethod("hotswanInstallDeltaV1")
    method.isAccessible = true
    return method.invoke(null) as Int
  }
}
