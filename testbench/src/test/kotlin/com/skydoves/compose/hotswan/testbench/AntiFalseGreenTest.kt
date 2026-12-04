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
import com.skydoves.compose.hotswan.testbench.fixture.AppState
import com.skydoves.compose.hotswan.testbench.fixture.FixtureApp
import com.skydoves.compose.hotswan.testbench.fixture.FixtureFrame
import com.skydoves.compose.hotswan.testbench.fixture.FixtureLoaders
import com.skydoves.compose.hotswan.testbench.fixture.FixtureRuns
import com.skydoves.compose.hotswan.testbench.fixture.Item
import com.skydoves.compose.hotswan.testbench.fixture.Nudges
import com.skydoves.compose.hotswan.testbench.fixture.Palette
import com.skydoves.compose.hotswan.testbench.fixture.ReloadedBodies
import com.skydoves.compose.hotswan.testbench.fixture.resetFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The harness must be able to fail.
 *
 * The largest risk of a testbench is building a faster source of false green: an oracle measuring the wrong
 * thing, or reporting a real shape change as no change because a refill step was forgotten. This file is the
 * standing challenge to the oracles:
 *
 * | Check | Where |
 * |---|---|
 * | Negative control: a cycle that pushes nothing must report "no change" | `a cycle that pushes nothing…` |
 * | Mutation check: break the installed body; the oracle must go red | the three `oracle N goes red…` tests |
 * | Anti-vacuity: the run must be of something | `the instruments are alive…` |
 * | Self-check suite, run as part of `check` | this class; `:testbench:test` is a `check` dependency |
 *
 * The compile-side half of anti-vacuity ("assert the compile actually produced adapted output") cannot live
 * here, because this module deliberately never loads the hotswan plugin. It is `:interpreter-compiler`'s
 * `RealComposeTestbenchGateTest`, which reads the plugin log.
 *
 * The attacks below are recorded whether or not they landed. Two are fixed at the root (`Node.renderName`,
 * `StateFingerprint.Entry.identityIsEvidence`); the rest are limits, pinned so that nobody writes an
 * assertion that depends on their absence. They all argue the same thing: the three oracles are a set, and a
 * verdict read off one of them alone is not a verdict.
 */
class AntiFalseGreenTest {

  @Before fun clean() {
    resetFixture()
  }

  @After fun cleanAfter() {
    resetFixture()
  }

  private fun harness(state: AppState, applier: TreeApplier = TreeApplier()): Harness =
    Harness(render = { FixtureFrame.line }, applier = applier) { FixtureApp(state) }

  // ── Anti-vacuity: the run must be of something ──────────────────────────────────────────────────

