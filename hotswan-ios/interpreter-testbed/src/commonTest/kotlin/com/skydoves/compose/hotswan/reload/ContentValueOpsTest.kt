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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [OP_INVOKE_CONTENT_VALUE] against the compiled call it stands in for: a receiver-scoped content slot invoked with the
 * enclosing content's scope (`ScopedFrame { content() }` where `content: @Composable FakeRowScope.() -> Unit`), and a
 * content lambda held in a local (`val c = content; c()`). Each walks one schedule through a compiled composable and
 * through the interpreted stream installed over [GreetingV3], and the rows ([LoopRow]: the text and the text its
 * `remember` slot was born with) must match at every step. The row's text carries the scope's own tag, so a scope that
 * is not the one the frame supplied reads differently.
 */
class ContentValueOpsTest {

    private val epochLocalId = 0x1201
    private val nameLocalId = 0x1202
    private val scopedLocalId = 0x1203
    private val plainLocalId = 0x1204
    private val localEpoch = compositionLocalOf { 0 }
    private val localName = compositionLocalOf { "" }
    private val localScoped = compositionLocalOf<@Composable FakeRowScope.() -> Unit> { {} }
    private val localPlain = compositionLocalOf<@Composable () -> Unit> { {} }

    @BeforeTest
    fun setUp() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        ScopedFrameRecorder.reset()
        HotSwanCompositionLocalRegistry.register(epochLocalId, localEpoch)
        HotSwanCompositionLocalRegistry.register(nameLocalId, localName)
        HotSwanCompositionLocalRegistry.register(scopedLocalId, localScoped)
        HotSwanCompositionLocalRegistry.register(plainLocalId, localPlain)
        HotSwanExitRegistrar.registerAll() // the scoped-content invoker for ScopedFrame (op-18)
        HotSwanExitRegistry.register(LOOP_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LOOP_ROW_ID, args, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        ScopedFrameRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** `ScopedFrame { content() }`: inside the scoped content, the slot pushed, then the frame's scope (params[0]). */
    private fun scopedStream() = OpStream(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_FRAME_ID, 0),
        arrayOf(
            OpStream(
                intArrayOf(OP_CONSUME_COMPOSITION_LOCAL, scopedLocalId, OP_LOAD_PARAM, 0, OP_INVOKE_CONTENT_VALUE, 1),
                emptyArray(),
            ),
        ),
    )

    /** `val c = content; c()`: the lambda stored in a local and invoked from it. */
    private fun aliasedStream() = OpStream(
        intArrayOf(
            OP_CONSUME_COMPOSITION_LOCAL, plainLocalId, OP_STORE_LOCAL, 0, OP_LOAD_LOCAL, 0, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        emptyArray(),
    )

    @Test
    fun aScopedSlotIsInvokedWithTheFramesScope() =
        assertSameWalk(scopedStream()) { content, _ -> CompiledScopedInvoke(content) }

    @Test
    fun aLambdaHeldInALocalIsInvokedLikeTheCompiledCall() =
        assertSameWalk(aliasedStream()) { _, plain -> CompiledAliasedInvoke(plain) }

    @Test
    fun theValidatorTakesTheValueAndAtMostOneScopeArgument() {
        assertTrue(validateOpStream(aliasedStream()), "a value then op-52 with no argument")
        // Each refused stream balances to the required end depth otherwise, so only the op's own rule refuses it (the
        // end-of-stream check would refuse a bare underflow whether or not the rule existed).
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_INVOKE_CONTENT_VALUE, 0, OP_PUSH_NULL), emptyArray())),
            "op-52 needs the lambda under it",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_NULL, OP_INVOKE_CONTENT_VALUE, 1, OP_PUSH_NULL), emptyArray())),
            "a scoped invoke needs the lambda and its scope",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_NULL, OP_PUSH_NULL, OP_PUSH_NULL, OP_INVOKE_CONTENT_VALUE, 2), emptyArray())),
            "no content slot takes two arguments",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_NULL, OP_INVOKE_CONTENT_VALUE, 0), emptyArray()), plainMode = true),
            "it needs a composer, so a data lambda may not carry it",
        )
    }

    // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

    private fun drainRows(): List<String> =
        LoopRowRecorder.rows.map { it.substringBefore('#') }.also { LoopRowRecorder.reset() }

    private fun assertSameWalk(
        stream: OpStream,
        compiled: @Composable (@Composable FakeRowScope.() -> Unit, @Composable () -> Unit) -> Unit,
    ) {
        var expected: List<List<String>> = emptyList()
        runComposition { expected = walk(null, compiled) }
        LoopRowRecorder.reset()
        var actual: List<List<String>> = emptyList()
        runComposition {
            val sink = Sink()
            actual = walk(stream) { _, _ -> GreetingV3(sink) }
        }
        assertTrue(expected.flatten().isNotEmpty(), "the compiled control rendered nothing, so the walk proves nothing")
        assertEquals(expected, actual, "the interpreted invoke must render and keep slots exactly as the compiled call")
    }

    private suspend fun CompositionScope.walk(
        stream: OpStream?,
        content: @Composable (@Composable FakeRowScope.() -> Unit, @Composable () -> Unit) -> Unit,
    ): List<List<String>> {
        val step = mutableStateOf(0)
        // The lambdas under test: one scoped (it stamps its row with the scope it was given), one plain.
        val scoped: @Composable FakeRowScope.() -> Unit = { LoopRow(stamp(localName.current), localEpoch.current) }
        val plain: @Composable () -> Unit = { LoopRow(localName.current, localEpoch.current) }
        setContent {
            CompositionLocalProvider(
                localEpoch provides step.value,
                localName provides NAMES[step.value],
                localScoped provides scoped,
                localPlain provides plain,
            ) { content(scoped, plain) }
        }
        advance()
        if (stream != null) {
            drainRows()
            assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "the stream must install")
            advance()
        }
        val out = ArrayList<List<String>>()
        out += drainRows()
        for (next in 1 until NAMES.size) {
            Snapshot.withMutableSnapshot { step.value = next }
            advance()
            out += drainRows()
        }
        return out
    }
}

private val NAMES = listOf("n0", "n1", "n1", "n3", "n4")

@Composable
private fun CompiledScopedInvoke(content: @Composable FakeRowScope.() -> Unit) {
    ScopedFrame { content() }
}

@Composable
private fun CompiledAliasedInvoke(content: @Composable () -> Unit) {
    val c = content
    c()
}
