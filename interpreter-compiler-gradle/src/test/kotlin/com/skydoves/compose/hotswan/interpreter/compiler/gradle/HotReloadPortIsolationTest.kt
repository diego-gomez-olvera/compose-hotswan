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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Gradle-task copy of `androidLocalForwardPort` to the same golden values the `:plugin` and
 * `:protocol` copies assert. The IDE and this task must derive an identical host-local forward port
 * from the same discovered device port (that is what lets them agree without communicating it); a
 * drift here would silently reintroduce the iOS↔Android host-port collision.
 */
class HotReloadPortIsolationTest {

  @Test fun `golden host-local ports match the plugin and protocol copies`() {
    assertEquals(8640, androidLocalForwardPort(8601))
    assertEquals(8642, androidLocalForwardPort(8603))
    assertEquals(8659, androidLocalForwardPort(8620))
    assertEquals(8660, androidLocalForwardPort(8601, deviceSlot = 1))
    assertEquals(8680, androidLocalForwardPort(8601, deviceSlot = 2))
    assertEquals(8659, androidLocalForwardPort(9999))
    assertEquals(8640, androidLocalForwardPort(8500))
  }

  @Test fun `reserved window clears the iOS host window and desktop 8621`() {
    assertEquals(8640, ANDROID_LOCAL_FORWARD_BASE)
    assertEquals(8601, HOTSWAN_PORT_SCAN_START)
    assertTrue("base must sit above desktop 8621", ANDROID_LOCAL_FORWARD_BASE > 8621)
    val iosWindow = HOTSWAN_PORT_SCAN_START until (HOTSWAN_PORT_SCAN_START + HOTSWAN_PORT_SCAN_RANGE)
    for (slot in 0..7) for (dp in 8601..8620) {
      val host = androidLocalForwardPort(dp, slot)
      assertTrue(host > 8621 && host !in iosWindow)
    }
  }

  /**
   * The end-to-end port-agreement gate for simultaneous Android and iOS apps: a second HotSwan app squats
   * 8601, so this app's server bound device port 8603. Whichever way the task learns 8603 (its own
   * discovery, or the IDE's `-PhotswanDevicePort=8603` override, which sets `configuredPort=8603` and turns
   * the task's discovery off), it must derive the same host-local forward port the IDE's `adbForward`
   * derived (`androidLocalForwardPort(8603)=8642`). Falling back to device 8601 would aim the push at host
   * 8640 while the IDE forwarded 8642→8603, so the push would hit a dead port (Connection refused).
   */
  @Test fun `a non-default device port resolves to the matching host-local forward port (IDE-task agreement)`() {
    val viaDiscovery = resolveDevicePort(cachedPort = null, discovered = 8603, configuredPort = 8601)
    val viaIdeOverride = resolveDevicePort(cachedPort = null, discovered = null, configuredPort = 8603)
    assertEquals(8603, viaDiscovery.port)
    assertEquals(8603, viaIdeOverride.port)
    // Both paths → device 8603 → host-local 8642 (== the IDE's adbForward host port). No 8640 divergence.
    assertEquals(8642, androidLocalForwardPort(viaDiscovery.port))
    assertEquals(8642, androidLocalForwardPort(viaIdeOverride.port))
    // The fallback mapping (device 8601 → host 8640) is the divergence a wrong device port would produce.
    assertEquals(8640, androidLocalForwardPort(8601))
  }
}
