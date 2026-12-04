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
package com.skydoves.compose.hotswan.testbench.fixture

import androidx.compose.runtime.snapshots.Snapshot
import com.skydoves.compose.hotswan.testbench.Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Every shape the fixture app carries, exercised.
 *
 * A shape nobody asserts on is decoration, so each shape below gets a test that would go red if the shape
 * stopped working, and two get more than an existence check:
 *
 * - the keyed list is reordered with a permutation that yields a multi-element `move`, because a reversal
 *   is four single moves a naive applier gets right by accident;
 * - the skippable child is reloaded the way a real push reloads it (by replacing the body with code Compose
 *   holds no subscription to), and the oracle is required to report that nothing reflected.
 */
class FixtureAppTest {

  @Before fun clean() {
    resetFixture()
  }

  @After fun cleanAfter() {
    resetFixture()
  }

  private fun harness(state: AppState): Harness =
    Harness(render = { FixtureFrame.line }) { FixtureApp(state) }

  // ── The whole app, once ─────────────────────────────────────────────────────────────────────────

  @Test fun `the fixture app composes every shape into one tree`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    assertEquals(
      """
      App(build="testbench-fixture", depth=1)
        Title(text="HOME")
        Home(accent="sakura")
          List
            Row(id="a", label="Alpha")
            Row(id="b", label="Bravo")
            Row(id="c", label="Charlie")
            Row(id="d", label="Delta")
            Row(id="e", label="Echo")
      """.trimIndent(),
      h.treeDump(),
    )
    assertEquals("home|5|sakura", FixtureFrame.line)
    h.dispose()
  }

  // ── The keyed list: identity + a multi-element reorder ──────────────────────────────────────────

  /**
   * `[a,b,c,d,e] → [b,c,d,e,a]`, because a reversal proves nothing: `[a,b,c,d] → [d,c,b,a]` is four single
   * backward moves, the direction in which the naive `repeat(count) { add(to, removeAt(from)) }` coincides
   * with the correct implementation. This permutation is one `move(1, 0, 4)`, which the naive form turns
   * into a complete no-op.
   */
  @Test fun `a keyed reorder is a multi-element move and every row keeps its node`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    val rowsBefore = h.applier.nodes().filter { it.name == "Row" }.map { System.identityHashCode(it) }
    h.applier.ops.clear()

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.items = state.items.drop(1) + state.items.first() }
    h.settle()
    val work = h.workSince(mark)

    assertEquals(
      "the runtime must emit ONE multi-element move for this permutation — a fixture that only ever " +
        "produces single-element moves cannot tell a correct applier from the naive one. ops = " +
        "${h.applier.ops}",
      listOf("move(List 1->0 x4)"),
      h.applier.ops,
    )
    assertEquals(
      "…and the tree must end in the composable's own source order. ${work.tree.unified()}",
      listOf("b", "c", "d", "e", "a"),
      h.applier.nodes().filter { it.name == "Row" }.map { it.props["id"] },
    )
    assertEquals(
      "IDENTITY: `key(item.id)` means every row NODE is moved, never rebuilt. A reload that rebuilt " +
        "them would lose everything each row remembers, which a screenshot of a reordered list cannot " +
        "show. before = $rowsBefore",
      rowsBefore.drop(1) + rowsBefore.first(),
      h.applier.nodes().filter { it.name == "Row" }.map { System.identityHashCode(it) },
    )
    h.dispose()
  }

  // ── The theme token ─────────────────────────────────────────────────────────────────────────────

  @Test fun `a compositionLocal theme token change reaches its consumer`() {
    val state = AppState()
    val h = harness(state)
    h.start()

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.palette = Palette(accent = "midnight", surface = "ink") }
    h.settle()
    val work = h.workSince(mark)

    assertEquals(
      "the token's new value must reach the consumer that reads `LocalPalette.current`, and nothing else " +
        "may move. ${work.report()}",
      listOf("- " + "  Home(accent=\"sakura\")", "+ " + "  Home(accent=\"midnight\")"),
      work.tree.changes,
    )
    assertEquals("home|5|midnight", work.renderedAfter)
    h.dispose()
  }

  // ── Navigation-ish state that must survive ──────────────────────────────────────────────────────

  @Test fun `the remembered back stack survives navigation, and navigating switches the screen object`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    val stack = requireNotNull(state.backStack) { "the app must publish its remembered back stack" }
    val stackIdentity = System.identityHashCode(stack)
    val homeRuns = FixtureRuns.home

    val mark = h.mark()
    Snapshot.withMutableSnapshot { stack.add(DetailScreen) }
    h.settle()
    val work = h.workSince(mark)

    assertEquals(
      "the remembered back stack must be the SAME object afterwards, and it must be PROVEN so — " +
        "`provenKept` excludes every value whose identity is shared by construction, so a `kept` that " +
        "only holds interned constants cannot pass this. ${work.state.report()}",
      1,
      work.state.provenKept.count { it.identity == stackIdentity },
    )
    assertEquals(
      "…and `DetailScreen`'s object body must be the one that ran. ${work.report()}",
      homeRuns,
      FixtureRuns.home,
    )
    assertTrue("`DetailScreen.Content` must have run", FixtureRuns.detail > 0)
    assertEquals(
      """
      App(build="testbench-fixture", depth=2)
        Title(text="DETAIL")
        Detail(badge="•••", of="a", surface="paper")
      """.trimIndent(),
      h.treeDump(),
    )
    h.dispose()
  }

  // ── `object X : Screen()` ───────────────────────────────────────────────────────────────────────

  @Test fun `an object Screen carries a composable body on a singleton nobody re-creates`() {
    assertEquals(
      "the shape is `object X : Screen()`, not a class — a reload has to reach a method on an instance " +
        "the JVM has already initialised and will never build again",
      HomeScreen,
      HomeScreen::class.java.getDeclaredField("INSTANCE").get(null),
    )
    val state = AppState()
    val h = harness(state)
    h.start()
    assertTrue("`HomeScreen.Content` must be what composed the list", FixtureRuns.home > 0)
    assertTrue("…and it must reach the tree", "Home(accent=" in h.treeDump())
    h.dispose()
  }

  // ── The cross-module top-level `val` ────────────────────────────────────────────────────────────

  @Test fun `the top-level val reaches the tree from its own file facade`() {
    // Anti-vacuity for this shape: prove the value comes from a separate file facade (the `<File>Kt` class a
    // cross-file push has to carry) rather than from a constant folded into the caller.
    val facade = Class.forName("com.skydoves.compose.hotswan.testbench.fixture.FixtureTokensKt")
    assertEquals(
      "the label must be READ from the facade at run time. A `const val` would be inlined into every " +
        "caller's constant pool, and the caller would keep the old value however the new one arrives.",
      "testbench-fixture",
      facade.getMethod("getFixtureBuildLabel").invoke(null),
    )
    val state = AppState()
    val h = harness(state)
    h.start()
    assertTrue(
      "…and the composable's read of it must reach the tree. tree =\n${h.treeDump()}",
      "build=\"testbench-fixture\"" in h.treeDump(),
    )
    h.dispose()
  }

  // ── The value-returning composable ──────────────────────────────────────────────────────────────

  @Test fun `a value-returning composable produces a value the tree carries`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    Snapshot.withMutableSnapshot { state.backStack!!.add(DetailScreen) }
    h.settle()
    assertTrue("the badge composable must have run", FixtureRuns.badge > 0)
    assertTrue("…and its RETURN VALUE must reach the tree. tree =\n${h.treeDump()}", "badge=\"•••\"" in h.treeDump())

    val mark = h.mark()
    Snapshot.withMutableSnapshot { state.items = state.items.take(2) }
    h.settle()
    val work = h.workSince(mark)
    assertTrue(
      "…and re-keying it on a new count must recompute it. ${work.report()}",
      "badge=\"••\"" in h.treeDump(),
    )
    h.dispose()
  }

  // ── The suspend lambda ──────────────────────────────────────────────────────────────────────────

  @Test fun `the suspend lambda a composable builds is a real ContinuationImpl`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    val loader = requireNotNull(FixtureLoaders.last) { "the fixture must have built a suspend lambda" }

    val supers = generateSequence(loader.javaClass as Class<*>) { it.superclass }.map { it.name }.toList()
    assertTrue(
      "A stripped suspend lambda must cross the reload boundary as a REAL " +
        "`ContinuationImpl`. A fixture that never declares one cannot notice when it stops being one. " +
        "supers = $supers",
      supers.any { it == "kotlin.coroutines.jvm.internal.ContinuationImpl" },
    )

    var result: Result<String>? = null
    loader.startCoroutine(
      object : Continuation<String> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(value: Result<String>) {
          result = value
        }
      },
    )
    assertEquals(
      "…and it must actually run. `FixtureLoaders.last` is the LAST row's, which is what makes this a " +
        "read of a lambda the composition really built rather than of one this test constructed.",
      "loaded:e",
      requireNotNull(result).getOrThrow(),
    )
    h.dispose()
  }

  // ── The `::privateFun` reference ────────────────────────────────────────────────────────────────

  @Test fun `a private function reference inside a composable goes through a synthesized accessor`() {
    val facade = Class.forName("com.skydoves.compose.hotswan.testbench.fixture.FixtureAppKt")
    assertTrue(
      "a `::privateFun` reference can crash the backend in the ACCESSOR our copy synthesises for it. " +
        "If the compiler ever stops emitting one, this fixture stops covering that case and the test " +
        "must say so. methods = " +
        facade.declaredMethods.map { it.name },
      facade.declaredMethods.any { it.name == "access\$shout" },
    )
    val state = AppState()
    val h = harness(state)
    h.start()
    assertTrue(
      "…and the reference must be the thing that produced the title. tree =\n${h.treeDump()}",
      "Title(text=\"HOME\")" in h.treeDump(),
    )
    h.dispose()
  }

  // ── The skippable-child shape ───────────────────────────────────────────────────────────────────

  /**
   * A reload of a skippable child reflects nothing, and the oracle says so.
   *
   * Skippable composables do not auto-reflect a body swap. Here that is three numbers: the row's body did
   * not run, the tree did not move, and `Work.happened` is `false`, on a push that was accepted.
   *
   * Then the invalidation lands and the same push reflects, which makes the first half a measurement of the
   * defect rather than of a broken fixture.
   */
  @Test fun `a reload of a skippable child reflects nothing until something invalidates it`() {
    val state = AppState()
    val h = harness(state)
    h.start()
    val rowRunsBefore = FixtureRuns.row
    val treeBefore = h.treeDump()

    // The push. A hot-swapped body is new code, and Compose holds no subscription to code, so this is written
    // as a plain `var`, not as snapshot state. Anything else would model a different bug.
    val mark = h.mark()
    ReloadedBodies.rowLabel = { item -> item.label.uppercase() }
    h.settle()
    val work = h.workSince(mark)

    assertEquals(
      "the skippable child's body did NOT run — its parameters did not change, so Compose skipped it " +
        "and the new body was never entered. ${work.report()}",
      rowRunsBefore,
      FixtureRuns.row,
    )
    assertFalse(
      "…so the oracle must report that NO work happened, on a push that was accepted. This is the " +
        "skippable-child stale screen as a number, not as two screenshots a human has to notice are identical. " +
        "${work.report()}",
      work.happened,
    )
    assertEquals("…and the tree is untouched.\n${work.tree.unified()}", treeBefore, h.treeDump())

    // The invalidation the product performs (`invalidateGroupsWithKey` + `forciblyRecompose`), modelled.
    val second = h.mark()
    Snapshot.withMutableSnapshot { Nudges.rows.value = Nudges.rows.value + 1 }
    h.settle()
    val after = h.workSince(second)

    assertTrue(
      "…and once something invalidates the row, the SAME push reflects — which is what makes the first " +
        "half a measurement of the defect rather than of a fixture that cannot reload at all. " +
        "${after.report()}",
      after.happened && FixtureRuns.row > rowRunsBefore,
    )
    assertEquals(
      "every row must pick up the new body, and only the labels may move. ${after.tree.unified()}",
      listOf("ALPHA", "BRAVO", "CHARLIE", "DELTA", "ECHO"),
      after.tree.added.map { it.substringAfter("label=\"").substringBefore('"') },
    )
    h.dispose()
  }
}
