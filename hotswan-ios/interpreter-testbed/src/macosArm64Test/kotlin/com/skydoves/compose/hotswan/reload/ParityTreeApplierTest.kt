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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Tests for the tree oracle itself.
 *
 * [ParityLegTest] grades every shape by comparing two tree dumps, so the dump is the leg's entire notion of
 * truth. A dump that can be forged, or that renders two different trees identically, is a forged verdict,
 * and nothing downstream could tell. Three of these tests cover dump forgeries, and one pins `move`, the
 * operation hand-written appliers most often get wrong.
 */
class ParityTreeApplierTest {

    @Test
    fun dumpIsOneNodePerLineWithTwoSpacesOfIndentPerLevel() {
        val dump = composeTree {
            Node("Column", mapOf("padding" to 8)) {
                Node("Text", mapOf("text" to "Example"))
            }
        }
        assertEquals("Column(padding=8)\n  Text(text=\"Example\")", dump)
    }

    /** A map's iteration order must not be able to leak into a dump, or a diff becomes order-sensitive. */
    @Test
    fun propsRenderSortedByKeyNotByInsertionOrder() {
        val dump = composeTree { Node("N", linkedMapOf("z" to 1, "a" to 2, "m" to 3)) }
        assertEquals("N(a=2, m=3, z=1)", dump)
    }

    /**
     * The forged-line hole. A node name carrying a newline must not dump as two lines, the second
     * indistinguishable from a real child, or a composable that builds a name out of data could make the
     * oracle report a tree that does not exist. The name is escaped, so it stays one line.
     */
    @Test
    fun aNewlineInANodeNameCannotForgeASecondTreeLine() {
        val forged = composeTree { Node("Evil\n  Ghost") }
        assertEquals(1, forged.lines().size, "a node name must never be able to add a line: <$forged>")
        val real = composeTree {
            Node("Evil") { Node("Ghost") }
        }
        assertNotEquals(real, forged, "a forged name must not be able to dump as a real parent/child pair")
    }

    /**
     * The leading-whitespace hole, the same forgery through indentation rather than through a newline:
     * `Node("  X")` at depth 0 must not dump identically to `Node("X")` one level down.
     */
    @Test
    fun leadingWhitespaceInANameCannotImpersonateADeeperNode() {
        val flat = composeTree {
            Node("P")
            Node("  X")
        }
        val nested = composeTree {
            Node("P") { Node("X") }
        }
        assertNotEquals(
            nested,
            flat,
            "a name of `  X` at depth 0 must not dump as `X` at depth 1:\nflat:\n$flat\nnested:\n$nested",
        )
    }

    /**
     * The identity-hash hole. A prop whose class does not override `toString` renders with an address that
     * differs on every run, so one such prop would make every dump assertion flaky and a real diff
     * indistinguishable from address noise. It is rendered by type instead, so the same tree dumps the same
     * way twice.
     */
    @Test
    fun aValueWithNoToStringOverrideRendersByTypeNotByItsIdentityHash() {
        val first = composeTree { Node("N", mapOf("v" to Opaque())) }
        val second = composeTree { Node("N", mapOf("v" to Opaque())) }
        assertEquals(first, second, "two different instances of the same opaque type must dump identically")
        assertTrue(
            first.startsWith("N(v=") && first.endsWith("@?)"),
            "an override-less value must render by type, not by address: <$first>",
        )
        // ...and a class that does override `toString` still renders its own text.
        assertEquals("N(v=stable)", composeTree { Node("N", mapOf("v" to Stable())) })
    }

    /**
     * `move` is the applier operation a hand-written implementation most often gets wrong, and list
     * reordering is a prime hot-reload failure mode, so the tree after a keyed reorder is pinned against the
     * composition's own source order, the only ground truth that cannot drift.
     *
     * `[a,b,c,d] -> [c,d,a,b]` moves a block of two on purpose: `[a,b,c,d] -> [d,c,b,a]` proves nothing,
     * because a wrong `move` agrees with a right one on it. The applier is also asserted to have actually
     * moved something, so the test cannot pass by Compose re-inserting the world.
     */
    @Test
    fun aKeyedListReorderProducesTheCompositionsOwnOrderThroughRealMoves() {
        runTreeComposition {
            val order = mutableStateOf(listOf("a", "b", "c", "d"))
            setContent {
                for (label in order.value) {
                    key(label) { Node("Row", mapOf("label" to label)) }
                }
            }
            advance()
            assertEquals(rows("a", "b", "c", "d"), treeDump(), "the initial order is the source order")
            val movesBefore = tree().moves
            val insertsBefore = tree().inserts

            Snapshot.withMutableSnapshot { order.value = listOf("c", "d", "a", "b") }
            advance()

            assertEquals(rows("c", "d", "a", "b"), treeDump(), "a keyed reorder must produce the new order")
            assertTrue(
                tree().moves > movesBefore,
                "the reorder must have gone through the applier's `move`, not through re-insertion: " +
                    tree().ops.joinToString(", "),
            )
            assertEquals(
                insertsBefore,
                tree().inserts,
                "a keyed reorder must MOVE the existing nodes, never insert new ones: " +
                    tree().ops.joinToString(", "),
            )

            // A second reorder, rotating the head to the tail: a three-element block move on top of the
            // two-element one above.
            //
            // Compose's `move` contract is not the obvious one (`to` is an index in the list before the move,
            // so the destination is `to - count` moving forward and `to` moving backward). The ops Compose
            // emits for both reorders here are `move(2->0 x2)` then `move(1->0 x3)`, both backward, the
            // direction on which a naive `remove`-then-`addAll(to, …)` and the correct destination coincide.
            // So on this leg the discriminator for a keyed reorder through movable groups is `move` versus
            // nothing, not naive versus correct, and the forward branch stays unexercised. `AbstractApplier`
            // is still used because it is the same code `UiApplier` runs, so the runtime's move records and
            // this applier agree by construction.
            Snapshot.withMutableSnapshot { order.value = listOf("d", "a", "b", "c") }
            advance()
            assertEquals(rows("d", "a", "b", "c"), treeDump(), "a second keyed reorder must also land")
            assertEquals(
                insertsBefore,
                tree().inserts,
                "the second reorder must also be a move, not a re-insertion: " + tree().ops.joinToString(", "),
            )
        }
    }

    private fun rows(vararg labels: String): String =
        labels.joinToString("\n") { "Row(label=\"$it\")" }

    private fun composeTree(content: @androidx.compose.runtime.Composable () -> Unit): String {
        var dump = ""
        runTreeComposition {
            setContent(content)
            advance()
            dump = treeDump()
        }
        return dump
    }

    /** No `toString` override: the identity-hash hazard, as a fixture. */
    private class Opaque

    /** Has one: the control, so the rule is "render the override", not "never render a value". */
    private class Stable {
        override fun toString(): String = "stable"
    }
}
