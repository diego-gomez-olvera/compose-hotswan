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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The semantics bridge against a real composition (the [runComposition] harness: a live
 * [androidx.compose.runtime.Recomposer] driving real recompositions, headless on `macosArm64Test`).
 * A provider registered through [HotSwanSemanticsBridge] serves the `0x17` dump from live snapshot
 * state, a `0x19` click's state write recomposes the live composition, and the very next dump
 * reflects it: the full agent loop (observe, act, verify) minus only the posix socket, which
 * `AgentDrivingSocketTest` covers over a real loopback connection.
 *
 * Not covered here (see [HotSwanSemanticsBridge]): a provider backed by Compose UI's own
 * `SemanticsOwner`. No public API hands library code the live scene's owner on iOS, and this repo's
 * compose modules depend on compose.runtime only. The provider here is a contract-shaped stand-in,
 * which is the right subject for this test: it pins the bridge against an arbitrary provider. The
 * production tree source (Compose's UIKit accessibility mirror) is covered by
 * `IosAccessibilitySemanticsProviderTest`, and the production registration lifecycle by
 * `SemanticsRegistrationLifecycleTest`.
 */
class SemanticsBridgeRealCompositionTest {

    @BeforeTest
    fun setUp() {
        HotSwanSemanticsBridge.clear()
    }

    @AfterTest
    fun tearDown() {
        HotSwanSemanticsBridge.clear()
    }

    private class FixtureHost {
        val label: MutableState<String> = mutableStateOf("initial")
        var renders: Int = 0
    }

    /** Reads [FixtureHost.label] so the composition subscribes to it; a click's write recomposes. */
    @Composable
    private fun SemanticsProbe(host: FixtureHost) {
        host.renders++
        host.label.value
    }

    /** The contract-shaped provider: dumps the live state, and `click` on node 1 mutates it. */
    private class FixtureProvider(private val host: FixtureHost) : IosSemanticsProvider {
        override fun dumpSemantics(): List<IosSemanticsNode> = listOf(
            IosSemanticsNode(
                id = 1,
                parentId = -1,
                text = host.label.value,
                role = "Button",
                bounds = listOf(0, 0, 100, 40),
                actions = listOf("OnClick"),
            ),
        )

        override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult =
            if (nodeId == 1 && action == "click") {
                host.label.value = "clicked"
                IosInputActionResult(true)
            } else {
                IosInputActionResult(false, "Action '$action' unavailable on node $nodeId")
            }
    }

    private fun actionFrame(json: String): ByteArray {
        val payload = json.encodeToByteArray()
        val frame = ByteArray(5 + payload.size)
        frame[0] = 0x19
        frame[1] = (payload.size ushr 24).toByte()
        frame[2] = (payload.size ushr 16).toByte()
        frame[3] = (payload.size ushr 8).toByte()
        frame[4] = payload.size.toByte()
        payload.copyInto(frame, 5)
        return frame
    }

    private fun dumpJson(): String =
        IosAgentDrivingHandler.handleSemanticsFrame(byteArrayOf(0x17, 0, 0, 0, 0))
            .let { it.decodeToString(5, it.size) }

    @Test
    fun dumpReflectsLiveStateClickRecomposesAndTheNextDumpSeesIt() = runComposition {
        val host = FixtureHost()
        HotSwanSemanticsBridge.register(FixtureProvider(host))
        assertTrue(HotSwanSemanticsBridge.isRegistered())

        setContent { SemanticsProbe(host) }
        advance()
        assertEquals(1, host.renders, "baseline composition ran once")

        // Observe: the dump is served through the registry seam from the live snapshot state.
        val before = dumpJson()
        assertTrue("\"text\":\"initial\"" in before, before)
        assertTrue("\"available\":true" in before, before)
        assertTrue("\"actions\":[\"OnClick\"]" in before, before)

        // Act: the wire-shaped 0x19 click mutates the MutableState the composition subscribed to...
        val reply = IosAgentDrivingHandler.handleInputActionFrame(
            actionFrame("""{"nodeId":1,"action":"click","args":{}}"""),
        ).let { it.decodeToString(5, it.size) }
        assertEquals("{\"success\":true}", reply)

        // ...and the real recomposer picks the write up on the next frame.
        advance()
        assertEquals(2, host.renders, "the semantics action's state write must recompose the live composition")

        // Verify: the very next dump reflects the acted-on UI state, closing the agent loop.
        val after = dumpJson()
        assertTrue("\"text\":\"clicked\"" in after, after)
    }

    @Test
    fun unavailableActionIsRelayedHonestlyAndDoesNotRecompose() = runComposition {
        val host = FixtureHost()
        HotSwanSemanticsBridge.register(FixtureProvider(host))
        setContent { SemanticsProbe(host) }
        advance()
        assertEquals(1, host.renders)

        val reply = IosAgentDrivingHandler.handleInputActionFrame(
            actionFrame("""{"nodeId":1,"action":"scrollToIndex","args":{"index":"3"}}"""),
        ).let { it.decodeToString(5, it.size) }
        assertEquals("{\"success\":false,\"errorMessage\":\"Action 'scrollToIndex' unavailable on node 1\"}", reply)

        advance()
        assertEquals(1, host.renders, "a refused action must not perturb the composition")
    }

    @Test
    fun clearingTheBridgeDegradesTheDumpToUnavailable() = runComposition {
        val host = FixtureHost()
        HotSwanSemanticsBridge.register(FixtureProvider(host))
        setContent { SemanticsProbe(host) }
        advance()

        HotSwanSemanticsBridge.clear()
        assertFalse(HotSwanSemanticsBridge.isRegistered())
        val dump = dumpJson()
        assertTrue("\"nodeCount\":0" in dump, dump)
        assertTrue("\"available\":false" in dump, dump)
        assertTrue("not exposing a semantics tree" in dump, dump)
    }
}
