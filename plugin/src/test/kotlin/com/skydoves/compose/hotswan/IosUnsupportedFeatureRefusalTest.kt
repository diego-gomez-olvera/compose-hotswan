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
 * Preview and the Layout Inspector must refuse an iOS-only session by name.
 *
 * Neither feature has an iOS implementation:
 *  - the inspector is an `INSPECTOR_REQUEST` (`0x0D`) frame, and the iOS simulator runtime's socket
 *    server dispatches only `0x0F` / `0x13` / `0x17` / `0x19` / `0x1D`, sending everything else to the
 *    op-stream reload handler, which answers `0x1C Failed` for a frame it cannot decode. The IDE then
 *    reports `unexpected response frame 0x1c (expected 0x0E)`, an opaque transport failure;
 *  - Preview is `adb shell am start` of a preview Activity, which has no iOS analogue at all.
 *
 * These tests pin that the refusal is (a) reached before any transport is attempted and (b) says
 * "iOS", so the user learns the feature is Android/Desktop-only instead of debugging a socket error.
 */
class IosUnsupportedFeatureRefusalTest : BasePlatformTestCase() {

  override fun tearDown() {
    try {
      HotSwanSettings.getInstance(project).setSelectedSerials(emptyList())
    } finally {
      super.tearDown()
    }
  }

  fun testInspectorRefusesAnIosOnlySessionByName() {
    HotSwanSettings.getInstance(project).setSelectedSerials(listOf("${IOS_SERIAL_PREFIX}TEST-UDID-0001"))
    val logs = mutableListOf<String>()
    val data = HotReloadService.getInstance(project).requestInspectorSnapshot { logs.add(it) }

    assertNull("An iOS-only session has no inspector endpoint, so no snapshot can come back", data)
    assertTrue(
      "The inspector must refuse an iOS-only session BY NAME (mentioning iOS) instead of failing " +
        "opaquely on the reload socket. Logged: $logs",
      logs.any { it.contains("iOS") },
    )
  }

  fun testPreviewRefusesAnIosOnlySessionByName() {
    HotSwanSettings.getInstance(project).setSelectedSerials(listOf("${IOS_SERIAL_PREFIX}TEST-UDID-0001"))
    val service = HotSwanService.getInstance(project)
    val logs = mutableListOf<String>()
    val listener = object : HotSwanStateListener {
      override fun onStateChanged(state: ReloadState) {}
      override fun onLogEntry(entry: LogEntry) { logs.add(entry.message) }
    }
    service.addListener(listener)
    try {
      com.skydoves.compose.hotswan.preview.PreviewLauncher.launch(
        project,
        "com.example.PreviewsKt.SamplePreview",
        "SamplePreview",
      )
    } finally {
      service.removeListener(listener)
    }

    assertTrue(
      "Preview must refuse an iOS-only session BY NAME (mentioning iOS) rather than falling through " +
        "to the adb path. Logged: $logs",
      logs.any { it.contains("iOS") },
    )
  }

  // --- the pure decision, across every session shape -------------------------------------------------

  private fun refusalFor(feature: IosUnsupportedFeature, serials: List<String>): String? =
    iosUnsupportedFeatureRefusal(feature, planReloadTargets(serials))

  fun testRefusalFiresOnlyForAnIosOnlySelection() {
    val ios = listOf("${IOS_SERIAL_PREFIX}UDID-A")
    for (feature in IosUnsupportedFeature.entries) {
      assertNotNull("$feature must be refused for an iOS-only selection", refusalFor(feature, ios))
      assertNull(
        "$feature must NOT be refused for an Android-only selection",
        refusalFor(feature, listOf("emulator-5554")),
      )
      assertNull(
        "$feature must NOT be refused for a Desktop-only selection",
        refusalFor(feature, listOf(DESKTOP_DEVICE_SERIAL)),
      )
      assertNull(
        "$feature must NOT be refused for a mixed Android+iOS selection — the Android leg serves it",
        refusalFor(feature, listOf("emulator-5554") + ios),
      )
      assertNull(
        "$feature must NOT be refused for a mixed Desktop+iOS selection — the Desktop leg serves it",
        refusalFor(feature, listOf(DESKTOP_DEVICE_SERIAL) + ios),
      )
      assertNull(
        "$feature must NOT be refused for an EMPTY selection — that is the legacy Android plan",
        refusalFor(feature, emptyList()),
      )
    }
  }

  fun testRefusalNamesTheFeatureAndAnAlternative() {
    for (feature in IosUnsupportedFeature.entries) {
      val message = refusalFor(feature, listOf("${IOS_SERIAL_PREFIX}UDID-A"))
      assertNotNull(message)
      assertTrue(
        "The refusal must name the feature so the user knows WHAT was refused: $message",
        message!!.contains(feature.displayName),
      )
      assertTrue("The refusal must say it is an iOS limitation: $message", message.contains("iOS"))
      assertTrue(
        "The refusal must name a working alternative so it is actionable: $message",
        message.contains(feature.availableOn),
      )
    }
  }
}
