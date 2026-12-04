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
import kotlin.test.assertTrue

/**
 * The install-time slot-key-differ gate as a runtime backstop. [DifferTest] covers [SlotKeyDiffer]
 * detecting a misaligned reload by comparing captured shapes; this test covers [HotSwanBlocks] using that
 * differ as a live install-time gate that reverts a silently corrupting reload.
 *
 * Both cases drive the real reload path ([HotSwanBlocks.install] + `interpreterGeneration` nudge +
 * `advance()`, as [IntegrationTest] does) on [GreetingV3] (which records its composition handle as the
 * gate's side channel), then call the gate's post-settle second phase [HotSwanBlocks.finishReloadGate]:
 *  1. [faithfulReloadPassesGateStatePreserved]: a faithful stream (`worldViaThunkOpStream`, 1 remember =
 *     the baseline's slot shape) is accepted (returns true), the reload is visible and the remember state
 *     is preserved.
 *  2. [misalignedReloadRevertedByGate]: a stream with an extra remember slot ([misalignedExtraStateStream])
 *     renders (silently corrupt) but its slot structure diverges, so the gate detects the mismatch, reverts
 *     to the compiled baseline (the composable shows its baseline, not the corrupt reload), and returns
 *     false.
 */
class InstallGateTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /**
     * A deliberately misaligned op-stream: it remembers twice where the baseline remembers once. It runs
     * without error (the second `OP_REMEMBER_STATE` lands a second `mutableStateOf` on a fresh slot, and
     * `OP_EMIT` reads that fresh state, so the preserved counter is silently dropped and it shows
     * "World 0"), but it lands an extra slot in the `ComposableLambda` restart group, so its slot structure
     * diverges from the compiled baseline's.
     */
    private val misalignedExtraStateStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

    @Test
    fun faithfulReloadPassesGateStatePreserved() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline renders")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Faithful interpreted reload: worldViaThunkOpStream remembers once (same slot shape as baseline)
        // and dispatches into compiled formatText (exit). install arms the gate (baseline already captured).
        val installed = HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream)
        assertTrue(installed, "a valid stream installs (gate armed)")
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World#5", sink.text, "faithful reload is visible and preserves the remember state")

        // Faithful side, post-settle: the reload reproduces the baseline's slot-key structure, so the gate
        // accepts it and the interpreted block stays installed.
        val kept = HotSwanBlocks.finishReloadGate(GREETINGV3_KEY)
        assertTrue(kept, "faithful reload must PASS the install-time gate")
        advance()
        assertEquals("World#5", sink.text, "gate kept the faithful reload (still shows the reloaded body)")
    }

    @Test
    fun misalignedReloadRevertedByGate() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline renders")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
        advance()
        assertEquals("Hello 7", sink.text)

        // A misaligned interpreted reload (extra remember slot). install arms the gate against the baseline
        // shape it captured at the first (pre-block) compose.
        val installed = HotSwanBlocks.install(GREETINGV3_KEY, misalignedExtraStateStream)
        assertTrue(installed, "the stream is well-formed so it installs (gate armed to verify it)")
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        // The corrupt reload rendered: it read the extra fresh state (0), silently dropping the preserved 7.
        assertEquals("World 0", sink.text, "misaligned reload renders (silently corrupt) before the gate runs")

        // Post-settle: the reloaded slot structure (2 remembers) diverges from the baseline (1), so the gate
        // rejects the reload and reverts the block.
        val kept = HotSwanBlocks.finishReloadGate(GREETINGV3_KEY)
        assertFalse(kept, "misaligned reload must be REJECTED by the install-time gate")

        // The revert bumped the generation; settle the recompose back to the compiled baseline.
        advance()
        assertEquals(
            "Hello 7",
            sink.text,
            "gate REVERTED to the compiled baseline: the composable shows its baseline (state preserved), " +
                "NOT the silently-corrupt reload",
        )
    }
}
