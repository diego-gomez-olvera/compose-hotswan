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
 * The compiler-generated shape ([GreetingV3]), hand-prototyped. Covers the full registry-driven reload:
 * a baseline compiled @Composable that, when an op-stream is installed for its key, reloads to the
 * interpreted body via the ComposableLambda-update adapter (slot preserved, exit dispatch into compiled
 * code) and does not infinite-loop before an op-stream is installed.
 */
class IntegrationTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun baselineDoesNotLoopThenRegistryReloadPreservesSlot() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        // No op-stream installed: the baseline renders and the recomposer settles (no infinite loop).
        assertEquals("Hello 0", sink.text, "baseline compiled body, no loop")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Install an interpreted op-stream for GreetingV3's key and nudge; the registry drives the reload.
        HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // Registry-driven interpreted reload (World#5 = exit dispatch) with the slot preserved (5).
        assertEquals("World#5", sink.text, "registry-driven interpreted reload must preserve state")
    }
}
