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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AppLivenessDecision.deadLeg` must reach the user, and a live Desktop leg must keep the
 * dispatch-counter poller running.
 *
 * `HotReloadService.isAppRunningOnDevice()` returns only `decision.running to decision.serial`, so
 * without a consumer-side decision a user whose Android app had died would see a bare "READY, Please
 * run your app" with no hint about the desktop half. Worse, with only the Desktop leg alive the
 * connection poll would see `connected == false` and switch the dispatch-counter poller off, taking
 * the tool window's readout and `/api/stats` (an MCP consumer) down with it while the desktop app was
 * receiving and applying every reload.
 *
 * The consumer side therefore re-derives the same decision from the (lossy) pair plus the desktop
 * probe, through the same pure [decideAppLiveness] rule.
 */
class LegLivenessSurfacingTest {

  private val android = "emulator-5554"
  private val desktopOnly = ReloadPlan(includeAndroid = false, includeDesktop = true)
  private val both = ReloadPlan(includeAndroid = true, includeDesktop = true)
  private val androidOnly = ReloadPlan(includeAndroid = true, includeDesktop = false)

  // ── the decision the poll tick carries ───────────────────────────────────────────────────────

  @Test fun `only the desktop leg alive — telemetry FOLLOWS it instead of being switched off`() {
    // `if (connected) start() else stop()` alone would stop the poller, leaving no dispatch counters
    // anywhere (tool window and /api/stats) even though the desktop app was serving reloads.
    val d = decideConnectionPoll(both, livenessConnected = false, livenessSerial = "", desktopAlive = true)

    assertEquals("the Android app decides `connected` for a mixed selection", false, d.connected)
    assertEquals("…and the dead leg is finally named", "android", d.deadLeg)
    assertEquals("…while telemetry follows the live desktop leg", DESKTOP_DEVICE_SERIAL, d.telemetrySerial)
    assertTrue("a non-empty telemetry serial is what keeps the poller running", d.telemetrySerial.isNotEmpty())
  }

  @Test fun `nothing alive stops telemetry and names both dead legs`() {
    val d = decideConnectionPoll(both, livenessConnected = false, livenessSerial = "", desktopAlive = false)
    assertEquals(false, d.connected)
    assertEquals("android+desktop", d.deadLeg)
    assertEquals("", d.telemetrySerial)
  }

  @Test fun `android up (mixed selection) is unchanged — telemetry follows the android serial`() {
    val up = decideConnectionPoll(both, livenessConnected = true, livenessSerial = android, desktopAlive = true)
    assertEquals(true, up.connected)
    assertEquals(android, up.serial)
    assertEquals("", up.deadLeg)
    assertEquals(android, up.telemetrySerial)

    val desktopDown = decideConnectionPoll(both, livenessConnected = true, livenessSerial = android, desktopAlive = false)
    assertEquals(DESKTOP_DEVICE_SERIAL, desktopDown.deadLeg)
    assertEquals("a dead desktop leg must not steal telemetry from the live android one", android, desktopDown.telemetrySerial)
  }

  @Test fun `a desktop-ONLY session is unchanged (its serial IS the desktop pseudo-device)`() {
    val up = decideConnectionPoll(desktopOnly, livenessConnected = true, livenessSerial = DESKTOP_DEVICE_SERIAL, desktopAlive = true)
    assertEquals(true, up.connected)
    assertEquals(DESKTOP_DEVICE_SERIAL, up.serial)
    assertEquals("", up.deadLeg)
    assertEquals(DESKTOP_DEVICE_SERIAL, up.telemetrySerial)

    val down = decideConnectionPoll(desktopOnly, livenessConnected = false, livenessSerial = "", desktopAlive = false)
    assertEquals(false, down.connected)
    assertEquals(DESKTOP_DEVICE_SERIAL, down.deadLeg)
    assertEquals("", down.telemetrySerial)
  }

  @Test fun `an android-only session is unchanged (no desktop probe, no desktop telemetry)`() {
    val up = decideConnectionPoll(androidOnly, livenessConnected = true, livenessSerial = android, desktopAlive = false)
    assertEquals(true, up.connected)
    assertEquals(android, up.telemetrySerial)
    assertEquals("", up.deadLeg)

    val down = decideConnectionPoll(androidOnly, livenessConnected = false, livenessSerial = "", desktopAlive = false)
    assertEquals(false, down.connected)
    assertEquals("android", down.deadLeg)
    assertEquals("", down.telemetrySerial)
  }

  @Test fun `the desktop pseudo-serial from the pair is never mistaken for a live android leg`() {
    // `isAppRunningOnDevice()` answers `true to "desktop"` for a desktop-only plan; feeding that back in
    // as an "android serial" would claim the android leg was up.
    val d = decideConnectionPoll(both, livenessConnected = true, livenessSerial = DESKTOP_DEVICE_SERIAL, desktopAlive = true)
    assertEquals(false, d.connected)
    assertEquals("android", d.deadLeg)
  }

  // ── what the user actually reads ─────────────────────────────────────────────────────────────────

  @Test fun `the connection line keeps its two existing texts verbatim`() {
    assertEquals(
      "Connected: $android (port 8601)",
      formatConnectionStatus(connected = true, deviceSerial = android, localPort = 8601, desktopLegAlive = false),
    )
    assertEquals(
      "Disconnected",
      formatConnectionStatus(connected = false, deviceSerial = "", localPort = 0, desktopLegAlive = false),
    )
  }

  @Test fun `a live desktop leg is not labelled Disconnected`() {
    val text = formatConnectionStatus(connected = false, deviceSerial = "", localPort = 0, desktopLegAlive = true)
    assertTrue("must say the desktop leg is live: $text", text.contains("Desktop"))
    assertTrue("…and why the android half is not: $text", text.contains("not running"))
  }

  @Test fun `the tooltip names the dead leg, and stays absent when there is nothing to say`() {
    assertNull("all-live, android-only session ⇒ no tooltip (unchanged)", formatLegTooltip("", desktopLegAlive = false))

    val deadAndroid = formatLegTooltip("android", desktopLegAlive = false)
    assertTrue("must name the dead leg: $deadAndroid", deadAndroid!!.contains("Android app is not running"))

    val deadAndroidLiveDesktop = formatLegTooltip("android", desktopLegAlive = true)
    assertTrue("must name the live leg too: $deadAndroidLiveDesktop", deadAndroidLiveDesktop!!.contains("Desktop"))
    assertTrue(
      "…and say a save still reloads that one: $deadAndroidLiveDesktop",
      deadAndroidLiveDesktop.contains("only"),
    )

    val deadDesktop = formatLegTooltip(DESKTOP_DEVICE_SERIAL, desktopLegAlive = false)
    assertTrue("must name the dead leg: $deadDesktop", deadDesktop!!.contains("Desktop (JVM) app is not running"))

    val deadBoth = formatLegTooltip("android+desktop", desktopLegAlive = false)
    assertTrue("must name both dead legs: $deadBoth", deadBoth!!.contains("android + desktop"))
  }
}
