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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * An edit that moves a group's own slots must re-create the group, not re-enter it. Two interpreted
 * versions of one body: in the first the arm remembers a `String` state, the second inserts the counter's
 * `remember { mutableStateOf(7) }` ahead of it. Re-entered under the same key, the inserted `remember` reads
 * the slot the first version wrote and takes that `String` state as the counter (the cast is erased, so it
 * fails only where something reads the value as an `Int`), while the arm's own state is re-created behind it.
 * Keyed by the arm's own-slot layout, as the producer salts every key, the edit opens the arm under a new key
 * and both start fresh.
 */
class LayoutKeyTest {

    private val elseKey = 0x7E15

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
    }

    /** `if (true) { <arm> }`, the arm under [thenKey]. */
    private fun armStream(thenKey: Int, arm: IntArray): OpStream =
        OpStream(
            intArrayOf(OP_LOAD_CONST, 0, OP_IF, thenKey, 1, elseKey, 2),
            arrayOf(true, OpStream(arm, arrayOf("old")), OpStream(IntArray(0), emptyArray())),
        )

    /** The first version remembers a `String` state; the second inserts a counter `remember` ahead of it. */
    private val v1 = intArrayOf(OP_REMEMBER_STATE_CONST, 0)
    private val v2 = intArrayOf(OP_REMEMBER_STATE, 7, OP_REMEMBER_STATE_CONST, 0)

    /** Runs the first version, then the second; returns the first one's arm state and the second one's sink. */
    private suspend fun CompositionScope.reloadInserting(v1Key: Int, v2Key: Int): Pair<MutableState<Any?>, Sink> {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            GreetingV3(sink)
        }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, armStream(v1Key, v1), valueParamCount = 1))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        val old = assertNotNull(sink.stateConst, "v1's arm remembered its state")
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, armStream(v2Key, v2), valueParamCount = 1))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        return old to sink
    }

    @Test
    fun aSameKeyReentersTheArmAndHandsTheOldSlotToTheInsertedRemember() = runComposition {
        val (old, sink) = reloadInserting(0x7E01, 0x7E01)
        // Under the same key, the counter the edit inserted is the first version's `String` state.
        assertSame<Any?>(old, sink.counter, "the inserted remember adopted the slot the arm's own state owned")
        assertNotSame<Any?>(old, sink.stateConst, "and the arm's own state was re-created behind it")
    }

    @Test
    fun aKeyThatMovesWithTheLayoutRecreatesTheArm() = runComposition {
        val (old, sink) = reloadInserting(0x7E01, 0x7E02)
        val counter = assertNotNull(sink.counter)
        assertNotSame<Any?>(old, counter, "the inserted remember starts fresh")
        assertEquals(7, counter.value)
        assertNotSame<Any?>(old, sink.stateConst, "the arm's own state starts fresh too: a new group")
    }
}
