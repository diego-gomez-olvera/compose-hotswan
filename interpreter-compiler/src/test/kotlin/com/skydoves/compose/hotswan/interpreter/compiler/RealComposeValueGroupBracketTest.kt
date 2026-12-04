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
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The value adapter's group bracket must close on every exit, checked structurally on real bytecode.
 *
 * `ReloadableAdapterInjector.tryTransformValue` wraps a value composable's whole body in
 * `$composer.startReplaceGroup(FUN_KEY)` ... `endReplaceGroup()` so the runtime slot gate has a group keyed to its
 * funKey to scope to (`SlotKeyDiffer.captureForKey` matches groups by `key == funKey`; without one the capture is
 * empty and `finishReloadGate` returns an unconditional ACCEPT; see `VALUE_PROLOGUE_ADMISSION_ENABLED`). That
 * bracket carries a hazard strictly worse than a stale screen: an unbalanced composer is a hard crash.
 *
 * So balance is the primary property, and this class is its structural half, one assertion per exit shape, read
 * off the emitted bytecode rather than argued from the IR:
 *
 *  - a single-return body (which Compose lowers with no group of its own),
 *  - a body with multiple returns (which Compose lowers with its own group and one `endReplaceGroup` per return,
 *    so the two brackets must nest, not cross),
 *  - a non-local return out of an inline lambda (a genuine exit of the function),
 *  - an expression body, and a `when`-expression body,
 *  - an anonymous function whose own `return` targets itself and must be left alone,
 *  - a `throw` path, which escapes unclosed, deliberately, and is pinned here against a hotswan-free control
 *    showing Compose's own group does exactly the same.
 *
 * The dynamic half (a real composition that actually takes these exits, where Compose itself fails loudly on an
 * imbalance) is `RealComposeValueGroupCompositionTest`.
 *
 * Each compile sets the injector's test-only `hotswan.test.valueGroupAdmission` property explicitly. The last test
 * here is the OFF control: with the admission forced off the emitted body must be byte-identical to a hotswan-free
 * compile.
 */
class RealComposeValueGroupBracketTest {

  @get:Rule val tmp = TemporaryFolder()

  @After fun clearAdmissionOverride() {
    System.clearProperty(ADMISSION_PROPERTY)
  }

