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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The cross-module exit registry plumbing. The interpreter's [OP_INVOKE_COMPOSABLE] prefers a registered
 * invoker ([HotSwanExitRegistry.lookup]) over the single-module compiler-filled bridge. This covers the
 * registry mechanism (register, lookup, invoke, reach a real compiled @Composable) end to end through a
 * live composition, and checks that an unregistered id still reaches the bridge. The registered invoker
 * here delegates to the existing bridge, so the test isolates the registry plumbing.
 */
class ExitRegistryTest {

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanExitRegistry.installStartupAggregator {} // reset the aggregator seam (clear() keeps it)
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun startupAggregatorInstallsThenRunsRegistrarsBeforeLookup() {
    // The startup exit-aggregator seam. The Gradle-generated `hotSwanRegisterAllExits()` (stubbed by hand
    // here) is installed at the app entry, then HotSwanReloadableRoot's `runStartupAggregator()` runs it,
    // populating the registry before any op-stream references an id. Install alone must not register; the run does.
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID))
    HotSwanExitRegistry.runStartupAggregator() // no aggregator installed -> no-op
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID))

    var aggregatorRuns = 0
    val invoker: HotSwanExitInvoker = { _, _, _ -> }
    HotSwanExitRegistry.installStartupAggregator {
      aggregatorRuns++
      HotSwanExitRegistry.register(LABEL_ID, invoker)
    }
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID), "install alone must NOT register (the run does)")
    assertEquals(0, aggregatorRuns)

    HotSwanExitRegistry.runStartupAggregator()
    assertSame(invoker, HotSwanExitRegistry.lookup(LABEL_ID), "the aggregator registered the id on run")
    assertEquals(1, aggregatorRuns)

    // A warm restart's fresh composition re-runs it, which is harmless because register() is CAS-idempotent.
    HotSwanExitRegistry.runStartupAggregator()
    assertSame(invoker, HotSwanExitRegistry.lookup(LABEL_ID))
    assertEquals(2, aggregatorRuns)
  }

  @Test
  fun registerLookupClearBehavesAsAMap() {
    assertFalse(HotSwanExitRegistry.isRegistered(LABEL_ID))
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID))
    val invoker: HotSwanExitInvoker = { _, _, _ -> }
    HotSwanExitRegistry.register(LABEL_ID, invoker)
    assertTrue(HotSwanExitRegistry.isRegistered(LABEL_ID))
    assertSame(invoker, HotSwanExitRegistry.lookup(LABEL_ID))
    HotSwanExitRegistry.register(LABEL_ID, invoker) // idempotent
    assertSame(invoker, HotSwanExitRegistry.lookup(LABEL_ID))
    HotSwanExitRegistry.clear()
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID))
  }

  @Test
  fun interpreterReachesRealComposableThroughTheRegistry() = runComposition {
    // A registered invoker for LABEL_ID: counts its own calls (so the registry path, not the bridge
    // fallback, drove the exit) and delegates into the compiler-filled bridge to reach the real @Composable
    // Label.
    var registryInvokerCalls = 0
    HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
      registryInvokerCalls++
      HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
    }

    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text)

    // Reload to the interpreted body whose OP_INVOKE_COMPOSABLE(LABEL_ID) now routes through the registry.
    HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream)
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals("World 5", sink.text, "outer interpreter counter preserved (slot fidelity unchanged)")
    assertTrue(registryInvokerCalls >= 1, "the REGISTERED invoker drove the EXIT (registry path, not the bridge)")
    assertEquals("Hi from Label", LabelRecorder.lastText, "the registry invoker reached the real @Composable Label")
    assertNotNull(LabelRecorder.rememberToken, "Label did its OWN remember (a real composer was threaded)")
  }

  @Test
  fun unregisteredIdFallsBackToBridgeNonBreaking() = runComposition {
    // Nothing registered for LABEL_ID: the interpreter must fall back to the compiler-filled bridge.
    assertNull(HotSwanExitRegistry.lookup(LABEL_ID), "no registration for this test")

    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream)
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals("Hi from Label", LabelRecorder.lastText, "bridge fallback still reaches Label for an unregistered id")
    assertNotNull(LabelRecorder.rememberToken, "the real @Composable ran via the fallback")
  }
}
