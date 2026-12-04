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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The node tree applier.
 *
 * `move` and `remove` must be genuinely correct, or list reordering (a prime hot-reload failure mode) is
 * silently untestable. So this proves the order end-to-end against a real composition of a keyed list,
 * where the ground truth is the fixture's own source order rather than a reading of the `Applier` contract,
 * and then shows the same composition and ops with a naive `move` producing a different, wrong tree.
 */
class TreeApplierTest {

  // ── The `Applier` contract, directly ────────────────────────────────────────────────────────────

  @Test fun `insertBottomUp puts a node at the requested index`() {
    val applier = TreeApplier()
    applier.insertBottomUp(0, node("b"))
    applier.insertBottomUp(0, node("a"))
    applier.insertBottomUp(2, node("c"))
    assertEquals("a b c", names(applier))
    assertEquals("three inserts must be counted as three", 3, applier.inserts)
  }

  @Test fun `insertTopDown is inert, because this applier builds bottom-up`() {
    val applier = TreeApplier()
    applier.insertTopDown(0, node("a"))
    assertEquals(
      "the composer calls ONE of the two per insert; if both acted, every node would be inserted twice",
      "",
      applier.dump(),
    )
  }

  @Test fun `down and up walk into and back out of a child`() {
    val applier = TreeApplier()
    val parent = node("parent")
    applier.insertBottomUp(0, parent)
    applier.down(parent)
    applier.insertBottomUp(0, node("child"))
    applier.up()
    applier.insertBottomUp(1, node("sibling"))
    assertEquals("parent\n  child\nsibling", applier.dump())
  }

  @Test fun `remove takes a contiguous run`() {
    val applier = seeded("a", "b", "c", "d")
    applier.remove(1, 2)
    assertEquals("a d", names(applier))
  }

  /**
   * Compose's `move` contract is not the obvious one: `to` is an index into the list as it stood before the
   * move, so a forward move lands at `to - count`. Getting this wrong is invisible until a list reorders.
   */
  @Test fun `move honours Compose's pre-move index contract`() {
    assertEquals("one element forward: a lands after d", "b c d a", moved(from = 0, to = 4, count = 1))
    assertEquals("one element backward: d lands first", "d a b c", moved(from = 3, to = 0, count = 1))
    assertEquals("a RUN forward", "c a b d", moved(from = 0, to = 3, count = 2))
    assertEquals("a RUN backward", "c d a b", moved(from = 2, to = 0, count = 2))
    assertEquals("a run onto its own position is a no-op", "a b c d", moved(from = 0, to = 2, count = 2))
  }

  /**
   * The same op through `repeat(count) { add(to, removeAt(from)) }`, the implementation everybody writes
   * first, and the one the runtime's real op stream discriminates against.
   *
   * It does not throw and it does not scramble the list: for `move(1, 0, 4)` it puts each element back where
   * it started and the list comes out completely unchanged. A reorder that silently does nothing is exactly
   * the untestable failure above, which is why [TreeApplier.move] delegates to `AbstractApplier`'s own
   * helper instead of being re-derived.
   */
  @Test fun `a naive move disagrees with the contract on the same op`() {
    val correct = seeded("a", "b", "c", "d", "e").also { it.move(1, 0, 4) }
    val naive = NaiveTreeApplier().also { seed(it, "a", "b", "c", "d", "e") }.also { it.move(1, 0, 4) }
    assertEquals("b c d e a", names(correct))
    assertEquals(
      "the naive move is not merely wrong, it is INVISIBLE: the list is exactly as it started",
      "a b c d e",
      names(naive),
    )
    assertNotEquals(
      "if these agreed, this file would be proving nothing about `move`",
      names(correct),
      names(naive),
    )
  }

  @Test fun `clear empties the tree and resets the cursor`() {
    val applier = seeded("a", "b")
    applier.down(applier.root.children[0])
    applier.clear()
    assertEquals("", applier.dump())
    assertSame("`clear` must return the cursor to the root", applier.root, applier.current)
    assertEquals(1, applier.clears)
  }

