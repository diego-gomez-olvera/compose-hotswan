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
@file:OptIn(InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val MEMO_OPS_TWIN_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoOpsTwin",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

/** An empty adapted body for [OP_MEMO_SLOTS] streams to fill: its own slots are the adapter shell's and then theirs. */
@Composable
fun MemoOpsTwin(sink: Sink, label: String) {
}

/**
 * [OP_MEMO_SLOTS], each descriptor on its own, in a live Kotlin/Native composition. What each writes, that it
 * writes it again the same way on every recomposition (the run must stay positionally stable), and what the
 * validator refuses. [MemoizedLambdaGateTest] holds the op against a compiled body.
 */
class MemoSlotOpsTest {

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    private val shell = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")

    private suspend fun CompositionScope.composeTwin(stream: OpStream, nudge: androidx.compose.runtime.MutableState<Int>): CompositionData {
        assertTrue(HotSwanBlocks.install(MEMO_OPS_TWIN_KEY, stream, valueParamCount = 2), "the stream installs")
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            nudge.value
            MemoOpsTwin(Sink(), "A")
        }
        advance()
        return handle!!
    }

    private fun twin(data: CompositionData): CompositionGroup {
        fun find(groups: Iterable<CompositionGroup>): CompositionGroup? {
            for (g in groups) {
                if (g.key == MEMO_OPS_TWIN_KEY) return g
                find(g.compositionGroups)?.let { return it }
            }
            return null
        }
        return find(data.compositionGroups) ?: error("MemoOpsTwin is not composed")
    }

    private fun ownSlots(data: CompositionData): List<Any?> = twin(data).data.toList().drop(shell.size)

    @Test
    fun eachDescriptorWritesTheTypeItNamesAndTheRunIsStable() = runComposition {
        val nudge = mutableStateOf(0)
        // A plain lambda's two runs as the producer emits them: the arm and its captures before the push, then the
        // pushed lambda itself into the cache slot. Then a composable cache.
        val stream = OpStream(
            intArrayOf(
                OP_LOAD_PARAM, 1,
                OP_LOAD_CONST, 0,
                OP_MEMO_SLOTS, 3, MEMO_SLOT_ARM, 1, 0,
                OP_PUSH_PLAIN_LAMBDA_N, 1, 0, 2,
                OP_MEMO_SLOTS, 1, 0,
                OP_MEMO_SLOTS, 1, MEMO_SLOT_CACHE_COMPOSABLE,
                OP_POP,
            ),
            arrayOf(7, OpStream(intArrayOf(OP_PUSH_NULL, OP_RETURN_VALUE), emptyArray())),
        )
        val data = composeTwin(stream, nudge)
        val first = ownSlots(data)
        assertEquals(
            listOf("Int", "String", "Int", null, "ComposableLambdaImpl"),
            first.map { it?.let { v -> v::class.simpleName } },
            "the arm, the capture at depth 1 (the param), the one at depth 0 (the const), the lambda (an anonymous " +
                "class, as the compiled cache's is), a composable cache",
        )
        assertTrue(first[3] is Function<*>, "the cache slot holds the lambda the body uses, not a placeholder")
        assertEquals(MEMO_ARM_INTERPRETED, first[0], "the arm holds the even interpreted value")
        assertEquals(0, MEMO_ARM_INTERPRETED % 2, "which no odd adapter salt can equal")
        assertEquals("A", first[1])
        assertEquals(7, first[2])

        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        val second = ownSlots(data)
        assertEquals(first.size, second.size, "a recomposition writes the same run, no more, no less")
        assertSame(first[4], second[4], "the placeholder lambda is kept, not minted again")
        assertTrue(second[3] !== first[3], "the cache follows the lambda each run builds, as a changed() write does")
    }

    @Test
    fun anUnboxedCaptureSlotIsItsPrimitivesZero() = runComposition {
        // A value-class capture, which Compose compares by its innermost primitive: the slot is that primitive.
        val nudge = mutableStateOf(0)
        val stream = OpStream(
            intArrayOf(
                OP_MEMO_SLOTS, 8,
                MEMO_SLOT_UNBOXED_INT, MEMO_SLOT_UNBOXED_LONG, MEMO_SLOT_UNBOXED_FLOAT, MEMO_SLOT_UNBOXED_DOUBLE,
                MEMO_SLOT_UNBOXED_BOOLEAN, MEMO_SLOT_UNBOXED_CHAR, MEMO_SLOT_UNBOXED_SHORT, MEMO_SLOT_UNBOXED_BYTE,
            ),
            emptyArray(),
        )
        val data = composeTwin(stream, nudge)
        assertEquals(
            listOf("Int", "Long", "Float", "Double", "Boolean", "Char", "Short", "Byte"),
            ownSlots(data).map { it?.let { v -> v::class.simpleName } },
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(8, ownSlots(data).size, "a recomposition writes the same run")
    }

    @Test
    fun theComposableCacheKeepsTheLambdaAlreadyThere() = runComposition {
        // A compiled body's composable cache holds its ComposableLambdaImpl, which the interpreted run keeps (its type
        // is the compiled one's), so here it is the second run that must not replace what the first one wrote.
        val nudge = mutableStateOf(0)
        val stream = OpStream(intArrayOf(OP_MEMO_SLOTS, 1, MEMO_SLOT_CACHE_COMPOSABLE), emptyArray())
        val data = composeTwin(stream, nudge)
        val first = ownSlots(data)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        val second = ownSlots(data)
        assertEquals(listOf("ComposableLambdaImpl"), second.map { it?.let { v -> v::class.simpleName } })
        assertSame(first[0], second[0])
    }

    @Test
    fun theValidatorRefusesWhatWouldMisalignTheRun() {
        fun valid(vararg ops: Int, plain: Boolean = false) = validateOpStream(OpStream(ops, arrayOf(1)), plainMode = plain)
        assertTrue(valid(OP_LOAD_CONST, 0, OP_MEMO_SLOTS, 2, MEMO_SLOT_ARM, 0, OP_POP))
        assertTrue(valid(OP_MEMO_SLOTS, 1, MEMO_SLOT_CACHE_COMPOSABLE), "depth-neutral: no push, no pop")
        assertFalse(valid(OP_MEMO_SLOTS, 1, 0), "a capture depth with nothing on the stack")
        assertFalse(valid(OP_LOAD_CONST, 0, OP_MEMO_SLOTS, 1, 1, OP_POP), "a depth past the stack")
        assertTrue(valid(OP_MEMO_SLOTS, 1, MEMO_SLOT_UNBOXED_FLOAT), "an unboxed capture's slot needs nothing on the stack")
        assertFalse(valid(OP_MEMO_SLOTS, 1, -12), "an unknown kind")
        assertFalse(valid(OP_MEMO_SLOTS, 1, -1), "the retired null cache: a plain cache is the pushed lambda's depth")
        assertFalse(valid(OP_MEMO_SLOTS, 0), "an empty run is never emitted")
        assertFalse(valid(OP_MEMO_SLOTS, 2, MEMO_SLOT_ARM), "a truncated run")
        val tooMany = IntArray(MAX_MEMO_SLOTS + 1) { MEMO_SLOT_CACHE_COMPOSABLE }
        assertFalse(valid(OP_MEMO_SLOTS, tooMany.size, *tooMany), "more slots than any site pays")
        assertFalse(valid(OP_MEMO_SLOTS, 1, MEMO_SLOT_ARM, plain = true), "a plain (composer-free) body")
    }
}
