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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Android host-local `adb forward` port isolation ([androidLocalForwardPort]).
 *
 * A running iOS simulator binds the host loopback `8601..8620` directly, so an Android host-local
 * forward on `8601` would fail and the Android push would land on the iOS op-stream server. The
 * Android host-local side therefore lives in a reserved window (`8640+`) above both the iOS-sim
 * window (`8601..8620`) and desktop (`8621`), derived deterministically from the device port so the
 * IDE and the Gradle task compute the same value without communicating it. These golden values are
 * asserted identically here and in the matching `:protocol` / `:interpreter-compiler-gradle` tests,
 * so any copy that drifts fails its pin.
 */
class HotReloadPortIsolationTest {

  @Test fun `slot-0 maps the device window 8601-8620 onto 8640-8659`() {
    assertEquals(8640, androidLocalForwardPort(8601))
    assertEquals(8642, androidLocalForwardPort(8603)) // a device port the app scanned up to
    assertEquals(8659, androidLocalForwardPort(8620))
  }

  @Test fun `each device slot gets its own 20-wide window (multi-device)`() {
    assertEquals(8660, androidLocalForwardPort(8601, deviceSlot = 1))
    assertEquals(8679, androidLocalForwardPort(8620, deviceSlot = 1))
    assertEquals(8680, androidLocalForwardPort(8601, deviceSlot = 2))
  }

  @Test fun `an out-of-window device port is clamped into the slot window (never below base or into another slot)`() {
    assertEquals(8659, androidLocalForwardPort(9999)) // above window -> top of slot 0
    assertEquals(8640, androidLocalForwardPort(8500)) // below window -> base of slot 0
  }

  @Test fun `the reserved window never collides with the iOS host window or desktop`() {
    assertEquals("base must sit above desktop 8621", true, ANDROID_LOCAL_FORWARD_BASE > DESKTOP_INTERPRETER_PORT)
    assertEquals(8640, ANDROID_LOCAL_FORWARD_BASE)
    assertEquals(8601, DEFAULT_ANDROID_DEVICE_PORT)
    val iosWindow = DEFAULT_ANDROID_DEVICE_PORT until (DEFAULT_ANDROID_DEVICE_PORT + 20) // 8601..8620
    for (slot in 0..7) {
      for (dp in 8601..8620) {
        val host = androidLocalForwardPort(dp, slot)
        assertTrue("host $host must be >= base", host >= ANDROID_LOCAL_FORWARD_BASE)
        assertTrue("host $host must clear desktop $DESKTOP_INTERPRETER_PORT", host > DESKTOP_INTERPRETER_PORT)
        assertTrue("host $host must not fall in the iOS/device window $iosWindow", host !in iosWindow)
      }
    }
  }

  /**
   * The IDE→Gradle-task device-port hand-off ([androidDevicePortGradleArgs]): the single source of truth
   * that keeps the task from diverging onto a wrong device port when the reused Gradle daemon can't see
   * `ANDROID_SERIAL`. The default 8601 (and any non-Android invocation) must emit nothing, so the common
   * command line and the Gradle config-cache bucket stay byte-for-byte unchanged.
   */
  @Test fun `default device port passes no -P (byte-identical command line, no CC churn)`() {
    assertTrue(androidDevicePortGradleArgs(androidInvolved = true, devicePort = 8601).isEmpty())
    assertTrue(androidDevicePortGradleArgs(androidInvolved = true, devicePort = DEFAULT_ANDROID_DEVICE_PORT).isEmpty())
  }

  @Test fun `a non-default device port is handed to the task as -PhotswanDevicePort`() {
    assertEquals(listOf("-PhotswanDevicePort=8603"), androidDevicePortGradleArgs(androidInvolved = true, devicePort = 8603))
    assertEquals(listOf("-PhotswanDevicePort=8605"), androidDevicePortGradleArgs(androidInvolved = true, devicePort = 8605))
  }

  @Test fun `a non-Android invocation never passes the device-port -P (Desktop-or-iOS-only)`() {
    // Even a non-default port must not leak onto a Desktop/iOS-only reload (no Android leg to route it).
    assertTrue(androidDevicePortGradleArgs(androidInvolved = false, devicePort = 8603).isEmpty())
    assertTrue(androidDevicePortGradleArgs(androidInvolved = false, devicePort = 8601).isEmpty())
  }

  /**
   * The seam ([primaryAndroidEndpoint]): what `adbForward` discovered is what is published.
   *
   * Every test above pins a pure function against a hand-written `devicePort`, so they stay green even
   * if `adbForward` forwards to the discovered port and then publishes the base instead. These pin the
   * wiring: the discovered port is published, and both consumers get it. Otherwise an app whose server
   * port-scanned to 8602 is forwarded as `tcp:8641 -> tcp:8602` while every consumer dials
   * `127.0.0.1:8640` and gets `ConnectException: Connection refused`, on the literal fast path and on
   * the full `hotReload` alike.
   */
  @Test fun `a discovered non-default device port is published to BOTH consumers (the outage)`() {
    val endpoint = primaryAndroidEndpoint(discoveredDevicePorts = listOf(8602), deviceBasePort = 8601)
    // (a) the host port the IDE's own literal fast path / pollers dial == the one it forwarded from.
    assertEquals(8641, endpoint.hostPort)
    assertEquals(8602, endpoint.devicePort)
    // (b) the Gradle task is pinned to the same device port, so it re-derives the same host port
    //     instead of falling back to its own discovery (which could diverge onto 8601 → 8640).
    assertEquals(listOf("-PhotswanDevicePort=8602"), androidDevicePortGradleArgs(androidInvolved = true, devicePort = endpoint.devicePort))
    assertEquals(endpoint.hostPort, androidLocalForwardPort(endpoint.devicePort))
  }

  @Test fun `the whole device window round-trips through the seam without ever landing on the base`() {
    for (dp in 8602..8620) {
      val endpoint = primaryAndroidEndpoint(listOf(dp), deviceBasePort = 8601)
      assertEquals(dp, endpoint.devicePort)
      assertEquals(androidLocalForwardPort(dp), endpoint.hostPort)
      assertTrue("device $dp must not publish the slot-0 base", endpoint.hostPort != ANDROID_LOCAL_FORWARD_BASE)
      assertTrue(androidDevicePortGradleArgs(androidInvolved = true, devicePort = endpoint.devicePort).isNotEmpty())
    }
  }

  /** The ordinary 8601 session must stay byte-identical: same host port, no `-P`, no CC churn. */
  @Test fun `the default device port and an empty discovery both reproduce the old behaviour exactly`() {
    val discovered = primaryAndroidEndpoint(listOf(8601), deviceBasePort = 8601)
    val none = primaryAndroidEndpoint(emptyList(), deviceBasePort = 8601)
    for (endpoint in listOf(discovered, none)) {
      assertEquals(DEFAULT_ANDROID_DEVICE_PORT, endpoint.devicePort)
      assertEquals(ANDROID_LOCAL_FORWARD_BASE, endpoint.hostPort)
      assertTrue(androidDevicePortGradleArgs(androidInvolved = true, devicePort = endpoint.devicePort).isEmpty())
    }
  }

  /** Multi-device: the primary is the slot-0 target, i.e. the first one `adbForward` walked. */
  @Test fun `the primary endpoint is the slot-0 target, not the last one discovered`() {
    val endpoint = primaryAndroidEndpoint(listOf(8604, 8602, 8601), deviceBasePort = 8601)
    assertEquals(8604, endpoint.devicePort)
    assertEquals(androidLocalForwardPort(8604), endpoint.hostPort)
  }
}