  /**
   * The worst possible green is a suite that passes because nothing was instrumented.
   *
   * `RealComposeHarnessSelfCheckTest` guards the compiler half of that question by reading the emitted
   * descriptor; this is the composition half. Every number below is one an empty or dead composition would
   * fail, and they are asserted as equalities rather than as `> 0` so that a fixture quietly shrinking to a
   * stub cannot keep them true.
   */
  @Test fun `the instruments are alive and the fixture really composed`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    assertEquals(
      "the applier must hold the fixture's whole tree — 1 App + 1 Title + 1 Home + 1 List + 5 Rows. A " +
        "suite that ran against an EMPTY tree would pass every `isEmpty`/`survived` assertion in this " +
        "module. tree =\n${h.treeDump()}",
      9,
      h.applier.nodes().size,
    )
    assertEquals("…and every one of them through a real insert", 9, h.applier.inserts)
    assertTrue(
      "the `CompositionObserver` must be counting — `Harness.start` refuses a composition it cannot " +
        "observe, because a silently-zeroed `bodyRuns` is exactly this section's failure mode",
      h.bodyRuns > 0,
    )
    assertTrue("…and the slot table must have been captured", h.data != null)
    assertTrue(
      "…and the fingerprint must have found real slots to fingerprint",
      h.fingerprint().size > 20,
    )
    assertEquals("…and every fixture body must have run", 1, FixtureRuns.app)
    assertEquals(5, FixtureRuns.row)
    h.dispose()
  }

  // ── Negative control ────────────────────────────────────────────────────────────────────────────

  /**
   * A cycle that pushes nothing must report "no change": a harness that reports a change whatever you do is
   * not measuring the change.
   */
  @Test fun `a cycle that pushes nothing reports no change, on every oracle at once`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    val treeBefore = h.treeDump()

    val mark = h.mark()
    val pumps = h.settle()
    val work = h.workSince(mark)

    assertEquals("a quiescent composition costs exactly the probe pump. ${h.pumpLog}", 1, pumps)
    assertFalse("oracle 3 — no work. ${work.report()}", work.happened)
    assertEquals(0, work.bodyRuns)
    assertEquals(0, work.treeOps)
    assertTrue("oracle 1 — no tree change. ${work.tree.unified()}", work.tree.isEmpty)
    assertTrue("oracle 3 — the shape is intact. ${work.groups.report()}", work.groups.balanced)
    assertTrue("oracle 2 — nothing was lost. ${work.state.report()}", work.state.survived)
    assertEquals("…and nothing was replaced either", 0, work.state.replaced.size)
    assertEquals(work.renderedBefore, work.renderedAfter)
    assertEquals(treeBefore, h.treeDump())
    h.dispose()
  }

  /**
   * …and the control is not vacuous. The same cycle, with one push, must report change on the same three
   * oracles; otherwise the test above would pass just as well against a dead harness.
   */
  @Test fun `the negative control is paired with a positive one, or it proves nothing`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.items = state.items + Item("f", "Foxtrot") }
    h.settle()
    val work = h.workSince(mark)

    assertTrue("oracle 3 must see work. ${work.report()}", work.happened && work.bodyRuns > 0)
    assertEquals(
      "oracle 1 must see the row. ${work.tree.unified()}",
      listOf("+ " + "      Row(id=\"f\", label=\"Foxtrot\")"),
      work.tree.changes,
    )
    assertTrue("oracle 3 must see the new groups. ${work.groups.report()}", work.groups.delta > 0)
    assertTrue("oracle 2 must see the new slots. ${work.state.report()}", work.state.added.isNotEmpty())
    h.dispose()
  }

  // ── Mutation check: break the installed body, one oracle at a time ───────────────────────────────

  /**
   * Mutation 1: the installed body emits the wrong tree. The oracle that must go red is oracle 1, and it must
   * name what is wrong rather than merely report that something is.
   */
  @Test fun `oracle 1 goes red when the installed body emits the wrong tree`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val mark = h.mark()
    ReloadedBodies.rowLabel = { "WRONG" }
    Snapshot.withMutableSnapshot { Nudges.rows.value += 1 }
    h.settle()
    val work = h.workSince(mark)

    assertFalse(
      "the tree oracle must NOT report 'no change' about a body that now emits something else — if it " +
        "does, it is not wired to the composition. ${work.report()}",
      work.tree.isEmpty,
    )
    assertEquals(
      "…and it must name every row it changed, not just say that a change occurred",
      List(5) { "      Row(id=\"" + "abcde"[it] + "\", label=\"WRONG\")" },
      work.tree.added,
    )
    h.dispose()
  }

  /**
   * Mutation 2: the installed body rebuilds remembered state. The oracle that must go red is oracle 2, and it
   * must go red while oracle 1 stays green, because that is why oracle 2 exists: a screenshot cannot see a
   * `remember` that was rebuilt.
   */
  @Test fun `oracle 2 goes red when a reload rebuilds remembered state the tree cannot show`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val loaderBefore = System.identityHashCode(FixtureLoaders.last)

    val mark = h.mark()
    // The push changes a `remember` key (one of the commonest real edits) and the value it rebuilds never
    // reaches the screen. Nothing a screenshot can show moves.
    ReloadedBodies.loaderKey = 1
    Snapshot.withMutableSnapshot { Nudges.rows.value += 1 }
    h.settle()
    val work = h.workSince(mark)

    assertTrue(
      "PRECONDITION: the TREE is byte-identical, so oracle 1 and a screenshot both report success. " +
        "${work.tree.unified()}",
      work.tree.isEmpty,
    )
    assertNotEquals(
      "arrange, measured independently of the oracle: the composable's own handle on its remembered " +
        "value is a different object now",
      loaderBefore,
      System.identityHashCode(FixtureLoaders.last),
    )
    assertFalse(
      "oracle 2 must go red anyway: five slots now hold different objects. This is the class of bug " +
        "this harness is worth the most for — on device it is inferred from a screenshot, here it is a list " +
        "of addresses. ${work.state.report()}",
      work.state.survived,
    )
    assertEquals(
      "…and it must NAME the rebuilt suspend lambdas — one per row — so the verdict is a list of losses " +
        "rather than a claim that there were some. (An anonymous class has no `simpleName`; without the " +
        "binary-name fallback this entry renders as a bare address and names nothing.) " +
        "${work.state.report()}",
      5,
      work.state.replaced.count { (before, _) -> "rememberLoader" in before.type },
    )
    h.dispose()
  }

  /**
   * Mutation 3: the installed body changes the composition's shape. The oracle that must go red is oracle 3,
   * and again while the tree stays byte-identical: on a device this shows up as an unrecoverable start/end
   * group imbalance, after a screenshot that showed nothing wrong.
   */
  @Test fun `oracle 3 goes red when the installed body changes the group count`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val mark = h.mark()
    ReloadedBodies.rowHelper = false
    Snapshot.withMutableSnapshot { Nudges.rows.value += 1 }
    h.settle()
    val work = h.workSince(mark)

    assertTrue(
      "PRECONDITION: the TREE is byte-identical — the helper emits nothing. ${work.tree.unified()}",
      work.tree.isEmpty,
    )
    assertEquals(
      "five helper groups left the composition, one per row. ${work.groups.report()}",
      -5,
      work.groups.delta,
    )
    assertFalse("…so the composition is not balanced across this push", work.groups.balanced)
    assertTrue(
      "…and the balance must name the key that moved. ${work.groups.report()}",
      work.groups.keyDelta.values.any { it == -5 },
    )
    assertTrue(
      "…including the SLOTS, which is the half that displaces a caller's later `remember`s. " +
        "${work.groups.report()}",
      work.groups.slotDelta.values.any { it < 0 },
    )
    h.dispose()
  }

  /**
   * Mutation 4: break the applier instead of the body. The fixture's reorder is only discriminating if a
   * wrong `move` produces a wrong tree through the fixture, not merely through `TreeApplierTest`'s synthetic
   * list. This check is what makes the fixture's list a real reorder test.
   */
  @Test fun `oracle 1 goes red when the applier under the fixture is the naive one`() {
    val state = AppState()
    val broken = NaiveTreeApplier()
    val h = harness(state, broken)
    h.start()
    val before = h.treeDump()

    Snapshot.withMutableSnapshot { state.items = state.items.drop(1) + state.items.first() }
    h.settle()

    assertNotEquals(
      "a naive `move` must NOT land on the right answer for THIS fixture's permutation — if it did, the " +
        "fixture's list would be decoration. ops = ${broken.ops}",
      before.replace("Row(id=\"a\", label=\"Alpha\")\n      ", "").trimEnd() + "\n",
      broken.dump(),
    )
    assertEquals(
      "…and it fails in the worst way: `repeat(count) { add(to, removeAt(from)) }` against the real " +
        "op `move(1, 0, 4)` puts every element back where it started, so the list comes out COMPLETELY " +
        "UNCHANGED. No exception, no missing row — a screenshot of a list that did not reorder is a " +
        "screenshot of a list. ops = ${broken.ops}",
      before,
      broken.dump(),
    )
    h.dispose()
  }

  // ── The attacks ─────────────────────────────────────────────────────────────────────────────────

  /**
   * Attack on oracle 1, landed and fixed. The dump is line-oriented and [TreeDiff] compares lines, so
   * anything that can put a `\n` into a line can forge one. `renderValue` escapes a prop value, and the node
   * name and prop keys must be escaped too, or `Node("Evil\n  Ghost(injected=true)")` would dump as two
   * lines, the second indistinguishable from a real child.
   */
  @Test fun `a node name or a prop key cannot forge a line in the dump`() {
    val h = Harness(render = { "x" }) {
      Node("Evil\n  Ghost(injected=true)")
      Node("Real", mapOf("a\nb" to 1))
    }
    h.start()
    assertEquals(
      "two nodes must dump as exactly two lines. Without escaping it would be FOUR, and the two forged " +
        "ones would be valid-looking children — so a composable that builds a node name out of data could " +
        "make the tree oracle report a tree that does not exist, or make two different trees dump identically.",
      2,
      h.treeDump().lines().size,
    )
    assertEquals(
      "\"Evil\\n  Ghost(injected=true)\"\nReal(\"a\\nb\"=1)",
      h.treeDump(),
    )
    h.dispose()
  }

  /**
   * The same attack in the masking direction, which is the dangerous one: a name made of leading whitespace
   * must not make a node at depth 0 dump byte-identically to a node one level down, or a reload that
   * re-parented a subtree would read as "no change".
   */
  @Test fun `two trees that differ in depth cannot be made to dump identically`() {
    val flat = TreeApplier()
    flat.insertBottomUp(0, node("A"))
    flat.insertBottomUp(1, node("  B"))

    val nested = TreeApplier()
    val a = node("A")
    nested.insertBottomUp(0, a)
    a.children.add(node("B"))

    assertNotEquals(
      "without escaping both would dump as `A\\n  B`, and re-parenting B under A would be invisible to " +
        "the tree oracle. flat =\n${flat.dump()}\nnested =\n${nested.dump()}",
      nested.dump(),
      flat.dump(),
    )
    assertTrue("the flat one must be the one that changed", "\"  B\"" in flat.dump())
  }

  /**
   * Attack on oracle 2, landed, and it cannot be fixed by measuring harder.
   *
   * `Diff.kept` means "same address, same object", which is easy to read as "the state survived". It does
   * not mean that for any value whose identity is shared by construction. Here the `remember`'s calculation
   * demonstrably re-ran (a counter the composable increments itself) and the value it produced is the same
   * interned `String` instance, so the slot's identity does not move and `kept` contains it.
   *
   * Identity is identity, so this is fixed in the API shape rather than in the measurement: `provenKept`
   * excludes such a slot, and `unprovenKept` names it. An assertion written against `kept` still passes,
   * which is why this test exists: the hole is a recorded limit rather than a surprise.
   */
  @Test fun `an interned remembered value is state loss that kept cannot see, and provenKept says so`() {
    val seed = mutableStateOf(0)
    val calls = IntArray(1)
    val held = arrayOfNulls<Any>(1)
    val h = Harness(render = { calls[0].toString() }) { Interned(seed, calls, held) }
    h.start()
    val firstIdentity = System.identityHashCode(held[0])
    assertEquals("arrange: the calculation ran once", 1, calls[0])

    val mark = h.mark()
    Snapshot.withMutableSnapshot { seed.value = 1 }
    h.settle()
    val work = h.workSince(mark)

    assertEquals(
      "the `remember` was genuinely REBUILT — the composable's own counter says so, independently of " +
        "the oracle",
      2,
      calls[0],
    )
    assertEquals(
      "…and it produced THE SAME INSTANCE, because the value is an interned String literal",
      firstIdentity,
      System.identityHashCode(held[0]),
    )
    assertTrue(
      "THE FALSE GREEN: `kept` contains the rebuilt value, so an assertion of the form \"the " +
        "remembered X is still the same object\" passes for state that was thrown away and remade. " +
        "${work.state.report()}",
      work.state.kept.any { it.identity == firstIdentity && it.type == "String" },
    )
    assertTrue(
      "…and this is the API shape that closes it: `provenKept` refuses to count it as evidence.",
      work.state.provenKept.none { it.identity == firstIdentity },
    )
    assertTrue(
      "…naming it instead, so the loss of proof is visible rather than silent. ${work.state.report()}",
      work.state.unprovenKept.any { it.identity == firstIdentity },
    )
    h.dispose()
  }

  /**
   * Attack on oracle 3: failed, and the reason is worth more than the attack.
   *
   * The hypothesis was that [GroupBalance] would be blind to a keyed-list swap: Compose's `key(…)` opens a
   * movable group, and if its group key were the call site's `sourceKey` with the key object in a data slot,
   * removing item `a` and adding item `f` would remove and add a group under the same key, and `keyDelta`
   * would come out empty on a real change.
   *
   * It does not: `CompositionGroup.key` for a movable group is the key object itself, so the balance reports
   * `keyDelta = {a=-1, f=+1}` and names the swap.
   *
   * What is worth pinning is the narrower statement: `delta`, and therefore [GroupBalance.balanced], is a
   * count and only a count. It reads `0` across this change because one group left and one arrived. A test
   * that asserted `balanced` and stopped would call this reload clean; `keyDelta` and the tree both name it.
   */
  @Test fun `a keyed swap leaves the group COUNT untouched, and keyDelta names it anyway`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.items = listOf(Item("f", "Foxtrot")) + state.items.drop(1) }
    h.settle()
    val work = h.workSince(mark)

    assertTrue(
      "the group COUNT is untouched — one movable group left, one arrived. A suite that read `balanced` " +
        "as a shape verdict and stopped would call this reload clean. ${work.groups.report()}",
      work.groups.balanced,
    )
    assertEquals(
      "…but `keyDelta` names it, because a movable group's key IS the `key(…)` object. That is the " +
        "measurement this attack was expecting to disprove, and it is why `keyDelta` rather than " +
        "`balanced` is the shape verdict. ${work.groups.report()}",
      mapOf("a" to -1, "f" to 1),
      work.groups.keyDelta,
    )
    assertEquals(
      "…and the tree names the swap exactly. Three oracles, read together.",
      listOf(
        "- " + "      Row(id=\"a\", label=\"Alpha\")",
        "+ " + "      Row(id=\"f\", label=\"Foxtrot\")",
      ),
      work.tree.changes,
    )
    h.dispose()
  }

  /**
   * Attack on `Work.happened`, landed as a limit, and the one most likely to be misread.
   *
   * `happened` answers "did work actually happen", and it answers it honestly. It does not answer "did the
   * reload reflect": a body that re-runs and produces the same output makes it `true` while the screen, the
   * state and the shape are all untouched. Any test that reads `happened` as "the push landed" is a false
   * green waiting to be written, so the limit is pinned here.
   */
  @Test fun `happened means a body ran, never that anything reflected`() {
    val probe = mutableStateOf(0)
    val state = AppState()
    val h = Harness(render = { FixtureFrame.line }) {
      probe.value
      FixtureApp(state)
    }
    h.start()

    val mark = h.mark()
    Snapshot.withMutableSnapshot { probe.value = 1 }
    h.settle()
    val work = h.workSince(mark)

    assertTrue("a body really did run. ${work.report()}", work.happened && work.bodyRuns > 0)
    assertTrue("…and NOTHING reflected: the tree is identical. ${work.tree.unified()}", work.tree.isEmpty)
    assertTrue("…the shape is identical. ${work.groups.report()}", work.groups.balanced)
    assertEquals("…and the rendered frame is identical.", work.renderedBefore, work.renderedAfter)
    h.dispose()
  }

  /**
   * Attack on `settle()`: failed, and here is why it held.
   *
   * The attempt was to make a composition report quiescence while work was still owed (the harness's
   * equivalent of a sleep that returns before the frame lands). It cannot be done through this API, for a
   * structural reason: `settle()`'s fixed point requires both that a pump did no work and that `pending` is
   * empty, and the only thing that can create new work in a hand-driven composition is a snapshot write,
   * which lands in `pending` via the apply observer. So a pump that finds neither cannot be followed by one
   * that finds either.
   *
   * What this test pins is the property that makes the argument true: a write performed between the two
   * halves of a settle is still seen.
   */
  @Test fun `settle cannot report quiescence while a write is still owed`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    assertEquals("arrange: quiescent", 1, h.settle())

    Snapshot.withMutableSnapshot { state.palette = state.palette }
    assertEquals(
      "a write of an EQUAL value is not a change, so the composition is still quiescent",
      1,
      h.settle(),
    )

    Snapshot.withMutableSnapshot { state.selected = "z" }
    assertEquals(
      "…and neither is a write NOBODY READS: `selected` is only read by the detail screen, which is not " +
        "composed. This is a real property of a composition, not a defect, and asserting it here keeps " +
        "the next assertion honest.",
      1,
      h.settle(),
    )

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.palette = Palette(accent = "midnight", surface = "ink") }
    val spent = h.settle()
    val work = h.workSince(mark)
    assertEquals("…while a write something reads costs one pump to do the work and one to prove there is none left", 2, spent)
    assertTrue("…which the oracle agrees was work. ${work.report()}", work.happened)
    h.dispose()
  }

  // ── Fixtures for the attacks ────────────────────────────────────────────────────────────────────

  /** A `remember` whose calculation is counted and whose value is interned by the compiler. */
  @Composable
  private fun Interned(seed: MutableState<Int>, calls: IntArray, held: Array<Any?>) {
    held[0] = remember(seed.value) {
      calls[0] = calls[0] + 1
      "an interned literal"
    }
    Node("N")
  }

  /** [TreeApplier.move], written the way it is written before someone reads the contract. */
  private class NaiveTreeApplier : TreeApplier() {
    override fun move(from: Int, to: Int, count: Int) {
      repeat(count) { current.children.add(to, current.children.removeAt(from)) }
    }
  }
}