  /**
   * Every exit shape a value composable can have. Deliberately not annotated `@Reloadable`: the compiles below run
   * in blanket mode, which is the shape that ships.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.ReadOnlyComposable
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    object Sink { @JvmField var last: String = "" }

    // ONE return, and a `remember` — the shape Compose lowers with NO group at all.
    @Composable fun singleReturn(seed: Int): MutableState<Int> {
      val s = remember { mutableStateOf(seed) }
      return s
    }

    // THREE returns — Compose lowers this WITH its own replace group and one `endReplaceGroup` per return,
    // so hotswan's bracket has to nest outside all three.
    @Composable fun multiReturn(seed: Int): Int {
      if (seed < 0) return -1
      val s = remember { mutableStateOf(seed) }
      if (seed == 0) return 0
      return s.value
    }

    // A NON-LOCAL return out of an INLINE lambda — an exit of `nonLocalReturn`, not of the lambda.
    @Composable fun nonLocalReturn(seed: Int): Int {
      listOf(1, 2, 3).forEach { if (it == seed) return it * 10 }
      return 0
    }

    // A `throw` alongside a normal return — the one exit that escapes the group unclosed (see the test).
    @Composable fun throwingValue(seed: Int): Int {
      if (seed < 0) throw IllegalStateException("neg")
      return seed + 1
    }

    // EXPRESSION body, and a `when`-expression body.
    @Composable fun exprBody(seed: Int): Int = seed + 1

    @Composable fun whenBody(seed: Int): String = when (seed) {
      0 -> "zero"
      1 -> "one"
      else -> "many"
    }

    // An anonymous function whose `return` targets ITSELF — must NOT be closed by the outer bracket.
    @Composable fun ownsInnerReturn(seed: Int): Int {
      val f = fun(x: Int): Int {
        if (x > 0) return x * 2
        return 0
      }
      return f(seed)
    }

    // `try`/`finally` around a return — the backend may duplicate the finally, so each duplicated exit must
    // still carry its own close.
    @Composable fun tryFinallyValue(seed: Int): Int {
      try {
        if (seed > 0) return seed
        return -seed
      } finally {
        Sink.last = "fin"
      }
    }

    // DECLINED shapes, kept in the same fixture so the declines are proven against the SAME compile that
    // proves the admissions (a decline asserted in isolation can pass because nothing was adapted at all).
    @Composable @ReadOnlyComposable fun readOnlyValue(seed: Int): Int = seed

    @Composable fun UnitControl(seed: Int) { Sink.last = "u" + seed }
  """

  private fun compile(tag: String, admission: Boolean, hotswan: Boolean = true) = run {
    System.setProperty(ADMISSION_PROPERTY, if (admission) "true" else "false")
    RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("bracket-$tag"),
      moduleName = "bracket$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = if (hotswan) listOf("reloadAdapterBlanket=true") else emptyList(),
      // The fixture inlines `remember`/`forEach` from the shipped (JVM-11) Compose runtime + stdlib.
      jvmTarget = "11",
    )
  }

  /**
   * The value composables the admission must take, each mapped to the number of `return`s in its source that target
   * it. Written by hand, because that count is the contract: the rewrite must emit exactly one `endReplaceGroup` per
   * own exit, plus one for the adapter's own interpreted early return.
   *
   * `ownsInnerReturn` counts 1, not 3: the anonymous function's two returns target itself.
   * `nonLocalReturn` counts 2: the non-local return out of the inline lambda is an exit of the function.
   */
  private val adaptedSubjects = mapOf(
    "singleReturn" to 1,
    "multiReturn" to 3,
    "nonLocalReturn" to 2,
    "throwingValue" to 1, // the `throw` is not a return; see the throw test
    "exprBody" to 1,
    "whenBody" to 1,
    "ownsInnerReturn" to 1,
    "tryFinallyValue" to 2,
  )

