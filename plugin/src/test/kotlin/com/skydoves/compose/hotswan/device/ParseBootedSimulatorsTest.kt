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
package com.skydoves.compose.hotswan.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure `xcrun simctl list devices booted` parser ([parseBootedSimulators], iOS-simulator KMP):
 * each booted entry becomes a `DeviceInfo(serial = "iossim:<UDID>", model = "<name>")`. Factored out of
 * [DeviceBridge.listBootedSimulators] so it is testable without launching `xcrun`.
 */
class ParseBootedSimulatorsTest {

  @Test fun `parses a booted device line into an iossim serial + name`() {
    val out = """
      == Devices ==
      -- iOS 18.2 --
          iPhone 16 Pro (5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F) (Booted)
    """.trimIndent()
    val devices = parseBootedSimulators(out)
    assertEquals(1, devices.size)
    assertEquals("iossim:5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F", devices[0].serial)
    assertEquals("iPhone 16 Pro", devices[0].model)
  }

  @Test fun `parses multiple booted devices, including names with parentheses and digits`() {
    val out = """
      == Devices ==
      -- iOS 18.2 --
          iPhone 16 Pro (5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F) (Booted)
          iPhone SE (3rd generation) (A1B2C3D4-1111-2222-3333-444455556666) (Booted)
      -- iPadOS 18.2 --
          iPad Pro 11-inch (0F0E0D0C-0B0A-0908-0706-050403020100) (Booted)
    """.trimIndent()
    val devices = parseBootedSimulators(out)
    assertEquals(3, devices.size)
    assertEquals("iossim:A1B2C3D4-1111-2222-3333-444455556666", devices[1].serial)
    // The (non-greedy) name capture must keep the trailing "(3rd generation)" but drop the UDID + state.
    assertEquals("iPhone SE (3rd generation)", devices[1].model)
    assertEquals("iPad Pro 11-inch", devices[2].model)
  }

  @Test fun `ignores headers, shutdown, and unavailable lines`() {
    val out = """
      == Devices ==
      -- iOS 18.2 --
          iPhone 15 (11111111-2222-3333-4444-555566667777) (Shutdown)
          iPhone 16 Pro (5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F) (Booted)
      -- Unavailable: com.apple.CoreSimulator.SimRuntime.iOS-17-0 --
          iPhone 14 (99999999-8888-7777-6666-555544443333) (Shutdown) (unavailable, ...)
    """.trimIndent()
    val devices = parseBootedSimulators(out)
    assertEquals(1, devices.size)
    assertEquals("iPhone 16 Pro", devices[0].model)
  }

  @Test fun `returns empty when nothing is booted`() {
    // `simctl list devices booted` prints only headers when no simulator is running.
    val out = """
      == Devices ==
    """.trimIndent()
    assertTrue(parseBootedSimulators(out).isEmpty())
    assertTrue(parseBootedSimulators("").isEmpty())
  }
}
