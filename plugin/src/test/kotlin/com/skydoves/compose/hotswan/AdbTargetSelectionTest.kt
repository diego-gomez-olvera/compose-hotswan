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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * **The `desktop` pseudo-serial never reaches adb, and "no device" is not `""`.**
 *
 * Every `DeviceBridge` command builds its target as
 * `if (deviceSerial.isNotEmpty()) listOf("-s", deviceSerial) else emptyList()`, so `""` means **run adb
 * with no `-s` flag**, adb's own "the single attached device" default. A picker that answers `""` for a
 * Desktop-only session turns a guaranteed failure (`adb -s desktop exec-out screencap`, which simply
 * errors) into a *wrong success*: an unrelated emulator's screen captured and filed as the before/after
 * pair of a desktop reload, and `adb shell input tap` typed into a device the user never selected.
 *
 * [pickAdbSerialOrNull] therefore has three outcomes, and the nullable return is what forces every call
 * site to handle the third (the compiler rejects passing `String?` to `DeviceBridge`). These cases are
 * exactly what those call sites feed it.
 */
class AdbTargetSelectionTest {

  private val android = "emulator-5554"
  private val android2 = "R5CT1234"

  @Test fun `a desktop-ONLY selection has NO adb target — the caller must skip, not use any device`() {
    // Not `""`: that would mean `adb exec-out screencap` with no `-s`, and whatever device happens to be
    // attached would be screenshotted as this desktop reload's before/after pair.
    assertNull(pickAdbSerialOrNull(emptyList(), listOf(DESKTOP_DEVICE_SERIAL)))
  }

  @Test fun `the pseudo-serial is matched trimmed and case-insensitively, so a hand-edited entry cannot leak`() {
    assertNull(pickAdbSerialOrNull(emptyList(), listOf("  Desktop ")))
    assertNull(pickAdbSerialOrNull(emptyList(), listOf("DESKTOP")))
    // …and it is never itself handed to adb when a real device is also selected.
    assertEquals(android, pickAdbSerialOrNull(emptyList(), listOf("DESKTOP", android)))
  }

  @Test fun `an EMPTY selection keeps the legitimate no-flag fallback (adb's single-device default)`() {
    // Distinct from the desktop case on purpose: nothing was selected, so "let adb pick the one
    // attached device" is the long-standing, correct behaviour and must stay as it is.
    assertEquals("", pickAdbSerialOrNull(emptyList(), emptyList()))
    assertNotNull("an empty selection must NOT be reported as 'no device'", pickAdbSerialOrNull(emptyList(), emptyList()))
  }

  @Test fun `blank-only entries still mean the no-flag fallback, never a blank -s target`() {
    assertEquals("", pickAdbSerialOrNull(listOf("", "  "), emptyList()))
    assertEquals(android, pickAdbSerialOrNull(listOf("", "  "), listOf(android)))
  }

  @Test fun `every Android case keeps the selection-first precedence exactly`() {
    assertEquals(android, pickAdbSerialOrNull(listOf(android), listOf(android2)))
    assertEquals(android, pickAdbSerialOrNull(listOf(android, android2), listOf(android2)))
    assertEquals(android, pickAdbSerialOrNull(emptyList(), listOf(android, android2)))
    assertEquals(android, pickAdbSerialOrNull(listOf(android), emptyList()))
    // A desktop entry in the active list is skipped too (belt and braces: adb never lists it).
    assertEquals(android, pickAdbSerialOrNull(listOf(DESKTOP_DEVICE_SERIAL), listOf(android)))
  }

  @Test fun `a desktop-first MIXED selection resolves to the real device`() {
    assertEquals(android, pickAdbSerialOrNull(emptyList(), listOf(DESKTOP_DEVICE_SERIAL, android)))
  }

