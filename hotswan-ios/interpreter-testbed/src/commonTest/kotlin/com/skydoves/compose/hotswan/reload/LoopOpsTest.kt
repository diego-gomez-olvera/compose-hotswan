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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Collection loops ([OP_FOREACH]) and object-keyed groups ([OP_START_MOVABLE_GROUP]) through a real
 * Compose composition, checked for equality with the compiled baseline.
 *
 * A loop's per-item state is a classic silent-corruption seam: getting the keying wrong does not throw,
 * it quietly hands row 0's `remember` to row 2. So these tests render the same scenario twice, once
 * through a compiled `forEach` and once through the interpreted op-stream that replaces it, and assert
 * the two produce identical per-row results at every step of a reorder / delete / insert / append
 * sequence. Anything the interpreter does differently from the body it stands in for is a defect.
 *
 * Each row records `"<current text>:<the text its remember slot was born with>#<epoch>"` (see
 * [LoopRowRecorder]), and the `text:bornAs` pair discriminates the two possible identities:
 *  - positional: reordering `[a, b, c]` → `[c, b, a]` reads `c:a  b:b  a:c`;
 *  - item: the same reorder reads `c:c  b:b  a:a`.
 *
 * The compiled baseline produces the first for an unkeyed `forEach` and the second for
 * `key(item) { … }`, and the interpreter must reproduce whichever one the source wrote: an unkeyed loop
 * that silently gained item identity would be as wrong as a keyed one that lost it.
 */
class LoopOpsTest {

    private val itemsLocalId = 0x1005
    private val epochLocalId = 0x1006
    private val localItems = compositionLocalOf { emptyList<String>() }
    private val localEpoch = compositionLocalOf { 0 }

    // The count driver for [OP_REPEAT]. Provided as `items.size` off the same step sequence, so the
    // count loop walks the identical grow/shrink schedule the collection loops do.
    private val countLocalId = 0x1007
    private val localCount = compositionLocalOf { 0 }

    private val loopGroupKey = 0x33333
    private val keyGroupKey = 0x44444
    private val itemSlot = 0
    private val indexSlot = 1

    /** The mutation sequence every scenario walks: initial, reorder, delete, insert-at-front, append. */
    private val steps = listOf(
        listOf("a", "b", "c"),
        listOf("c", "b", "a"),
        listOf("c", "a"),
        listOf("z", "c", "a"),
        listOf("z", "c", "a", "q"),
    )

