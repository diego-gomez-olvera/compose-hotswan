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
package com.skydoves.compose.hotswan.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins `Protocol.androidLocalForwardPort` to the same golden values the `:plugin` and
 * `:interpreter-compiler-gradle` copies assert. The three implementations are duplicated (no shared
 * compile dependency), like `DEFAULT_INTERPRETER_PORT` / `DEFAULT_DESKTOP_PORT`, so a copy that drifts
 * fails its pin.
 */
class AndroidLocalForwardPortTest {

  @Test fun `golden host-local ports (slot 0 and multi-device slots)`() {
    assertEquals(8640, Protocol.androidLocalForwardPort(8601))
    assertEquals(8642, Protocol.androidLocalForwardPort(8603))
    assertEquals(8659, Protocol.androidLocalForwardPort(8620))
    assertEquals(8660, Protocol.androidLocalForwardPort(8601, deviceSlot = 1))
    assertEquals(8680, Protocol.androidLocalForwardPort(8601, deviceSlot = 2))
    // clamp out-of-window device ports into the slot window
    assertEquals(8659, Protocol.androidLocalForwardPort(9999))
    assertEquals(8640, Protocol.androidLocalForwardPort(8500))
  }

  @Test fun `reserved window clears the iOS host window and desktop`() {
    assertEquals(8640, Protocol.ANDROID_LOCAL_FORWARD_BASE)
    assertTrue(Protocol.ANDROID_LOCAL_FORWARD_BASE > Protocol.DEFAULT_DESKTOP_PORT)
    val iosWindow = Protocol.DEFAULT_INTERPRETER_PORT until (Protocol.DEFAULT_INTERPRETER_PORT + 20)
    for (slot in 0..7) for (dp in 8601..8620) {
      val host = Protocol.androidLocalForwardPort(dp, slot)
      assertTrue(host > Protocol.DEFAULT_DESKTOP_PORT && host !in iosWindow)
    }
  }
}
