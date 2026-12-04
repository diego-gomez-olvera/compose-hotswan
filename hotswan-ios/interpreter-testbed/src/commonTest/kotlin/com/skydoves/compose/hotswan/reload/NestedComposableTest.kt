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
 * The interpreter drives a nested real `@Composable` (a content lambda).
 *
 * [ComposableExitTest] covers a leaf `@Composable` exit ([Label]). Here the interpreted body reloads
 * [GreetingV3] to `Container { Label(...) }`, where [Container] is a real compiled `@Composable` that
 * takes children and the children are a nested interpreted sub-op-stream. The interpreter builds the
 * content lambda in the lowered `(Composer, Int) -> Unit` shape and threads it through the
 * compiler-generated [HotSwanComposableThunks.invokeComposableWithContent] into [Container]'s content
 * param. Slot fidelity must propagate through the nesting:
 *  1. the outer interpreter counter survives the reload;
 *  2. [Container] actually ran and did its own `remember` (only possible with a genuine composer);
 *  3. the nested [Label] ran inside [Container] with its arg threaded and did its own `remember`;
 *  4. on a second reload that re-executes the nested [Label] (new arg), both [Container]'s and the
 *     nested [Label]'s `remember` slots persist (same tokens), so the composer really was threaded
 *     through two levels of composition.
 *
 * Depends on the compiler pass (`injectReloadAdapter` on) having filled `invokeComposableWithContent`;
 * with the flag off the content dispatch stays a no-op and assertions (2) to (4) fail.
 */
class NestedComposableTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        ContainerRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** `Container { Label(labelText) }`: the outer counter is kept; the nested child is the real [Label]. */
    private fun containerStream(labelText: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1),
            arrayOf(
                "World",
                OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf(labelText)),
            ),
        )

    @Test
    fun interpreterDrivesNestedContainerWithLabelChildPreservingState() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload to the interpreted body that runs Container { Label("Nested Label") } (nested real composables).
        HotSwanBlocks.install(GREETINGV3_KEY, containerViaComposableOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter survives the reload; its slot re-entered despite the nesting.
        assertEquals("World 5", sink.text, "outer counter preserved through the content-calling body")

        // (2) Container (the content-taking @Composable) ran and did its own remember (real composer).
        val containerToken1 = ContainerRecorder.rememberToken
        assertTrue(ContainerRecorder.invocations >= 1, "Container executed")
        assertNotNull(containerToken1, "Container's own remember produced a token (requires a real composer)")

        // (3) The nested Label ran inside Container, with its arg threaded and its own remember executed.
        assertEquals("Nested Label", LabelRecorder.lastText, "nested Label ran inside Container with its arg")
        val labelToken1 = LabelRecorder.rememberToken
        val labelInvocations1 = LabelRecorder.invocations
        assertNotNull(labelToken1, "nested Label's own remember produced a token (composer threaded 2 levels deep)")
        assertTrue(labelInvocations1 >= 1, "nested Label executed")

        // (4) A second reload with a different nested arg re-executes the nested Label, and both its and
        //     Container's remember slots must persist (same groups re-entered, same tokens).
        HotSwanBlocks.install(GREETINGV3_KEY, containerStream("Nested again"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals("Nested again", LabelRecorder.lastText, "nested Label re-executed with the new arg")
        assertTrue(LabelRecorder.invocations > labelInvocations1, "nested Label re-executed on the input change")
        assertSame(
            labelToken1,
            LabelRecorder.rememberToken,
            "the nested Label's remember slot must persist across the reload — the composer was threaded " +
                "through Container into a stable nested group (a one-shot would re-remember a fresh token)",
        )
        assertSame(
            containerToken1,
            ContainerRecorder.rememberToken,
            "Container's own remember slot must persist across the reload too (its group re-entered)",
        )
    }
}
