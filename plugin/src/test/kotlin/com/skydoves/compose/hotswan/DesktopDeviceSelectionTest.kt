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
 * A selected Desktop target must survive its app exiting.
 *
 * The Desktop pseudo-device is only visible while a JVM-desktop `HotSwanV2Server` answers. Pruning the
 * selection to the visible serials (`retainAll(visibleSerials)`) would drop `desktop` from the
 * in-memory selection while the persisted selection, the one every reload decision reads via
 * `HotSwanSettings.getSelectedSerials()` → [planReloadTargets], still said `desktop`. The UI and
 * behaviour would diverge, and the first open/close of the device popup would persist the pruned set
 * and lose the Desktop target for good.
 *
 * These pin [reconcileDeviceSelection] + [applyDeviceSelectionChoice], the pure decisions the Swing
 * refresh and the popup map their state through. Each `desktop` case below would lose `desktop` under
 * a plain `retainAll` / rebuild-from-checkboxes rule; the real-adb-serial cases pin that
 * prune-on-disconnect still applies to real devices.
 */
class DesktopDeviceSelectionTest {

  private val android = "emulator-5554"
  private val android2 = "R5CT1234"

  // ─────────────────────────── refresh: reconcileDeviceSelection ───────────────────────────

  @Test fun `desktop SURVIVES its app exiting (old retainAll dropped it)`() {
    // Desktop app closed → it is no longer in the visible list. A plain retainAll gives {emulator-5554}.
    val result = reconcileDeviceSelection(
      currentSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      persistedSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), result)
    // …and the routing that actually runs must still see the desktop leg.
    assertTrue(planReloadTargets(result).includeDesktop)
  }

  @Test fun `a desktop-only selection survives with NO devices visible at all`() {
    // A plain retainAll(emptySet()) ⇒ {} ⇒ the next reload would silently become an Android push.
    val result = reconcileDeviceSelection(
      currentSelection = listOf(DESKTOP_DEVICE_SERIAL),
      persistedSelection = listOf(DESKTOP_DEVICE_SERIAL),
      visibleSerials = emptyList(),
    )
    assertEquals(setOf(DESKTOP_DEVICE_SERIAL), result)
    val plan = planReloadTargets(result)
    assertTrue(plan.includeDesktop)
    assertFalse("a surviving desktop-only selection must NOT turn into an Android push", plan.includeAndroid)
  }

  @Test fun `a desktop app that comes back is still selected (no re-select ritual)`() {
    val afterExit = reconcileDeviceSelection(
      currentSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      persistedSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android),
    )
    // Desktop app relaunches → the pseudo-device is discoverable again.
    val afterRestart = reconcileDeviceSelection(
      currentSelection = afterExit,
      persistedSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), afterRestart)
  }

  @Test fun `a real adb serial is still DROPPED on disconnect (unchanged behaviour)`() {
    val result = reconcileDeviceSelection(
      currentSelection = listOf(android, android2),
      persistedSelection = listOf(android, android2),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(android), result)
  }

  @Test fun `an unplugged real device is not resurrected by the persisted list`() {
    // Only the Desktop pseudo-device is mirrored back from settings. Real serials stay display-pruned
    // (and stay in settings, which is what brings them back when they reconnect).
    val result = reconcileDeviceSelection(
      currentSelection = listOf(android),
      persistedSelection = listOf(android, android2),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(android), result)
  }

  @Test fun `an empty in-memory selection still restores from settings`() {
    val result = reconcileDeviceSelection(
      currentSelection = emptyList(),
      persistedSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `nothing selected anywhere auto-selects visible REAL devices only (Desktop stays opt-in)`() {
    val result = reconcileDeviceSelection(
      currentSelection = emptyList(),
      persistedSelection = emptyList(),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals("never silently start pushing into a desktop app", setOf(android), result)
  }

  @Test fun `nothing selected and nothing visible stays empty (legacy auto-detect-all)`() {
    val result = reconcileDeviceSelection(emptyList(), emptyList(), emptyList())
    assertTrue(result.isEmpty())
    assertTrue("an empty selection must keep meaning 'Android, auto-detect'", planReloadTargets(result).includeAndroid)
  }

  @Test fun `persisted Desktop is mirrored back into the UI selection`() {
    // The persisted set is authoritative for the desktop leg (the reload reads it), so a Desktop
    // selection made outside this window (settings restore, /api/select-devices) must show up
    // rather than leave the chips claiming fewer targets than the reload will push to.
    val result = reconcileDeviceSelection(
      currentSelection = listOf(android),
      persistedSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `an odd-cased persisted desktop entry is canonicalized`() {
    // The chip row and the popup rows match the pseudo-device by the constant; planReloadTargets
    // matches it case-insensitively. Canonicalizing keeps all three in agreement.
    val result = reconcileDeviceSelection(
      currentSelection = listOf(" Desktop "),
      persistedSelection = listOf(" Desktop "),
      visibleSerials = emptyList(),
    )
    assertEquals(setOf(DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `blank entries never survive the reconcile`() {
    val result = reconcileDeviceSelection(
      currentSelection = listOf("", "   ", DESKTOP_DEVICE_SERIAL),
      persistedSelection = listOf(""),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(DESKTOP_DEVICE_SERIAL), result)
  }

  // ─────────────────────────── popup: applyDeviceSelectionChoice ───────────────────────────

  @Test fun `the popup KEEPS a selected Desktop it was unable to show`() {
    // The popup builds rows from the visible devices, so with the desktop app closed there is no
    // Desktop row. Rebuilding the selection from checkboxes alone would give {emulator-5554} and
    // persist that loss immediately, just from opening and closing the popup once.
    val result = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `un-checking a VISIBLE Desktop really de-selects it`() {
    // The carry-over must never override a deliberate user choice: if the row was there, it wins.
    val result = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals(setOf(android), result)
    assertFalse(planReloadTargets(result).includeDesktop)
  }

  @Test fun `checking Desktop selects it`() {
    val result = applyDeviceSelectionChoice(
      checkedSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
      previousSelection = listOf(android),
      visibleSerials = listOf(android, DESKTOP_DEVICE_SERIAL),
    )
    assertEquals(setOf(android, DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `un-checking a real device still de-selects it`() {
    val result = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = listOf(android, android2),
      visibleSerials = listOf(android, android2),
    )
    assertEquals(setOf(android), result)
  }

  @Test fun `de-selecting everything with no Desktop history yields an empty selection`() {
    val result = applyDeviceSelectionChoice(
      checkedSerials = emptyList(),
      previousSelection = listOf(android, android2),
      visibleSerials = listOf(android, android2),
    )
    assertTrue(result.isEmpty())
  }

  @Test fun `popup carry-over uses the canonical desktop spelling`() {
    val result = applyDeviceSelectionChoice(
      checkedSerials = emptyList(),
      previousSelection = listOf("DESKTOP"),
      visibleSerials = listOf(android),
    )
    assertEquals(setOf(DESKTOP_DEVICE_SERIAL), result)
  }

  @Test fun `popup then refresh is stable (no oscillation between the two decisions)`() {
    // What the UI actually does: popup writes both sets, the 3s device poll reconciles right after.
    val afterPopup = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = listOf(android, DESKTOP_DEVICE_SERIAL),
      visibleSerials = listOf(android),
    )
    val afterRefresh = reconcileDeviceSelection(
      currentSelection = afterPopup,
      persistedSelection = afterPopup.toList(),
      visibleSerials = listOf(android),
    )
    assertEquals(afterPopup, afterRefresh)
  }
}
