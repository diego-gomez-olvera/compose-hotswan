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

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The install-gate accounting for [OP_FOREACH] / [OP_START_MOVABLE_GROUP] / [OP_END_MOVABLE_GROUP]. Every
 * malformed shape must be rejected at install (baseline kept) rather than reaching the composer, where a
 * bad slot operand, an unbalanced group or a stack underflow would corrupt the slot table or crash
 * mid-render.
 */
class LoopOpsGateTest {

    private val loopKey = 0x33333
    private val keyKey = 0x44444

    private fun body(vararg ops: Int) = OpStream(intArrayOf(*ops), emptyArray())

    /** A well-formed loop: push a param, iterate it, exit with the element bound to slot 0. */
    private fun wellFormed() = OpStream(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1),
        arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
    )

    @Test
    fun wellFormedLoopValidates() {
        assertTrue(validateOpStream(wellFormed(), valueParamCount = 1))
    }

    @Test
    fun loopWithoutACollectionOnTheStackIsRejected() {
        // No preceding push, so nothing to pop as the collection.
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_FOREACH, loopKey, 0, 0, -1),
                    arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    /**
     * The loop body shares the enclosing frame's value stack, and an op-6/op-18 content invoke inside the
     * body consumes the entire current stack as its leading args. A value left pushed before the loop
     * would be silently swallowed there, and the later pop that stream's own depth accounting promised
     * would underflow at render. So the collection must be the only stacked value.
     */
    @Test
    fun loopWithAStaleValueLeftOnTheSharedStackIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, // a stray value the loop body's content invoke would swallow
                        OP_LOAD_PARAM, 0, // the collection
                        OP_FOREACH, loopKey, 0, 0, -1,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1, // "pops" the stray, which underflows at render
                    ),
                    arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
            "a non-empty stack under the collection must be rejected (net depth alone would have accepted it)",
        )
    }

    @Test
    fun loopWithTruncatedOperandsIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0), arrayOf(body())),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopWithACorruptItemSlotIsRejected() {
        for (slot in listOf(-1, MAX_LOCAL_SLOTS_FOR_TEST, 2_000_000_000)) {
            assertFalse(
                validateOpStream(
                    OpStream(
                        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, slot, -1),
                        arrayOf(body()),
                    ),
                    valueParamCount = 1,
                ),
                "itemSlot=$slot must be rejected (the runtime auto-sizes locals up to it)",
            )
        }
    }

    @Test
    fun loopWithACorruptIndexSlotIsRejected() {
        for (slot in listOf(2_000_000_000, MAX_LOCAL_SLOTS_FOR_TEST, -2)) {
            assertFalse(
                validateOpStream(
                    OpStream(
                        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, slot),
                        arrayOf(body()),
                    ),
                    valueParamCount = 1,
                ),
                "indexSlot=$slot must be rejected (only -1 means 'unbound')",
            )
        }
    }

    /**
     * Aliased loop variables would have the runtime write the element and then immediately overwrite it
     * with the boxed index, so every body read of the element yields 0, 1, 2, ...: a wrong render (or a CCE
     * in a typed invoker), not a rejection. The producer allocates two distinct slots, so this can only
     * arrive from a corrupt or skewed stream, which is what the gate is for.
     */
    @Test
    fun loopWhoseItemAndIndexSlotsAliasIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, 0),
                    arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    /**
     * A conditional branch runs in the enclosing frame, so a slot the enclosing stream already stored is
     * readable inside it, and the producer's branch scope copies the outer local bindings for that reason.
     * Rejecting such a read would make a body `covered=true` that silently no-ops on a device.
     */
    @Test
    fun aConditionalBranchMayReadAnOuterLocalButNotAnUnwrittenSlot() {
        assertTrue(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 3, // an outer local, stored before the conditional
                        OP_LOAD_PARAM, 0, // the Boolean
                        OP_IF_VALUE, 0, 1,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                    ),
                    arrayOf(body(OP_LOAD_LOCAL, 3), body(OP_LOAD_PARAM, 0)),
                ),
                valueParamCount = 1,
            ),
            "a value-if branch shares the enclosing frame, so it may read a slot the enclosing stream wrote",
        )
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1),
                    arrayOf(body(OP_LOAD_LOCAL, 3), body(OP_LOAD_PARAM, 0)),
                ),
                valueParamCount = 1,
            ),
            "…but a slot nothing ever writes is still rejected",
        )
    }

    /**
     * The op-29 twin of [loopWithAStaleValueLeftOnTheSharedStackIsRejected]: an op-29 branch also runs in
     * the enclosing frame and shares its stack, so a residual value under the Boolean would be swallowed by
     * the first content invoke in the branch and the promised pop would underflow at render.
     */
    @Test
    fun composableIfWithAStaleValueLeftOnTheSharedStackIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, // the stray
                        OP_LOAD_PARAM, 0, // the Boolean
                        OP_IF, 1, 0, 2, 1,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                    ),
                    arrayOf(body(), body()),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopWhoseBodyConstIsNotAnOpStreamIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1), arrayOf("not a stream")),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopWhoseBodyLeavesAValueOnTheStackIsRejected() {
        // The body must be a balanced statement stream; a leftover push would grow the shared stack per
        // iteration and be mis-consumed by whatever invoke follows the loop.
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1),
                    arrayOf(body(OP_LOAD_LOCAL, 0)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopBodyMayReadTheLoopVariablesAndOuterLocalsButNotAnUnwrittenSlot() {
        // slot 0 = the item, slot 1 = the index, slot 2 = an outer local written before the loop: all legal.
        assertTrue(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 2,
                        OP_LOAD_PARAM, 0,
                        OP_FOREACH, loopKey, 0, 0, 1,
                    ),
                    arrayOf(
                        body(
                            OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                            OP_LOAD_LOCAL, 1, OP_INVOKE_COMPOSABLE_STACK, INDEXED_ROW_ID, 1,
                            OP_LOAD_LOCAL, 2, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                        ),
                    ),
                ),
                valueParamCount = 1,
            ),
            "the loop body shares the enclosing frame, so it may read the loop variables and outer locals",
        )
        // slot 7 is written by nobody, so rejected (the runtime would read an unwritten or out-of-range local).
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1),
                    arrayOf(body(OP_LOAD_LOCAL, 7, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
        // The index slot is only seeded when indexSlot >= 0; reading it from a plain `forEach` is rejected.
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1),
                    arrayOf(body(OP_LOAD_LOCAL, 1, OP_INVOKE_COMPOSABLE_STACK, INDEXED_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopBodyIsValidatedWithTheEnclosingArityBound() {
        // OP_LOAD_PARAM 3 inside the body of a 1-param block must be rejected, exactly as at the top level.
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, loopKey, 0, 0, -1),
                    arrayOf(body(OP_LOAD_PARAM, 3, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun loopBodyEXITsAreSubjectToTheRegistryPredicate() {
        assertFalse(
            validateOpStream(
                wellFormed(),
                valueParamCount = 1,
                isRegistered = { false },
            ),
            "an unregistered EXIT id inside a loop body must reject the whole stream",
        )
        assertTrue(validateOpStream(wellFormed(), valueParamCount = 1, isRegistered = { it == LOOP_ROW_ID }))
    }

    // ── movable groups ────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun balancedMovableGroupValidates() {
        assertTrue(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0,
                        OP_START_MOVABLE_GROUP, keyKey,
                        OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                        OP_END_MOVABLE_GROUP,
                    ),
                    emptyArray(),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun movableGroupWithoutAKeyOnTheStackIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_START_MOVABLE_GROUP, keyKey, OP_END_MOVABLE_GROUP), emptyArray()),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun unclosedMovableGroupIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_START_MOVABLE_GROUP, keyKey), emptyArray()),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun unopenedMovableGroupEndIsRejected() {
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_END_MOVABLE_GROUP), emptyArray())))
    }

    /**
     * The kind of an open group is tracked, not just the count: a `startMovable … endReplace` (or the
     * mirror) balances numerically but calls the wrong `Composer` close and corrupts the slot table.
     */
    @Test
    fun mismatchedGroupKindsAreRejectedEvenThoughTheyBalanceNumerically() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_START_MOVABLE_GROUP, keyKey, OP_END_REPLACE_GROUP),
                    emptyArray(),
                ),
                valueParamCount = 1,
            ),
            "startMovable closed by endReplace must be rejected",
        )
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_START_REPLACE_GROUP, keyKey, OP_END_MOVABLE_GROUP), emptyArray()),
                valueParamCount = 1,
            ),
            "startReplace closed by endMovable must be rejected",
        )
    }

    // ── [OP_REPEAT]'s static accounting ───────────────────────────────────────────────────────────────
    //
    // Op 49 is op 30 with a count driver and no element slot, so every gate below is op 30's gate restated
    // for the operand that moved. They are written out rather than shared because the hazard here is "the
    // two loop arms drifted": a gate that exists for one and not the other is how a corrupt count loop
    // would reach the composer.

    /** A well-formed count loop: push a count, iterate it, exit with the index bound to slot 0. */
    private fun wellFormedRepeat(indexSlot: Int = 0) = OpStream(
        intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, indexSlot),
        arrayOf(body(OP_LOAD_LOCAL, indexSlot, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
    )

    @Test
    fun wellFormedRepeatValidates() {
        assertTrue(validateOpStream(wellFormedRepeat(), valueParamCount = 1))
    }

    @Test
    fun repeatWithoutACountOnTheStackIsRejected() {
        // No preceding push, so nothing to pop as the count.
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_REPEAT, loopKey, 0, 0),
                    arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    /**
     * The same stale-stack hazard [loopWithAStaleValueLeftOnTheSharedStackIsRejected] documents, for the
     * same reason: the body shares this frame's value stack, so an op-6/op-18 content invoke inside it
     * would silently swallow anything left under the count and the later pop would underflow at render.
     */
    @Test
    fun repeatWithAStaleValueLeftOnTheSharedStackIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, // a stray value the loop body's content invoke would swallow
                        OP_LOAD_PARAM, 0, // the count
                        OP_REPEAT, loopKey, 0, 0,
                        OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1, // "pops" the stray, which underflows at render
                    ),
                    arrayOf(body(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
            "a non-empty stack under the count must be rejected (net depth alone would have accepted it)",
        )
    }

    @Test
    fun repeatWithTruncatedOperandsIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0), arrayOf(body())),
                valueParamCount = 1,
            ),
        )
    }

    /**
     * The one place op 49's accounting differs from op 30's: `-1` is not an "unbound" form here.
     * `repeat`'s action is always `(Int) -> Unit`, so the producer always binds the index to a real slot;
     * accepting a negative one would let a corrupt stream write outside `locals`.
     */
    @Test
    fun repeatWithACorruptIndexSlotIsRejected() {
        for (slot in listOf(-1, -2, MAX_LOCAL_SLOTS_FOR_TEST, 2_000_000_000)) {
            assertFalse(
                validateOpStream(
                    OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, slot), arrayOf(body())),
                    valueParamCount = 1,
                ),
                "indexSlot=$slot must be rejected (op-49 has no `-1` unbound form, unlike op-30)",
            )
        }
    }

    @Test
    fun repeatWhoseBodyConstIsNotAStreamIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, 0), arrayOf("not a stream")),
                valueParamCount = 1,
            ),
        )
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 7, 0), arrayOf(body())),
                valueParamCount = 1,
            ),
            "a body const index outside the const array must be rejected",
        )
    }

    /**
     * The body runs in the same frame, so it is seeded with the enclosing stream's written locals plus the
     * index. A read of an unwritten slot must still be rejected, or a body could be `covered` and render
     * `null` on a device.
     */
    @Test
    fun repeatBodyMayReadTheIndexAndOuterLocalsButNotAnUnwrittenSlot() {
        assertTrue(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 3, // an outer local, stored before the loop
                        OP_LOAD_PARAM, 0,
                        OP_REPEAT, loopKey, 0, 0,
                    ),
                    arrayOf(
                        body(
                            OP_LOAD_LOCAL, 3, // the outer local
                            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                            OP_LOAD_LOCAL, 0, // the index
                            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1,
                        ),
                    ),
                ),
                valueParamCount = 1,
            ),
            "the count-loop body shares the enclosing frame, so it reads outer locals and its own index",
        )
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, 0),
                    arrayOf(body(OP_LOAD_LOCAL, 5, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 1)),
                ),
                valueParamCount = 1,
            ),
            "a body read of a slot nothing ever wrote must be rejected",
        )
    }

    /**
     * `repeat(n) { }`, an empty body. Degenerate as source, but the producer converts it (nothing in
     * `appendRepeatLoop` requires a non-empty body), so the runtime must accept it: a body the compiler
     * marks covered and the device then install-rejects would be invisible in a green build.
     */
    @Test
    fun repeatWithAnEmptyBodyValidates() {
        assertTrue(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, 0), arrayOf(body())),
                valueParamCount = 1,
            ),
            "the producer emits this for `repeat(n) { }`; rejecting it would be a false-covered stream",
        )
    }

    /** An unbalanced group inside the body must take the whole stream down, exactly as it does under op-30. */
    @Test
    fun repeatWhoseBodyLeavesAGroupOpenIsRejected() {
        assertFalse(
            validateOpStream(
                OpStream(
                    intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, loopKey, 0, 0),
                    arrayOf(body(OP_LOAD_PARAM, 0, OP_START_MOVABLE_GROUP, keyKey)),
                ),
                valueParamCount = 1,
            ),
        )
    }

    @Test
    fun nestedGroupsOfDifferentKindsValidateWhenProperlyPaired() {
        assertTrue(
            validateOpStream(
                OpStream(
                    intArrayOf(
                        OP_START_REPLACE_GROUP, 1,
                        OP_LOAD_PARAM, 0,
                        OP_START_MOVABLE_GROUP, keyKey,
                        OP_END_MOVABLE_GROUP,
                        OP_END_REPLACE_GROUP,
                    ),
                    emptyArray(),
                ),
                valueParamCount = 1,
            ),
        )
    }
}

/** Mirrors the interpreter's private `MAX_LOCAL_SLOTS` so the gate test can probe exactly the boundary. */
private const val MAX_LOCAL_SLOTS_FOR_TEST: Int = 1 shl 16
