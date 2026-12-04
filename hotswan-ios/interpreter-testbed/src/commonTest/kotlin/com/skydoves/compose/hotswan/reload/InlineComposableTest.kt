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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * OP_INVOKE_INLINE_COMPOSABLE (op 20): the interpreter runs an inline-expanded private callee's body.
 *
 * Where [ComposableExitTest] drives a real `@Composable` via an exit reference ([OP_INVOKE_COMPOSABLE]),
 * this drives a callee whose body was inline-expanded into a nested op-stream, the producer's answer to a
 * `private @Composable` whose exit symbol the app-embedding link would partial-linkage-stub. The op pops
 * its args off the value stack, then runs the nested stream with those args as its `params[0..]` in the
 * current composer. Covers:
 *  1. the outer interpreter counter survives the reload (slot fidelity through an inline-calling body);
 *  2. the arg bound at the op-20 call site arrives as the nested stream's `params[0]` and is forwarded into
 *     a real leaf exit ([Label]) inside the inlined body, which does its own `remember` (a non-null token is
 *     only possible with a genuine composer threaded through the inline);
 *  3. on a second reload that re-executes the inlined Label (new arg), the nested Label's `remember` slot
 *     persists (same token), so the composer was threaded through the op-20 inline into a stable nested
 *     group (a one-shot would re-remember a fresh token).
 *
 * Reuses [GreetingV3]/[GREETINGV3_KEY]/[Label]/[LabelRecorder] (the same headless fixtures as
 * [ComposableExitTest]); depends on the compiler pass having filled the [Label] exit bridge (with
 * `injectReloadAdapter` off the inner exit is a no-op and assertions (2)/(3) fail).
 */
class InlineComposableTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /**
     * `<outer counter> ; INLINE( nested = { Label(param0) } )(labelText)`: the outer counter is kept; op 20
     * pops `labelText` off the stack and runs the nested stream with it as `params[0]`, which the nested
     * `OP_LOAD_PARAM 0` forwards into the real [Label] exit. Mirrors a producer inline expansion of a
     * private `@Composable Impl(text) { Label(text) }` called with `labelText`.
     */
    private fun inlineLabelStream(labelText: String): OpStream =
        OpStream(
            intArrayOf(
                OP_REMEMBER_STATE, 0, // the outer counter (its slot must survive the reload)
                OP_EMIT, 0, // sink.text = "World ${counter.value}" (reads the counter, so subscribes)
                OP_LOAD_CONST, 1, // push the inline callee's arg (the nested stream's params[0])
                OP_INVOKE_INLINE_COMPOSABLE, 2, 1, // run consts[2] (the nested body) with 1 popped arg
            ),
            arrayOf(
                "World",
                labelText,
                // The inlined callee body: Label(params[0]), forwarding its param 0 into the real leaf exit.
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf()),
            ),
        )

    @Test
    fun interpreterRunsInlineExpandedCalleeBodyPreservingState() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload to an interpreted body that inline-runs a private callee's body (Label(arg)) via op 20.
        HotSwanBlocks.install(GREETINGV3_KEY, inlineLabelStream("Inlined Label"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter is preserved through the reload; its slot re-entered despite the inline.
        assertEquals("World 5", sink.text, "outer counter preserved through the inline-calling body")

        // (2) The arg bound at the op-20 site arrived as the nested params[0] and reached the real Label exit,
        //     which did its own remember (a non-null token requires a genuine composer threaded through inline).
        assertEquals("Inlined Label", LabelRecorder.lastText, "inline arg forwarded as nested params[0] into Label")
        val token1 = LabelRecorder.rememberToken
        val invocations1 = LabelRecorder.invocations
        assertNotNull(token1, "the inlined Label's own remember produced a token (composer threaded through op-20)")
        assertTrue(invocations1 >= 1, "the inlined Label executed")

        // (3) A second reload with a different inline arg changes the nested Label's input, so it re-executes,
        //     and its remember slot must persist across the reload (same GREETINGV3_KEY group re-entered),
        //     giving the same token.
        HotSwanBlocks.install(GREETINGV3_KEY, inlineLabelStream("Inlined again"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals("Inlined again", LabelRecorder.lastText, "the inlined Label re-executed with the new arg")
        assertTrue(LabelRecorder.invocations > invocations1, "the inlined Label re-executed on the input change")
        assertSame(
            token1,
            LabelRecorder.rememberToken,
            "the inlined Label's remember slot must persist across the reload — the composer was threaded " +
                "through the op-20 inline into a stable nested group (a one-shot would re-remember a fresh token)",
        )
    }

    /**
     * The op-20 install gate: a nested inline stream whose `OP_LOAD_PARAM` index exceeds the popped-arg count
     * (its params) is rejected at install (baseline kept), never an IndexOutOfBounds at render; the nested
     * stream is validated bounded by the op-20 argCount.
     */
    @Test
    fun inlineStreamWithOutOfBoundsNestedParamIsRejected() {
        // Op 20 with argCount 1, but the nested stream loads params[1], out of bounds (only params[0] exists).
        val bad = OpStream(
            intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_INLINE_COMPOSABLE, 1, 1),
            arrayOf(
                "arg",
                OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf()),
            ),
        )
        assertFalse(
            HotSwanBlocks.install(GREETINGV3_KEY, bad),
            "a nested inline stream loading a param beyond the popped-arg count must be install-rejected",
        )
    }

    /** A balanced op 20 (nested stream well-formed, params in bounds) installs. */
    @Test
    fun wellFormedInlineStreamInstalls() {
        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, inlineLabelStream("ok")),
            "a well-formed op-20 inline stream must install",
        )
    }
}
