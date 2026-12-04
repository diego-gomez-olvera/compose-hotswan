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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tool window's cold start must reconcile the device selection.
 *
 * `HotSwanToolWindow.refreshDevices()` skips work when the visible device list matches
 * `knownDevices`, whose initial value is an empty list. Comparing only those, the first refresh of a
 * session with zero adb devices and the desktop app closed would see `[] == []` and return: no chip
 * drawn, no rows in the "Select Devices" popup (so a persisted Desktop target could be neither seen
 * nor switched off), while a save still pushes the desktop leg because reloads read the persisted
 * selection. The user must be able to see that Desktop is still armed even when its app is closed.
 *
 * [shouldReconcileDeviceSelection] is that gate, keyed off both inputs the reconciliation reads and
 * treating "never reconciled" as changed.
 */
class DeviceSelectionColdStartTest {

  private val android = "emulator-5554"

  private fun signature(visible: List<String>, persisted: List<String>) =
    DeviceSelectionSignature(visibleSerials = visible, persistedSelection = persisted)

  @Test fun `a cold start reconciles even when the visible list is empty`() {
    // Comparing only `devices.map{serial} == knownDevices.map{serial}` gives `[] == []`: an early
    // return, forever.
    assertTrue(
      shouldReconcileDeviceSelection(last = null, current = signature(emptyList(), listOf(DESKTOP_DEVICE_SERIAL))),
    )
    // …including the completely empty session: the reconciliation is what renders the placeholder.
    assertTrue(shouldReconcileDeviceSelection(last = null, current = signature(emptyList(), emptyList())))
  }

  @Test fun `an unchanged refresh still early-returns (the performance intent is kept)`() {
    val sig = signature(listOf(android), listOf(android))
    assertFalse(shouldReconcileDeviceSelection(last = sig, current = sig))
    assertFalse(
      shouldReconcileDeviceSelection(
        last = sig,
        current = signature(listOf(android), listOf(android)), // equal by value
      ),
    )
  }

  @Test fun `a device appearing or disappearing reconciles`() {
    val before = signature(emptyList(), listOf(android))
    assertTrue(shouldReconcileDeviceSelection(before, signature(listOf(android), listOf(android))))
    assertTrue(shouldReconcileDeviceSelection(signature(listOf(android), listOf(android)), before))
  }

  @Test fun `a selection changed from OUTSIDE this window reconciles too`() {
    // Settings restore / `/api/select-devices` can add the Desktop leg without any device-list change.
    // Without reconciling, the chips would claim fewer targets than the next save pushes to.
    val visible = listOf(android)
    assertTrue(
      shouldReconcileDeviceSelection(
        last = signature(visible, listOf(android)),
        current = signature(visible, listOf(android, DESKTOP_DEVICE_SERIAL)),
      ),
    )
  }

  @Test fun `cold start + a persisted desktop leg ends with a Desktop chip and a removable popup row`() {
    // The composed outcome the user sees: the gate lets the reconciliation run, and the reconciliation
    // keeps the (never-pruned) Desktop target, so `updateDeviceChips` renders the dimmed
    // "Desktop (not running)" chip and `showDeviceSelectionPopup` has a row to uncheck.
    val current = signature(visible = emptyList(), persisted = listOf(DESKTOP_DEVICE_SERIAL))
    assertTrue(shouldReconcileDeviceSelection(last = null, current = current))

    val reconciled = reconcileDeviceSelection(
      currentSelection = emptySet(), // the tool window's initial in-memory state
      persistedSelection = current.persistedSelection,
      visibleSerials = current.visibleSerials,
    )
    assertEquals(setOf(DESKTOP_DEVICE_SERIAL), reconciled)

    // …and unchecking that row removes it for good (the popup's own pure decision).
    assertEquals(
      emptySet<String>(),
      applyDeviceSelectionChoice(
        checkedSerials = emptyList(),
        previousSelection = reconciled,
        visibleSerials = listOf(DESKTOP_DEVICE_SERIAL), // the row the popup now shows
      ),
    )
  }
}
