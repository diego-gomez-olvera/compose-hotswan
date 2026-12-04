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
package com.skydoves.compose.hotswan.testbench

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Does a hand-driven composition honour more than one state-driven cycle, and how does it compare with a
 * real [Recomposer]?
 *
 * [Harness] drives a [Composition] by hand (`recordModificationsOf` + `recompose()` + `applyChanges()`).
 * `RealComposeValueGroupCompositionTest` documents that a second `recordModificationsOf` for an
 * already-recomposed scope yields `recompose() == false` when driven bare, identically with hotswan's
 * value-group admission on and off, i.e. a property of the driver rather than of hotswan. A multi-cycle
 * scenario built on a wrong answer here would produce a confident wrong answer, so it is measured.
 *
 * Every arm composes the same [Counter] against the same [UnitApplier]; only the driver differs, so any
 * difference in the run count is attributable to the driver and to nothing else.
 */
class DrivenRecomposerProbeTest {

  /**
   * Reads [state] (so its restart scope subscribes) and counts its own runs in [runs] (an `IntArray`, i.e. an
   * unstable parameter, so the function is never skipped and the count means what it says).
   */
  @Composable
  private fun Counter(state: MutableState<Int>, runs: IntArray) {
    runs[0] = runs[0] + 1
    sink = state.value
  }

  /**
   * Arm A: the hand-driven [Harness], exactly what every fixture uses, honours every state-driven cycle.
   *
   * [Harness.pump] recomposes inside a read-observing snapshot; without it the scope loses its state
   * subscription after cycle one (arm C identifies the mechanism, arm D reproduces the failure). Remove the
   * `takeMutableSnapshot(recordReadOf, recordWriteOf)` from [Harness.pump] and this goes red.
   *
   * There is no fixed pump count: [Harness.settle] pumps until the composition reports a fixed point rather
   * than `repeat(3) { pump() }`, the same improvement a quiescence wait makes over a `sleep`.
   */
  @Test(timeout = 60_000)
  fun `the hand-driven harness recomposes the same scope on every cycle`() {
    val state = mutableStateOf(0)
    val runs = IntArray(1)
    val harness = Harness(render = { runs[0].toString() }) { Counter(state, runs) }

    harness.start()
    val atStart = runs[0]
    val bodyRunsAtStart = harness.bodyRuns

    val perCycle = ArrayList<Int>()
    val settles = ArrayList<Int>()
    val observed = ArrayList<Int>()
    repeat(CYCLES) { i ->
      Snapshot.withMutableSnapshot { state.value = i + 1 }
      settles.add(harness.settle())
      perCycle.add(runs[0])
      observed.add(harness.bodyRuns)
    }
    harness.dispose()

    val trace = "runs: start=$atStart perCycle=$perCycle settles=$settles observed=$observed, " +
      "pumpLog=${harness.pumpLog}"
    assertEquals("the initial composition must run the body exactly once. $trace", 1, atStart)
    assertEquals(
      "the hand-driven harness recomposes the SAME scope on every cycle; a bare pump without the " +
        "read-observer would give [2, 2, 2, 2]. $trace",
      List(CYCLES) { it + 2 },
      perCycle,
    )
    assertEquals(
      "AND THE ORACLE AGREES WITH THE HAND COUNT: `Harness.bodyRuns` is a `CompositionObserver` " +
        "scope-enter count, and `runs[0]` is a counter the composable increments itself. They are " +
        "independent instruments measuring the same thing, so their agreement is what lets the " +
        "third oracle use the observer alone in fixtures that cannot carry a counter. $trace",
      perCycle.map { it - atStart },
      observed.map { it - bodyRunsAtStart },
    )
  }

  /**
   * Arm B: a real [Recomposer] running `runRecomposeAndApplyChanges`, with frames advanced through a
   * [BroadcastFrameClock] and quiescence awaited via `awaitIdle` instead of guessed at with a pump count. Same
   * composable, same applier, four cycles.
   */
  @Test(timeout = 60_000)
  fun `a driven Recomposer recomposes the same scope on every cycle`() = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    val composition = Composition(UnitApplier(), recomposer)

