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

import com.skydoves.compose.hotswan.bridge.ReloadHealthTarget
import com.skydoves.compose.hotswan.bridge.aggregateReloadHealth
import com.skydoves.compose.hotswan.bridge.resolveReloadHealthTargets
import com.skydoves.compose.hotswan.bridge.unreachableReloadHealthReason
import com.skydoves.compose.hotswan.stats.ReloadHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `/api/reload-health` must poll the leg(s) the reload actually pushes to.
 *
 * A JVM-desktop server binds [DESKTOP_INTERPRETER_PORT] (8621) directly and never goes through
 * `adb forward`, so polling only `HotSwanSettings.v2HotReloadPort` (the Android port, 8601) would
 * leave a desktop-only session with `{"available":false}`. Targets come from the same selection →
 * [planReloadTargets] routing every reload uses, so health can never report on a leg the reload
 * doesn't push to, or miss one it does.
 */
class DesktopReloadHealthTest {

  private val androidPort = 8601
  private val android = "emulator-5554"

  private fun target(label: String, port: Int) = ReloadHealthTarget(label, port)

  // ─────────────────────────────── which server(s) to poll ───────────────────────────────

  @Test fun `a desktop-only session polls the DESKTOP port`() {
    assertEquals(
      listOf(target("desktop", DESKTOP_INTERPRETER_PORT)),
      resolveReloadHealthTargets(listOf(DESKTOP_DEVICE_SERIAL), androidPort),
    )
  }

  @Test fun `an android-only session polls the android port (unchanged)`() {
    assertEquals(
      listOf(target("android", androidPort)),
      resolveReloadHealthTargets(listOf(android), androidPort),
    )
  }

  @Test fun `an EMPTY selection still polls the android port (legacy auto-detect-all)`() {
    assertEquals(
      listOf(target("android", androidPort)),
      resolveReloadHealthTargets(emptyList(), androidPort),
    )
  }

  @Test fun `both selected polls BOTH legs, android first`() {
    assertEquals(
      listOf(target("android", androidPort), target("desktop", DESKTOP_INTERPRETER_PORT)),
      resolveReloadHealthTargets(listOf(android, DESKTOP_DEVICE_SERIAL), androidPort),
    )
  }

  @Test fun `a non-default android port is honoured (and desktop stays fixed)`() {
    // v2HotReloadPort is a user setting; DESKTOP_INTERPRETER_PORT is fixed (the desktop bind and the
    // Gradle push convention both hardcode it), so an override must never move the desktop leg.
    assertEquals(
      listOf(target("android", 8605), target("desktop", DESKTOP_INTERPRETER_PORT)),
      resolveReloadHealthTargets(listOf(android, DESKTOP_DEVICE_SERIAL), 8605),
    )
  }

  @Test fun `the desktop pseudo-serial is matched like planReloadTargets does`() {
    assertEquals(
      listOf(target("desktop", DESKTOP_INTERPRETER_PORT)),
      resolveReloadHealthTargets(listOf("  Desktop "), androidPort),
    )
  }

  // ──────────────────────────────── aggregation across legs ────────────────────────────────

  private val clean = ReloadHealth(caughtCount = 0, firstClass = null, recoverable = false)
  private val degraded = ReloadHealth(
    caughtCount = 2,
    firstClass = "java.lang.ClassCastException",
    recoverable = true,
  )
  private val schemaChanged = ReloadHealth(
    caughtCount = 1,
    firstClass = "java.lang.NoSuchMethodError",
    recoverable = false,
    reloadAttributable = true,
  )

  @Test fun `a single reachable leg reproduces the legacy top-level fields verbatim`() {
    val agg = aggregateReloadHealth(listOf(target("desktop", DESKTOP_INTERPRETER_PORT) to degraded))
    assertTrue(agg.available)
    assertEquals(2, agg.caughtCount)
    assertTrue(agg.degraded)
    assertEquals("java.lang.ClassCastException", agg.firstClass)
    assertTrue(agg.recoverable)
    assertFalse(agg.reloadAttributable)
  }

  @Test fun `a clean single leg reports available and not degraded`() {
    val agg = aggregateReloadHealth(listOf(target("android", androidPort) to clean))
    assertTrue(agg.available)
    assertEquals(0, agg.caughtCount)
    assertFalse(agg.degraded)
    assertEquals("", agg.firstClass)
  }

  @Test fun `all legs unreachable is available=false`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to null,
        target("desktop", DESKTOP_INTERPRETER_PORT) to null,
      ),
    )
    assertFalse(agg.available)
  }

  @Test fun `one leg down still reports the leg that answered`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to null,
        target("desktop", DESKTOP_INTERPRETER_PORT) to degraded,
      ),
    )
    assertTrue("a live desktop app must not be hidden by a dead android leg", agg.available)
    assertEquals(2, agg.caughtCount)
    assertTrue(agg.degraded)
  }

  @Test fun `counts sum and degraded is ANY leg (a stale subtree is never masked by a clean sibling)`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to clean,
        target("desktop", DESKTOP_INTERPRETER_PORT) to degraded,
      ),
    )
    assertEquals(2, agg.caughtCount)
    assertTrue(agg.degraded)
    assertEquals("java.lang.ClassCastException", agg.firstClass)
  }

  @Test fun `recoverable is false when ANY degraded leg is unrecoverable`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to degraded,
        target("desktop", DESKTOP_INTERPRETER_PORT) to schemaChanged,
      ),
    )
    assertEquals(3, agg.caughtCount)
    assertFalse("conservative: one unrecoverable leg makes the whole answer unrecoverable", agg.recoverable)
  }

  @Test fun `reloadAttributable is ANY leg (a signature change on either app means rebuild+reinstall)`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to clean,
        target("desktop", DESKTOP_INTERPRETER_PORT) to schemaChanged,
      ),
    )
    assertTrue(agg.reloadAttributable)
  }

  @Test fun `firstClass names a real error and skips a clean leading leg`() {
    val agg = aggregateReloadHealth(
      listOf(
        target("android", androidPort) to clean,
        target("desktop", DESKTOP_INTERPRETER_PORT) to schemaChanged,
      ),
    )
    assertEquals("java.lang.NoSuchMethodError", agg.firstClass)
  }

  // ────────────────────────────── the unreachable `reason` ──────────────────────────────

  @Test fun `the android-only unreachable reason is preserved VERBATIM`() {
    assertEquals(
      "could not reach the device (app not running?)",
      unreachableReloadHealthReason(listOf(target("android", androidPort))),
    )
  }

  @Test fun `a desktop-only unreachable reason names the desktop app and port`() {
    // "could not reach the device" is meaningless advice for a JVM-desktop app that isn't running.
    assertEquals(
      "could not reach the Desktop (JVM) app on 127.0.0.1:$DESKTOP_INTERPRETER_PORT (app not running?)",
      unreachableReloadHealthReason(listOf(target("desktop", DESKTOP_INTERPRETER_PORT))),
    )
  }

  @Test fun `a both-legs unreachable reason lists every probed target`() {
    val reason = unreachableReloadHealthReason(
      listOf(target("android", androidPort), target("desktop", DESKTOP_INTERPRETER_PORT)),
    )
    assertTrue(reason.contains("android:$androidPort"))
    assertTrue(reason.contains("desktop:$DESKTOP_INTERPRETER_PORT"))
  }
}
