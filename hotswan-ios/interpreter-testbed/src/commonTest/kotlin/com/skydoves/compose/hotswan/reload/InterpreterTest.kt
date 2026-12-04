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
 * The reloaded body is produced by the interpreter from an op-stream ([worldOpStream]), not hand-written.
 * Reloading it through the ComposableLambda-`update` mechanism must still preserve the `remember` slot
 * (World 5), so the interpreter emits a slot-faithful Compose-lowered block.
 */
class InterpreterTest {

    @AfterTest
    fun tearDown() {
        m1CurrentBlockN = m1BaselineBlockN
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun interpretedBlockPreservesRememberSlot() = runComposition {
        val sink = Sink()
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload with an interpreted block produced from an op-stream (not a hand-written lambda).
        m1CurrentBlockN = interpretBlock(worldOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // The interpreter-produced block re-entered the same slot, so the counter is preserved.
        assertEquals("World 5", sink.text, "interpreted block must preserve the remember slot")
    }
}
