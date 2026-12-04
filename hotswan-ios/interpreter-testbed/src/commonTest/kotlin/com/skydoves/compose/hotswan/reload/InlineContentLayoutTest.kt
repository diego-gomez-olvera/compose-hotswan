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
@file:OptIn(ComposeCompilerApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.ComposeCompilerApi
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
 * Where does an inline layout callee's content keep its slots across two interpreted
 * versions? `Column`/`Row`/`Box` are inline; their content runs inside `ReusableComposeNode`'s content group, whose key
 * is a constant in compiled code (`0x7ab4aae9`) that no producer key can salt. The invoker below reproduces that shape
 * with the composer directly. The body is the reloaded composable's root, where no enclosing key of ours exists either.
 * The producer therefore brackets the content with a group keyed by the content's own-slot layout (op 27/op 28), so a
 * moved layout opens a new group and the same layout re-enters the old one.
 */
class InlineContentLayoutTest {

    private val constNode = 0x1C0A

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanExitRegistry.registerContent(constNode) { _, content, c, _ ->
            c.startReplaceGroup(0x7ab4aae9)
            content(c, 0)
            c.endReplaceGroup()
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
    }

    private fun body(content: IntArray): OpStream =
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, constNode, 0), arrayOf(OpStream(content, arrayOf("old"))))

    /** [content] inside the wrapper the producer emits for an inline content, under [key]. */
    private fun wrapped(key: Int, content: IntArray): IntArray =
        intArrayOf(OP_START_REPLACE_GROUP, key) + content + intArrayOf(OP_END_REPLACE_GROUP)

    /** Runs the two versions in order; returns the first one's content state and the second one's sink. */
    private suspend fun CompositionScope.twoVersions(v1: IntArray, v2: IntArray): Pair<MutableState<Any?>, Sink> {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            GreetingV3(sink)
        }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, body(v1), valueParamCount = 1), "v1 installs")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        val old: MutableState<Any?> = assertNotNull(sink.stateConst, "v1's content remembered its state")
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, body(v2), valueParamCount = 1), "v2 installs")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        return old to sink
    }

    @Test
    fun aWrapperWhoseKeyMovedWithTheLayoutRecreatesTheContent() = runComposition {
        val (old, sink) = twoVersions(
            wrapped(0x1C01, intArrayOf(OP_REMEMBER_STATE_CONST, 0)),
            wrapped(0x1C02, intArrayOf(OP_REMEMBER_STATE, 7, OP_REMEMBER_STATE_CONST, 0)),
        )
        val counter = assertNotNull(sink.counter)
        assertNotSame<Any?>(old, counter, "the inserted remember starts fresh instead of taking v1's slot")
        assertEquals(7, counter.value)
        assertNotSame<Any?>(old, sink.stateConst, "and so does the content's own state, in a new group")
    }

    @Test
    fun aWrapperUnderTheSameKeyKeepsTheContentsState() = runComposition {
        val (old, sink) = twoVersions(
            wrapped(0x1C01, intArrayOf(OP_REMEMBER_STATE_CONST, 0)),
            wrapped(0x1C01, intArrayOf(OP_REMEMBER_STATE_CONST, 0)),
        )
        assertSame<Any?>(old, sink.stateConst, "the same layout re-enters the group and keeps its state")
    }

    @Test
    fun anInsertedRememberInAnInlineContentAtTheRootReadsTheOldSlot() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            GreetingV3(sink)
        }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, body(intArrayOf(OP_REMEMBER_STATE_CONST, 0)), valueParamCount = 1))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        val old: MutableState<Any?> = assertNotNull(sink.stateConst, "v1's content remembered its state")
        assertTrue(
            HotSwanBlocks.install(
                GREETINGV3_KEY,
                body(intArrayOf(OP_REMEMBER_STATE, 7, OP_REMEMBER_STATE_CONST, 0)),
                valueParamCount = 1,
            ),
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        println("INLINE-CONTENT v2: counter===old ${sink.counter === old}, stateConst===old ${sink.stateConst === old}")
        assertSame<Any?>(old, sink.counter, "pinned: the inserted remember adopts v1's slot inside the constant-key group")
    }
}
