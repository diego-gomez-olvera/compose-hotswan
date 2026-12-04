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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NativeMode] + [NativeBridge] Kotlin-side contract tests.
 *
 * These cover the host-JVM behaviour: with no `libhotswan_interp.so` available
 * (unit tests run on macOS / linux JVM, not Android device), ensure that:
 *   1. NativeMode defaults to OFF when no override is set
 *   2. NativeBridge.ensureLoaded() returns false gracefully (no exception)
 *   3. Subsequent calls cache the FAILED state (no repeat UnsatisfiedLinkError)
 *   4. Calling decodeMethod / run / freeMethod when not loaded never crashes
 *   5. overrideForTest / resetForTest work for test isolation
 */
class NativeModeTest {

  @After fun tearDown() { NativeMode.resetForTest() }

  // ─── NativeMode flag ──────────────────────────────────────────────────────

  @Test fun `NativeMode defaults to OFF in unit-test env (no property)`() {
    NativeMode.resetForTest()
    assertEquals(NativeMode.Mode.OFF, NativeMode.current)
    assertFalse(NativeMode.isEnabled())
    assertFalse(NativeMode.isShadow())
    assertFalse(NativeMode.isFull())
  }

  @Test fun `overrideForTest changes current mode`() {
    NativeMode.overrideForTest(NativeMode.Mode.SHADOW)
    assertEquals(NativeMode.Mode.SHADOW, NativeMode.current)
    assertTrue(NativeMode.isEnabled())
    assertTrue(NativeMode.isShadow())
    assertFalse(NativeMode.isFull())

    NativeMode.overrideForTest(NativeMode.Mode.FULL)
    assertTrue(NativeMode.isFull())
    assertFalse(NativeMode.isShadow())
  }

  @Test fun `resetForTest restores OFF (initial in test env)`() {
    NativeMode.overrideForTest(NativeMode.Mode.FULL)
    assertEquals(NativeMode.Mode.FULL, NativeMode.current)
    NativeMode.resetForTest()
    assertEquals(NativeMode.Mode.OFF, NativeMode.current)
  }
}

/**
 * [NativeBridge] Kotlin-side test. Verifies graceful fallback when the .so is
 * unavailable (host JVM). On a device test, this same logic exercises the .so
 * load + version round-trip.
 */
class NativeBridgeTest {

  @Test fun `ensureLoaded returns false on host JVM (so not present)`() {
    // First call: attempts to load, fails (host JVM has no libhotswan_interp).
    val loaded = NativeBridge.ensureLoaded()
    assertFalse("host JVM should not find libhotswan_interp, got loaded=$loaded", loaded)
    assertEquals(NativeBridge.LoadState.FAILED, NativeBridge.state())
    assertNotNull("loadError should be populated", NativeBridge.loadError())
  }

  @Test fun `ensureLoaded caches FAILED state second call returns false without retry`() {
    NativeBridge.ensureLoaded()
    val before = NativeBridge.loadError()
    val secondTry = NativeBridge.ensureLoaded()
    assertFalse(secondTry)
    // loadError shouldn't change: same FAILED cache.
    assertEquals(before, NativeBridge.loadError())
  }

  @Test fun `decodeMethod returns 0 when so not loaded (graceful fallback)`() {
    val handle = NativeBridge.decodeMethod(
      opcodes = intArrayOf(),
      operands = intArrayOf(),
      operandOffsets = intArrayOf(),
      maxLocals = 0,
      maxStack = 0,
    )
    assertEquals("decodeMethod must return 0 on load-fail (caller falls back)", 0L, handle)
  }

  @Test fun `freeMethod(0) is a no-op`() {
    // Should not crash even when .so isn't loaded.
    NativeBridge.freeMethod(0L)
  }

  @Test fun `run throws UnsupportedOperationException when so not loaded`() {
    val ex = runCatching {
      NativeBridge.run(handle = 42L, args = emptyArray())
    }.exceptionOrNull()
    assertTrue(
      "expected UnsupportedOperationException, got $ex",
      ex is UnsupportedOperationException,
    )
  }

  @Test fun `run with handle=0 throws regardless of load state`() {
    val ex = runCatching {
      NativeBridge.run(handle = 0L, args = emptyArray())
    }.exceptionOrNull()
    assertTrue(ex is UnsupportedOperationException)
  }
}
