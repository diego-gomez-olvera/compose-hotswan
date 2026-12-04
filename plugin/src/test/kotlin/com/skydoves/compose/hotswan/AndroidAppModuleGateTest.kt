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

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * The Android app-module bootstrap must not run for a session that has no Android leg.
 *
 * `resolveAppModulePath(settings)` ends in `logError("':app' module not found. …")` whenever the
 * configured module path is the default `:app` and no Android application module can be found under
 * it, which is the normal shape of a pure iOS/KMP project (`composeApp` + an Xcode `iosApp`, no `:app`
 * at all). Called from `start()` before the branch that decides which legs (Android / Desktop / iOS)
 * the session pushes to, it would greet an iOS-only user with a red, wrong, actionable-looking error
 * on every session.
 *
 * Resolving `:app` is an Android-leg concern (it only feeds `detectAppPackage`, i.e. the
 * `applicationId` + launcher activity used by adb), so it is gated on [ReloadPlan.includeAndroid].
 * An empty selection still means Android (the auto-detect path in [planReloadTargets]), so
 * Android-only and mixed sessions are unaffected, which the last two tests pin.
 *
 * The three shapes are driven through the real [HotSwanService.start] so the assertion is on what the
 * user actually sees in the tool-window log, not on an internal seam.
 */
class AndroidAppModuleGateTest : BasePlatformTestCase() {

  /** The exact error text `resolveAppModulePath` emits when no Android application module is found. */
  private val appModuleNotFound = "':app' module not found"

  override fun tearDown() {
    try {
      val service = HotSwanService.getInstance(project)
      if (service.isRunning) service.stop()
      // Light tests share one project across the class: reset the selection we set.
      HotSwanSettings.getInstance(project).setSelectedSerials(emptyList())
    } finally {
      super.tearDown()
    }
  }

  /** Run one `start()` with [serials] selected and return every log line it produced. */
  private fun logsFromStart(serials: List<String>): List<String> {
    val service = HotSwanService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)
    settings.setSelectedSerials(serials)
    settings.appModulePath = ":app"
    val logs = mutableListOf<String>()
    val listener = object : HotSwanStateListener {
      override fun onStateChanged(state: ReloadState) {}
      override fun onLogEntry(entry: LogEntry) { logs.add(entry.message) }
    }
    service.addListener(listener)
    try {
      service.start()
    } finally {
      if (service.isRunning) service.stop()
      service.removeListener(listener)
    }
    return logs
  }

  fun testIosOnlySessionDoesNotResolveTheAndroidAppModule() {
    val logs = logsFromStart(listOf("${IOS_SERIAL_PREFIX}TEST-UDID-0001"))
    assertFalse(
      "An iOS-simulator-only session must never report a missing Android ':app' module — " +
        "a pure iOS/KMP project has none by design. Logged: $logs",
      logs.any { it.contains(appModuleNotFound) },
    )
  }

  fun testDesktopOnlySessionDoesNotResolveTheAndroidAppModule() {
    val logs = logsFromStart(listOf(DESKTOP_DEVICE_SERIAL))
    assertFalse(
      "A Desktop-only session must never report a missing Android ':app' module. Logged: $logs",
      logs.any { it.contains(appModuleNotFound) },
    )
  }

  fun testAndroidOnlySessionStillResolvesTheAndroidAppModule() {
    val logs = logsFromStart(listOf("emulator-9999"))
    assertTrue(
      "An Android session in a project with no ':app' module MUST still get the actionable error — " +
        "gating the resolution on the Android leg must not silence it. Logged: $logs",
      logs.any { it.contains(appModuleNotFound) },
    )
  }

  fun testMixedAndroidAndIosSessionStillResolvesTheAndroidAppModule() {
    val logs = logsFromStart(listOf("emulator-9999", "${IOS_SERIAL_PREFIX}TEST-UDID-0001"))
    assertTrue(
      "A mixed Android+iOS session still pushes to Android, so the ':app' resolution must still run. " +
        "Logged: $logs",
      logs.any { it.contains(appModuleNotFound) },
    )
  }
}
