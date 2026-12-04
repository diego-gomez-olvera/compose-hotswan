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

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The runtime unregistered-exit gate. After the startup aggregator has run (so the cross-module
 * [HotSwanExitRegistry] is the source of truth), an op-stream that dispatches to a `@Composable` id with no
 * registered invoker is either a silent no-op ([dispatchComposable] finds nothing to call, so the mid-chain
 * exit renders nothing) or a downstream `args[i] as T` CCE at render. So [validateOpStream] /
 * [HotSwanBlocks.install] reject such a stream (baseline kept) instead of installing a half-broken reload.
 *
 * The strictness is gated on [HotSwanExitRegistry.aggregatorHasRun]: before startup (a testbed reaching
 * targets through the injected bridge fallback, which the registry is blind to) the bounds-only trust
 * boundary applies. Fail-safe throughout: a rejection returns `false` and keeps the compiled baseline,
 * never a crash.
 */
class UnregisteredExitGateTest {

  // A minimal single-exit stream: invoke @Composable id=LABEL_ID with one String arg. valueParamCount = 1.
  private val singleExitStream: OpStream =
    OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Hi"))

  @BeforeTest
  fun setUp() {
    // Isolate the global registry latch/registrations from any prior test (aggregatorHasRun is process-wide).
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @Test
  fun validateRejectsUnregisteredExitIdWhenPredicateGivenAcceptsRegistered() {
    // The predicate install passes after startup rejects an id with no registered invoker...
    assertFalse(
      validateOpStream(singleExitStream, valueParamCount = 1, isRegistered = { false }),
      "an EXIT id with no registered invoker must be rejected once the registry is authoritative",
    )
    // ...and accepts a registered one (bounds are fine, so only the registration decides).
    assertTrue(
      validateOpStream(singleExitStream, valueParamCount = 1, isRegistered = { it == LABEL_ID }),
      "a registered EXIT id passes the gate",
    )
    // No predicate (the testbed bridge-fallback path): bounds-only, so accepted.
    assertTrue(
      validateOpStream(singleExitStream, valueParamCount = 1),
      "without a predicate the bounds-only trust boundary is preserved",
    )
    // The same holds for the real sample exit stream (OP_REMEMBER_STATE/OP_EMIT + OP_INVOKE_COMPOSABLE LABEL_ID).
    assertFalse(
      validateOpStream(labelViaComposableOpStream, valueParamCount = 1, isRegistered = { false }),
      "the real sample EXIT stream is rejected when its LABEL_ID is unregistered",
    )
    assertTrue(
      validateOpStream(labelViaComposableOpStream, valueParamCount = 1, isRegistered = { it == LABEL_ID }),
      "the real sample EXIT stream passes when its LABEL_ID is registered",
    )
  }

  @Test
  fun installRejectsUnregisteredExitAfterAggregatorRanKeepingBaseline() {
    // Simulate an app startup whose registrars registered nothing for LABEL_ID, then a reload referencing it.
    HotSwanExitRegistry.installStartupAggregator { /* registers no exit targets */ }
    HotSwanExitRegistry.runStartupAggregator()
    assertTrue(HotSwanExitRegistry.aggregatorHasRun, "the aggregator ran ⇒ the registry is authoritative")

    val installed = HotSwanBlocks.install(GREETINGV3_KEY, singleExitStream, valueParamCount = 1)
    assertFalse(installed, "an unregistered EXIT id after startup is rejected (baseline kept, no crash)")
    // Fail-safe: no block was installed, so blockFor returns the baseline sentinel unchanged.
    val baseline = Any()
    assertTrue(
      HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline) === baseline,
      "the compiled baseline is preserved on rejection",
    )
  }

  @Test
  fun installAcceptsRegisteredExitAfterAggregatorRan() {
    HotSwanExitRegistry.installStartupAggregator {
      HotSwanExitRegistry.register(LABEL_ID) { _, _, _ -> }
    }
    HotSwanExitRegistry.runStartupAggregator()

    val installed = HotSwanBlocks.install(GREETINGV3_KEY, singleExitStream, valueParamCount = 1)
    assertTrue(installed, "a registered EXIT id passes the runtime gate after startup")
  }

  @Test
  fun installDoesNotRejectBeforeAggregatorRunsSoBridgeFallbackIsPreserved() {
    // No aggregator run (a testbed reaching Label via the injected bridge fallback), so the registry is not
    // yet authoritative and the unregistered id must not be rejected.
    assertFalse(HotSwanExitRegistry.aggregatorHasRun, "no aggregator has run in this test")
    val installed = HotSwanBlocks.install(GREETINGV3_KEY, singleExitStream, valueParamCount = 1)
    assertTrue(installed, "before startup the bounds-only trust boundary is preserved (bridge-fallback path)")
  }
}
