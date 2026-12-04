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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The value adapter's group bracket, checked in a real composition (the half a bytecode test cannot give).
 *
 * `RealComposeValueGroupBracketTest` checks the bracket is emitted at every exit. This checks the three things only
 * a running Compose runtime can say, by taking each exit for real:
 *
 *  1. The composer stays balanced. Compose fails loudly on an unbalanced group, hardest on the second pass, when
 *     the slot table is re-read rather than written. So the fixture composes bodies that between them take every
 *     exit shape (a single return, all three arms of a multi-return, an inline-lambda non-local return and that
 *     same body's tail return, and a `when`-expression body), and then a real recomposition re-enters all of them,
 *     this time with the subject taking the adapter's own interpreted early return. An imbalance in any of those
 *     closes makes Compose throw here.
 *  2. The value subject's funKey is a live group key. That is what `SlotKeyDiffer.captureForKey(handle, funKey)`
 *     matches on, so it is the difference between a gate that can be armed and `finishReloadGate`'s unconditional
 *     `no-pending-mark` accept (see `ReloadableAdapterInjector.VALUE_PROLOGUE_ADMISSION_ENABLED`). It is the
 *     deliberate flip of `RealComposeValueSubjectGateTest`'s negative assertion, reached only with the admission
 *     forced on.
 *  3. Containment. The value body's `remember` slot lands in its own group instead of the caller's run, so an
 *     interpreted body with a different slot footprint cannot displace the caller's later `remember`s. The
 *     installed block writes zero slots where the compiled body writes one (an under-run that would otherwise
 *     shift the caller), and the caller's `remember`s after the call must still read their own values.
 *
 * ### Harness notes
 *
 * One recomposition cycle is all this test needs, and it spends it on the highest-value one: the install, which is
 * both a real recomposition and the interpreted exit.
 *
 * The composition is `:testbench`'s `com.skydoves.compose.hotswan.testbench.Harness`, which the fixture below wraps
 * in a thin `object Harness` shim.
 *
 * "Did a composable body actually run?" is answered by `pumpLog`'s `bodyRuns=` field (a
 * `CompositionObserver.onScopeEnter` count taken at the source), not by `recomposed=true`: under a read-observing
 * pump `ControlledComposition.recompose()` reports applier changes, not body runs, and reads `false` even while the
 * body runs.
 *
 * The admission ships off; the ON path is reached through the injector's test-only
 * `hotswan.test.valueGroupAdmission` property, which is cleared again after every test.
 */
class RealComposeValueGroupCompositionTest {

  @get:Rule val tmp = TemporaryFolder()

  @After fun clearAdmissionOverride() {
    System.clearProperty(ADMISSION_PROPERTY)
  }

  /** Source-signature contracts, written by hand so the test cannot agree with a wrong key derivation. */
  private val valueContract = "demo.valueSubject(kotlin.Int)"
  private val multiContract = "demo.multiReturn(kotlin.Int)"
  private val nonLocalContract = "demo.nonLocalReturn(kotlin.Int)"
  private val whenContract = "demo.whenBody(kotlin.Int)"
  private val callerContract = "demo.Caller(kotlin.Int)"

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.reload.HotSwanBlocks
    import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness

    object Sink { @JvmField var last: String = "" }

    // ONE return + a `remember` — the shape Compose lowers with NO group of its own, i.e. the one whose slot
    // would land in the CALLER's run without its own group. This is the reload SUBJECT.
    @Composable fun valueSubject(seed: Int): MutableState<Int> {
      val s = remember { mutableStateOf(seed) }
      return s
    }

    // THREE returns, one of them after a `remember` — Compose lowers this WITH its own replace group, so
    // hotswan's bracket has to nest around Compose's and close after it on every path.
    @Composable fun multiReturn(seed: Int): Int {
      if (seed < 0) return -1
      val s = remember { mutableStateOf(seed) }
      if (seed == 0) return 0
      return s.value * 2
    }

    // A NON-LOCAL return out of an inline lambda, plus the tail return the lambda does not reach.
    @Composable fun nonLocalReturn(seed: Int): Int {
      listOf(1, 2, 3).forEach { if (it == seed) return it * 10 }
      return 0
    }

