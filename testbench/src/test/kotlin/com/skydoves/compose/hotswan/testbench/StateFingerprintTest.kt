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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Oracle 2: did memory survive?
 *
 * A `remember` can be destroyed and rebuilt while the tree does not change by one character (see the
 * second test below). Neither a screenshot nor a tree dump can see that; the state fingerprint can, which
 * is what lets a harness check for silent state loss.
 *
 * Every test here cross-checks the instrument against a hand-held reference (`holder`, written by the
 * composable itself), so the fingerprint is never its own oracle.
 */
class StateFingerprintTest {

  /**
   * Reads [tick] so it recomposes on demand, and parks its three remembered objects in [holder] so a test
   * can compare identities without the fingerprint.
   *
   * Its emitted node is deliberately constant: nothing this composable puts on screen depends on [seed],
   * which makes the seed change invisible to oracle 1 and visible only to this one.
   */
  @Composable
  private fun Panel(seed: Int, tick: MutableState<Int>, holder: Array<Any?>) {
    val survivor = remember { Any() }
    val counter = remember { mutableStateOf(0) }
    val scoped = remember(seed) { Any() }
    holder[SURVIVOR] = survivor
    holder[COUNTER] = counter
    holder[SCOPED] = scoped
    holder[TICK] = tick.value
    Node("Panel", mapOf("label" to "constant"))
  }

  @Test fun `a plain recomposition preserves every remembered identity`() {
    val tick = mutableStateOf(0)
    val holder = arrayOfNulls<Any>(4)
    val harness = harness(seed = mutableStateOf(1), tick = tick, holder = holder)
    harness.start()
    val survivorBefore = holder[SURVIVOR]
    val counterBefore = holder[COUNTER]

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { tick.value = 1 }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertTrue("the body must have re-run, or nothing was tested. ${work.report()}", work.bodyRuns > 0)
    assertTrue("EVERY remembered value must survive a plain recomposition. ${work.state.report()}", work.state.survived)
    assertEquals("…and none of them may be replaced", emptyList<Any>(), work.state.replaced)
    assertEquals(1.0, work.state.survivalRate, 0.0)
    // The independent instrument agrees.
    assertTrue(survivorBefore === holder[SURVIVOR] && counterBefore === holder[COUNTER])
    harness.dispose()
  }

  /**
   * A `MutableState` whose value changes has not been lost. An oracle that confused the two would call every
   * working counter a state-loss bug.
   */
  @Test fun `writing through a MutableState is not state loss`() {
    val tick = mutableStateOf(0)
    val holder = arrayOfNulls<Any>(4)
    val harness = harness(seed = mutableStateOf(1), tick = tick, holder = holder)
    harness.start()

    val mark = harness.mark()

    @Suppress("UNCHECKED_CAST")
    val counter = holder[COUNTER] as MutableState<Int>
    Snapshot.withMutableSnapshot { counter.value = 42 }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertEquals("the state object itself must be untouched", 42, counter.value)
    assertTrue(
      "a value write is not an identity change: the `MutableState` is the same object at the same " +
        "address. ${work.state.report()}",
      work.state.survived,
    )
    harness.dispose()
  }

  /**
   * The demonstration: `remember(seed) { … }` is rebuilt when `seed` changes. The composable's emitted node
   * does not mention `seed`, so:
   *
   * - oracle 1 (tree diff) sees nothing: the dump is byte-identical, and so would a screenshot be;
   * - oracle 2 names the loss, with the address of the slot and the two identities.
   *
   * This is the shape of every "the reload looked fine but my list scrolled back to the top" report.
   */
  @Test fun `a re-keyed remember is state loss the tree oracle cannot see`() {
    val seed = mutableStateOf(1)
    val holder = arrayOfNulls<Any>(4)
    val harness = harness(seed = seed, tick = mutableStateOf(0), holder = holder)
    harness.start()
    val survivorBefore = holder[SURVIVOR]
    val scopedBefore = holder[SCOPED]

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { seed.value = 2 }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertTrue(
      "PRECONDITION, and the whole point: the tree is IDENTICAL. Oracle 1 reports success here, and so " +
        "would a pixel diff. tree =\n${work.tree.unified()}",
      work.tree.isEmpty,
    )
    assertTrue("the body must have re-run. ${work.report()}", work.bodyRuns > 0)

    assertFalse("…and yet state was lost. ${work.state.report()}", work.state.survived)
    val lost = work.state.replaced.filter { (before, _) -> before.type == "Object" }
    assertEquals(
      "exactly ONE remembered object may be rebuilt — the `remember(seed)` one. ${work.state.report()}",
      1,
      lost.size,
    )
    val (before, after) = lost.single()
    assertEquals(
      "the oracle must be pointing at the object the composable itself says was rebuilt, not at some " +
        "other slot that happened to move. ${work.state.report()}",
      System.identityHashCode(scopedBefore),
      before.identity,
    )
    assertEquals(System.identityHashCode(holder[SCOPED]), after.identity)
    assertNotEquals("…and it really is a different object", scopedBefore, holder[SCOPED])

    assertTrue(
      "the UNKEYED `remember` must be in `kept`, or this test is measuring a composition that was torn " +
        "down wholesale rather than a single re-keyed slot. ${work.state.report()}",
      work.state.kept.any { it.identity == System.identityHashCode(survivorBefore) },
    )
    assertTrue(
      "survival must be reported as a NUMBER, not a boolean — a reload that keeps 99% of state is a " +
        "different event from one that keeps 10%. ${work.state.report()}",
      work.state.survivalRate > 0.5 && work.state.survivalRate < 1.0,
    )
    harness.dispose()
  }

  /** A group that leaves the composition is `removed`, and that is state loss too. */
  @Test fun `a group that leaves the composition is reported as removed`() {
    val show = mutableStateOf(true)
    val harness = Harness(render = { show.value.toString() }) {
      Node("Root") {
        if (show.value) {
          Sub()
        }
      }
    }
    harness.start()

    val mark = harness.mark()
    Snapshot.withMutableSnapshot { show.value = false }
    harness.settle()
    harness.snapshot()
    val work = harness.workSince(mark)

    assertEquals(listOf("- " + "  Sub(kind=\"gone\")"), work.tree.changes)
    assertTrue(
      "the vanished group's slots must be REMOVED, not silently absent from the comparison. " +
        "${work.state.report()}",
      work.state.removed.isNotEmpty(),
    )
    assertFalse(work.state.survived)
    harness.dispose()
  }

  @Composable
  private fun Sub() {
    remember { Any() }
    Node("Sub", mapOf("kind" to "gone"))
  }

  private fun harness(seed: MutableState<Int>, tick: MutableState<Int>, holder: Array<Any?>): Harness =
    Harness(render = { seed.value.toString() }) { Panel(seed.value, tick, holder) }

  private companion object {
    const val SURVIVOR = 0
    const val COUNTER = 1
    const val SCOPED = 2
    const val TICK = 3
  }
}
