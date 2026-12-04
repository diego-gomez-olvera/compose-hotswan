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

class HotSwanServiceTest : BasePlatformTestCase() {

  fun testServiceRegistered() {
    val service = project.getService(HotSwanService::class.java)
    assertNotNull("HotSwanService should be registered as a project service", service)
  }

  fun testInitialStateIsIdle() {
    val service = HotSwanService.getInstance(project)
    assertEquals(ReloadState.IDLE, service.state)
  }

  fun testIsRunningFalseWhenIdle() {
    val service = HotSwanService.getInstance(project)
    assertFalse("isRunning should be false when IDLE", service.isRunning)
  }

  fun testStateListenerReceivesUpdates() {
    val service = HotSwanService.getInstance(project)
    val states = mutableListOf<ReloadState>()
    val listener = object : HotSwanStateListener {
      override fun onStateChanged(state: ReloadState) { states.add(state) }
      override fun onLogEntry(entry: LogEntry) {}
    }

    service.addListener(listener)
    try {
      // Service starts in IDLE. Calling stop() on IDLE should be a no-op.
      service.stop()
      assertTrue("No state changes expected when stopping from IDLE", states.isEmpty())
    } finally {
      service.removeListener(listener)
    }
  }

  fun testToggleFromIdleAttempsStart() {
    val service = HotSwanService.getInstance(project)
    val logs = mutableListOf<String>()
    val listener = object : HotSwanStateListener {
      override fun onStateChanged(state: ReloadState) {}
      override fun onLogEntry(entry: LogEntry) { logs.add(entry.message) }
    }

    service.addListener(listener)
    try {
      // toggle() from IDLE calls start(), which logs the startup banner ("Compose HotSwan <version>"
      // followed by "starting (...)") at the top of start().
      // It may fail later (no device) but it should at least attempt + log the banner.
      service.toggle()
      assertTrue(
        "toggle() from IDLE should attempt to start",
        logs.any { it.contains("Compose HotSwan") && it.contains("starting") },
      )
    } finally {
      // Clean up: stop if it got started
      if (service.isRunning) service.stop()
      service.removeListener(listener)
    }
  }
}
