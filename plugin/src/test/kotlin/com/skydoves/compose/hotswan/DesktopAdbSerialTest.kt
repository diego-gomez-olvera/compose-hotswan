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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `desktop` pseudo-serial must never reach an adb command line.
 *
 * The screenshot call sites in `HotSwanService` pick their adb target from a mixed list (real adb
 * serials + the [DESKTOP_DEVICE_SERIAL] pseudo-device). Taking the first entry would shell out
 * `adb -s desktop exec-out screencap` the moment Desktop sorted first, a target adb has never heard
 * of. Captures are best-effort, so that fails silently: the timeline/snapshot pane just stops
 * producing images.
 *
 * Every case below feeds [pickAdbSerial] what those call sites feed it. The Android cases pin the
 * precedence: active serials first, then the persisted selection, then `""` ⇒ adb runs with no `-s`
 * flag.
 */
class DesktopAdbSerialTest {

  private val android = "emulator-5554"
  private val android2 = "R5CT1234"

  @Test fun `desktop-FIRST selection resolves to the real device, never 'adb -s desktop'`() {
    assertEquals(android, pickAdbSerial(emptyList(), listOf(DESKTOP_DEVICE_SERIAL, android)))
  }

  @Test fun `desktop-ONLY selection yields no serial (adb runs without -s, never with a bogus one)`() {
    assertEquals("", pickAdbSerial(emptyList(), listOf(DESKTOP_DEVICE_SERIAL)))
  }

  @Test fun `the pseudo-serial is filtered case- and whitespace-insensitively`() {
    // Matched exactly like planReloadTargets matches it, so a hand-edited settings entry can't leak.
    assertEquals("", pickAdbSerial(emptyList(), listOf("  Desktop ")))
    assertEquals(android, pickAdbSerial(emptyList(), listOf("DESKTOP", android)))
  }

  @Test fun `an active serial still wins over the persisted selection (unchanged precedence)`() {
    assertEquals(android, pickAdbSerial(listOf(android), listOf(android2)))
    assertEquals(android, pickAdbSerial(listOf(android, android2), listOf(android2)))
  }

  @Test fun `android-only selection is unchanged`() {
    assertEquals(android, pickAdbSerial(emptyList(), listOf(android, android2)))
    assertEquals(android, pickAdbSerial(listOf(android), emptyList()))
  }

  @Test fun `nothing anywhere yields the empty serial (no -s flag)`() {
    assertEquals("", pickAdbSerial(emptyList(), emptyList()))
  }

  @Test fun `a desktop entry in the ACTIVE list is skipped too (belt and suspenders)`() {
    // `activeDeviceSerials` is fed from `adb devices`, so it should never hold the pseudo-serial, but
    // the guard is on both inputs so a future caller can't reintroduce the leak.
    assertEquals(android, pickAdbSerial(listOf(DESKTOP_DEVICE_SERIAL), listOf(android)))
  }

  @Test fun `blank entries are skipped rather than becoming a blank -s target`() {
    assertEquals(android, pickAdbSerial(listOf("", "  "), listOf(android)))
  }
}
