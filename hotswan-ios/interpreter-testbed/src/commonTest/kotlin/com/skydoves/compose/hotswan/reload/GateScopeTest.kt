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
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The gate's scope, and why it may be armed on a real device.
 *
 * `InstallGateTest` covers the slot-table gate accepting a faithful reload and reverting a misaligned
 * one, in a composition that holds still. A real screen does not hold still. `install` captures the
 * baseline and `finishReloadGate` reads the reloaded shape at two different moments, and in between an
 * animation frame, a `LaunchedEffect` delivering data, a `collectAsState` emission or a list gaining a
 * row can add or remove groups elsewhere in the composition.
 *
 * A gate fingerprinting the whole composition (`SlotKeyDiffer.capture`) would read any such unrelated
 * change as a mismatch and revert, silently discarding a correct reload and producing the very "the edit
 * did not land" symptom it is meant to prevent. With `captureForKey` replaced by `capture`,
 * [unrelatedCompositionChurnDoesNotRevertAFaithfulReload] fails with `kept=false`.
 *
 * The answer is scope, not tolerance: the gate compares only the subtree(s) rooted at the reloaded
 * composable's own `ComposableLambda` restart group ([SlotKeyDiffer.captureForKey]), the region the
 * interpreted body is responsible for. This class pins both directions, because a scope narrow enough to
 * ignore everything would also catch nothing:
 *  - [unrelatedCompositionChurnDoesNotRevertAFaithfulReload]: churn outside the composable is ignored;
 *  - [misalignedReloadIsStillCaughtUnderUnrelatedChurn]: a corrupt body is still caught in the presence
 *    of that same churn.
 */
class GateScopeTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** Remembers twice where the baseline remembers once: the same corrupt stream `InstallGateTest` uses. */
    private val misalignedExtraStateStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

    @Test
    fun unrelatedCompositionChurnDoesNotRevertAFaithfulReload() = runComposition {
        val sink = Sink()
        // A sibling of the reloaded composable that gains a group and a slot when it flips: the minimal
        // stand-in for a real screen's concurrent recomposition.
        val unrelated = mutableStateOf(false)
        setContent {
            GreetingV3(sink)
            if (unrelated.value) {
                remember { Any() }
            }
        }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline renders")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // A faithful reload (the stream InstallGateTest shows the gate accepts) applied in the same settle
        // as the unrelated structural change.
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream), "the faithful stream installs")
        Snapshot.withMutableSnapshot {
            interpreterGeneration.value++
            unrelated.value = true
        }
        advance()
        assertEquals("World#5", sink.text, "the faithful reload rendered with its state preserved")

        assertTrue(
            HotSwanBlocks.finishReloadGate(GREETINGV3_KEY),
            "a faithful reload must survive unrelated composition churn — a whole-composition fingerprint " +
                "reverts here, which on device means silently throwing away the user's edit",
        )
        advance()
        assertEquals("World#5", sink.text, "the gate kept the reload")
    }

    @Test
    fun misalignedReloadIsStillCaughtUnderUnrelatedChurn() = runComposition {
        val sink = Sink()
        val unrelated = mutableStateOf(false)
        setContent {
            GreetingV3(sink)
            if (unrelated.value) {
                remember { Any() }
            }
        }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
        advance()
        assertEquals("Hello 7", sink.text)

        // The corrupt stream, under the same churn that must not by itself trip the gate.
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, misalignedExtraStateStream))
        Snapshot.withMutableSnapshot {
            interpreterGeneration.value++
            unrelated.value = true
        }
        advance()
        assertEquals("World 0", sink.text, "the misaligned reload rendered (silently corrupt) before the gate")

        assertFalse(
            HotSwanBlocks.finishReloadGate(GREETINGV3_KEY),
            "narrowing the gate's scope must not blind it: an EXTRA remember slot inside the composable's " +
                "own group is still a mismatch",
        )
        advance()
        assertEquals("Hello 7", sink.text, "the gate reverted to the compiled baseline, state preserved")
    }

    /**
     * Anti-vacuity: `install` must not arm a gate it cannot evaluate. Installing before the composable has
     * ever composed leaves no restart group to capture, so an empty baseline would be stored and later
     * compared against an equally empty reload shape, a gate that passes everything while appearing armed.
     * The runtime refuses to store an empty baseline; `finishReloadGate` therefore reports "nothing to
     * verify" rather than a hollow success, and the reload still applies.
     */
    @Test
    fun installBeforeAnyCompositionDoesNotArmAHollowGate() = runComposition {
        val sink = Sink()
        // No composition yet for GREETINGV3_KEY: nothing has recorded a handle and no group exists.
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream), "the stream still installs")
        assertTrue(
            HotSwanBlocks.finishReloadGate(GREETINGV3_KEY),
            "an unarmed gate accepts — but it must be unarmed because there was NO baseline, not because it " +
                "compared two empty shapes",
        )
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("World#0", sink.text, "the ungated reload is applied, exactly as before")
    }
}
