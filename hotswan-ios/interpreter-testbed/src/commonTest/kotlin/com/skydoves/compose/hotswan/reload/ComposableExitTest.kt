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
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The interpreter drives a real compiled `@Composable` exit.
 *
 * Beyond `OP_INVOKE_EMIT` (the plain [formatText], a Sink write), this reloads [GreetingV3] to an
 * interpreted body ([labelViaComposableOpStream]) whose `OP_INVOKE_COMPOSABLE` invokes the real compiled
 * `@Composable` [Label], which does its own `remember` and emit, with the composer threaded through the
 * compiler-generated [HotSwanComposableThunks.invokeComposable] dispatch. Three things a plain-function
 * exit cannot show:
 *  1. the outer interpreter counter survives the reload (slot fidelity through a composable-calling body);
 *  2. the compiled `@Composable` actually ran with its arg threaded: it does its own `remember`, which is
 *     impossible from a non-`@Composable` context, so a non-null remember token shows a real composable ran;
 *  3. [Label]'s own `remember` slot persists across a reload that re-executes it (a second reload with a
 *     different arg): it re-`remember`s the same token, so the interpreter threaded a genuine composer
 *     into a stable group (a one-shot or fake composer would produce a fresh token).
 *
 * Depends on the compiler pass (`injectReloadAdapter` on in `interpreter-testbed/build.gradle.kts`)
 * having filled `invokeComposable`; with the flag off the dispatch stays a no-op and assertions (2)/(3)
 * fail (same family of negative control as [GeneratedAdapterTest]).
 */
class ComposableExitTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** A reload stream that exits into the real @Composable [Label] with [text] as its arg (outer counter kept). */
    private fun labelStream(text: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
            arrayOf("World", text),
        )

    @Test
    fun interpreterDrivesRealComposableLabelPreservingOuterState() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload to the interpreted body that exits into the real compiled @Composable Label (composer threaded).
        HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter is preserved through the reload (OP_REMEMBER_STATE re-entered its slot).
        assertEquals("World 5", sink.text, "outer counter preserved through the composable-calling body")

        // (2) The real @Composable ran, its arg threaded, and its own `remember` executed (a non-null token
        //     is only possible with a genuine composer; a plain-function exit could never remember).
        assertEquals("Hi from Label", LabelRecorder.lastText, "interpreter invoked the compiled @Composable Label")
        val token1 = LabelRecorder.rememberToken
        val invocations1 = LabelRecorder.invocations
        assertNotNull(token1, "Label's own remember produced a token (requires a real composer)")
        assertTrue(invocations1 >= 1, "Label executed")

        // (3) A second reload with a different arg changes Label's input, so it re-executes (not skipped),
        //     and its own remember slot must persist across the block swap (same GREETINGV3_KEY group),
        //     giving the same token.
        HotSwanBlocks.install(GREETINGV3_KEY, labelStream("Hi again"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals("Hi again", LabelRecorder.lastText, "Label re-executed with the new arg (input changed)")
        assertTrue(LabelRecorder.invocations > invocations1, "Label re-executed on the input change")
        assertSame(
            token1,
            LabelRecorder.rememberToken,
            "Label's remember slot must persist across the reload — the interpreter threaded a REAL " +
                "composer into a stable group (a one-shot would re-remember a fresh token)",
        )
    }
}
