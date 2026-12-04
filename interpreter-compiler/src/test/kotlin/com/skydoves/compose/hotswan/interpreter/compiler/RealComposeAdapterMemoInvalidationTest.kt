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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * ## The adapter must not freeze a memoised lambda that captures a parameter
 *
 * Compose's `$dirty` skip mask has two uses. Forwarded to a child as `$dirty and <mask>`, a `0` reads as
 * `ParamState.Uncertain` ("assume changed"), which is conservative and matches the op-stream interpreter's own
 * `changed = 0` dispatch. But the same mask also feeds the invalidation predicate of `Composer.cache(invalid, ...)`,
 * which every intrinsic `remember` and every memoised lambda folds down to `(($dirty and 14) == 4)`. There a
 * constant `0` inverts the meaning: `((0 and 14) == 4)` is a compile-time `false`, i.e. "this parameter definitely
 * did not change", i.e. never invalidate. The memoised lambda would be returned forever, still holding the parameter
 * values it captured the first time.
 *
 * ### Not a hot-reload-only bug
 *
 * Nothing here reloads: one module, one file, one composition, no delta, no socket, no device. Any ordinary runtime
 * parameter change would hit it (a theme toggle leaving an adapted `HorizontalDivider` drawing its old colour),
 * because it would be a defect of the adapted app itself. The same folded predicate is handled on the Android leg by
 * `StackInterpreter.voidStaticParamStateFieldsBelow`.
 *
 * ### What these tests assert, and why behaviourally
 *
 * The failure is a constant fold: every structural gate passes, the build is green, and the emitted bytecode is
 * valid. So the tests do the one thing a fold cannot fake: they load the emitted classes, run a real headless
 * composition against a real `Recomposer`, and compare the adapted module against a hotswan-free control compiled
 * from byte-identical source. The control is stock Compose, so it defines the right answer.
 *
 * ### Mutations each test catches
 *
 * - `BaselineRemapper.maskFor` returning `0` unconditionally: `REPAIR` fails with `rendered` frozen at the
 *   first value.
 * - `dirtyPrologueEndIdx` returning `startIdx` unconditionally (deleting Compose's `$dirty` prologue so the shell
 *   has no real mask to pass): `REPAIR` fails the same way, and `PLACEMENT` fails on the missing
 *   `Composer.changed*` call.
 * - The honest mask applied outside `cache` too (dropping the scoping): `PARITY` fails, because a child then
 *   receives a real mask, starts skipping, and stops running its body every pass.
 */
class RealComposeAdapterMemoInvalidationTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * `Subject` is the real shape reduced to runtime-only types: it memoises a lambda capturing its own parameter and
   * hands it to a child that invokes it (`HorizontalDivider(thickness, color)` wrapping
   * `Canvas { drawLine(color, ...) }`). Everything else in it prices the repair: a skippable child (does it still
   * refuse to skip?), an unkeyed `remember` (did the shell's restored prologue shift the body's slots?), and a
   * `DisposableEffect` keyed on the parameter (did anything restart spuriously?).
   */
  private val fixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.DisposableEffect
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import kotlin.coroutines.EmptyCoroutineContext

    object Probe {
      @JvmField val rendered: ArrayList<String> = ArrayList()
      @JvmField val lambdaIds: LinkedHashSet<Int> = LinkedHashSet()
      @JvmField var childRuns: Int = 0
      @JvmField var nativeChildRuns: Int = 0
      @JvmField var subjectRuns: Int = 0
      @JvmField var effectStarts: Int = 0
      @JvmField var effectDisposes: Int = 0
      @JvmField val kept: ArrayList<Int> = ArrayList()
      @JvmField val defaulted: ArrayList<String> = ArrayList()
      @JvmField var seq: Int = 0
    }

    // A DEFAULTED parameter: Compose reroutes its reads through a `var <p> = <p>` SHADOW local and probes
    // THAT in the `${'$'}dirty` prologue, so the harvest has to resolve the shadow to the same parameter index.
    // Passed explicitly by the caller, so the value really varies rather than sitting on its default.
    @Composable fun DefaultedSubject(shown: String = "x") { DefaultedLeaf { shown } }

    @Composable fun DefaultedLeaf(body: () -> String) { Probe.defaulted.add(body()) }

    @Composable fun Leaf(body: () -> String) {
      Probe.lambdaIds.add(System.identityHashCode(body))
      Probe.rendered.add(body())
    }

    @Composable fun SkippableChild(tag: String) { Probe.childRuns++ }

    // A member `@Composable` that READS its LIVE-INSTANCE receiver: the adapter declines it
    // (`RECEIVER_CAPTURE` — an instance receiver has no compile-time value the extracted baseline could
    // substitute), so this one keeps its native skip envelope and is therefore the only child whose SKIP
    // DECISION is still its own — i.e. the only observable of the change-mask its adapted parent actually
    // handed it. An EXTENSION composable would be adapted, so a LIVE-INSTANCE member is the shape that keeps
    // this property, and the COST assertion below pins the control value too so the comparison cannot be
    // vacuous.
    class NativeChildHost(@JvmField val step: Int) {
      @Composable fun SkippableNativeChild(tag: String) { Probe.nativeChildRuns += step }
    }

    val nativeChildHost: NativeChildHost = NativeChildHost(1)

    @Composable fun Subject(tag: String) {
      Probe.subjectRuns++
      Leaf { tag }
      SkippableChild(tag)
      nativeChildHost.SkippableNativeChild(tag)
      val kept = remember { ++Probe.seq }
      Probe.kept.add(kept)
      DisposableEffect(tag) { Probe.effectStarts++; onDispose { Probe.effectDisposes++ } }
    }

    @Composable fun Root(state: MutableState<String>) {
      Subject(state.value)
      DefaultedSubject(state.value)
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      @JvmField val trace: ArrayList<String> = ArrayList()

      private val tag = mutableStateOf("A")
      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent { Root(tag) }
        snap("start")
      }

      fun retag(v: String) { tag.value = v; repeat(3) { pump() }; snap("retag") }

      fun forceRecompose() {
        val c = composition ?: return
        c.invalidateAll()
        repeat(3) { pump() }
        snap("force")
      }

      private fun snap(label: String) {
        trace.add(
          label + "|rendered=" + Probe.rendered.joinToString(",") + "|lambdaIds=" + Probe.lambdaIds.size +
            "|subjectRuns=" + Probe.subjectRuns + "|childRuns=" + Probe.childRuns +
            "|nativeChildRuns=" + Probe.nativeChildRuns +
            "|kept=" + Probe.kept.joinToString(",") + "|effectStarts=" + Probe.effectStarts +
            "|effectDisposes=" + Probe.effectDisposes +
            "|defaulted=" + Probe.defaulted.joinToString(","),
        )
      }

      private fun pump() {
        Snapshot.sendApplyNotifications()
        val c = composition ?: return
        if (pending.isNotEmpty()) {
          val changed = LinkedHashSet(pending)
          pending.clear()
          c.recordModificationsOf(changed)
        }
        if (c.recompose()) c.applyChanges()
      }

      fun dispose() { handle?.dispose(); handle = null; composition?.dispose(); composition = null }
    }
  """

  private data class Run(val result: RealComposeK2Compiler.Result, val trace: List<String>) {
    /** The metrics after the final step, parsed out of the harness's own trace line. */
    fun metric(name: String): String =
      trace.last().split("|").first { it.startsWith("$name=") }.substringAfter("=")

    fun int(name: String): Int = metric(name).toInt()

    fun list(name: String): List<String> = metric(name).let { if (it.isEmpty()) emptyList() else it.split(",") }
  }

  /**
   * Composes the fixture for real. The step order is deliberate: `force` with nothing changed comes first, so a
   * repair that simply invalidates the memo on every pass (the cheap alternative) shows up as lambda-identity churn
   * on that step rather than hiding behind the step that legitimately changes the tag.
   */
  private fun run(tag: String, adapt: Boolean): Run {
    val result = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-$tag"),
      moduleName = "memo$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = if (adapt) listOf("reloadAdapterBlanket=true") else emptyList(),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${result.errors}", result.exitOk)
    val adapted = result.pluginLog.any { "generated reloadable adapter for `demo.Subject`" in it }
    assertEquals("the adapter must be ${if (adapt) "ON" else "OFF"} or the experiment proves nothing", adapt, adapted)

    val loader = RealComposeK2Compiler.classLoaderFor(result)
    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    harness.getMethod("forceRecompose").invoke(instance)
    harness.getMethod("retag", String::class.java).invoke(instance, "B")
    harness.getMethod("forceRecompose").invoke(instance)
    @Suppress("UNCHECKED_CAST")
    val trace = (harness.getField("trace").get(instance) as ArrayList<String>).toList()
    harness.getMethod("dispose").invoke(instance)
    println("[adapt=$adapt] " + trace.joinToString("\n           "))
    return Run(result, trace)
  }

  /**
   * `REPAIR`: the gate. The last value the memoised lambda produced must be the current parameter, and the
   * adapted module must agree with stock Compose about it.
   */
  @Test fun `REPAIR - a memoised lambda re-runs when its captured parameter changes`() {
    val control = run("off", adapt = false)
    val adapted = run("on", adapt = true)

    assertEquals(
      "CONTROL (stock Compose) must end on the new tag, or the fixture does not exercise the defect",
      "B",
      control.list("rendered").last(),
    )
    assertEquals(
      "ADAPTED must end on the new tag too. Frozen at \"A\" means `Composer.cache`'s invalidation " +
        "predicate folded to a compile-time `false` — the memoised lambda still holds the parameter " +
        "value it captured when it was first built.",
      "B",
      adapted.list("rendered").last(),
    )
    assertEquals(
      "…and the same for a memo capturing a DEFAULTED parameter, which Compose probes through its `var <p> " +
        "= <p>` SHADOW rather than through the parameter. That is not a corner: it is `Icon`'s `tint` and " +
        "any defaulted `iconRotation`-style parameter, and a harvest that resolves only the parameter leaves " +
        "exactly those frozen.",
      control.list("defaulted").last(),
      adapted.list("defaulted").last(),
    )
    assertEquals("the control must actually change, or that assertion is vacuous", "B", control.list("defaulted").last())
  }

  /**
   * `COST`: what the repair costs.
   *
   * - lambdaIds = 2: the memo is rebuilt exactly once, on the pass where the parameter actually changed. Two
   *   `force` steps with an unchanged parameter rebuild nothing, so an adapted composable's lambda keeps its
   *   identity: children keyed on it keep skipping and `DisposableEffect`/`LaunchedEffect`/`pointerInput` keyed on
   *   it do not restart. (Substituting an all-`Different` constant for the predicate would read 4 here, one per
   *   pass.)
   * - effectStarts = 2, effectDisposes = 1: exactly one restart, on the real change. Identical to control.
   * - kept: the unkeyed `remember` returns the same value on every pass, which shows the shell's restored `$dirty`
   *   prologue did not shift the body's own slots.
   */
  @Test fun `COST - the repair rebuilds the memo once, keeps remember state, restarts no effect`() {
    val control = run("off", adapt = false)
    val adapted = run("on", adapt = true)

    assertEquals("the memo is rebuilt exactly once — on the pass that changed the parameter", 2, adapted.int("lambdaIds"))
    assertEquals("no spurious effect restart", control.int("effectStarts"), adapted.int("effectStarts"))
    assertEquals("no spurious effect dispose", control.int("effectDisposes"), adapted.int("effectDisposes"))
    assertEquals(
      "the unkeyed `remember` must survive every pass — a shifted slot would hand back a fresh value",
      List(adapted.list("kept").size) { "1" },
      adapted.list("kept"),
    )
    assertEquals(
      "a child that kept its own skip envelope must skip exactly as often as it does under stock Compose: " +
        "`changed = 0` does not mean \"run anyway\", it means \"work it out yourself\", and it works out the " +
        "same answer. So the parity constant costs a `Composer.changed` call, never a lost skip.",
      control.int("nativeChildRuns"),
      adapted.int("nativeChildRuns"),
    )
    assertEquals(
      "…and the control must actually SKIP, or the equality above compares two non-skips and proves " +
        "nothing. Three passes, one real change: a skipping child runs exactly once.",
      1,
      control.int("nativeChildRuns"),
    )
  }

  /**
   * `PARITY`: the op-stream contract this must not disturb, pinned on the bytecode that ships.
   *
   * `OpStreamInterpreter.dispatchComposable` pushes a literal `0` for every child it dispatches. The compiled
   * baseline has to push `0` too, or a reloaded body and the compiled body it replaces would tell a child two
   * different things, and the difference is not cosmetic: a child told `Uncertain` runs `Composer.changed(p)` and
   * therefore consumes a slot that a child told `Same`/`Different` does not, so the slot signature the reload gate
   * captured from the baseline would stop matching the reloaded run.
   *
   * A runtime probe cannot see this: `changed = 0` does not stop a child skipping, it only makes the child work the
   * answer out itself, and it works out the same answer. So the assertion is structural: every in-module composable
   * call must push its `changed` argument with `ICONST_0`, except the ones Compose emits inside its own
   * `endRestartGroup().updateScope { }` restart lambda, which are native code this adapter never touches and which
   * push `updateChangedFlags(...)`.
   */
  @Test fun `PARITY - an adapted body still dispatches every child with a literal changed = 0`() {
    val adapted = run("on", adapt = true)
    val dispatches = childDispatches(adapted.result.bytesOf("demo/ScreenKt")!!)

    val fromBaseline = dispatches.filter { it.pushedBy != UPDATE_CHANGED_FLAGS }
    assertTrue(
      "the extracted baselines must actually dispatch children, or this test passes vacuously — got $dispatches",
      fromBaseline.size >= 3,
    )
    assertEquals(
      "every child dispatched out of an extracted baseline must be handed a literal `0`. Anything else means " +
        "the honest mask leaked out of the `Composer.cache` predicate it was introduced for, which is the " +
        "op-stream parity break this fix exists to avoid.",
      emptyList<Dispatch>(),
      fromBaseline.filter { it.pushedBy != ICONST_0 },
    )
  }

  /**
   * `PLACEMENT`: where the change-tracking lives.
   *
   * Rebuilding the honest mask in the shell, by keeping Compose's `$dirty` prologue there, would put N
   * change-tracking slots (where `Composer.changed(p)` runs) back into the composable's outer restart group, the
   * group this adapter reduces to nothing but its recompose scope: `[RecomposeScopeImpl]` would become
   * `[RecomposeScopeImpl, Sink, String]` (see `ComposeMemoizationSlotCensusNativeTest`).
   *
   * The change-tracking therefore lives below, inside the funKey group, next to the `Composer.cache` that consumes
   * it, which is where Compose itself puts it when a memoised lambda captures a local rather than a parameter. So
   * this test pins both halves at once, on the bytecode that ships:
   *  - the shell (`Subject`) asks the composer nothing about its parameters, and
   *  - the extracted baseline (the `Subject$lambda$N` the block is lowered to) asks it about them.
   *
   * Either half alone is satisfiable by a broken build: no `changed` anywhere is the frozen memo, and `changed` in
   * both places is the slot regression.
   */
  @Test fun `PLACEMENT - change-tracking lives in the extracted block, never in the shell`() {
    val adapted = run("on", adapt = true)
    val bytes = adapted.result.bytesOf("demo/ScreenKt")
    assertNotNull("the fixture's file class must have been emitted", bytes)
    val calls = composerCallsIn(bytes!!)

    val shell = calls["Subject"].orEmpty()
    assertEquals(
      "the adapted shell must ask the composer NOTHING about its parameters — a `changed`/`changedInstance` " +
        "here is a change-tracking slot in the callee's OUTER restart group, which the census pins empty. " +
        "Found $shell",
      emptyList<String>(),
      shell.filter { it == "changed" || it == "changedInstance" },
    )

    val blockProbes = calls.entries
      .filter { it.key.startsWith("Subject\$lambda") }
      .flatMap { it.value }
      .filter { it == "changed" || it == "changedInstance" }
    assertTrue(
      "the extracted baseline must ask the composer whether its captured parameter changed, or the " +
        "`Composer.cache` predicate inside it has no answer and the memo is frozen again — found " +
        calls.filterKeys { it.startsWith("Subject") },
      blockProbes.isNotEmpty(),
    )
  }

  /** Every `androidx.compose.runtime.Composer` method each method of [classBytes] invokes, in order. */
  private fun composerCallsIn(classBytes: ByteArray): Map<String, List<String>> {
    val out = LinkedHashMap<String, MutableList<String>>()
    ClassReader(classBytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(
          access: Int,
          name: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): MethodVisitor {
          val calls = out.getOrPut(name) { mutableListOf() }
          return object : MethodVisitor(Opcodes.ASM9) {
            override fun visitMethodInsn(
              opcode: Int,
              owner: String,
              mName: String,
              desc: String,
              isInterface: Boolean,
            ) {
              if (owner == COMPOSER_INTERNAL) calls += mName
            }
          }
        }
      },
      0, // full code: the prologue is an instruction, not a signature
    )
    return out
  }

  private data class Dispatch(val from: String, val callee: String, val pushedBy: String)

  /**
   * Every call in [classBytes] to an in-module `@Composable` (a `demo/ScreenKt` method taking a `Composer`
   * and a `changed` int), tagged with the instruction that pushed the `changed` argument. Read from real
   * bytecode, because the question is what shipped, not what the IR intended.
   */
  private fun childDispatches(classBytes: ByteArray): List<Dispatch> {
    val out = mutableListOf<Dispatch>()
    ClassReader(classBytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(
          access: Int,
          name: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
          private var prev: String = "?"

          override fun visitInsn(opcode: Int) { prev = if (opcode == Opcodes.ICONST_0) ICONST_0 else "insn:$opcode" }
          override fun visitVarInsn(opcode: Int, varIndex: Int) { prev = "var:$opcode:$varIndex" }
          override fun visitIntInsn(opcode: Int, operand: Int) { prev = "int:$opcode:$operand" }
          override fun visitLdcInsn(value: Any?) { prev = "ldc:$value" }
          override fun visitFieldInsn(o: Int, ow: String, n: String, d: String) { prev = "field:$n" }
          override fun visitTypeInsn(o: Int, t: String) { prev = "type:$t" }
          override fun visitJumpInsn(o: Int, l: org.objectweb.asm.Label?) { prev = "jump:$o" }

          override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            mName: String,
            desc: String,
            isInterface: Boolean,
          ) {
            // Only the plain `(..., Composer, changed)` shape: for a callee with defaults the last int pushed is
            // `$default`, not `$changed`, so `prev` would name the wrong argument. Excluding that shape keeps the pin
            // honest; the fixture still dispatches four children through the plain shape, which the non-vacuity
            // assertion below requires.
            val tail = desc.substringAfter("Landroidx/compose/runtime/Composer;", "")
            if (owner == MODULE_INTERNAL && tail.startsWith("I)")) {
              out += Dispatch(name, mName, prev)
            }
            prev = if (mName == "updateChangedFlags") UPDATE_CHANGED_FLAGS else "call:$mName"
          }
        }
      },
      0, // full code: a dispatch is an instruction, not a signature
    )
    return out
  }

  private companion object {
    const val COMPOSER_INTERNAL = "androidx/compose/runtime/Composer"
    const val MODULE_INTERNAL = "demo/ScreenKt"
    const val ICONST_0 = "ICONST_0"
    const val UPDATE_CHANGED_FLAGS = "call:updateChangedFlags"
  }
}
