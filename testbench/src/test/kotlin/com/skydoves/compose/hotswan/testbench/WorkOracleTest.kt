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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Oracle 3, "did work actually happen?", and the group balance.
 *
 * `pumpLog`'s `recomposed=` flag cannot be this oracle: the second test here runs two composable bodies inside
 * a real node-emitting composition while the flag says `false` on every pump, so an oracle built on it would
 * report a working reload as broken. [Work.happened] counts body runs (`CompositionObserver.onScopeEnter`) and
 * tree operations, and the flag is kept only as a log line.
 *
 * The group balance is the other half: a body that changes its group count while leaving the tree
 * byte-identical shows up on a device as an unrecoverable start/end imbalance shortly afterwards. Here it is
 * `delta=-1`, before anything crashes.
 */
class WorkOracleTest {

  // ── Fixtures ────────────────────────────────────────────────────────────────────────────────────

  /** Recomposes on [tick], counts its own runs, and emits a node whose props never change. */
  @Composable
  private fun Constant(tick: MutableState<Int>, runs: IntArray) {
    runs[0] = runs[0] + 1
    sink = tick.value
    Node("Const", mapOf("label" to "x"))
  }

  /** Emits nothing; exists only to own a group and a slot. */
  @Composable
  private fun Helper() {
    remember { Any() }
  }

  /** Same tree either way; only the group count moves. */
  @Composable
  private fun Degrade(flag: MutableState<Boolean>) {
    if (flag.value) {
      Helper()
    }
    Node("Same", mapOf("k" to "v"))
  }

  /** Writes the state it reads: never quiescent. */
  @Composable
  private fun Forever(state: MutableState<Int>) {
    state.value = state.value + 1
    Node("N")
  }

  // ── The negative control ────────────────────────────────────────────────────────────────────────

  @Test fun `a window in which nothing changed reports no work`() {
    val tick = mutableStateOf(0)
    val runs = IntArray(1)
    val harness = Harness(render = { runs[0].toString() }) { Constant(tick, runs) }
    harness.start()

    val mark = harness.mark()
    val pumps = harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertEquals(
      "a quiescent composition must settle in ONE probe pump — the pump that proves there is nothing " +
        "left to do. ${work.report()}",
      1,
      pumps,
    )
    assertFalse("nothing changed, so nothing may be reported as work. ${work.report()}", work.happened)
    assertEquals(0, work.bodyRuns)
    assertEquals(0, work.treeOps)
    assertTrue(work.tree.isEmpty)
    assertTrue("…and the shape must be intact. ${work.groups.report()}", work.groups.balanced)
    assertTrue(work.state.survived)
    harness.dispose()
  }

  // ── The counterexample for a `recomposed=` oracle ────────────────────────────────────────────────

  /**
   * Two bodies ran; `recomposed=` said `false` on every pump.
   *
   * `ControlledComposition.recompose()` reports whether there are applier changes to apply. [Constant] emits a
   * node whose name and props are unchanged, so the update produces no applier change, and the flag reads
   * `false` while the composition demonstrably recomposed. An oracle of "a reload that recomposed nothing is a
   * failure" would fail this working reload.
   */
  @Test fun `work is counted from body runs, not from recompose()'s boolean`() {
    val tick = mutableStateOf(0)
    val runs = IntArray(1)
    val harness = Harness(render = { runs[0].toString() }) { Constant(tick, runs) }
    harness.start()
    val runsBefore = runs[0]

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { tick.value = 1 }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)
    val pumps = harness.pumpLog.takeLast(work.pumps)

    assertEquals(
      "the body must have re-run exactly once — the hand-held counter, independent of the oracle",
      runsBefore + 1,
      runs[0],
    )
    assertTrue("…and the oracle must agree that work happened. ${work.report()}", work.happened)
    assertTrue("…by counting bodies, which is what it counts. ${work.report()}", work.bodyRuns > 0)

