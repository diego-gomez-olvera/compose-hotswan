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
import kotlin.test.assertNotEquals

/**
 * Overloaded `@Composable`s get distinct funKeys and reload independently.
 *
 * `OverloadedReloadable(Sink)` and `OverloadedReloadable(Box)` share a fully qualified name; the
 * value-parameter type signature in the key keeps them apart. Installing a reload at only the
 * `(Sink)` overload's key must reload the `(Sink)` composable and leave the `(Box)` one at its
 * baseline. If the keys collided, the `(Box)` overload would be cross-wired and crash, because the
 * interpreted body casts `p1 as Sink`.
 */
class OverloadKeyTest {

    @AfterTest
    fun tearDown() = HotSwanBlocks.clear()

    @Test
    fun overloadedComposablesGetDistinctKeysAndReloadIndependently() = runComposition {
        val sink = Sink()
        val box = Box()
        setContent {
            OverloadedReloadable(sink)
            OverloadedReloadable(box)
        }
        advance()
        assertEquals("SinkHello 0", sink.text, "the (Sink) overload's compiled baseline")
        assertEquals("BoxHello 0", box.text, "the (Box) overload's compiled baseline")

        // The value-parameter signature disambiguates the two overloads.
        assertNotEquals(OVERLOAD_SINK_KEY, OVERLOAD_BOX_KEY, "overloads must map to DISTINCT funKeys")

        // Install a reload for only the (Sink) overload; install() alone triggers the state-preserving
        // recompose. The interpreted body casts p1 to Sink, so a key collision would cross-wire it
        // into the (Box) overload and throw a ClassCastException.
        HotSwanBlocks.install(OVERLOAD_SINK_KEY, worldViaThunkOpStream)
        advance()

        // The (Sink) overload reloaded at its own key while the (Box) overload kept its baseline.
        assertEquals("World#0", sink.text, "the (Sink) overload reloaded independently at its own funKey")
        assertEquals(
            "BoxHello 0",
            box.text,
            "the (Box) overload must NOT be cross-wired by the (Sink) reload (distinct keys)",
        )
    }
}
