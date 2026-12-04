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
 * The Kotlin/Native Compose hot-reload path end to end on a real Recomposer: the plugin-injected prologue
 * diverts `Greeting` to an installed override on recompose, and the `remember` counter survives the reload
 * (via the `sink.counter` hand-out; full-body slot re-entry is covered by [AdapterTest]). Driver:
 * [runComposition] in TestHarness.kt.
 */
class SpineTest {

    @AfterTest
    fun tearDown() {
        HotSwanRegistry.clear()
        Snapshot.withMutableSnapshot { reloadGeneration.value = 0 }
    }

    @Test
    fun prologueDivertsAndPreservesRememberState() = runComposition {
        val sink = Sink()
        setContent { Greeting(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "baseline body renders before any override")

        // Bump the remember counter to 5: the non-serializable in-place state the reload must preserve.
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text, "counter observed as 5 (baseline still)")

        // Install the reloaded body ("World") and nudge a state-preserving recompose. The injected prologue
        // calls `HotSwanRegistry.consult(K, arrayOf(sink))`, so the override receives `sink` as args[0]
        // and writes the reloaded render output as a side effect, reading the live counter via sink.counter.
        HotSwanRegistry.install(GREETING_KEY) { args ->
            val diverted = args[0] as Sink
            diverted.text = "World ${diverted.counter?.value}"
        }
        Snapshot.withMutableSnapshot { reloadGeneration.value++ }
        advance()

        // The prologue diverted (Hello -> World) and the remember counter survived (still 5).
        assertEquals("World 5", sink.text)
    }
}
