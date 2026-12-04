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
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The interpreter forwards a live incoming @Composable param into a real @Composable exit.
 *
 * [ComposableExitTest] covers the interpreter driving a real `@Composable` ([Label]) with a const arg
 * (from the op-stream's const pool). Here the arg to [Label] comes from the consumer's live incoming
 * params ([TwoArg]'s `label: String`), forwarded by [OP_LOAD_PARAM], not the const pool. This is what a
 * real body like `Greeting(name) { Label(name) }` needs: the callee is driven from the composable's own
 * params.
 *
 * The reload stream carries a decoy const at the same index as the loaded param index, so if
 * [OP_LOAD_PARAM] read the const pool the assertion would see the decoy, not the live value. The live
 * values ("LiveAlpha"/"LiveBeta") appear in no const pool, so only a genuine live-param read can produce
 * them.
 *
 * Covers:
 *  (a) the live param value (TwoArg's incoming `label`) reached [Label], distinct from any const;
 *  (b) [Label]'s own `remember` token is the same instance across a reload that re-executes it (a second
 *      install plus a changed live param), so state is preserved through the live-param-forwarding body;
 *  (c) [constArgStreamStillReachesLabelAfterGeneralization]: the const-arg [OP_INVOKE_COMPOSABLE] still
 *      works with `runOps` taking a `params` array.
 *
 * Depends on the compiler pass (`injectReloadAdapter` on) having transformed [TwoArg] into the reloadable
 * adapter and filled the [Label] branch of the exit bridge (same toggle as [ComposableExitTest]/[MultiParamTest]).
 */
class LiveParamTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /**
     * A reload body for the 2-param [TwoArg] that keeps the outer counter (`OP_REMEMBER_STATE`/`OP_EMIT`) and
     * forwards the live 2nd value param (`params[1]` = `label`) into the real [Label] via the value stack:
     * `OP_LOAD_PARAM 1` pushes the live label, `OP_INVOKE_COMPOSABLE_STACK LABEL_ID 1` pops it as Label's arg.
     * The const pool holds only "World" (the OP_EMIT prefix) and a decoy at index 1, so a const-path bug would
     * hand Label the decoy, never the live value.
     */
    private fun liveLabelForwardStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_REMEMBER_STATE, 0,
                OP_EMIT, 0,
                OP_LOAD_PARAM, 1,
                OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
            ),
            arrayOf("World", "CONST_DECOY_NOT_LIVE"),
        )

    @Test
    fun interpreterForwardsLiveParamIntoRealComposableLabelPreservingState() = runComposition {
        val sink = Sink()
        // The live 2nd param, driven from a snapshot state so it can change mid-composition (forcing Label to
        // re-execute across the reload). The root reads it, so changing it re-invokes TwoArg with the new label.
        val liveLabel = mutableStateOf("LiveAlpha")
        setContent { TwoArg(sink, liveLabel.value) }
        advance()
        assertEquals("LiveAlpha 0", sink.text, "compiled baseline renders using the live label param")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("LiveAlpha 5", sink.text, "state advances through the 2-param baseline")

        // Reload TwoArg to the interpreted body that forwards the live label (params[1]) into Label.
        HotSwanBlocks.install(TWOARG_KEY, liveLabelForwardStream(), valueParamCount = 2)
        advance()

        // (a) The live incoming param reached Label, not the const pool.
        assertEquals("World 5", sink.text, "outer counter preserved through the live-param-forwarding body")
        assertEquals(
            "LiveAlpha",
            LabelRecorder.lastText,
            "the LIVE label param (params[1], TwoArg's incoming arg) reached Label via OP_LOAD_PARAM",
        )
        assertNotEquals(
            "CONST_DECOY_NOT_LIVE",
            LabelRecorder.lastText,
            "the value came from the live param, not the const pool (a const-path read would see the decoy)",
        )
        val token1 = LabelRecorder.rememberToken
        val invocations1 = LabelRecorder.invocations
        assertNotNull(token1, "Label did its OWN remember (a real composer was threaded)")
        assertTrue(invocations1 >= 1, "Label executed via the live-param forward")

        // (b) State preserved across a reload: change the live param (Label's input changes, so it re-executes)
        //     and install a fresh stream (a genuine _block swap). Label must re-enter the same slot (same token).
        Snapshot.withMutableSnapshot { liveLabel.value = "LiveBeta" }
        HotSwanBlocks.install(TWOARG_KEY, liveLabelForwardStream(), valueParamCount = 2)
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals(
            "LiveBeta",
            LabelRecorder.lastText,
            "the NEW live param value reached Label across the reload (a genuinely live, changing param)",
        )
        assertTrue(LabelRecorder.invocations > invocations1, "Label re-executed on the live-param change")
        assertSame(
            token1,
            LabelRecorder.rememberToken,
            "Label's remember slot persisted across the reload — the interpreter threaded a REAL composer into " +
                "a stable group while forwarding a live param (a one-shot would re-remember a fresh token)",
        )
    }

    @Test
    fun constArgStreamStillReachesLabelAfterGeneralization() = runComposition {
        // The const-arg OP_INVOKE_COMPOSABLE (args from the const pool, no value stack) must keep working with
        // runOps taking `params: Array<Any?>`.
        val sink = Sink()
        setContent { TwoArg(sink, "live-unused") }
        advance()
        assertEquals("live-unused 0", sink.text, "baseline renders")

        val constArgStream =
            OpStream(
                intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
                arrayOf("World", "ConstLabel"),
            )
        HotSwanBlocks.install(TWOARG_KEY, constArgStream, valueParamCount = 2)
        advance()

        assertEquals("World 0", sink.text, "outer counter preserved through the const-arg body")
        assertEquals(
            "ConstLabel",
            LabelRecorder.lastText,
            "const-arg OP_INVOKE_COMPOSABLE still reaches Label unchanged (non-breaking)",
        )
        assertNotNull(LabelRecorder.rememberToken, "Label did its own remember via the const path")
    }
}
