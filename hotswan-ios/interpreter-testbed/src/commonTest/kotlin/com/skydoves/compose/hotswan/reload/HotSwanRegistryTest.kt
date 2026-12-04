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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The registry and the KMP/Kotlin-Native module infrastructure in isolation (Compose-free), without a
 * headless composition. Runs on macosArm64 (fast) and iosSimulatorArm64.
 */
class HotSwanRegistryTest {

    @AfterTest
    fun tearDown() = HotSwanRegistry.clear()

    @Test
    fun installLookupAndInPlaceSwap() {
        assertNull(HotSwanRegistry.lookup(GREETING_KEY), "no override before install")

        HotSwanRegistry.install(GREETING_KEY) { args -> "World ${args[0]}" }
        val body = HotSwanRegistry.lookup(GREETING_KEY)
        assertNotNull(body, "override present after install")
        assertEquals("World 5", body.invoke(arrayOf(5)))

        // Re-install swaps the body in place (Slot identity stable).
        HotSwanRegistry.install(GREETING_KEY) { args -> "Mars ${args[0]}" }
        assertEquals("Mars 5", HotSwanRegistry.lookup(GREETING_KEY)!!.invoke(arrayOf(5)))
    }
}
