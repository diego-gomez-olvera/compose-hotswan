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
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The [interpreter-compiler] `ReloadableAdapterInjector` pass auto-generates the registry-driven
 * reloadable shape that [IntegrationTest] builds by hand for [GreetingV3].
 *
 * [GreetingV4] is a plain `@Composable` (remember counter + `sink.text = "Hello $n"`) with no hand-written
 * adapter, only the `@Reloadable` marker. With `injectReloadAdapter` on, the pass rewrites its body into
 * the `HotSwanBlocks.blockFor(...)` + `rememberComposableLambda(...)` adapter, so:
 *  1. the baseline renders "Hello 0" and the recomposer settles (no infinite-recompose loop: the compiled
 *     baseline is a stable, non-capturing singleton, so nothing swaps until an op-stream is installed);
 *  2. installing an interpreted op-stream at `GREETINGV4_KEY` plus a recompose nudge reloads the body to
 *     the interpreted "World#5" (exit dispatch into compiled `formatText`) with the `remember` slot preserved.
 *
 * Negative control: flipping `injectReloadAdapter` off in `interpreter-testbed/build.gradle.kts` leaves
 * `GreetingV4` a plain composable; `HotSwanBlocks.install(...)` then has no effect, the body stays
 * "Hello 5", and the final assertion below fails.
 */
class GeneratedAdapterTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    @Test
    fun compilerGeneratedAdapterBaselineNoLoopThenRegistryReloadPreservesSlot() = runComposition {
        val sink = Sink()
        // The root reads `nudge`; bumping it recomposes the root, re-invokes GreetingV4 (non-skippable, so its
        // outer body re-runs), and `blockFor`/`update` swaps `_block`. This is the compiler-generated
        // adapter's recompose trigger (the shipped pass uses `invalidateGroupsWithKey`).
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            GreetingV4(sink)
        }
        advance()
        // No op-stream installed: the auto-generated baseline renders and the recomposer settles (no loop).
        assertEquals("Hello 0", sink.text, "auto-generated baseline body renders, no infinite loop")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text, "state advances through the generated baseline")

        // Install an interpreted op-stream for GreetingV4's funKey and nudge; the registry drives the reload.
        HotSwanBlocks.install(GREETINGV4_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        // The compiler-generated adapter reloads to the interpreted body (World#5 = exit dispatch into
        // compiled `formatText`) and preserves the remember slot (counter still 5).
        assertEquals(
            "World#5",
            sink.text,
            "compiler-generated adapter must reload to the interpreted body with state preserved",
        )
    }
}