    @BeforeTest
    fun setUp() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        HotSwanCompositionLocalRegistry.register(itemsLocalId, localItems)
        HotSwanCompositionLocalRegistry.register(epochLocalId, localEpoch)
        HotSwanCompositionLocalRegistry.register(countLocalId, localCount)
        HotSwanExitRegistry.register(LOOP_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LOOP_ROW_ID, args, c, changed)
        }
        HotSwanExitRegistry.register(INDEXED_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(INDEXED_ROW_ID, args, c, changed)
        }
        HotSwanExitRegistry.register(REPEAT_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(REPEAT_ROW_ID, args, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    // ── The interpreted streams under test ────────────────────────────────────────────────────────────────

    /**
     * ```
     * items.forEach { LoopRow(it, epoch) }
     * ```
     * `[10 itemsLocal]` pushes the live list; `[30 …]` pops it, opens the one loop group, and runs the body
     * per element with the element bound to local slot 0.
     */
    private fun unkeyedLoopStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_CONSUME_COMPOSITION_LOCAL, itemsLocalId,
                OP_FOREACH, loopGroupKey, 0, itemSlot, -1,
            ),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_LOAD_LOCAL, itemSlot,
                        OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                    ),
                    emptyArray(),
                ),
            ),
        )

    /**
     * ```
     * items.forEach { key(it) { LoopRow(it, epoch) } }
     * ```
     * Same loop, but the body brackets its exit in an object-keyed group whose key is the element itself
     * (`[31 keyGroupKey] … [32]`): the lowered form of `key(it) { … }`, and the only construct that makes
     * the row's slots follow the item instead of the position.
     */
    private fun keyedLoopStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_CONSUME_COMPOSITION_LOCAL, itemsLocalId,
                OP_FOREACH, loopGroupKey, 0, itemSlot, -1,
            ),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_LOAD_LOCAL, itemSlot,
                        OP_START_MOVABLE_GROUP, keyGroupKey,
                        OP_LOAD_LOCAL, itemSlot,
                        OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                        OP_END_MOVABLE_GROUP,
                    ),
                    emptyArray(),
                ),
            ),
        )

    /**
     * ```
     * items.forEachIndexed { i, _ -> IndexedRow(i, epoch) }
     * ```
     * The index binding: the body reads slot 1 (the index), so a stream that never writes slot 1 would be
     * rejected at install and a runtime that never binds it would render `null`.
     */
    private fun indexedLoopStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_CONSUME_COMPOSITION_LOCAL, itemsLocalId,
                OP_FOREACH, loopGroupKey, 0, itemSlot, indexSlot,
            ),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_LOAD_LOCAL, indexSlot,
                        OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                        OP_INVOKE_COMPOSABLE_STACK, INDEXED_ROW_ID, 2,
                    ),
                    emptyArray(),
                ),
            ),
        )

    /**
     * ```
     * repeat(items.size) { RepeatRow(it, epoch) }
     * ```
     * `[10 countLocal]` pushes the live count; `[49 …]` pops it, opens the one loop group, and runs the body
     * that many times with the 0-based index bound to local slot 0. The same shape as [unkeyedLoopStream]
     * with the collection driver swapped for a count.
     */
    private fun repeatStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_CONSUME_COMPOSITION_LOCAL, countLocalId,
                OP_REPEAT, loopGroupKey, 0, itemSlot,
            ),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_LOAD_LOCAL, itemSlot,
                        OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                        OP_INVOKE_COMPOSABLE_STACK, REPEAT_ROW_ID, 2,
                    ),
                    emptyArray(),
                ),
            ),
        )

    // ── Compiled against interpreted ──────────────────────────────────────────────────────────────────────

    @Test
    fun unkeyedLoopReproducesTheCompiledPositionalBaselineExactly() = runComposition {
        val compiled = walkCompiled { items, epoch -> CompiledUnkeyedLoop(items, epoch) }
        val interpreted = walkInterpreted(unkeyedLoopStream())

        // The recorded ground truth for an unkeyed loop: identity is positional. Pinned literally so a change
        // in either the compiled baseline or the interpreter is visible, not just "they still agree".
        assertEquals(
            listOf(
                listOf("a:a", "b:b", "c:c"),
                listOf("c:a", "b:b", "a:c"), // reorder: each slot stayed with its position
                listOf("c:a", "a:b"), // delete: the tail slot is dropped, the rest keep their positions
                listOf("z:a", "c:b", "a:a"), // insert at front: everything shifts down one position
                listOf("z:a", "c:b", "a:a", "q:q"), // append: a fresh slot only for the new tail
            ),
            compiled,
            "the COMPILED unkeyed forEach is positional (this is the baseline the interpreter must match)",
        )
        assertEquals(
            compiled,
            interpreted,
            "OP_FOREACH must reproduce the compiled unkeyed loop EXACTLY — adding per-item keys here would " +
                "silently change the semantics of the very body it replaces",
        )
    }

    @Test
    fun keyedLoopReproducesTheCompiledItemIdentityBaselineExactly() = runComposition {
        val compiled = walkCompiled { items, epoch -> CompiledKeyedLoop(items, epoch) }
        val interpreted = walkInterpreted(keyedLoopStream())

        // The recorded ground truth for a keyed loop: identity follows the item across reorder, delete and
        // insert, and never leaks between items (no row ever reports another item's `bornAs`).
        assertEquals(
            listOf(
                listOf("a:a", "b:b", "c:c"),
                listOf("c:c", "b:b", "a:a"), // reorder: every slot moved with its item
                listOf("c:c", "a:a"), // delete: b's slot is discarded, c and a keep theirs
                listOf("z:z", "c:c", "a:a"), // insert: only the new item gets a fresh slot
                listOf("z:z", "c:c", "a:a", "q:q"), // append: likewise
            ),
            compiled,
            "the COMPILED key(item) { … } loop follows the ITEM (the baseline the interpreter must match)",
        )
        assertEquals(
            compiled,
            interpreted,
            "OP_START_MOVABLE_GROUP must reproduce the compiled keyed loop EXACTLY — state follows its item " +
                "across reorder, insert and delete, and never leaks between items",
        )
        // An independent statement of the property (so an edit that broke identity but kept both sides
        // equally broken would still fail here): no row ever renders another item's remembered text.
        interpreted.forEachIndexed { step, rows ->
            rows.forEach { row ->
                val (text, born) = row.split(':')
                assertEquals(text, born, "step $step: row `$row` leaked another item's slot")
            }
        }
    }

    /**
     * A plain `for (s in items)` against the same schedule, keyed and unkeyed. The producer encodes it as the op-30
     * loop `forEach` rides, which is faithful only if the compiled `for` keeps exactly the slots the compiled
     * `forEach` does: the Compose compiler sees the two before `forEach` is inlined.
     */
    @Test
    fun aPlainForLoopKeepsTheSameSlotsAsForEachAndOp30() = runComposition {
        val forEach = walkCompiled { items, epoch -> CompiledUnkeyedLoop(items, epoch) }
        val forLoop = walkCompiled { items, epoch -> CompiledForLoop(items, epoch) }
        assertEquals(forEach, forLoop, "the compiled unkeyed `for` must be as positional as the compiled `forEach`")
        assertEquals(forLoop, walkInterpreted(unkeyedLoopStream()), "and OP_FOREACH must reproduce it")
        val keyedForEach = walkCompiled { items, epoch -> CompiledKeyedLoop(items, epoch) }
        val keyedFor = walkCompiled { items, epoch -> CompiledKeyedForLoop(items, epoch) }
        assertEquals(keyedForEach, keyedFor, "a keyed `for` must follow its items as a keyed `forEach` does")
        assertEquals(keyedFor, walkInterpreted(keyedLoopStream()), "and OP_FOREACH with a movable group must too")
    }

    @Test
    fun forEachIndexedBindsBothTheItemAndTheIndexSlot() = runComposition {
        val compiled = walkCompiled { items, epoch -> CompiledIndexedLoop(items, epoch) }
        val interpreted = walkInterpreted(indexedLoopStream())
        assertEquals(
            listOf(
                listOf("0", "1", "2"),
                listOf("0", "1", "2"),
                listOf("0", "1"),
                listOf("0", "1", "2"),
                listOf("0", "1", "2", "3"),
            ),
            compiled,
            "the compiled forEachIndexed renders the 0-based index per row",
        )
        assertEquals(compiled, interpreted, "OP_FOREACH must bind the index slot exactly like forEachIndexed")
    }

    /**
     * [OP_REPEAT] against its compiled control, over the same grow/shrink schedule.
     *
     * The count is a live value (a composition local carrying `items.size`), so this drives the operand the
     * opcode exists for, not just a constant. It pins that the count decides the iteration count, the index
     * slot carries the 0-based index, and a shrink then a regrow disposes and re-creates the right
     * per-iteration slots, all checked for equality with the compiled `repeat` rendered in the same
     * composition.
     *
     * It does not discriminate positional from item identity: `repeat`'s loop variable is the position, so
     * `born` equals `index` under either. That question belongs to
     * [unkeyedLoopReproducesTheCompiledPositionalBaselineExactly], where the element and the position can
     * disagree; op 49 inherits the answer by sharing op 30's group contract (no per-iteration group).
     */
    @Test
    fun repeatReproducesTheCompiledCountLoopBaselineExactly() = runComposition {
        val compiled = walkCompiled { items, epoch -> CompiledRepeatLoop(items.size, epoch) }
        val interpreted = walkInterpreted(repeatStream())

        assertEquals(
            listOf(
                listOf("0:0", "1:1", "2:2"),
                listOf("0:0", "1:1", "2:2"), // the count did not change, so nothing is re-remembered
                listOf("0:0", "1:1"), // shrink 3 -> 2: the tail slot is dropped, the rest keep their positions
                listOf("0:0", "1:1", "2:2"), // regrow 2 -> 3: only the new tail takes a fresh slot
                listOf("0:0", "1:1", "2:2", "3:3"),
            ),
            compiled,
            "the COMPILED repeat is positional and 0-based (the baseline the interpreter must match)",
        )
        assertEquals(
            compiled,
            interpreted,
            "OP_REPEAT must reproduce the compiled repeat EXACTLY — same iteration count, same 0-based index " +
                "binding, same per-iteration slot lifetimes across a shrink and a regrow",
        )
    }

    /**
     * A zero count must still open and close the loop group, and a later refill must repopulate it. The
     * 0-iteration case is where an unbalanced group corrupts the slot table, and it is also `repeat`'s own
     * behaviour for a negative count (`for (index in 0 until times)`), so the runtime's floor is the
     * faithful answer rather than merely a defensive one.
     */
    @Test
    fun aZeroCountRepeatKeepsTheSlotTableBalancedAndRefills() = runComposition {
        val count = mutableStateOf(0)
        val epoch = mutableStateOf(0)
        val sink = Sink()
        setContent {
            CompositionLocalProvider(
                localCount provides count.value,
                localEpoch provides epoch.value,
            ) { GreetingV3(sink) }
        }
        advance()
        drainRows()
        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, repeatStream(), valueParamCount = 1),
            "the count-loop stream must pass the install gate",
        )
        advance()
        assertEquals(emptyList<String>(), drainRows(), "a zero count must render no rows")

        Snapshot.withMutableSnapshot {
            count.value = 3
            epoch.value++
        }
        advance()
        assertEquals(
            listOf("0:0", "1:1", "2:2"),
            drainRows(),
            "refilling after a zero count must repopulate the loop group, not corrupt the slot table",
        )

        Snapshot.withMutableSnapshot {
            count.value = -5
            epoch.value++
        }
        advance()
        assertEquals(
            emptyList<String>(),
            drainRows(),
            "a NEGATIVE count iterates zero times, exactly as `repeat`'s own `0 until times` does",
        )
    }

    /**
     * An empty collection must still open and close the loop group, and a later refill must repopulate it:
     * the 0-iteration case is where an unbalanced group would corrupt the slot table (the harness `advance()`
     * fails loudly on that), and where a sibling after the loop would drift if the loop had no group of its own.
     */
    @Test
    fun emptyAndRefilledCollectionsKeepTheSlotTableBalanced() = runComposition {
        val items = mutableStateOf(emptyList<String>())
        val epoch = mutableStateOf(0)
        val sink = Sink()
        setContent {
            CompositionLocalProvider(
                localItems provides items.value,
                localEpoch provides epoch.value,
            ) { GreetingV3(sink) }
        }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, unkeyedLoopStream(), valueParamCount = 1))
        advance()
        assertEquals(emptyList(), drainRows(), "an empty collection emits no rows")

        for ((expected, next) in listOf(
            listOf("a:a", "b:b") to listOf("a", "b"),
            emptyList<String>() to emptyList(),
            listOf("x:x") to listOf("x"),
        )) {
            Snapshot.withMutableSnapshot {
                items.value = next
                epoch.value++
            }
            advance()
            assertEquals(expected, drainRows(), "collection $next renders cleanly")
        }
    }

    // ── Harness ───────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The rows recorded since the last drain, with the `#epoch` suffix stripped (it exists only to defeat
     * Compose's skipping so every row is recorded; see [LoopRowRecorder]).
     */
    private fun drainRows(): List<String> =
        LoopRowRecorder.rows.map { it.substringBefore('#') }.also { LoopRowRecorder.reset() }

    /** Render [content] over every step of [steps] through a compiled composable, snapshotting the rows. */
    private suspend fun CompositionScope.walkCompiled(
        content: @Composable (List<String>, Int) -> Unit,
    ): List<List<String>> {
        val items = mutableStateOf(steps.first())
        val epoch = mutableStateOf(0)
        val out = ArrayList<List<String>>()
        setContent { content(items.value, epoch.value) }
        advance()
        out += drainRows()
        for (step in steps.drop(1)) {
            Snapshot.withMutableSnapshot {
                items.value = step
                epoch.value++
            }
            advance()
            out += drainRows()
        }
        return out
    }

    /**
     * The same walk, but through the interpreter: compose the reloadable [GreetingV3] baseline, install
     * [stream] over it, then drive the identical mutation sequence. The list and the epoch arrive through
     * live `CompositionLocal`s (op 10), so each mutation re-invalidates the interpreted body.
     */
    private suspend fun CompositionScope.walkInterpreted(stream: OpStream): List<List<String>> {
        val items = mutableStateOf(steps.first())
        val epoch = mutableStateOf(0)
        val sink = Sink()
        setContent {
            CompositionLocalProvider(
                localItems provides items.value,
                localEpoch provides epoch.value,
                localCount provides items.value.size,
            ) { GreetingV3(sink) }
        }
        advance()
        drainRows() // the compiled `Hello N` baseline emits no rows; clear anything incidental
        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
            "the loop stream must pass the install gate",
        )
        advance()
        val out = ArrayList<List<String>>()
        out += drainRows()
        for (step in steps.drop(1)) {
            Snapshot.withMutableSnapshot {
                items.value = step
                epoch.value++
            }
            advance()
            out += drainRows()
        }
        return out
    }
}