    // An EXPRESSION body (a `when`), which Compose lowers into a block body with a single return.
    @Composable fun whenBody(seed: Int): String = when (seed) {
      0 -> "zero"
      1 -> "one"
      else -> "many"
    }

    // The CALLER: its own `remember`s sit BEFORE and AFTER the value calls, which is what makes a displaced
    // callee slot observable. Every value body below is called at least once per exit shape.
    @Composable fun Caller(seed: Int) {
      val before = remember { "B" }
      val s = valueSubject(seed)
      val negative = multiReturn(-1)   // exit 1: the early `return -1`
      val zero = multiReturn(0)        // exit 2: the `return 0` AFTER the remember
      val positive = multiReturn(5)    // exit 3: the tail `return s.value * 2`
      val hit = nonLocalReturn(2)      // the NON-LOCAL exit out of the inline lambda
      val miss = nonLocalReturn(9)     // …and that body's tail return
      val w = whenBody(1)              // the expression-body exit
      val after = remember { "AFTER" }
      Sink.last = before + "|" + s.value + "|" + negative + "|" + zero + "|" + positive + "|" + hit +
        "|" + miss + "|" + w + "|" + after
    }

    // The fixture-side SHIM over the extracted harness (`:testbench`). Everything the
    // composition host does now lives in `ComposeHarness`; what stays here is the only part that names
    // fixture-local declarations — this fixture's root composable, its `Sink`, its `HotSwanBlocks` — plus
    // the `@JvmField` re-exports, because the test drives all of it reflectively through the child loader.
    // The three lists are the harness's own instances, so `snapshot()`'s clear-and-refill is visible here.
    object Harness {
      private val harness = ComposeHarness(render = { Sink.last }) { Caller(7) }

      @JvmField val groupDump: List<String> = harness.groupDump

      @JvmField val rendered: List<String> = harness.rendered

      @JvmField val pumpLog: List<String> = harness.pumpLog

      fun start() {
        harness.start()
      }

      /**
       * Publish an interpreted body for [key] exactly as an accepted socket install does (block map + per-key
       * generation bump), then let the composition settle. The block writes NO slot where the compiled body
       * writes one — the under-run that would displace the CALLER's later `remember`s — and it returns a
       * different value, so "the interpreted body ran" is observable rather than assumed.
       */
      fun installValueBlock(key: Int) {
        val block: (Any?, Composer, Int) -> Any? = { seed, _, _ -> mutableStateOf((seed as Int) + 100) }
        HotSwanBlocks.installBlock(key, block)
        // `settle()` pumps until the composition REPORTS a fixed point and throws if it never reaches
        // one; `repeat(3) { pump() }` would only guess, the way a fixed `sleep` guesses.
        harness.settle()
        harness.snapshot()
      }

