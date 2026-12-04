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

/**
 * Swapping the whole @Composable body via a plain `var` (a different lambda instance) does not preserve
 * the reloaded block's `remember`: Compose keys the block's group by lambda identity/position, so the new
 * block's `remember` lands on a fresh slot and the counter resets to 0 (not 5).
 *
 * Slot fidelity therefore cannot come from a plain block-var swap. It requires the ComposableLambda-`update`
 * mechanism: an identity-stable `ComposableLambda` with a fixed key whose internal `_block` is swapped in
 * place (so `startRestartGroup(K)` matches the same group and remember slots persist), as [AdapterTest]
 * covers. If this test ever starts preserving state, the mechanism changed.
 */
class SlotFidelityTest {

    @AfterTest
    fun tearDown() {
        currentBlock = baselineBlock
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun naiveFullBodyVarSwapDoesNotPreserveRememberSlot() = runComposition {
        val sink = Sink()
        setContent { ReloadableGreeting(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "baseline block")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload by swapping the whole body var (different lambda instance) and nudge a recompose.
        currentBlock = worldBlock
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // The new block's `remember` reset to 0 (fresh slot): a naive var swap loses state, which is why the
        // ComposableLambda-update adapter is needed (see the class KDoc).
        assertEquals("World 0", sink.text, "naive var swap resets the remember slot (finding)")
    }
}
