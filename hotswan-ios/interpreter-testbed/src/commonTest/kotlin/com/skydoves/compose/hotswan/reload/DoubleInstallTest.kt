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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two shape-different installs of the same funKey against one live composition. A second stream of a
 * different shape (different op mix, an added exit group) installs while the composition is active;
 * it must win, render, and leave the composition fully live (further state changes and installs keep
 * applying). [CompositionScope.advance] fails loudly on an invalidation storm (its frame-cap guard), so
 * a perpetual-invalidate defect cannot pass silently; a settle failure or slot corruption would also
 * surface as a wrong sink/recorder value.
 *
 * Two temporal shapes:
 *  1. back-to-back with a settle between installs (two pushes a few seconds apart);
 *  2. both installs before the first reload recompose runs (the second bump lands before the first's
 *     recompose): the per-key generation coalesces them into one settled recompose of the last stream.
 */
class DoubleInstallTest {

  @BeforeTest
  fun setUp() {
    // Deterministic pre-startup shape: registrations and the startup latch are process-wide, and a leaked
    // armed latch (with nothing registered) would reject this test's bridge-served exit streams.
    HotSwanExitRegistry.clearStartupAggregator()
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clearStartupAggregator()
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
  }

  @Test
  fun secondShapeDifferentInstallWinsAndCompositionStaysLive() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline before any install")

    // Install 1 (shape 1: remember + emit, no exit) and let it settle: the first push.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldOpStream))
    advance()
    assertEquals("World 0", sink.text, "first stream applied")
    assertEquals(0, LabelRecorder.invocations, "shape 1 has no EXIT")

    // Install 2 (shape-different: adds a real-@Composable exit group): the second push.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream))
    advance()
    assertEquals("World 0", sink.text, "second stream's emit applied")
    assertTrue(LabelRecorder.invocations >= 1, "the second stream's EXIT fired (second stream WON)")
    assertEquals("Hi from Label", LabelRecorder.lastText)

    // The composition is live after the double install: a state change still recomposes the reloaded body...
    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("World 5", sink.text, "state change recomposes after a shape-different double install")

    // ...and a third install still lands and visibly swaps the body: the thunk stream formats via the
    // compiled `formatText` ("World#5"), distinct from op 2's "World 5".
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream))
    advance()
    assertEquals("World#5", sink.text, "a further install keeps applying — no wedged composition")
  }

  @Test
  fun twoInstallsBeforeTheReloadRecomposeCoalesceToTheSecond() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text)

    // Both installs land before the first reload recompose runs (no advance between): the second
    // generation bump arrives while the first's recompose is still pending.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldOpStream))
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream))
    advance() // the storm guard inside advance() fails loudly if this ever stops settling

    assertEquals("World 0", sink.text, "the coalesced recompose ran the LAST-installed stream")
    assertTrue(LabelRecorder.invocations >= 1, "the LAST stream's EXIT fired")

    // Fully live afterwards.
    Snapshot.withMutableSnapshot { sink.counter!!.value = 3 }
    advance()
    assertEquals("World 3", sink.text)
  }
}
