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
 * The production reload trigger. Unlike tests that bump a manual `interpreterGeneration` nudge to force a
 * recompose, this installs an op-stream on the compiler-generated `GreetingV4` and asserts the reload
 * happens from `install()` alone: `HotSwanBlocks.blockFor` (which the generated adapter calls) reads the
 * registry's snapshot generation, so `install()` bumping it triggers a state-preserving recompose.
 */
class TriggerTest {

    @AfterTest
    fun tearDown() = HotSwanBlocks.clear()

    @Test
    fun installAloneTriggersStatePreservingReload() = runComposition {
        val sink = Sink()
        setContent { GreetingV4(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiler-generated baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Install without any manual nudge: the registry's own generation must drive the recompose.
        HotSwanBlocks.install(GREETINGV4_KEY, worldViaThunkOpStream)
        advance()

        // install() alone reloaded the compiler-generated composable (World#5 = exit dispatch) and preserved
        // the counter, with no external nudge: the production trigger path.
        assertEquals("World#5", sink.text, "install() alone must trigger a state-preserving reload")
    }
}
