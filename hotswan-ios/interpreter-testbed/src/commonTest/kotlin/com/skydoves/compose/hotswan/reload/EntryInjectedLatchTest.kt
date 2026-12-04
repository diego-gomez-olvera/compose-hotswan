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
 * The startup latch under the entry-injected startup shape. A real app never installs a startup
 * aggregator: the pre-plugin's entry wrap (`ComposeEntryRootWrapper`) injects direct calls to every
 * module's registrar at `MainViewController` creation, before the composition and
 * `HotSwanReloadableRoot`'s [HotSwanExitRegistry.runStartupAggregator] call. If the latch armed only on
 * an installed aggregator, it would stay `false` on a device and [HotSwanBlocks.install] would never
 * reject a stream referencing an unregistered cross-library exit id; the id would dispatch into a silent
 * no-op and the interpreted body would render blank with no exception (for example a
 * `coil3.compose.AsyncImage` call). [HotSwanExitRegistry.runStartupAggregator] therefore arms the latch
 * whenever startup registration actually happened: an installed aggregator ran, or the registry is
 * already populated (the entry-injected path).
 */
class EntryInjectedLatchTest {

  @BeforeTest
  fun setUp() {
    // Deterministic aggregator-less startup shape, regardless of what an earlier test wired (the aggregator
    // seam and the latch are process-wide).
    HotSwanExitRegistry.clearStartupAggregator()
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clearStartupAggregator()
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @Test
  fun entryInjectedRegistrationsArmTheLatchOnRunStartupAggregator() {
    // Nothing installed, nothing registered: must stay unarmed (a bridge-fallback-only testbed's shape;
    // rejecting its bridge-served ids, invisible to isRegistered, would break the bridge fallback).
    HotSwanExitRegistry.runStartupAggregator()
    assertFalse(
      HotSwanExitRegistry.aggregatorHasRun,
      "empty registry + no aggregator must NOT arm the latch",
    )

    // The real-app shape: an entry-injected direct registrar call populated the registry before the root's
    // startup call. Registration is complete at that point, so the run must arm the latch.
    HotSwanExitRegistry.register(LABEL_ID) { _, _, _ -> }
    HotSwanExitRegistry.runStartupAggregator()
    assertTrue(
      HotSwanExitRegistry.aggregatorHasRun,
      "a populated registry at runStartupAggregator ⇒ startup registration completed ⇒ latch armed",
    )
  }

  @Test
  fun unregisteredExitStreamIsRejectedAfterEntryInjectedStartup() {
    // Entry-injected startup: direct registration, then the root's aggregator-less startup call.
    HotSwanExitRegistry.register(LABEL_ID) { _, _, _ -> }
    HotSwanExitRegistry.runStartupAggregator()
    assertTrue(HotSwanExitRegistry.aggregatorHasRun, "latch armed via the entry-injected path")

    // A stream whose exit id is unregistered (a `coil3.compose.AsyncImage`-like call) must be rejected at
    // install, keeping the baseline, instead of installing a silent-blank no-op dispatch.
    val unregistered = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID + 1, 0), emptyArray())
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, unregistered, valueParamCount = 1),
      "an unregistered EXIT id must be rejected once entry-injected startup completed",
    )
    val baseline = Any()
    assertTrue(
      HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline) === baseline,
      "the compiled baseline is preserved on rejection",
    )

    // The registered id still installs.
    val registered = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 0), emptyArray())
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, registered, valueParamCount = 1),
      "a registered EXIT id passes the gate after entry-injected startup",
    )
  }
}
