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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **`captureAllPreviews` may not guess which device it drives.**
 *
 * Taking `devices.first()` (whichever serial `adb devices` lists first) while ignoring `ANDROID_SERIAL`
 * is not a quiet failure with a phone beside an emulator: the task force-launches
 * `HotSwanPreviewActivity` on the wrong device, turns its System UI **Demo Mode** on (clock 12:00,
 * battery 100 %), screenshots it, and finally `am start`s the app's MainActivity there. The user gets a
 * catalog of the wrong screen, or *"App is not running on device"* for an app that is running perfectly
 * well on the other one.
 *
 * The answer matches the reload path: `ANDROID_SERIAL`, the variable `adb` itself honours, that
 * `HotReloadTask` reads and that the IDE exports onto its Gradle invocation. Two halves, both pinned below:
 *  - **one device and no `ANDROID_SERIAL` must behave as it always has**: that is the common case and
 *    breaking it would be worse than the bug;
 *  - **ambiguity refuses by name**, because `HotReloadService.gradleAndroidSerialOrNull` already
 *    refuses, and guessing here while the reload path refuses is the same defect with a different
 *    blast radius.
 */
class CaptureDeviceSelectionTest {

  private val emu = "emulator-5554"
  private val phone = "PHONE000001"

  // ── the case that must not change ──────────────────────────────────────────────────────────────

  @Test fun `one attached device and no ANDROID_SERIAL is unchanged`() {
    assertEquals(
      CaptureDeviceChoice.Chosen(emu),
      chooseCaptureDevice(listOf(emu), androidSerial = null),
    )
    assertEquals(
      CaptureDeviceChoice.Chosen(emu),
      chooseCaptureDevice(listOf(emu), androidSerial = ""),
    )
    assertEquals(
      "a blank-but-present env var is the same as absent",
      CaptureDeviceChoice.Chosen(emu),
      chooseCaptureDevice(listOf(emu), androidSerial = "   "),
    )
  }

  @Test fun `no device attached still refuses, as it always did`() {
    val choice = chooseCaptureDevice(emptyList(), androidSerial = null)
    assertTrue(choice is CaptureDeviceChoice.Refused)
    assertTrue((choice as CaptureDeviceChoice.Refused).reason.startsWith("No connected devices found."))
  }

  // ── the defect ─────────────────────────────────────────────────────────────────────────────────

  @Test fun `two attached devices and nothing named refuses instead of guessing`() {
    val choice = chooseCaptureDevice(listOf(phone, emu), androidSerial = null)
    assertTrue("must not pick one: $choice", choice is CaptureDeviceChoice.Refused)
    val why = (choice as CaptureDeviceChoice.Refused).reason
    assertTrue("names BOTH devices so the user can choose: $why", why.contains(phone) && why.contains(emu))
    assertTrue("names the remedy: $why", why.contains("ANDROID_SERIAL"))
    assertTrue(
      "says WHY guessing is not acceptable here — the task mutates the device it drives: $why",
      why.contains("Demo Mode"),
    )
  }

  @Test fun `ANDROID_SERIAL names the device even when several are attached`() {
    assertEquals(
      CaptureDeviceChoice.Chosen(phone),
      chooseCaptureDevice(listOf(emu, phone), androidSerial = phone),
    )
    assertEquals(
      "surrounding whitespace from a shell export must not defeat the match",
      CaptureDeviceChoice.Chosen(emu),
      chooseCaptureDevice(listOf(emu, phone), androidSerial = " $emu "),
    )
  }

  /**
   * The trap this closes in the other direction: honouring a serial that is not attached would drop
   * straight back to "first device" behaviour under a name that made it look deliberate.
   */
  @Test fun `an ANDROID_SERIAL that is not attached refuses rather than falling back`() {
    val choice = chooseCaptureDevice(listOf(emu), androidSerial = "emulator-9999")
    assertTrue("must not silently use the attached one: $choice", choice is CaptureDeviceChoice.Refused)
    val why = (choice as CaptureDeviceChoice.Refused).reason
    assertTrue("names what was asked for: $why", why.contains("emulator-9999"))
    assertTrue("names what is actually attached: $why", why.contains(emu))
    assertFalse("must not read as a success: $why", why.contains("Using device"))
  }

  @Test fun `a stale ANDROID_SERIAL with nothing attached says both facts`() {
    val why = (chooseCaptureDevice(emptyList(), androidSerial = phone) as CaptureDeviceChoice.Refused).reason
    assertTrue(why.startsWith("No connected devices found."))
    assertTrue("mentions the set-but-useless env var: $why", why.contains(phone))
  }
}
