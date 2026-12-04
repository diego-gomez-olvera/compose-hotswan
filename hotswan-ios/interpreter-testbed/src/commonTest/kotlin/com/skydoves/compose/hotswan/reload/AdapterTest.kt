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
 * Reloads the whole body via the ComposableLambda-`update` mechanism ([ReloadableGreetingV2]) and
 * asserts the reloaded body's `remember` (low-level `c.cache`) re-enters the same slot, so the counter
 * survives a full-body reload through real slot re-entry. Contrast [SlotFidelityTest] (naive var swap
 * gives World 0).
 */
class AdapterTest {

    @AfterTest
    fun tearDown() {
        m1CurrentBlockN = m1BaselineBlockN
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun composableLambdaUpdatePreservesRememberSlot() = runComposition {
        val sink = Sink()
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "baseline lowered body")

        // Bump the counter to 5 through the live c.cache state.
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload the whole body via ComposableLambda.update (swap the _block) and nudge a recompose.
        m1CurrentBlockN = m1WorldBlockN
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // The new body re-ran `c.cache` at the same slot, so the counter is preserved (5), not 0.
        assertEquals("World 5", sink.text, "ComposableLambda-update must preserve the remember slot")
    }
}
