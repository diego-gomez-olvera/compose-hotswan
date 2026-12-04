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
@file:OptIn(ExperimentalTestApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull

/**
 * The interpreter drives actual compose.ui/foundation layout nodes on the simulator.
 *
 * It renders a reloadable root through a real Compose composition (`runComposeUiTest`, backed by the
 * simulator's UIKit surface and a genuine semantics tree) and checks that `:interpreter-testbed`'s
 * interpreter drives [UiText] (a `@ComposableThunk` whose body is
 * [androidx.compose.foundation.text.BasicText], a real compose.ui text layout node) with content only the
 * interpreter path can produce, that a reload changes the visible text, and that a composer-threaded
 * `remember` slot survives.
 *
 * ## Why only the interpreter atop a real, persisted slot can pass
 * [UiText] renders `"$text|$firstSeen"` where `firstSeen = remember { text }` is captured on first composition.
 *  - The reloadable roots ([GreetingV3]/[TwoArg]) emit no compose.ui node in their baseline, so any matched Text
 *    node exists only because the interpreter reached [UiText] via the shared [HotSwanExitRegistry].
 *  - After a reload to a new text on the same slot, `firstSeen` keeps the original value: `"Beta|Alpha"`. A lost
 *    slot or one-shot composer would re-capture to `"Beta|Beta"` (asserted absent). So `"Beta|Alpha"` shows the
 *    interpreter drove the new text and threaded a genuine composer into a stable group (state preserved).
 *  - The live-param case forwards a live snapshot value (`"LiveB"`, present in no stream const; the const pool
 *    holds only a decoy) into the node via `OP_LOAD_PARAM`/`OP_INVOKE_COMPOSABLE_STACK`, so the rendered
 *    `"LiveB|LiveA"` can come only from a genuine live-param read reaching a real node.
 *
 * The consumer's own compile (injectReloadAdapter on for this module's `main`) filled [registerUiExits] with the
 * stored `UiText`/`UiColumn` invokers; with the pass off it stays a no-op and the `assertNotNull` below fails.
 */
class UiExitRenderTest {

    @AfterTest
    fun tearDown() {
        // registerUiExits() populated the global registry shared with `:interpreter-testbed`; installs cached blocks.
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** GreetingV3 reload body: keep the outer counter (OP_REMEMBER_STATE/OP_EMIT), then exit into the real-node
     * [UiText] with a const [text] (same as :interpreter-testbed's `labelViaComposableOpStream`, but UITEXT_ID). */
    private fun uiTextConstStream(text: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, UITEXT_ID, 1, 1),
            arrayOf("World", text),
        )

    @Test
    fun interpreterDrivesRealBasicTextNode_reloadChangesText_andRememberSlotSurvives() = runComposeUiTest {
        // Clean slate: the only thing that can register UITEXT_ID is this module's compiler-filled registrar.
        HotSwanExitRegistry.clear()
        registerUiExits()
        assertNotNull(
            HotSwanExitRegistry.lookup(UITEXT_ID),
            "this module's compiler-filled registerUiExits() registered a stored @Composable invoker for " +
                "UITEXT_ID (a no-op body would leave this null — injectReloadAdapter must be ON for main)",
        )

        val sink = Sink()
        setContent { GreetingV3(sink) }
        waitForIdle()
        // Baseline GreetingV3 emits no compose.ui node, so the interpreter-only text is absent (negative control).
        onNodeWithText("Alpha|Alpha").assertDoesNotExist()

        // Reload #1: the interpreter exits into UiText("Alpha"), a real BasicText node "Alpha|Alpha".
        HotSwanBlocks.install(GREETINGV3_KEY, uiTextConstStream("Alpha"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        Snapshot.sendApplyNotifications()
        waitForIdle()
        onNodeWithText("Alpha|Alpha").assertExists(
            "a REAL compose.ui Text node (BasicText) rendered with content the INTERPRETER supplied",
        )

        // Reload #2: change the text; UiText re-enters the same slot, firstSeen persists, "Beta|Alpha".
        HotSwanBlocks.install(GREETINGV3_KEY, uiTextConstStream("Beta"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        Snapshot.sendApplyNotifications()
        waitForIdle()
        onNodeWithText("Beta|Alpha").assertExists(
            "the reload changed the VISIBLE text AND the remember-backed firstSeen survived (state preserved)",
        )
        onNodeWithText("Alpha|Alpha").assertDoesNotExist() // old text is gone
        onNodeWithText("Beta|Beta").assertDoesNotExist() // firstSeen not re-captured: the slot genuinely persisted
    }

    /** TwoArg (2 value params) reload body: forward the live 2nd param (`params[1]`) into the real-node [UiText]
     * via the value stack (OP_LOAD_PARAM 1, then OP_INVOKE_COMPOSABLE_STACK). The const pool holds only a decoy, so
     * a const-path bug would render the decoy; the live values appear in no const. */
    private fun uiTextLiveParamStream(): OpStream =
        OpStream(
            intArrayOf(
                OP_REMEMBER_STATE, 0,
                OP_EMIT, 0,
                OP_LOAD_PARAM, 1,
                OP_INVOKE_COMPOSABLE_STACK, UITEXT_ID, 1,
            ),
            arrayOf("World", "CONST_DECOY_NOT_LIVE"),
        )

    @Test
    fun interpreterForwardsLiveParamIntoRealBasicTextNode() = runComposeUiTest {
        HotSwanExitRegistry.clear()
        registerUiExits()

        val sink = Sink()
        // A live String param driven by snapshot state so it can change mid-composition (forcing a reload render).
        val liveLabel = mutableStateOf("LiveA")
        setContent { TwoArg(sink, liveLabel.value) }
        waitForIdle()

        // Reload #1: forward the live label ("LiveA") into UiText, real node "LiveA|LiveA".
        HotSwanBlocks.install(TWOARG_KEY, uiTextLiveParamStream(), valueParamCount = 2)
        Snapshot.sendApplyNotifications()
        waitForIdle()
        onNodeWithText("LiveA|LiveA").assertExists(
            "the LIVE incoming param reached a REAL Text node via OP_LOAD_PARAM (not the const pool)",
        )
        onNodeWithText("CONST_DECOY_NOT_LIVE|CONST_DECOY_NOT_LIVE").assertDoesNotExist()

        // Reload #2: change the live param (input changes, so UiText re-executes on the same slot).
        Snapshot.withMutableSnapshot { liveLabel.value = "LiveB" }
        HotSwanBlocks.install(TWOARG_KEY, uiTextLiveParamStream(), valueParamCount = 2)
        Snapshot.sendApplyNotifications()
        waitForIdle()
        onNodeWithText("LiveB|LiveA").assertExists(
            "the NEW live param reached the real node AND firstSeen survived the reload (live-param + state preserved)",
        )
        onNodeWithText("LiveA|LiveA").assertDoesNotExist()
    }

    /** GreetingV3 reload body: exit into the real container [UiColumn] whose content is a nested interpreted
     * op-stream that itself invokes [UiText], a real Column node containing an interpreter-driven real Text node
     * (same as :interpreter-testbed's `containerViaComposableOpStream`, but UICOLUMN_ID/UITEXT_ID). */
    private fun uiColumnNestedStream(text: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE_CONTENT, UICOLUMN_ID, 1),
            arrayOf("World", OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, UITEXT_ID, 1, 0), arrayOf(text))),
        )

    @Test
    fun interpreterDrivesRealColumnContainerWithNestedRealText() = runComposeUiTest {
        HotSwanExitRegistry.clear()
        registerUiExits()
        assertNotNull(
            HotSwanExitRegistry.lookupContent(UICOLUMN_ID),
            "registerUiExits() registered a content invoker for UICOLUMN_ID (the compiler filled registerContent)",
        )

        val sink = Sink()
        setContent { GreetingV3(sink) }
        waitForIdle()

        HotSwanBlocks.install(GREETINGV3_KEY, uiColumnNestedStream("Nested"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        Snapshot.sendApplyNotifications()
        waitForIdle()
        // A real Column (compose.ui layout node) containing a real BasicText driven by the nested interpreted stream.
        onNodeWithText("Nested|Nested").assertExists(
            "a REAL compose.ui Column node contains an interpreter-driven REAL Text node (nested content EXIT)",
        )
    }
}
