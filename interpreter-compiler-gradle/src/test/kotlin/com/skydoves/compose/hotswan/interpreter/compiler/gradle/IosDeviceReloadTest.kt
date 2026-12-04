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
 * **The iOS device target's answer.**
 *
 * A project declaring `iosArm64` must not get silence (no `hotswanReload…` task, so running on a
 * plugged-in iPhone does nothing and explains nothing). These pin the two halves that make the answer
 * honest: the target gate (the device path must never claim a simulator target, and vice versa) and the
 * refusal text (it must name what is missing and must not claim the behaviour has been verified on
 * hardware, because it has not).
 */
class IosDeviceReloadTest {

  // ── the gate ───────────────────────────────────────────────────────────────

  @Test
  fun `only the native device target is a device reload target`() {
    assertTrue(IosDeviceReload.isIosDeviceReloadTarget(isNative = true, targetName = "iosArm64"))
    assertTrue("case must not decide it", IosDeviceReload.isIosDeviceReloadTarget(true, "IOSARM64"))
    // The simulator is served by the real reload task; claiming it here would replace a working leg
    // with an explanation, which is the one way this file could do damage.
    assertFalse(IosDeviceReload.isIosDeviceReloadTarget(true, "iosSimulatorArm64"))
    assertFalse(IosDeviceReload.isIosDeviceReloadTarget(true, "iosX64"))
    assertFalse("a non-native target is never an iOS device", IosDeviceReload.isIosDeviceReloadTarget(false, "iosArm64"))
    for (other in listOf("jvm", "android", "js", "wasmJs", "macosArm64", "watchosArm64")) {
      assertFalse("`$other` must not be a device reload target", IosDeviceReload.isIosDeviceReloadTarget(true, other))
    }
  }

  // ── the commands the refusal quotes ────────────────────────────────────────

  @Test
  fun `the container copy names the app data container and the file being pulled`() {
    // A device has no `get_app_container` answering with a path, so the port file is copied out instead.
    val command = IosDeviceReload.containerFileCopyCommand(
      udid = "  DEV-1  ",
      bundleId = " com.example.app ",
      sourceRelativePath = "Documents/hotswan_v2_port",
      destination = "/tmp/port",
    )
    assertEquals(listOf("xcrun", "devicectl", "device", "copy", "from"), command.take(5))
    assertEquals("whitespace must be trimmed, or devicectl sees a device that does not exist", "DEV-1", command[command.indexOf("--device") + 1])
    assertEquals("com.example.app", command[command.indexOf("--domain-identifier") + 1])
    assertEquals("appDataContainer", command[command.indexOf("--domain-type") + 1])
    assertEquals("Documents/hotswan_v2_port", command[command.indexOf("--source") + 1])
    assertEquals("/tmp/port", command[command.indexOf("--destination") + 1])
  }

  @Test
  fun `the usbmuxd forward puts the HOST port first, which is the opposite of adb`() {
    // The single most likely thing to get backwards, and it would silently forward the wrong way.
    assertEquals(
      listOf("iproxy", "9001", "8601", "-u", "DEV-1"),
      IosDeviceReload.portForwardCommand(udid = " DEV-1 ", hostPort = 9001, devicePort = 8601),
    )
  }

  // ── the refusal ────────────────────────────────────────────────────────────

  @Test
  fun `the refusal names both missing halves and never claims a reload happened`() {
    val text = IosDeviceReload.iosDeviceReloadRefusal("DEV-1", "com.example.app", forwarderPresent = true)
    assertTrue("must say plainly that it is not implemented", text.contains("NOT implemented"))
    assertTrue("must name the port-file half", text.contains("devicectl device copy from"))
    assertTrue("must name the transport half", text.contains("iproxy"))
    assertTrue("must quote the caller's own device", text.contains("DEV-1"))
    assertTrue("must quote the caller's own bundle", text.contains("com.example.app"))
    // The load-bearing sentence: this code has never run against an iPhone, and the message may not let
    // a reader believe otherwise.
    assertTrue("must state that hardware behaviour is unverified", text.contains("unverified"))
    for (lie in listOf("reloaded", "applied", "instantly", "no rebuild needed")) {
      assertFalse("must never read like a successful reload — found `$lie`", text.contains(lie))
    }
  }

  @Test
  fun `a missing forwarder is called out, and a present one is not nagged about`() {
    val absent = IosDeviceReload.iosDeviceReloadRefusal("D", "b", forwarderPresent = false)
    assertTrue("must say where iproxy comes from", absent.contains("libimobiledevice"))
    val present = IosDeviceReload.iosDeviceReloadRefusal("D", "b", forwarderPresent = true)
    assertFalse(
      "a developer who already has the tool must not be told to install it",
      present.contains("libimobiledevice"),
    )
  }

  @Test
  fun `an unknown udid or bundle degrades to a placeholder instead of an empty argument`() {
    // An empty `--device` would produce a command that reads as valid and targets nothing.
    val text = IosDeviceReload.iosDeviceReloadRefusal(null, "   ", forwarderPresent = true)
    assertTrue(text.contains("<device-udid>"))
    assertTrue(text.contains("<bundle-id>"))
  }
}