    assertTrue(
      "THE COUNTEREXAMPLE: every pump in this window logged `recomposed=false` while the body ran. " +
        "An oracle reading that flag reports 'the reload did nothing' about a reload that recomposed. " +
        "pumps = $pumps",
      pumps.isNotEmpty() && pumps.none { "recomposed=true" in it },
    )
    assertTrue(
      "…and the tree is identical too, so neither the flag NOR oracle 1 could have seen this. " +
        "tree =\n${work.tree.unified()}",
      work.tree.isEmpty,
    )
    harness.dispose()
  }

  // ── Group balance ───────────────────────────────────────────────────────────────────────────────

  /**
   * A shape change with an identical tree. On a device this class of defect surfaces as `ReloadCrashBackstop`
   * shortly before a `ComposeRuntimeError`, because a changed group count leaves the composer's start/end
   * bracketing unrecoverable. Here it is a subtraction, and [GroupBalance.keyDelta] says which key moved.
   */
  @Test fun `a changed group count is a NUMBER, even when the tree is identical`() {
    val flag = mutableStateOf(true)
    val harness = Harness(render = { flag.value.toString() }) { Degrade(flag) }
    harness.start()

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { flag.value = false }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertTrue(
      "PRECONDITION: the TREE does not change — oracle 1 and a screenshot both report success. " +
        "tree =\n${work.tree.unified()}",
      work.tree.isEmpty,
    )
    assertEquals(
      "the group count must fall by exactly the vanished helper's one group. ${work.groups.report()}",
      -1,
      work.groups.delta,
    )
    assertFalse("…so the composition is NOT balanced across this edit", work.groups.balanced)
    assertTrue(
      "…and the balance must name the key that moved, not merely report that something did. " +
        "${work.groups.report()}",
      work.groups.keyDelta.values.any { it < 0 },
    )
    assertTrue(
      "…including the SLOT count, which is the half that displaces a caller's later `remember`s. " +
        "${work.groups.report()}",
      work.groups.slotDelta.values.any { it < 0 },
    )
    harness.dispose()
  }

  /**
   * The oracles must not depend on the caller remembering to call `snapshot()`.
   *
   * If `mark()` and `workSince()` read the harness's own `groupDump`/`rendered` lists, which only `snapshot()`
   * refills, a forgotten `snapshot()` would produce `delta=0` and an unchanged rendered value: a reload that
   * changed the composition's shape reported as one that changed nothing. Both take every reading fresh, and
   * this test deliberately never calls `snapshot()`.
   */
  @Test fun `the balance and the rendered value are read fresh, with no snapshot call`() {
    val flag = mutableStateOf(true)
    val harness = Harness(render = { flag.value.toString() }) { Degrade(flag) }
    harness.start()

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { flag.value = false }
    harness.settle()
    val work = harness.workSince(mark)

    assertEquals("the shape change must be seen without a `snapshot()`. ${work.groups.report()}", -1, work.groups.delta)
    assertEquals("true", work.renderedBefore)
    assertEquals("false", work.renderedAfter)
    harness.dispose()
  }

  /** Both dumps of one comparison carry `Harness`'s own restart group, so it cancels out of every delta. */
  @Test fun `the harness's own group cancels out of the balance`() {
    val tick = mutableStateOf(0)
    val runs = IntArray(1)
    val harness = Harness(render = { runs[0].toString() }) { Constant(tick, runs) }
    harness.start()
    val mark = harness.mark()
    Snapshot.withMutableSnapshot { tick.value = 1 }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)
    assertEquals(
      "`Harness` contributes one restart group whose key is a `sourceKey` over its own " +
        "file offsets, so it MOVES when lines move in Harness.kt. Absolute counts are hostage to that; " +
        "deltas are not, because both dumps come from one run. ${work.groups.report()}",
      emptyMap<String, Int>(),
      work.groups.keyDelta,
    )
    harness.dispose()
  }

  // ── Quiescence, reported rather than assumed ────────────────────────────────────────────────────

  @Test fun `settle reports quiescence instead of guessing at it with a pump count`() {
    val tick = mutableStateOf(0)
    val runs = IntArray(1)
    val harness = Harness(render = { runs[0].toString() }) { Constant(tick, runs) }
    harness.start()

    Snapshot.withMutableSnapshot { tick.value = 1 }
    val first = harness.settle()
    assertEquals(
      "one pump to do the work, one to prove there is none left. `repeat(3) { pump() }` would have spent " +
        "three and known nothing. pumpLog = ${harness.pumpLog}",
      2,
      first,
    )
    assertTrue(
      "the LAST pump of a settle is always a workless one — the negative control for the pumps before it",
      harness.pumpLog.last().endsWith("bodyRuns=+0 treeOps=+0"),
    )
    assertEquals("a second settle on a quiescent composition costs exactly the probe pump", 1, harness.settle())
    harness.dispose()
  }

  @Test fun `a composition that never settles fails loudly instead of hanging`() {
    val state = mutableStateOf(0)
    val harness = Harness(render = { state.value.toString() }) { Forever(state) }
    harness.start()
    Snapshot.withMutableSnapshot { state.value = 100 }
    val thrown = try {
      harness.settle(maxPumps = 6)
      null
    } catch (e: IllegalStateException) {
      e
    }
    harness.dispose()
    assertTrue(
      "a composition that recomposes forever is a FINDING. Silently spending a fixed pump budget and " +
        "carrying on would report it as a settled composition. thrown = $thrown",
      thrown != null && thrown.message.orEmpty().startsWith("the composition did not settle within 6"),
    )
  }

  // ── All three at once, on a reload that really did change the screen ─────────────────────────────

  /**
   * This test also pins the fingerprint's granularity.
   *
   * A node's prop bag lives in a slot, so an edit that changes a prop legitimately replaces the object at that
   * address. [StateFingerprint.Diff.survived] is therefore too blunt a verdict for any edit that changes data:
   * it goes `false` on a healthy reload. The useful verdict is "which addresses were replaced": here, the prop
   * map and nothing else, with the `remember`ed object still in [StateFingerprint.Diff.kept]. (The converse
   * also holds and makes this usable: an unchanged prop bag is `equals` to the previous one, `Updater.set`
   * skips the write, and the slot is not disturbed; see the first test in `StateFingerprintTest`.)
   */
  @Test fun `a change that reaches the screen is reported by all three oracles at once`() {
    val label = mutableStateOf("before")
    val held = arrayOfNulls<Any>(1)
    val harness = Harness(render = { label.value }) {
      Node("Root") {
        held[0] = remember { Any() }
        Node("Text", mapOf("text" to label.value))
      }
    }
    harness.start()
    val remembered = System.identityHashCode(held[0])

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { label.value = "after" }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertEquals(
      listOf("- " + "  Text(text=\"before\")", "+ " + "  Text(text=\"after\")"),
      work.tree.changes,
    )
    assertTrue("oracle 3: work happened. ${work.report()}", work.happened && work.bodyRuns > 0)
    assertTrue("…the shape is intact. ${work.groups.report()}", work.groups.balanced)
    assertTrue(
      "oracle 2: the `remember`ed object is the SAME object afterwards. ${work.state.report()}",
      work.state.kept.any { it.identity == remembered },
    )
    assertTrue("…nothing disappeared. ${work.state.report()}", work.state.removed.isEmpty())
    assertTrue(
      "…and the only replaced slots are the node prop bags the edit changed on purpose — a `Map`, never " +
        "the remembered object. ${work.state.report()}",
      work.state.replaced.isNotEmpty() && work.state.replaced.all { (before, _) -> "Map" in before.type },
    )
    assertEquals("before", work.renderedBefore)
    assertEquals("after", work.renderedAfter)
    harness.dispose()
  }

  private companion object {
    /** Somewhere for [Constant]'s state read to land that the compiler cannot fold away. */
    var sink: Int = 0
  }
}
