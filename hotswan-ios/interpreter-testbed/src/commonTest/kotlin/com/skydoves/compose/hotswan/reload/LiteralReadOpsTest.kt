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
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [OP_LOAD_LITERAL]: an interpreted body reads a literal through the patch overlay. The reader stands in for
 * the iOS runtime's `Interpreter.literalXxx`: a snapshot read during composition, so a patch recomposes the body that
 * read it, as it does a compiled wrapper. A literal pushed from the const pool instead would never see a patch.
 */
class LiteralReadOpsTest {

    private val patched = mutableStateOf<Map<String, Any>>(emptyMap())
    private val seen = ArrayList<Triple<String, Any, Int>>()

    @BeforeTest
    fun setUp() {
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        HotSwanExitRegistry.register(LOOP_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LOOP_ROW_ID, args, c, changed)
        }
        HotSwanLiteralReads.reader = { key, default, kind ->
            seen += Triple(key, default, kind)
            patched.value[key] ?: default
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        HotSwanLiteralReads.reader = null
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** `LoopRow("Hello", 7)`, both arguments read through the overlay. */
    private fun rowStream() = OpStream(
        intArrayOf(
            OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_PLAIN,
            OP_LOAD_LITERAL, 2, 3, LITERAL_KIND_PLAIN,
            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf<Any?>("i:Screen.kt:10", "Hello", "i:Screen.kt:20", 7),
    )

    private fun drainRows(): List<String> = LoopRowRecorder.rows.toList().also { LoopRowRecorder.reset() }

    @Test
    fun aPatchReachesTheInterpretedBodyAndKeepsItsState() = runComposition {
        setContent { GreetingV3(Sink()) }
        advance()
        drainRows()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rowStream(), valueParamCount = 1), "the stream must install")
        advance()
        assertEquals(listOf("Hello:Hello#7"), drainRows(), "the defaults render before any patch")
        assertEquals(
            listOf(Triple("i:Screen.kt:10", "Hello" as Any, LITERAL_KIND_PLAIN), Triple("i:Screen.kt:20", 7 as Any, LITERAL_KIND_PLAIN)),
            seen.distinct(),
            "each literal is read under its key, with its default and kind",
        )

        Snapshot.withMutableSnapshot { patched.value = mapOf("i:Screen.kt:10" to "Patched", "i:Screen.kt:20" to 8) }
        advance()
        // The row's `remember` was born "Hello" and keeps it: the patch recomposed the body, it did not reset it.
        assertEquals(listOf("Patched:Hello#8"), drainRows(), "the patch reaches the interpreted body")
    }

    @Test
    fun theValidatorNeedsAReaderAndWellFormedOperands() {
        val ok = OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_PLAIN, OP_POP), arrayOf<Any?>("i:F.kt:1", 5))
        assertTrue(validateOpStream(ok), "a key, a default and a known kind")
        assertTrue(validateOpStream(ok, plainMode = true), "a data lambda reads a literal the same way")
        assertTrue(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_DP, OP_POP), arrayOf<Any?>("i:F.kt:1", 12))),
            "a value class built from a number",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_PLAIN, OP_POP), arrayOf<Any?>(3, 5))),
            "the key is a string",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_PLAIN, OP_POP), arrayOf<Any?>("F.kt:1", 5))),
            "a key outside the interpreted namespace would share a compiled reader's entry",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, 9, OP_POP), arrayOf<Any?>("i:F.kt:1", 5))),
            "an unknown kind",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1, LITERAL_KIND_COLOR, OP_POP), arrayOf<Any?>("i:F.kt:1", "x"))),
            "a value class is built from a number",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 5, LITERAL_KIND_PLAIN, OP_POP), arrayOf<Any?>("i:F.kt:1", 5))),
            "the default index is in bounds",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_LOAD_LITERAL, 0, 1), arrayOf<Any?>("i:F.kt:1", 5))),
            "a truncated op",
        )
        HotSwanLiteralReads.reader = null
        assertFalse(validateOpStream(ok), "without a reader the stream is refused, never read from a frozen default")
    }
}
