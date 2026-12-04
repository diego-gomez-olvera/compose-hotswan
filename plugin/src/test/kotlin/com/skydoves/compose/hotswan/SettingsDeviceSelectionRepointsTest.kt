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

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Every way of changing the device selection must re-point the running session.
 *
 * The tool window's device popup calls `onDeviceSelectionChanged`, and so must the Settings dialog. If
 * its `apply()` only wrote `settings.deviceSerials`, editing the field mid-session would persist a new
 * selection while `activeDeviceSerials` kept targeting the devices chosen before it, and screenshots
 * and the single-Android reach notice would both name a device the user had just deselected.
 *
 * This is a source pin rather than a behavioural one because `HotSwanConfigurable` is a `Configurable`
 * over a live `Project`, which no test tier here can construct. What it can pin is the shape: the
 * previous value is captured before the write, and the service is told only when it actually changed.
 * Deleting either half turns this red.
 */
class SettingsDeviceSelectionRepointsTest {

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private val configurable by lazy { source("HotSwanConfigurable.kt") }

  private fun applyBody(): String {
    val start = configurable.indexOf("override fun apply()")
    assertTrue("apply() not found in HotSwanConfigurable", start >= 0)
    val next = configurable.indexOf("\n  override fun ", start + 1)
    return if (next >= 0) configurable.substring(start, next) else configurable.substring(start)
  }

  @Test
  fun `apply tells the service when the device selection actually changed`() {
    val body = applyBody()
    assertTrue(
      "apply() writes settings.deviceSerials and never calls onDeviceSelectionChanged — a selection " +
        "edited in Settings would not re-point the running session",
      body.contains("onDeviceSelectionChanged()"),
    )
  }

  @Test
  fun `the call is guarded by a real change rather than fired on every apply`() {
    val body = applyBody()
    assertTrue(
      "onDeviceSelectionChanged() must be conditional: apply() runs on every OK, and re-pointing the " +
        "session for an unrelated settings edit is the cost this guard avoids",
      Regex("""if \([^)]*deviceSerials[^)]*\)""").containsMatchIn(body),
    )
  }

  @Test
  fun `the previous value is captured before the writes that overwrite it`() {
    val body = applyBody()
    val captured = body.indexOf("val previousDeviceSerials = settings.deviceSerials")
    val written = body.indexOf("settings.deviceSerials = ")
    assertTrue("apply() does not capture the previous deviceSerials at all", captured >= 0)
    assertTrue("apply() does not write deviceSerials — has this method moved?", written >= 0)
    assertTrue(
      "the previous value is read AFTER the write, so the comparison can never be true",
      captured < written,
    )
  }

  @Test
  fun `the tool window popup still re-points too, so the two entry points agree`() {
    val service = source("HotSwanService.kt")
    assertTrue(
      "onDeviceSelectionChanged has disappeared from the service; this test's premise is gone",
      service.contains("fun onDeviceSelectionChanged()"),
    )
  }
}
