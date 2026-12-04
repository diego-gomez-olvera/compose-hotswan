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
import kotlin.test.assertNotEquals

/**
 * The `ReloadableAdapterInjector` blanket mode (`reloadAdapterBlanket=true`, wired onto this test
 * compilation in `build.gradle.kts`) auto-transforms an unmarked plain `@Composable` and excludes one
 * that already carries a hand-written adapter, so the plugin works with nothing but the plugin applied.
 *
 * The `main` compilation stays marker-gated, so this is fully isolated from the hand-written protos.
 * See `BlanketFixture.kt` for the two subjects.
 *
 * Negative control: flipping `reloadAdapterBlanket` off on the test compile leaves `BlanketGreeting` a
 * plain composable, `install(...)` has no effect, the body stays "Hello N", and
 * [blanketAutoTransformsUnmarkedComposableAndReloads]'s final assertion fails (as with the
 * `GeneratedAdapterTest` marker-mode negative control).
 */
class BlanketAdapterTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    @Test
    fun blanketAutoTransformsUnmarkedComposableAndReloads() = runComposition {
        val sink = Sink()
        // Root reads `nudge`; bumping it recomposes the root, re-invokes BlanketGreeting (non-skippable),
        // and `blockFor`/`update` swaps `_block`. Same recompose trigger as the marker-mode GeneratedAdapterTest.
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            BlanketGreeting(sink)
        }
        advance()
        // No op-stream installed: the blanket-generated baseline renders and the recomposer settles (no loop).
        assertEquals("Hello 0", sink.text, "blanket-generated baseline renders on an UNMARKED composable, no loop")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text, "state advances through the blanket-generated baseline")

        // Install an interpreted op-stream for BlanketGreeting's funKey and nudge; the registry drives the reload.
        HotSwanBlocks.install(BLANKET_GREETING_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        // A plain unmarked composable, blanket-transformed, reloads to the interpreted body (World#5 = exit
        // dispatch into compiled `formatText`) and preserves its remember slot (counter still 5).
        assertEquals(
            "World#5",
            sink.text,
            "blanket-transformed UNMARKED composable must reload with state preserved (no marker needed)",
        )
    }

    @Test
    fun blanketSkipsComposableThatAlreadyReferencesAdapterRuntime() = runComposition {
        // The key the blanket pass would assign HandWrittenAdapterGreeting (fqName + Sink signature). It must
        // differ from the hand-adapter's own explicit key, or the discriminator below is meaningless.
        val fqNameKey =
            hotswanFunKey("com.skydoves.compose.hotswan.reload.HandWrittenAdapterGreeting", "com.skydoves.compose.hotswan.reload.Sink")
        assertNotEquals(HANDWRITTEN_EXPLICIT_KEY, fqNameKey, "explicit key must differ from the fqName-derived blanket key")

        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            HandWrittenAdapterGreeting(sink)
        }
        advance()
        assertEquals("Hand 0", sink.text, "the hand-written adapter renders its own baseline (not double-wrapped)")

        // Install at the fqName key the blanket pass would have used. Because blanket skipped this
        // composable, nothing subscribes to that key, so this install is inert and the body stays "Hand 0".
        // (Had blanket wrapped it at fqNameKey, this would divert it to "World#0".)
        HotSwanBlocks.install(fqNameKey, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("Hand 0", sink.text, "install at the blanket fqName key is INERT → composable was NOT blanket-wrapped")

        // ...and it still reloads through its own hand-written adapter (its explicit key), so it is the
        // intact hand-written composable, left native by the proto-exclusion guard.
        HotSwanBlocks.install(HANDWRITTEN_EXPLICIT_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("World#0", sink.text, "the hand-written adapter still reloads via its OWN blockFor key")
    }
}
