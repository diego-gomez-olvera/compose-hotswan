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
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Per-key reload isolation. Two independent reloadable composables [IsoA] and [IsoB] render in one
 * composition, each bumping its sink's [Sink.recomposeCount] when its block runs. Installing a reload
 * at only [IsoA]'s key must recompose [IsoA] (its count rises and it reloads to the interpreted body)
 * while [IsoB]'s recompose count stays unchanged.
 *
 * This holds because `HotSwanBlocks` keeps a per-key generation (`genFor(key)`): `install(A)` bumps
 * only A's snapshot state, invalidating only A's scope. With a single global generation both
 * composables would subscribe to one state, [IsoB] would recompose too, and the final assertion
 * would fail.
 */
class PerKeyReloadTest {

    @AfterTest
    fun tearDown() = HotSwanBlocks.clear()

    @Test
    fun installIsPerKeyAndRecomposesOnlyThatComposable() = runComposition {
        val sinkA = Sink()
        val sinkB = Sink()
        setContent {
            IsoA(sinkA)
            IsoB(sinkB)
        }
        advance()
        assertEquals("A 0", sinkA.text, "IsoA baseline")
        assertEquals("B 0", sinkB.text, "IsoB baseline")
        assertEquals(1, sinkA.recomposeCount, "IsoA ran its baseline exactly once")
        assertEquals(1, sinkB.recomposeCount, "IsoB ran its baseline exactly once")

        // Install a reload for only IsoA. The per-key generation must recompose IsoA and leave IsoB alone.
        HotSwanBlocks.install(ISO_A_KEY, worldViaThunkOpStream)
        advance()

        // IsoA recomposed: its count rose (1 to 2) and it reloaded to the interpreted body (World#0).
        assertEquals("World#0", sinkA.text, "IsoA reloaded to the interpreted body")
        assertEquals(2, sinkA.recomposeCount, "IsoA recomposed once more (the reload) → count rose")
        // IsoB's count is unchanged and it stays at its baseline; a shared generation would have
        // recomposed it (count == 2).
        assertEquals(
            1,
            sinkB.recomposeCount,
            "IsoB must NOT recompose when only IsoA is installed (per-key isolation)",
        )
        assertEquals("B 0", sinkB.text, "IsoB stays at its baseline (not cross-recomposed)")
    }
}