      fun dispose() {
        harness.dispose()
      }
    }
  """

  /**
   * The extracted headless-Compose harness the fixture's `object Harness` shim wraps. The same list goes to the
   * compile (so `ComposeHarness` resolves) and to the child loader (so it can be loaded); see
   * [RealComposeK2Compiler.testbenchJars].
   */
  private val testbench = RealComposeK2Compiler.testbenchJars()

  private fun compile(tag: String, admission: Boolean): RealComposeK2Compiler.Result {
    System.setProperty(ADMISSION_PROPERTY, if (admission) "true" else "false")
    return RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("valuegroup-$tag"),
      moduleName = "valuegroup$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // The fixture inlines `remember`/`forEach` from the shipped (JVM-11) Compose runtime + stdlib.
      jvmTarget = "11",
      extraClasspath = testbench,
    )
  }

  /** The rendered line every pass must produce off the compiled bodies: every exit shape, in order. */
  private val compiledRender = "B|7|-1|0|10|20|0|one|AFTER"

  @Test fun `a bracketed value composable composes and reloads with a balanced composer and contained slots`() {
    val r = compile("live", admission = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // Anti-vacuity: every assertion below is about bodies this pass rewrote.
    for (name in listOf("valueSubject", "multiReturn", "nonLocalReturn", "whenBody")) {
      assertTrue(
        "`demo.$name` must be adapted or this test proves nothing; log:\n" +
          r.pluginLog.filter { "adapter for" in it }.joinToString("\n"),
        r.pluginLog.any { "VALUE-prologue adapter for `demo.$name`" in it },
      )
    }

    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    val valueKey = valueContract.hashCode()
    val multiKey = multiContract.hashCode()

    // ── Pass 1: initial composition. Every compiled exit shape runs here, in one composer. ─────────────
    // If any of them failed to close its group, Compose's own group bookkeeping fails inside `setContent`.
    harness.getMethod("start").invoke(instance)
    val firstDump = dumpOf(harness, instance)
    assertEquals(
      "every exit shape must render its own value — a wrong one here means an exit was mis-rewritten, not " +
        "merely unbalanced",
      compiledRender,
      renderedOf(harness, instance).last(),
    )

    // (2) The funKey is a group key: the deliberate flip of `RealComposeValueSubjectGateTest`.
    assertTrue(
      "the VALUE subject's funKey ($valueKey) must be a live GROUP key: that is exactly what " +
        "`SlotKeyDiffer.captureForKey(handle, funKey)` matches on, and without it `install` stores no " +
        "baseline, `pendingGates` never arms and `finishReloadGate` answers `no-pending-mark` ACCEPT. " +
        "dump = $firstDump",
      keysIn(firstDump).contains(valueKey.toString()),
    )
    assertEquals(
      "each of `multiReturn`'s THREE call sites must own its own funKey-keyed group — `captureForKey` " +
        "collects every matching instance and `finishReloadGate` compares them per root. dump = $firstDump",
      3,
      keysIn(firstDump).count { it == multiKey.toString() },
    )
    for ((label, contract) in listOf("nonLocalReturn" to nonLocalContract, "whenBody" to whenContract)) {
      assertTrue(
        "`$label`'s funKey (${contract.hashCode()}) must be a group key too — its exit shape must not have " +
          "skipped the bracket. dump = $firstDump",
        keysIn(firstDump).contains(contract.hashCode().toString()),
      )
    }

    // (3) Containment: the value body's remembered state sits in its group, not the caller's own-slot run.
    val valueSlots = slotsOf(firstDump, valueKey).single()
    assertTrue(
      "the value composable's `remember`ed state must land in its OWN group's slots — that is what stops a " +
        "slot divergence in an interpreted value body from displacing the CALLER's later `remember`s. " +
        "value group slots = $valueSlots",
      valueSlots.any { "State" in it },
    )
    val callerSlots = slotsOf(firstDump, callerContract.hashCode()).single()
    assertFalse(
      "…and the CALLER's own-slot run must no longer carry it. This assertion is the whole point of the " +
        "bracket: while the value body was groupless its slot was interior to this run, so a shorter " +
        "interpreted run shifted everything after it. caller slots = $callerSlots, dump = $firstDump",
      callerSlots.any { "State" in it },
    )

    // ── Pass 2: a real recomposition, on the interpreted exit ──────────────────────────────────────────
    // This is the pass an imbalance is fatal in: the slot table is re-read, every bracketed body re-enters its
    // group, and the subject takes a different exit than pass 1 did (the adapter's own early return) with a
    // different slot footprint (zero, against the compiled body's one).
    harness.getMethod("installValueBlock", Int::class.javaPrimitiveType).invoke(instance, valueKey)
    val pumps = pumpsOf(harness, instance)
    assertTrue(
      "the install must have driven a real recomposition — a pass that recomposed nothing would make every " +
        "assertion below a restatement of pass 1. This counts BODY RUNS (`CompositionObserver.onScopeEnter`), " +
        "not `recompose()`'s boolean: that boolean reports applier changes, and this fixture's applier " +
        "receives none, so it reads `false` through a recomposition that demonstrably happened. pumps = $pumps",
      pumps.any { bodyRunsIn(it) > 0 },
    )
    val afterInstall = renderedOf(harness, instance).last()
    assertTrue(
      "the installed interpreted block must RUN (its value is 107, not the compiled body's 7) — otherwise " +
        "the interpreted early-return exit was never taken and its group close was never executed. " +
        "rendered = ${renderedOf(harness, instance)}",
      afterInstall.startsWith("B|107|"),
    )
    assertEquals(
      "CONTAINMENT, the hard way: the interpreted block writes ZERO slots where the compiled body writes " +
        "one. Before the bracket that under-run shifted the CALLER's later slots and its " +
        "`remember { \"AFTER\" }` read the callee's leftover `MutableState`. Inside its own group it " +
        "displaces nothing, and every OTHER value body must be untouched by the reload.",
      compiledRender.replaceFirst("|7|", "|107|"),
      afterInstall,
    )
    val finalDump = dumpOf(harness, instance)
    assertTrue(
      "the value subject's group must still exist after the reload — it is what a later " +
        "`finishReloadGate` capture compares against. dump = $finalDump",
      keysIn(finalDump).contains(valueKey.toString()),
    )
    assertFalse(
      "…and the caller's own-slot run must STILL be free of the callee's state after the reload. " +
        "caller slots = ${slotsOf(finalDump, callerContract.hashCode()).single()}",
      slotsOf(finalDump, callerContract.hashCode()).single().any { "State" in it },
    )

    harness.getMethod("dispose").invoke(instance)
  }

  /**
   * The OFF control, in a real composition. With the admission off the same fixture must compose to the same
   * rendered result and expose no funKey-keyed group for the value subject (the state
   * `RealComposeValueSubjectGateTest` pins statically), re-checked here against the live slot table so the ON test
   * above cannot be read as "the bracket changed what the compiled bodies compute".
   */
  @Test fun `with the admission off the same fixture renders identically and owns no funKey group`() {
    val r = compile("off", admission = false)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "no value composable may be adapted while the admission is off; log:\n" +
        r.pluginLog.filter { "adapter for" in it }.joinToString("\n"),
      r.pluginLog.none { "VALUE-prologue adapter for" in it },
    )

    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    val dump = dumpOf(harness, instance)
    assertEquals(
      "the bracket must be BEHAVIOUR-neutral for the compiled path: with it off, the same fixture renders " +
        "exactly what it renders with it on",
      compiledRender,
      renderedOf(harness, instance).last(),
    )
    assertFalse(
      "with the admission off a value composable owns no funKey-keyed group, so `captureForKey` returns an " +
        "EMPTY shape and the gate cannot be armed — the state the kill switch records. dump = $dump",
      keysIn(dump).contains(valueContract.hashCode().toString()),
    )
    assertTrue(
      "…and its `remember`ed state lands in the CALLER's own-slot run instead, which is why an interpreted " +
        "under-run displaced the caller's later slots. caller slots = " +
        "${slotsOf(dump, callerContract.hashCode()).single()}",
      slotsOf(dump, callerContract.hashCode()).single().any { "State" in it },
    )
    harness.getMethod("dispose").invoke(instance)
  }

  @Suppress("UNCHECKED_CAST")
  /**
   * `.toList()` is load-bearing: the field is the harness's own list, which `snapshot()` clears and refills in
   * place, so without the copy `firstDump` and `finalDump` would be the same live object and the before/after
   * comparison would silently compare the dump with itself.
   */
  private fun dumpOf(harness: Class<*>, instance: Any): List<String> =
    (harness.getField("groupDump").get(instance) as List<String>).toList()

  @Suppress("UNCHECKED_CAST")
  private fun renderedOf(harness: Class<*>, instance: Any): List<String> =
    harness.getField("rendered").get(instance) as List<String>

  @Suppress("UNCHECKED_CAST")
  private fun pumpsOf(harness: Class<*>, instance: Any): List<String> =
    harness.getField("pumpLog").get(instance) as List<String>

  /**
   * Body runs reported by one `pumpLog` line. The field is a `CompositionObserver` scope-enter count kept
   * by the harness, i.e. an instrument that watches the composition rather than a return value that
   * happens to correlate with it.
   */
  private fun bodyRunsIn(line: String): Int =
    line.substringAfter("bodyRuns=+").substringBefore(' ').toInt()

  private fun keysIn(dump: List<String>): List<String> = dump.map { it.substringBefore('|') }

  /** Every `key`-matching group's own-slot type list, in composition order. */
  private fun slotsOf(dump: List<String>, key: Int): List<List<String>> =
    dump.filter { it.substringBefore('|') == key.toString() }
      .map { it.substringAfter('|').split(',').filter { s -> s.isNotEmpty() } }

  private companion object {
    const val ADMISSION_PROPERTY = "hotswan.test.valueGroupAdmission"
  }
}