  // ═══════════════════════════════════════════════════════════════════════════════════════════════
  // `iossim:<UDID>` is a simctl UDID, not an adb serial.
  //
  // Read as a real adb target, an iOS-simulator selection would make this function return
  // `"iossim:<UDID>"`, with two silent, user-visible consequences in `HttpBridgeServer`, both keyed on a
  // `null` return:
  //   - `handleScreenshot` would never reach its `xcrun simctl io … screenshot` branch and would instead
  //     shell `adb -s iossim:<UDID> exec-out screencap`, a target adb has never heard of, so the agent
  //     would have no way to see an iOS simulator at all;
  //   - `iosInputActionOrNull` starts with `if (inputSerial() != null) return null`, so all five input
  //     tools (click / long-click / setText / scroll / scrollToIndex) would skip the semantics path (the
  //     only input path a simulator has) and fall through to `adb shell input …` with a bogus serial.
  // Every other call site (planReloadTargets, effectiveReloadSelection, decideConnectionPoll) filters
  // the prefix out; these tests pin that this one agrees with them.
  // ═══════════════════════════════════════════════════════════════════════════════════════════════

  private val iosSim = "${IOS_SERIAL_PREFIX}5B26CAF3-1E3A-4E2A-8F9A-0A1B2C3D4E5F"

  @Test fun `an iOS-simulator-ONLY selection has NO adb target — the caller must skip`() {
    // Never the pseudo-serial itself: `adb -s iossim:… exec-out screencap` would run (and fail silently)
    // instead of the simctl screenshot, and every input tool would go to adb.
    assertNull(pickAdbSerialOrNull(emptyList(), listOf(iosSim)))
  }

  @Test fun `an iossim entry is never handed to adb even when it sorts first`() {
    assertEquals(android, pickAdbSerialOrNull(emptyList(), listOf(iosSim, android)))
    assertEquals(android, pickAdbSerialOrNull(listOf(iosSim), listOf(android)))
    // …and a mixed Android+iOS session still targets the Android device (the adb path owns input there).
    assertEquals(android, pickAdbSerialOrNull(listOf(iosSim, android), emptyList()))
  }

  @Test fun `desktop plus iOS with no real device is still 'no adb device', not adb's default`() {
    assertNull(pickAdbSerialOrNull(emptyList(), listOf(DESKTOP_DEVICE_SERIAL, iosSim)))
    assertNull(pickAdbSerialOrNull(listOf(iosSim), listOf(DESKTOP_DEVICE_SERIAL)))
  }

  @Test fun `the iossim prefix is matched TRIMMED, exactly like planReloadTargets matches it`() {
    // `planReloadTargets` trims before testing the prefix, so a hand-edited `"  iossim:X "` entry is an
    // iOS target there. It must not be an adb target here, or the two would disagree about one entry.
    assertNull(pickAdbSerialOrNull(emptyList(), listOf("  $iosSim ")))
    assertEquals(
      "the same entry is an iOS leg to the planner",
      listOf(iosSim.removePrefix(IOS_SERIAL_PREFIX)),
      planReloadTargets(listOf("  $iosSim ")).iosUdids,
    )
  }

  @Test fun `a bare 'iossim' prefix with no UDID is still not an adb serial`() {
    assertNull(pickAdbSerialOrNull(emptyList(), listOf(IOS_SERIAL_PREFIX)))
  }

  @Test fun `an EMPTY selection is still adb's single-device default — the iOS handling must not widen it`() {
    assertEquals("", pickAdbSerialOrNull(emptyList(), emptyList()))
  }

  @Test fun `the legacy String view collapses 'no device' onto the adb default — which is why it is not used`() {
    // `pickAdbSerial` is retained and documents this exact loss of information: "" and null are the same
    // value to it, so a desktop-only session becomes "any device".
    assertEquals("", pickAdbSerial(emptyList(), listOf(DESKTOP_DEVICE_SERIAL)))
    assertNull(pickAdbSerialOrNull(emptyList(), listOf(DESKTOP_DEVICE_SERIAL)))
    // Everything it can express is identical to the nullable picker.
    assertEquals(pickAdbSerialOrNull(emptyList(), listOf(android)), pickAdbSerial(emptyList(), listOf(android)))
    assertEquals(pickAdbSerialOrNull(emptyList(), emptyList()), pickAdbSerial(emptyList(), emptyList()))
  }
}
