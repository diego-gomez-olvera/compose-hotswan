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

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The interpreter drives a receiver-scoped content `@Composable` (the `Box/Row/Column { … }` shape).
 * [ScopedFrame] takes `content: @Composable FakeRowScope.() -> Unit` (lowered
 * `Function3<FakeRowScope, Composer, Int, Unit>`) and invokes it over a live scope instance; the
 * interpreted body reloads [GreetingV3] to `ScopedFrame { Label(scope.stamp("x")) }` via
 * [OP_INVOKE_COMPOSABLE_CONTENT_SCOPED]. The whole contract end to end:
 *  1. the compiler-filled registrar registered a scoped-content invoker (`registerScopedContent`); with an
 *     older compiler this stays empty and the reload renders nothing;
 *  2. the scope instance reaches the nested sub-stream as `params[0]` (the scope-as-params[0] contract):
 *     a scope-member op-13 call (`FakeRowScope.stamp`, the `Modifier.weight` analogue, dispatch receiver
 *     = `args[0]` from `OP_LOAD_PARAM 0`) computes over it and its result threads into the real [Label]
 *     exit;
 *  3. slot fidelity propagates through the scoped nesting: the outer interpreter counter, [ScopedFrame]'s
 *     own `remember`, and the nested [Label]'s `remember` all keep their tokens across a second reload.
 */
class ScopedContentTest {

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        ScopedFrameRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /**
     * `ScopedFrame { Label(this.stamp(value)) }`: the outer counter kept; the nested sub-stream loads the
     * scope from `params[0]` (the op-18 contract), applies the scope member (op 13, receiver = `args[0]`),
     * and exits into the real [Label] with the computed string.
     */
    private fun scopedStream(value: String): OpStream =
        OpStream(
            intArrayOf(
                OP_REMEMBER_STATE, 0, OP_EMIT, 0,
                OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_FRAME_ID, 1,
            ),
            arrayOf(
                "World",
                OpStream(
                    intArrayOf(
                        OP_LOAD_PARAM, 0, // the scope instance, prepended by the op-18 contract
                        OP_LOAD_CONST, 0,
                        OP_INVOKE_REGISTERED, FAKE_ROW_SCOPE_STAMP_ID, 2, // scope.stamp(value)
                        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1, // Label(<the stamped string>)
                    ),
                    arrayOf(value),
                ),
            ),
        )

    @Test
    fun interpreterDrivesScopedContentWithScopeAsParamsZeroPreservingState() = runComposition {
        // The compiler-filled registrar is the only path to the scoped invoker.
        HotSwanExitRegistry.clear()
        HotSwanExitRegistrar.registerAll()
        assertNotNull(
            HotSwanExitRegistry.lookupScopedContent(SCOPED_FRAME_ID),
            "the compiler-filled registerAll must register a SCOPED-content invoker for ScopedFrame " +
                "(Function3 content — an older compiler/runtime pair leaves this null)",
        )
        // The scope member the nested stream calls over params[0]: a plain function, hand-registered as
        // the compiler's op-13 fill would: args[0] = the dispatch receiver (the scope).
        HotSwanFunctionRegistry.register(FAKE_ROW_SCOPE_STAMP_ID) { args ->
            (args[0] as FakeRowScope).stamp(args[1] as String)
        }

        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline")
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload to the interpreted body that runs ScopedFrame { Label(scope.stamp("x")) }.
        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, scopedStream("x")),
            "the op-18 stream must pass the install gate",
        )
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter is preserved through the reload.
        assertEquals("World 5", sink.text, "outer counter preserved through the scoped-content body")

        // (2) ScopedFrame ran and did its own remember (real composer through the scoped invoker).
        val frameToken1 = ScopedFrameRecorder.rememberToken
        assertTrue(ScopedFrameRecorder.invocations >= 1, "ScopedFrame executed")
        assertNotNull(frameToken1, "ScopedFrame's own remember produced a token")

        // (3) The nested stream received the live scope instance as params[0]: the scope-member op 13
        //     stamped over it ("frame:" prefix = scopedFrameScope.tag) and the result threaded into the real
        //     Label exit.
        assertEquals(
            "frame:x",
            LabelRecorder.lastText,
            "the nested sub-stream must see the scope instance at params[0] and drive the scope member over it",
        )
        val labelToken1 = LabelRecorder.rememberToken
        assertNotNull(labelToken1, "nested Label's own remember produced a token (composer threaded 2 levels)")

        // (4) A second reload with a different const re-executes the nested Label; all three slots persist.
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, scopedStream("y")))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals("frame:y", LabelRecorder.lastText, "nested Label re-executed with the re-stamped arg")
        assertSame(
            labelToken1,
            LabelRecorder.rememberToken,
            "the nested Label's remember slot must persist across the scoped reload (stable nested group)",
        )
        assertSame(
            frameToken1,
            ScopedFrameRecorder.rememberToken,
            "ScopedFrame's own remember slot must persist across the reload (its group re-entered)",
        )
    }
}