  @Test fun `every RETURN in an adapted value body is immediately preceded by endReplaceGroup`() {
    val r = compile("on", admission = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    // Anti-vacuity: without this, every "each return closes" assertion below holds trivially on a body that
    // was never touched.
    for (name in adaptedSubjects.keys) {
      assertTrue(
        "`demo.$name` must be adapted by the VALUE-prologue adapter or this test proves nothing; log:\n" +
          r.pluginLog.filter { "adapter for" in it || "left native" in it }.joinToString("\n"),
        r.pluginLog.any { "VALUE-prologue adapter for `demo.$name`" in it },
      )
    }

    val node = classNodeOf(r)
    for (name in adaptedSubjects.keys) {
      val m = composableMethodOf(node, name)
      val returns = m.instructions.toList().filter { it.opcode in RETURN_OPCODES }
      assertTrue("`$name` must have at least one return instruction", returns.isNotEmpty())
      for ((i, ret) in returns.withIndex()) {
        val previous = nearestPrecedingCall(m, ret)
        assertEquals(
          "`demo.$name` return #$i is not preceded by the group close. EVERY exit of a value body must run " +
            "`Composer.endReplaceGroup()` — a composer left with an open group is a HARD CRASH on device, " +
            "not a stale screen. calls = ${callSequence(m)}",
          "androidx/compose/runtime/Composer.endReplaceGroup",
          previous?.let { "${it.owner}.${it.name}" },
        )
      }
    }
  }

  /**
   * The differential count, which the "every RETURN is preceded by a close" test alone cannot see.
   *
   * A non-local return out of an inline lambda is a real exit of the function, but the JVM inliner routes it to the
   * function's shared exit rather than emitting its own `xRETURN`. So a rewrite that forgot exactly that exit still
   * passes the instruction-adjacency test, while the real composition throws a `ClassCastException`.
   *
   * Counting closes against a hotswan-free control of the same source closes that hole with no guesswork: whatever
   * Compose emits for a body it emits in both compiles, so the difference must be exactly the adapter's own
   * contribution: one open, and one close per source-level exit plus one for the interpreted early return.
   */
  @Test fun `the adapter adds exactly one open and one close per own exit, against a hotswan-free control`() {
    val on = compile("count-on", admission = true)
    assertTrue("compile must succeed: ${on.errors}", on.exitOk)
    val free = compile("count-free", admission = false, hotswan = false)
    assertTrue("control compile must succeed: ${free.errors}", free.exitOk)
    val onNode = classNodeOf(on)
    val freeNode = classNodeOf(free)

    for ((name, ownExits) in adaptedSubjects) {
      val adapted = composableMethodOf(onNode, name)
      val native = composableMethodOf(freeNode, name)
      assertEquals(
        "`demo.$name` must open exactly ONE group more than Compose does on its own — the funKey bracket. " +
          "adapted calls = ${callSequence(adapted)}",
        groupCalls(native, "startReplaceGroup") + 1,
        groupCalls(adapted, "startReplaceGroup"),
      )
      assertEquals(
        "`demo.$name` must close its bracket on EVERY one of its $ownExits source exit(s) PLUS the " +
          "adapter's own interpreted early return — ${ownExits + 1} closes more than the hotswan-free " +
          "lowering emits. A missing one is an exit that leaves the composer with an open group; the JVM " +
          "inliner merges a non-local return into the shared exit, so only this count can see that one. " +
          "adapted calls = ${callSequence(adapted)}",
        groupCalls(native, "endReplaceGroup") + ownExits + 1,
        groupCalls(adapted, "endReplaceGroup"),
      )
    }
  }

  @Test fun `the bracket opens exactly once, on the funKey, before anything else the adapter emits`() {
    val r = compile("open", admission = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val node = classNodeOf(r)

    for (name in adaptedSubjects.keys) {
      val m = composableMethodOf(node, name)
      val insns = m.instructions.toList()
      val starts = insns.withIndex().filter { (_, it) ->
        it is MethodInsnNode && it.owner == COMPOSER && it.name == "startReplaceGroup"
      }
      // `multiReturn`/`nonLocalReturn` also carry Compose's own replace group, so the count is not fixed; what is
      // fixed is that exactly one of them is keyed with hotswan's funKey, and that it is the first group opened
      // (the bracket must contain Compose's, not sit inside it).
      val funKey = adapterFunKey(name)
      val ours = starts.filter { (i, _) -> precedingIntConst(insns, i) == funKey }
      assertEquals(
        "`demo.$name` must open EXACTLY ONE group keyed with its funKey ($funKey); starts = " +
          starts.map { (i, _) -> precedingIntConst(insns, i) },
        1,
        ours.size,
      )
      assertEquals(
        "`demo.$name`'s funKey group must be the FIRST group opened in the body — it has to CONTAIN " +
          "Compose's own replace group (and the consult prologue), never nest inside it",
        starts.first().index,
        ours.single().index,
      )
      // ...and the arming call must sit inside it: a group nothing records is a gate that looks armed and verifies
      // nothing, which is the state the kill switch exists to prevent.
      val record = insns.indexOfFirst {
        it is MethodInsnNode && it.owner == HOTSWAN_BLOCKS && it.name == "recordComposition"
      }
      val consult = insns.indexOfFirst {
        it is MethodInsnNode && it.owner == HOTSWAN_BLOCKS && it.name == "consultValue"
      }
      assertTrue("`demo.$name` must call HotSwanBlocks.recordComposition", record >= 0)
      assertTrue("`demo.$name` must call HotSwanBlocks.consultValue", consult >= 0)
      assertTrue(
        "`demo.$name` must record its composition INSIDE the funKey group and BEFORE the consult",
        ours.single().index < record && record < consult,
      )
      assertEquals(
        "`demo.$name`'s recordComposition must bake the SAME funKey the group is opened with — a baseline " +
          "filed under any other key is one no reload of this composable compares against",
        funKey,
        precedingIntConst(insns, record),
      )
    }
  }

  /**
   * The one exit that is not closed, stated explicitly.
   *
   * A `throw` escapes the bracket with the group still open. That is deliberate and it is what Compose's own codegen
   * does (the control below shows it on a hotswan-free build of the same function), because Compose treats a throw
   * during composition as fatal to that composition and tears the composer down (`ComposerImpl.abortRoot`).
   * Wrapping the body in `try`/`finally` would reshape the lowered body far more than the group does, for a
   * composition that is already dead.
   */
  @Test fun `a throw escapes the group unclosed — exactly as Compose's own group does`() {
    val r = compile("throw", admission = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val adapted = composableMethodOf(classNodeOf(r), "throwingValue")
    val athrow = adapted.instructions.toList().single { it.opcode == Opcodes.ATHROW }
    assertFalse(
      "the throw path is a KNOWN, Compose-identical exposure — if it ever starts closing the group, this " +
        "test is the place to record why. calls = ${callSequence(adapted)}",
      nearestPrecedingCall(adapted, athrow)
        ?.let { "${it.owner}.${it.name}" } == "$COMPOSER.endReplaceGroup",
    )

    // Control: Compose's own multi-return group behaves the same way, so hotswan is matching the platform's
    // discipline rather than inventing a weaker one.
    val control = compile("throw-control", admission = false, hotswan = false)
    assertTrue("control compile must succeed: ${control.errors}", control.exitOk)
    val native = composableMethodOf(classNodeOf(control), "multiReturn")
    assertTrue(
      "control precondition: Compose's own lowering of a multi-return value composable DOES open a replace " +
        "group and close it at each return — calls = ${callSequence(native)}",
      callSequence(native).count { it == "$COMPOSER.endReplaceGroup" } ==
        native.instructions.toList().count { it.opcode in RETURN_OPCODES },
    )
  }

  @Test fun `an inner function's own return is left alone, and the declined shapes stay native`() {
    val r = compile("inner", admission = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val node = classNodeOf(r)

    // The anonymous function lifted out of `ownsInnerReturn`: its `return` targets itself, so the outer bracket must
    // not have touched it. (It has no `Composer` parameter, so it is not a composable method.)
    val inner = node.methods.filter {
      it.name.startsWith("ownsInnerReturn$") && "Landroidx/compose/runtime/Composer;" !in it.desc
    }
    assertTrue("the anonymous function must be lifted to its own method; methods = ${node.methods.map { it.name }}", inner.isNotEmpty())
    for (m in inner) {
      assertTrue(
        "`${m.name}` is a NESTED function whose returns target itself — closing the OUTER composable's " +
          "group there would close a group that function never opened. calls = ${callSequence(m)}",
        callSequence(m).none { it == "$COMPOSER.endReplaceGroup" },
      )
    }

    // `@ReadOnlyComposable` is the shape Compose deliberately keeps groupless; the adapter declines it.
    assertFalse(
      "`demo.readOnlyValue` is `@ReadOnlyComposable` and must be DECLINED — Compose emits no group for that " +
        "shape by contract; log:\n" + r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "VALUE-prologue adapter for `demo.readOnlyValue`" in it },
    )
    assertTrue(
      "`demo.readOnlyValue` must carry no HotSwanBlocks call at all; calls = " +
        callSequence(composableMethodOf(node, "readOnlyValue")),
      callSequence(composableMethodOf(node, "readOnlyValue")).none { it.startsWith(HOTSWAN_BLOCKS) },
    )
    // ...and the Unit control still takes the (unchanged) shell path, so this change is scoped to value bodies.
    assertTrue(
      "control: the Unit composable must still be adapted by the SHELL; log:\n" + r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "generated reloadable adapter for `demo.UnitControl`" in it },
    )
  }

  /**
   * The OFF control. With the admission forced off the pass must not touch a single value body: not "declines but
   * still splices something".
   */
  @Test fun `with the admission off every value body is byte-identical to a hotswan-free compile`() {
    val off = compile("off", admission = false)
    assertTrue("compile must succeed: ${off.errors}", off.exitOk)
    val free = compile("free", admission = false, hotswan = false)
    assertTrue("control compile must succeed: ${free.errors}", free.exitOk)

    assertTrue(
      "no value composable may be adapted while the admission is off; log:\n" + off.pluginLog.joinToString("\n"),
      off.pluginLog.none { "VALUE-prologue adapter for" in it },
    )
    // Anti-vacuity: the pass did run on this compile (it adapted the Unit control).
    assertTrue(
      "the adapter pass must have run — otherwise 'nothing was adapted' says nothing",
      off.pluginLog.any { "generated reloadable adapter for `demo.UnitControl`" in it },
    )

    val withHotswan = classNodeOf(off)
    val without = classNodeOf(free)
    for (name in adaptedSubjects.keys + listOf("readOnlyValue")) {
      assertEquals(
        "`demo.$name` must be byte-for-byte the hotswan-free Compose lowering (call-sequence identity) " +
          "while the admission is off — nothing added, nothing moved",
        callSequence(composableMethodOf(without, name)),
        callSequence(composableMethodOf(withHotswan, name)),
      )
    }
  }

  // ───────────────────────────── Bytecode helpers ─────────────────────────────

  private fun classNodeOf(r: RealComposeK2Compiler.Result): ClassNode {
    val bytes = requireNotNull(r.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in ${r.classesDir}" }
    val node = ClassNode()
    ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return node
  }

  /** The one Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(node: ClassNode, name: String): MethodNode =
    node.methods.single { it.name == name && "Landroidx/compose/runtime/Composer;" in it.desc }
      .also { assertNotNull("no composable method `$name`", it) }

  private fun callSequence(m: MethodNode): List<String> =
    m.instructions.toList().filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }

  /** How many times [m] invokes `Composer.[name]`: the bracket-balance count. */
  private fun groupCalls(m: MethodNode, name: String): Int =
    m.instructions.toList().count { it is MethodInsnNode && it.owner == COMPOSER && it.name == name }

  /** The nearest [MethodInsnNode] before [at] in linear instruction order, or null. */
  private fun nearestPrecedingCall(m: MethodNode, at: AbstractInsnNode): MethodInsnNode? {
    val insns = m.instructions.toList()
    for (i in insns.indexOf(at) - 1 downTo 0) (insns[i] as? MethodInsnNode)?.let { return it }
    return null
  }

  /** The int constant pushed nearest before instruction [index]: the funKey for the group/record calls. */
  private fun precedingIntConst(insns: List<AbstractInsnNode>, index: Int): Int? {
    for (i in index - 1 downTo 0) {
      val n = insns[i]
      when {
        n is org.jetbrains.org.objectweb.asm.tree.LdcInsnNode && n.cst is Int -> return n.cst as Int
        n is org.jetbrains.org.objectweb.asm.tree.IntInsnNode &&
          (n.opcode == Opcodes.BIPUSH || n.opcode == Opcodes.SIPUSH) -> return n.operand
        n is InsnNode && n.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 ->
          return n.opcode - Opcodes.ICONST_0
      }
    }
    return null
  }

  /**
   * The funKey the injector bakes for `demo.<name>(kotlin.Int)`. Written out of the same contract string the
   * subjects sidecar publishes, by hand, so the test cannot agree with a wrong derivation.
   */
  private fun adapterFunKey(name: String): Int = "demo.$name(kotlin.Int)".hashCode()

  private companion object {
    const val ADMISSION_PROPERTY = "hotswan.test.valueGroupAdmission"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val HOTSWAN_BLOCKS = "com/skydoves/compose/hotswan/reload/HotSwanBlocks"
    val RETURN_OPCODES = Opcodes.IRETURN..Opcodes.ARETURN
  }
}
