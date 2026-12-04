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

class HotSwanSettingsTest : BasePlatformTestCase() {

  fun testSettingsRegistered() {
    val settings = project.getService(HotSwanSettings::class.java)
    assertNotNull("HotSwanSettings should be registered as a project service", settings)
  }

  fun testDefaultValues() {
    // Create a fresh instance to verify defaults (project-level service may
    // have been modified by other tests since Light Tests share the project)
    val fresh = HotSwanSettings()
    assertTrue(fresh.autoReloadOnSave)
    assertEquals(300L, fresh.debounceDelayMs)
    // There is no balloon toggle here: the IDE's own Notifications settings switch the
    // `Compose HotSwan` group off, for every balloon.
    assertEquals(":app", fresh.appModulePath)
    assertEquals("", fresh.appPackageName)
    assertEquals("", fresh.mainActivity)
    assertEquals("", fresh.buildVariant)
    assertEquals("", fresh.deviceSerial)
  }

  fun testSettingsPersistence() {
    val settings = HotSwanSettings.getInstance(project)
    settings.appModulePath = ":feature:home"
    settings.appPackageName = "com.example.test"
    settings.buildVariant = "demoDebug"
    settings.debounceDelayMs = 500L

    // getState() returns the same instance for XML serialization
    val state = settings.state
    assertEquals(":feature:home", state.appModulePath)
    assertEquals("com.example.test", state.appPackageName)
    assertEquals("demoDebug", state.buildVariant)
    assertEquals(500L, state.debounceDelayMs)
  }

  fun testLoadState() {
    val settings = HotSwanSettings.getInstance(project)

    val newState = HotSwanSettings()
    newState.appModulePath = ":lib"
    newState.appPackageName = "com.loaded.pkg"
    newState.autoReloadOnSave = false

    settings.loadState(newState)

    assertEquals(":lib", settings.appModulePath)
    assertEquals("com.loaded.pkg", settings.appPackageName)
    assertFalse(settings.autoReloadOnSave)
  }
}
