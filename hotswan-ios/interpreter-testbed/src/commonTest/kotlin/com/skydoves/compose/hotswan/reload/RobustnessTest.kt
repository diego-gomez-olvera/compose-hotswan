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
 * Interpreter robustness. The reload transport may deliver corrupt or version-skewed op-streams; a
 * malformed stream must be rejected (baseline kept, no crash) instead of throwing
 * NPE/CCE/IndexOutOfBounds inside the composition.
 */
class RobustnessTest {

    @AfterTest
    fun tearDown() = HotSwanBlocks.clear()

    @Test
    fun validateAcceptsWellFormedRejectsMalformed() {
        assertTrue(validateOpStream(worldOpStream), "well-formed remember+emit")
        assertTrue(validateOpStream(worldViaThunkOpStream), "well-formed remember+invoke")

        assertFalse(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE), arrayOf())), "missing operand")
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_EMIT, 5), arrayOf("x"))), "const index OOB")
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_EMIT, 0), arrayOf(42))), "const wrong type")
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_INVOKE_EMIT, 999, 0), arrayOf("x"))),
            "unknown thunk id",
        )
        assertFalse(validateOpStream(OpStream(intArrayOf(42), arrayOf())), "unknown opcode")
    }

    @Test
    fun installRejectsMalformedKeepsBaselineNoCrash() = runComposition {
        val sink = Sink()
        setContent { GreetingV4(sink) }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Malformed install: rejected, baseline kept, no crash in composition.
        val bad = HotSwanBlocks.install(GREETINGV4_KEY, OpStream(intArrayOf(OP_EMIT, 5), arrayOf("Boom")))
        advance()
        assertFalse(bad, "malformed install rejected")
        assertEquals("Hello 5", sink.text, "baseline kept (graceful degradation), state intact")

        // A subsequent valid install still reloads correctly.
        assertTrue(HotSwanBlocks.install(GREETINGV4_KEY, worldViaThunkOpStream))
        advance()
        assertEquals("World#5", sink.text)
    }
}
