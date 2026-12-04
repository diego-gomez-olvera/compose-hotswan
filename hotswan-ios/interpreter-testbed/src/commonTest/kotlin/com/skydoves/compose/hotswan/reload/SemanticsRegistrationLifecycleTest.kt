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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The production semantics registration, against a real composition. Without a production call site,
 * [IosSemanticsProviderRegistry] would be `null` in every shipped app and the iOS agent-driving leg would
 * be dead code at runtime.
 *
 * [HotSwanSemanticsRegistration] is the production call site, and it lives in a module on the headless
 * `macosArm64` target so this can be a real composition test (a live `Recomposer`, real
 * `DisposableEffect` disposal) rather than something only reachable from a simulator.
 *
 * The warm-restart case matters most: on an iOS hot reload the incoming root composes before the
 * outgoing one disposes, so an owner-blind `clear()` would null out the live provider and silently kill
 * the capability for the rest of the session.
 */
class SemanticsRegistrationLifecycleTest {

    @BeforeTest
    fun setUp() = HotSwanSemanticsBridge.clear()

    @AfterTest
    fun tearDown() = HotSwanSemanticsBridge.clear()

    private class StubProvider(val name: String) : IosSemanticsProvider {
        override fun dumpSemantics(): List<IosSemanticsNode> = emptyList()
        override fun performAction(nodeId: Int, action: String, args: Map<String, String>) =
            IosInputActionResult(true)
    }

    @Test
    fun composingTheRegistrationInstallsTheProvider() = runComposition {
        val provider = StubProvider("live")
        // Nothing registered before the registration composes.
        assertNull(IosSemanticsProviderRegistry.current(), "arrange: registry starts empty")

        setContent { HotSwanSemanticsRegistration(provider) }
        advance()

        assertSame(provider, IosSemanticsProviderRegistry.current(), "the composition must register it")
        assertTrue(HotSwanSemanticsBridge.isRegistered())
    }

    @Test
    fun aNullProviderRegistersNothingAndIsNotAnError() = runComposition {
        setContent { HotSwanSemanticsRegistration(null) }
        advance()
        // The correct state for a platform that cannot reach a tree: the frames keep their
        // `available:false` + reason reply rather than reporting an empty screen.
        assertNull(IosSemanticsProviderRegistry.current())
    }

    @Test
    fun recompositionDoesNotChurnTheRegistry() = runComposition {
        val provider = StubProvider("stable")
        var tick by mutableStateOf(0)
        var compositions = 0

        setContent {
            compositions++
            tick // subscribe
            HotSwanSemanticsRegistration(provider)
        }
        advance()
        assertEquals(1, compositions)

        tick = 1
        advance()
        assertEquals(2, compositions, "arrange: the body really did recompose")
        assertSame(provider, IosSemanticsProviderRegistry.current(), "same identity ⇒ no re-registration")
    }

    @Test
    fun swappingTheProviderRegistersTheNewOneAndDropsTheOld() = runComposition {
        val first = StubProvider("first")
        val second = StubProvider("second")
        var current by mutableStateOf<IosSemanticsProvider>(first)

        setContent { HotSwanSemanticsRegistration(current) }
        advance()
        assertSame(first, IosSemanticsProviderRegistry.current())

        current = second
        advance()
        assertSame(second, IosSemanticsProviderRegistry.current(), "the new scene's provider wins")
    }

    @Test
    fun disposingTheCompositionClearsTheProvider() = runComposition {
        val provider = StubProvider("doomed")
        setContent { HotSwanSemanticsRegistration(provider) }
        advance()
        assertSame(provider, IosSemanticsProviderRegistry.current())

        dispose()

        // A provider outliving its scene would report a tree that is no longer on screen.
        assertNull(IosSemanticsProviderRegistry.current(), "disposal must retract the provider")
    }

    @Test
    fun aWarmRestartsOutgoingRootMustNotClearTheIncomingOnesProvider() = runComposition {
        // The ordering an iOS warm restart produces: the incoming image composes its root, and only
        // afterwards is the outgoing composition disposed.
        val outgoing = StubProvider("outgoing")
        setContent { HotSwanSemanticsRegistration(outgoing) }
        advance()
        assertSame(outgoing, IosSemanticsProviderRegistry.current())

        val incoming = StubProvider("incoming")
        HotSwanSemanticsBridge.register(incoming) // the new root, in the new Kotlin/Native image

        dispose() // ...and now the old root tears down

        assertSame(
            incoming,
            IosSemanticsProviderRegistry.current(),
            "an owner-blind clear() here would null out the LIVE provider and silently kill " +
                "agent-driving for the rest of the session",
        )
    }
}
