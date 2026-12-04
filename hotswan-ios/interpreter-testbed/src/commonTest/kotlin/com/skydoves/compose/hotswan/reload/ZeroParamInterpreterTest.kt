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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The runtime half of zero-param support (the counterpart of [InterpreterTest] / [ComposableExitTest]).
 * Covers:
 *  1. [HotSwanBlocks.install] with `valueParamCount = 0` selects the [interpretBlock0] arm and accepts a
 *     well-formed vpc=0 stream (while still rejecting a malformed one, baseline kept, never a crash);
 *  2. [interpretBlock0] runs its ops on the empty `params` array a zero-param block passes without crashing:
 *     an [OP_INVOKE_COMPOSABLE] still drives the compiled `@Composable` [Label], and a defensive
 *     [OP_REMEMBER_STATE] (a `Sink` op that would read `params[0]`) degrades to a graceful no-op instead of
 *     `IndexOutOfBounds` (the null-safe `Array<Any?>.sink` hand-out).
 */
class ZeroParamInterpreterTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        ScreenRecorder.reset()
        LabelRecorder.reset()
    }

    @Test
    fun installSelectsInterpretBlock0ForArityZeroAndRejectsMalformed() {
        // The `0 -> interpretBlock0` arm: a well-formed vpc=0 stream installs (no composition needed: an
        // install before any composition is ungated, so this isolates the arity routing and validation).
        val wellFormed = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Zero"))
        assertTrue(
            HotSwanBlocks.install(SCREEN_KEY, wellFormed, valueParamCount = 0),
            "a well-formed vpc=0 stream must install via the interpretBlock0 arm",
        )
        // Validation still runs for arity 0: a stream with an out-of-bounds const index is rejected (baseline
        // kept), returning false rather than crashing at render.
        val malformed = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 7), arrayOf("Zero")) // const idx 7 OOB
        assertFalse(
            HotSwanBlocks.install(SCREEN_KEY, malformed, valueParamCount = 0),
            "a malformed vpc=0 stream must be rejected (baseline kept, no crash)",
        )
    }

    @Test
    fun interpretBlock0RunsOpsOnEmptyParamsWithoutIndexOutOfBounds() = runComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ReloadableScreen()
        }
        advance()
        assertEquals("Screen 0", ScreenRecorder.text, "baseline")

        // A vpc=0 stream whose first op is a Sink op (OP_REMEMBER_STATE reads `params[0]` for the counter
        // hand-out). With interpretBlock0's empty params, `params.getOrNull(0) as? Sink` is null, so the state
        // write is skipped (no IndexOutOfBounds), the counter slot is still remembered, and the following
        // OP_INVOKE_COMPOSABLE still reaches the compiled @Composable Label: interpretBlock0 executes every op
        // on empty params without crashing.
        val installed = HotSwanBlocks.install(
            SCREEN_KEY,
            OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Zero EXIT")),
            valueParamCount = 0,
        )
        assertTrue(installed, "the defensive vpc=0 stream (OP_REMEMBER_STATE + EXIT) must install")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance() // if runOps threw IndexOutOfBounds on the empty params, advance() would propagate it and fail

        assertEquals(
            "Zero EXIT",
            LabelRecorder.lastText,
            "interpretBlock0 ran OP_REMEMBER_STATE (skipped the absent Sink) then the EXIT — no crash on empty params",
        )
        assertTrue(LabelRecorder.invocations >= 1, "the EXIT composable executed under interpretBlock0")
    }
}