// ── Compiled controls: the exact source shapes the op-streams above stand in for ──────────────────────────

/** The unkeyed control: `items.forEach { LoopRow(it, epoch) }`. Positional identity. */
@Composable
private fun CompiledUnkeyedLoop(items: List<String>, epoch: Int) {
    items.forEach { LoopRow(it, epoch) }
}

/** The keyed control: `items.forEach { key(it) { LoopRow(it, epoch) } }`. Item identity. */
@Composable
private fun CompiledKeyedLoop(items: List<String>, epoch: Int) {
    items.forEach { s -> key(s) { LoopRow(s, epoch) } }
}

/** The plain `for` controls (the producer encodes `for` as op 30): unkeyed, then keyed. */
@Composable
private fun CompiledForLoop(items: List<String>, epoch: Int) {
    for (s in items) LoopRow(s, epoch)
}

@Composable
private fun CompiledKeyedForLoop(items: List<String>, epoch: Int) {
    for (s in items) key(s) { LoopRow(s, epoch) }
}

/** The indexed control: `items.forEachIndexed { i, _ -> IndexedRow(i, epoch) }`. */
@Composable
private fun CompiledIndexedLoop(items: List<String>, epoch: Int) {
    items.forEachIndexed { i, _ -> IndexedRow(i, epoch) }
}

/** The count control: `repeat(count) { RepeatRow(it, epoch) }`. Positional identity, 0-based index. */
@Composable
private fun CompiledRepeatLoop(count: Int, epoch: Int) {
    repeat(count) { RepeatRow(it, epoch) }
}
