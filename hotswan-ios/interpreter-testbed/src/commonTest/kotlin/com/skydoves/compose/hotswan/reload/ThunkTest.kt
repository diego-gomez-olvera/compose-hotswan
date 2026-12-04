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
 * The interpreted body dispatches into compiled code by id (OP_INVOKE_EMIT → HotSwanThunks → the
 * compiled [formatText]) to produce its render text, instead of building the string itself. The `#`
 * marker (only [formatText] emits it) shows the interpreter really reached compiled code, and the counter
 * still survives the reload (slot fidelity through the interpreter and the exit dispatch).
 */
class ThunkTest {

    @AfterTest
    fun tearDown() {
        m1CurrentBlockN = m1BaselineBlockN
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun interpretedBodyDispatchesIntoCompiledCode() = runComposition {
        val sink = Sink()
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload with an interpreted body whose OP_INVOKE_EMIT dispatches into the compiled formatText.
        m1CurrentBlockN = interpretBlock(worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // "World#5": the '#' shows compiled formatText ran (exit dispatch), and the counter (5) shows slot
        // fidelity held through the interpreter and the compiled call.
        assertEquals("World#5", sink.text, "interpreter must reach compiled code by id, preserving state")
    }
}