  // ── The dump ────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the dump is indented, one node per line, with props sorted by key`() {
    val applier = TreeApplier()
    val column = Node("Column", mapOf("padding" to 8), ArrayList())
    applier.insertBottomUp(0, column)
    applier.down(column)
    applier.insertBottomUp(0, Node("Text", linkedMapOf("text" to "Pokédex"), ArrayList()))
    val row = Node("Row", linkedMapOf("z" to 1, "key" to 1, "a" to null), ArrayList())
    applier.insertBottomUp(1, row)
    applier.up()
    assertEquals(
      "Column(padding=8)\n  Text(text=\"Pokédex\")\n  Row(a=null, key=1, z=1)",
      applier.dump(),
    )
  }

  /**
   * A prop whose class does not override `toString` renders as `Foo@1b2c3d`, its identity hash, which changes
   * on every JVM run. One of those in a fixture would make every tree assertion in the suite flaky, and would
   * make real diff noise indistinguishable from address noise.
   */
  @Test fun `a prop with no stable toString is rendered by TYPE, not by address`() {
    class Opaque
    val applier = TreeApplier()
    applier.insertBottomUp(0, Node("N", mapOf("v" to Opaque()), ArrayList()))
    assertEquals("N(v=Opaque@?)", applier.dump())
  }

  // ── The end-to-end proof: a real composition of a keyed list ─────────────────────────────────────

  /**
   * The ground truth is the fixture's own source order. `Items` emits one node per entry of a `List<String>`
   * under `key(item)`; reversing the list must reverse the tree. This asserts that the tree Compose produced
   * matches the list the composable was given, not that `move` matches a reading of the contract.
   */
  @Test fun `a composed keyed list reorders correctly`() {
    val order = mutableStateOf(listOf("a", "b", "c", "d", "e"))
    val applier = TreeApplier()
    val harness = harnessFor(order, applier)

    harness.start()
    assertEquals(dumpOf("a", "b", "c", "d", "e"), applier.dump())

    Snapshot.withMutableSnapshot { order.value = listOf("b", "c", "d", "e", "a") }
    harness.settle()
    harness.snapshot()

    assertTrue(
      "ANTI-VACUITY: if the runtime removed and re-inserted the nodes instead of MOVING them, this test " +
        "would pass with a `move` that does nothing at all. ops = ${applier.ops}",
      applier.moves > 0,
    )
    assertEquals(
      "the tree must match the composable's source order after the reorder. ops = ${applier.ops}",
      dumpOf("b", "c", "d", "e", "a"),
      applier.dump(),
    )
    harness.dispose()
  }

  /**
   * The same composition, driven into a naive `move`, produces a wrong tree.
   *
   * Without a correct `move`, a reorder still composes, still recomposes, still throws nothing, and still
   * leaves a plausible-looking list. The only thing that changes is that it is in the wrong order.
   */
  @Test fun `the same reorder through a naive move produces a wrong tree`() {
    val order = mutableStateOf(listOf("a", "b", "c", "d", "e"))
    val applier = NaiveTreeApplier()
    val harness = harnessFor(order, applier)

    harness.start()
    assertEquals(
      "the naive applier must start from the same tree, or the comparison is not a comparison",
      dumpOf("a", "b", "c", "d", "e"),
      applier.dump(),
    )

    Snapshot.withMutableSnapshot { order.value = listOf("b", "c", "d", "e", "a") }
    harness.settle()
    harness.snapshot()

    assertNotEquals(
      "the naive `move` must NOT land on the right answer — if it did, this reorder would be too weak a " +
        "case to justify the correct implementation and the fixture would need a harder permutation. " +
        "ops = ${applier.ops}",
      dumpOf("b", "c", "d", "e", "a"),
      applier.dump(),
    )
    assertEquals(
      "…and it fails QUIETLY, in the worst possible way: the reorder left the list EXACTLY as it was. " +
        "No exception, no crash, no missing row — a screenshot of a list that did not scroll is " +
        "indistinguishable from a list that did not reorder.",
      dumpOf("a", "b", "c", "d", "e"),
      applier.dump(),
    )
    harness.dispose()
  }

  // ── Fixtures ────────────────────────────────────────────────────────────────────────────────────

  @Composable
  private fun Items(items: List<String>) {
    Node("List") {
      for (item in items) {
        key(item) { Node("Item", mapOf("id" to item)) }
      }
    }
  }

  private fun harnessFor(order: MutableState<List<String>>, applier: TreeApplier): Harness =
    Harness(render = { order.value.joinToString(",") }, applier = applier) { Items(order.value) }

  private fun dumpOf(vararg ids: String): String =
    "List\n" + ids.joinToString("\n") { "  Item(id=\"" + it + "\")" }

  /** [TreeApplier.move], written the way it is written before someone reads the contract. */
  private class NaiveTreeApplier : TreeApplier() {
    override fun move(from: Int, to: Int, count: Int) {
      repeat(count) { current.children.add(to, current.children.removeAt(from)) }
    }
  }

  /** `a b c d` after one [TreeApplier.move]. */
  private fun moved(from: Int, to: Int, count: Int): String =
    names(seeded("a", "b", "c", "d").also { it.move(from, to, count) })

  private companion object {
    fun seeded(vararg names: String): TreeApplier = TreeApplier().also { seed(it, *names) }

    fun seed(applier: TreeApplier, vararg names: String) {
      for ((i, n) in names.withIndex()) applier.insertBottomUp(i, node(n))
    }

    fun names(applier: TreeApplier): String = applier.root.children.joinToString(" ") { it.name }
  }
}