    val state = mutableStateOf(0)
    val runs = IntArray(1)
    composition.setContent { Counter(state, runs) }
    val atStart = runs[0]

    val perCycle = ArrayList<Int>()
    repeat(CYCLES) { i ->
      Snapshot.withMutableSnapshot { state.value = i + 1 }
      Snapshot.sendApplyNotifications()
      withTimeout(FRAME_TIMEOUT_MS) {
        // The recomposer asks for a frame only once it has seen the invalidation; sending one before it
        // awaits would be swallowed and the arm would measure the race instead of the bookkeeping.
        while (!clock.hasAwaiters) yield()
        clock.sendFrame(0L)
        recomposer.awaitIdle()
      }
      perCycle.add(runs[0])
    }

    composition.dispose()
    recomposer.cancel()
    runner.join()

    val trace = "runs: start=$atStart perCycle=$perCycle"
    assertEquals("the initial composition must run the body exactly once. $trace", 1, atStart)
    assertEquals(
      "a driven `Recomposer` recomposes the SAME scope on every cycle, where a bare hand-driven pump " +
        "(arm D) stops after one. $trace",
      List(CYCLES) { it + 2 },
      perCycle,
    )
  }

  /**
   * Arm C: the mechanism behind the one-cycle limit of a bare pump.
   *
   * If the cause were "a hand-driven `ControlledComposition` cannot do it", a driven `Recomposer` would be the
   * only way out; if the cause is "the pump recomposes outside the snapshot read-observer that
   * `Recomposer.composing()` installs", the hand-driven path is fixable in place.
   *
   * The mechanism, from the Compose runtime 1.11.0 sources: `Composition.addPendingInvalidationsLocked` ends
   * with `observations.removeScopeIf { it in invalidatedScopes }`, so the first `recordModificationsOf`
   * consumes the `state → scope` subscription. The only re-subscription path is `recordReadOf`, which
   * `Recomposer` installs by running `recompose()` inside `Snapshot.takeMutableSnapshot(readObserverOf(composition), …)`.
   *
   * So this arm is a pump with exactly one difference from the bare one: the recompose runs inside such a
   * snapshot, mirroring `Recomposer.performRecompose`. Everything else (the apply observer, the pending set,
   * `recordModificationsOf` outside the snapshot, `applyChanges` after, the pump count) is identical.
   */
  @Test(timeout = 60_000)
  fun `a hand-driven pump WITH the snapshot read-observer recomposes on every cycle`() {
    val state = mutableStateOf(0)
    val runs = IntArray(1)
    val pending = LinkedHashSet<Any>()
    val pumpLog = ArrayList<String>()

    val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
    val handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }

    fun pump() {
      Snapshot.sendApplyNotifications()
      val had = pending.size
      if (pending.isNotEmpty()) {
        val changed = LinkedHashSet<Any>(pending)
        pending.clear()
        c.recordModificationsOf(changed)
      }
      var did = false
      // ── the one difference from a bare pump ──────────────────────────────────────────────────────
      val snapshot = Snapshot.takeMutableSnapshot({ c.recordReadOf(it) }, { c.recordWriteOf(it) })
      try {
        snapshot.enter { did = c.recompose() }
        snapshot.apply().check()
      } finally {
        snapshot.dispose()
      }
      // ──────────────────────────────────────────────────────────────────────────────────────────
      if (did) c.applyChanges()
      pumpLog.add("pending=" + had + " recomposed=" + did + " runs=" + runs[0])
    }

    val perCycle = ArrayList<Int>()
    val atStart: Int
    try {
      c.setContent { Counter(state, runs) }
      atStart = runs[0]
      repeat(CYCLES) { i ->
        Snapshot.withMutableSnapshot { state.value = i + 1 }
        repeat(PUMPS_PER_CYCLE) { pump() }
        perCycle.add(runs[0])
      }
    } finally {
      handle.dispose()
      c.dispose()
    }

    val trace = "runs: start=$atStart perCycle=$perCycle, pumpLog=$pumpLog"
    assertEquals("the initial composition must run the body exactly once. $trace", 1, atStart)
    assertEquals(
      "THE MECHANISM: with the read-observer installed the SAME hand-driven pump recomposes the SAME scope " +
        "on every cycle. The one-cycle limit is therefore a property of `Harness.pump()` recomposing " +
        "outside a read-observing snapshot — a fixable harness defect — and NOT of hand-driving a " +
        "`ControlledComposition`. $trace",
      List(CYCLES) { it + 2 },
      perCycle,
    )
    assertTrue(
      "AND A SECOND OBSERVATION, free with the first: every pump above reports `recomposed=false` while the " +
        "body demonstrably ran four more times (`runs=` climbs 2→3→4→5, once per `pending=1` pump). " +
        "`ControlledComposition.recompose()` returns whether there are APPLIER changes to apply, not " +
        "whether a body re-ran — so `pumpLog`'s `recomposed=` field is NOT a \"did work happen\" " +
        "oracle. This arm is the counterexample. $trace",
      pumpLog.all { "recomposed=false" in it },
    )
  }

  /**
   * Arm D: the bare pump, kept reproducible.
   *
   * A pump that calls `recompose()` outside any read-observing snapshot. Arm C and this arm differ in exactly
   * one statement and disagree in the result, which makes the read-observer (and not "hand-driving") the
   * cause.
   *
   * The bare pump's first cycle logs `recomposed=true`, where arm C's read-observing pump logs `false` on all
   * twelve. So `recompose()`'s boolean does not merely under-report: the same composable, applier and body run
   * produce a different flag depending on how the pump is written. An oracle whose value depends on the
   * instrument rather than the subject is not measuring the subject, so that flag is kept out of the oracles.
   */
  @Test(timeout = 60_000)
  fun `a hand-driven pump WITHOUT the read-observer stops after the first cycle`() {
    val state = mutableStateOf(0)
    val runs = IntArray(1)
    val pending = LinkedHashSet<Any>()
    val pumpLog = ArrayList<String>()

    val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
    val handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }

    fun pump() {
      Snapshot.sendApplyNotifications()
      val had = pending.size
      if (pending.isNotEmpty()) {
        val changed = LinkedHashSet<Any>(pending)
        pending.clear()
        c.recordModificationsOf(changed)
      }
      // ── the bare pump: no `Snapshot.takeMutableSnapshot({ recordReadOf }, { recordWriteOf })` ──────
      val did = c.recompose()
      if (did) c.applyChanges()
      pumpLog.add("pending=" + had + " recomposed=" + did + " runs=" + runs[0])
    }

    val perCycle = ArrayList<Int>()
    val atStart: Int
    try {
      c.setContent { Counter(state, runs) }
      atStart = runs[0]
      repeat(CYCLES) { i ->
        Snapshot.withMutableSnapshot { state.value = i + 1 }
        repeat(PUMPS_PER_CYCLE) { pump() }
        perCycle.add(runs[0])
      }
    } finally {
      handle.dispose()
      c.dispose()
    }

    val trace = "runs: start=$atStart perCycle=$perCycle, pumpLog=$pumpLog"
    assertEquals("the initial composition must run the body exactly once. $trace", 1, atStart)
    assertEquals(
      "THE DEFECT, reproduced: without the read-observer `Composition.addPendingInvalidationsLocked` " +
        "drops the `state -> scope` subscription after the first cycle and never gets it back, so cycles " +
        "2..n recompose nothing. Arms A and C differ from this by one statement. $trace",
      listOf(2, 2, 2, 2),
      perCycle,
    )
    assertEquals(
      "…and the mechanism is a LOST SUBSCRIPTION, not a lost notification: all four cycles delivered " +
        "their modification to the composition (`pending=1` four times) and only the first one produced " +
        "a recomposition. $trace",
      4 to 1,
      pumpLog.count { "pending=1" in it } to pumpLog.count { "recomposed=true" in it },
    )
  }

  private companion object {
    /** The pump count per cycle for the hand-written pumps (arms C and D). */
    const val PUMPS_PER_CYCLE = 3

    /** Four, so "only the first cycle" cannot be mistaken for "some cycles". */
    const val CYCLES = 4

    const val FRAME_TIMEOUT_MS = 15_000L

    /** Somewhere for [Counter]'s state read to land that the compiler cannot fold away. */
    var sink: Int = 0
  }
}
