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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **A selection the user can always undo.**
 *
 * With one Android device connected and two iOS simulators still selected from an earlier session, both
 * `Shutdown`, the user must be able to deselect them without booting a simulator they do not want.
 *
 * Three individually correct rules meet here: `refreshDevices` lists only booted simulators;
 * [reconcileDeviceSelection] never prunes an `iossim:` selection (a reload reads it, and a simulator
 * booted five minutes later must still join); [applyDeviceSelectionChoice] carries an unshown one over
 * so it cannot be lost. Together they would make the entry invisible and permanent. The Desktop leg
 * answers the same problem with a synthesized `Desktop (not running)` row; iOS needs that row too.
 *
 * These pin [offlineSelectedTargets] (the row half, one rule for both legs) and the round trip the user
 * actually performs. The last section pins the wiring: a row-builder the popup does not call would be a
 * false green.
 */
class IosSelectionRemovabilityTest {

  private val android = "PHONE000001"

  /** Two selected simulators. */
  private val simA = "0F0F0F0F-0000-4000-8000-000000000001"
  private val simB = "A1B2C3D4-0000-4000-8000-000000000002"

  private fun sim(udid: String) = IOS_SERIAL_PREFIX + udid

  /**
   * What `showDeviceSelectionPopup` builds: the visible devices, then one row per selected target it
   * could not show. Kept in lockstep with the real thing by `the popup's rows come from
   * offlineSelectedTargets` below, so this mirror can never quietly stop resembling the UI.
   */
  private fun popupRowSerials(selection: Collection<String>, visible: List<String>): List<String> =
    visible + offlineSelectedTargets(selection, visible).map { it.serial }

  // ─────────────────────── the row that was missing ───────────────────────

  @Test fun `a selected simulator that is not booted gets a row — the dead end`() {
    val rows = offlineSelectedTargets(listOf(android, sim(simA)), visibleSerials = listOf(android))
    assertEquals(listOf(sim(simA)), rows.map { it.serial })
    // Without the row the popup would show [android] only, with no way to reach the iOS entry at all.
    assertEquals(listOf(android, sim(simA)), popupRowSerials(listOf(android, sim(simA)), listOf(android)))
  }

  @Test fun `the row names the simulator in full and says what state it is in`() {
    val row = offlineSelectedTargets(listOf(sim(simA)), emptyList()).single()
    assertTrue("the popup row must carry the WHOLE UDID — it is the only handle the log gives the user",
      row.rowLabel.contains(simA))
    assertTrue("a row whose state is not obvious is what created this dead end", row.rowLabel.contains("not booted"))
    assertTrue("it must be identifiable as a simulator", row.rowLabel.contains("iOS Simulator"))
  }

  @Test fun `the tooltip offers BOTH exits, so it never depends on which unreachable state this is`() {
    val tip = offlineSelectedTargets(listOf(sim(simA)), emptyList()).single().tooltip
    assertTrue("the full serial, so it matches the reload log's line", tip.contains(sim(simA)))
    assertTrue("boot it — the shut-down case", tip.contains("Boot the simulator"))
    assertTrue("or un-tick it — the case this fix exists for", tip.contains("un-tick"))
    assertTrue("…and explicitly the answer for a simulator that is gone", tip.contains("no longer exists"))
  }

  @Test fun `a booted selected simulator gets NO synthetic row — it already has a real one`() {
    // Duplicated rows would fight over one checkbox and re-open the loss from the other side.
    assertTrue(offlineSelectedTargets(listOf(sim(simA)), visibleSerials = listOf(sim(simA))).isEmpty())
    assertEquals(listOf(sim(simA)), popupRowSerials(listOf(sim(simA)), listOf(sim(simA))))
  }

  @Test fun `a deleted UDID gets the SAME removable row as a shut-down one, and is never auto-dropped`() {
    // Decision (see [offlineSelectedTargets]): this window cannot tell "Shutdown" from "no such simulator"
    // without spawning `xcrun simctl list devices`, and the state it would misread is `Undetermined` (no
    // Xcode / a timeout), which would silently delete a live iOS selection. Both states therefore keep a
    // row; only the reload leg, which asks simctl per save, names the difference.
    val deleted = "DEAD-BEEF-0000-0000-000000000000"
    val rows = offlineSelectedTargets(listOf(sim(deleted)), visibleSerials = emptyList())
    assertEquals(listOf(sim(deleted)), rows.map { it.serial })
    assertTrue("nothing may vanish on its own — it is un-ticked, or it stays", rows.single().rowLabel.contains(deleted))
    // …and the reconcile keeps it too, so "not booted" can never mean "quietly gone".
    assertEquals(
      setOf(sim(deleted)),
      reconcileDeviceSelection(listOf(sim(deleted)), listOf(sim(deleted)), emptyList()),
    )
  }

  /**
   * Feeding the same set as `currentSelection` and `persistedSelection` would mask the loop's
   * never-prune rule behind the persisted mirror at the end: a prune slipped into the loop would still
   * pass. Both halves are load-bearing on their own (the loop is live user intent, the mirror is a
   * selection made outside this window), and a silent drop from either is the failure mode this rule
   * exists to avoid (the user who boots that simulator in five minutes must find it still ticked).
   */
  @Test fun `never-prune lives in the reconcile loop itself, not only in the persisted mirror`() {
    assertEquals(setOf(sim(simA)), reconcileDeviceSelection(listOf(sim(simA)), emptyList(), emptyList()))
    assertEquals(setOf(sim(simA)), reconcileDeviceSelection(emptyList(), listOf(sim(simA)), emptyList()))
    // …and the Desktop twin this rule is modelled on, checked the same way.
    assertEquals(
      setOf(DESKTOP_DEVICE_SERIAL),
      reconcileDeviceSelection(listOf(DESKTOP_DEVICE_SERIAL), emptyList(), emptyList()),
    )
  }

  @Test fun `two selected simulators are told apart on both surfaces`() {
    val rows = offlineSelectedTargets(listOf(sim(simA), sim(simB)), emptyList())
    assertEquals(listOf(sim(simA), sim(simB)), rows.map { it.serial })
    assertEquals("two rows that read the same are one un-tickable row twice", 2, rows.map { it.rowLabel }.toSet().size)
    assertEquals("…and the chip row must distinguish them too", 2, rows.map { it.chipLabel }.toSet().size)
    // The chip is width-bounded, so it carries the leading UDID group, which is what the UDID starts with.
    assertTrue(rows[0].chipLabel.contains("0F0F0F0F"))
    assertFalse("the chip must NOT carry the whole 36-char UDID", rows[0].chipLabel.contains(simA))
  }

  @Test fun `one simulator named twice is ONE row`() {
    val rows = offlineSelectedTargets(listOf(sim(simA), " ${sim(simA)} "), emptyList())
    assertEquals(listOf(sim(simA)), rows.map { it.serial })
  }

  // ─────────────────────── the other legs are untouched ───────────────────────

  @Test fun `Desktop keeps its not-running row, byte for byte`() {
    val rows = offlineSelectedTargets(listOf(DESKTOP_DEVICE_SERIAL), visibleSerials = emptyList())
    assertEquals(listOf(DESKTOP_DEVICE_SERIAL), rows.map { it.serial })
    assertEquals("Desktop (not running)", rows.single().rowLabel)
    assertEquals("Desktop (not running)", rows.single().chipLabel)
    assertEquals("Desktop (not running)", DESKTOP_OFFLINE_LABEL)
  }

  @Test fun `a running Desktop is not given a second, contradictory row`() {
    assertTrue(
      offlineSelectedTargets(listOf(DESKTOP_DEVICE_SERIAL), listOf(DESKTOP_DEVICE_SERIAL)).isEmpty(),
    )
    // …matched the way [isDesktopPseudoSerial] matches, so a spelling difference can't duplicate it.
    assertTrue(offlineSelectedTargets(listOf(" desktop "), listOf(DESKTOP_DEVICE_SERIAL)).isEmpty())
  }

  @Test fun `a disconnected real device still gets NO row (display-pruned, unchanged)`() {
    // Unlike a pseudo-device it is not a standing target: [reconcileDeviceSelection] prunes it from the
    // UI and [effectiveReloadSelection] drops it from the plan; re-plugging it is what brings it back.
    assertTrue(offlineSelectedTargets(listOf(android, "emulator-5554"), listOf(android)).isEmpty())
  }

  // ─────────────────────── one matching rule with the reload path ───────────────────────

  @Test fun `a padded iossim spelling is a real reload target, so it gets a real row`() {
    val padded = " ${sim(simA)} "
    // planReloadTargets trims before it matches, so this is a live iOS target…
    assertEquals(listOf(simA), planReloadTargets(listOf(padded)).iosUdids)
    // …and an un-trimmed `startsWith` in the UI would drop it: a target with no chip and no row.
    assertEquals(setOf(sim(simA)), reconcileDeviceSelection(listOf(padded), listOf(padded), emptyList()))
    assertEquals(listOf(sim(simA)), offlineSelectedTargets(listOf(padded), emptyList()).map { it.serial })
  }

  @Test fun `a bare iossim entry names no simulator, so it is dropped rather than kept unshowable`() {
    assertNull(iosPseudoUdidOrNull(IOS_SERIAL_PREFIX))
    assertNull(iosPseudoUdidOrNull("emulator-5554"))
    assertEquals(simA, iosPseudoUdidOrNull(" ${sim(simA)} "))
    // It targets nothing (planReloadTargets drops it) and can be given no row; keeping it would leave
    // exactly the un-removable entry this file exists to abolish.
    assertFalse(planReloadTargets(listOf(IOS_SERIAL_PREFIX)).includeIos)
    assertTrue(offlineSelectedTargets(listOf(IOS_SERIAL_PREFIX), emptyList()).isEmpty())
    assertEquals(
      emptySet<String>(),
      reconcileDeviceSelection(listOf(IOS_SERIAL_PREFIX), listOf(IOS_SERIAL_PREFIX), emptyList()),
    )
  }

  /**
   * **The invariant, not the case.** Whatever the selection, every iOS simulator a reload would push to
   * is either a visible device or has a row, i.e. no future edit can re-create an iOS target the user
   * cannot see and switch off.
   */
  @Test fun `every iOS target a reload would push to is visible or has a row`() {
    val visible = listOf(android, sim(simB))
    val selections = listOf(
      listOf(android, sim(simA), sim(simB)),
      listOf(sim(simA)),
      listOf(" ${sim(simA)} ", DESKTOP_DEVICE_SERIAL),
      listOf(sim(simA), sim(simA), sim(simB)),
      listOf(android),
      emptyList(),
    )
    for (selection in selections) {
      val reconciled = reconcileDeviceSelection(selection, selection, visible)
      val shown = popupRowSerials(reconciled, visible).mapNotNull { iosPseudoUdidOrNull(it) }.toSet()
      for (udid in planReloadTargets(reconciled).iosUdids) {
        assertTrue("selection=$selection would push to $udid with no row to un-tick it", udid in shown)
      }
    }
  }

  // ─────────────────────── the user's round trip ───────────────────────

  @Test fun `the user's session — both simulators removed without booting either`() {
    val persisted = listOf(android, sim(simA), sim(simB))
    val visible = listOf(android) // only the Android device is connected

    // 1. the refresh: the iOS entries survive (they must; the user may boot them in five minutes)…
    val reconciled = reconcileDeviceSelection(emptySet(), persisted, visible)
    assertEquals(setOf(android, sim(simA), sim(simB)), reconciled)

    // 2. …and they are rows, so the popup can be used without booting anything.
    val rows = popupRowSerials(reconciled, visible)
    assertEquals(listOf(android, sim(simA), sim(simB)), rows)

    // 3. the user un-ticks both iOS rows and closes the popup.
    val afterPopup = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = reconciled,
      visibleSerials = rows,
    )
    assertEquals(setOf(android), afterPopup)

    // 4. the acceptance bar: HotSwan does not consider iOS at all any more.
    val plan = planReloadTargets(afterPopup)
    assertFalse("no iOS leg", plan.includeIos)
    assertEquals(emptyList<String>(), plan.iosUdids)
    assertTrue("…and the Android device the user IS working on still reloads", plan.includeAndroid)
    assertFalse("no iOS pre-warm to steal the Gradle daemon", shouldPrewarmIos(plan.includeIos, false, ReloadState.WATCHING))
  }

  @Test fun `the removal survives the next 3s refresh (it does not oscillate back)`() {
    val afterPopup = applyDeviceSelectionChoice(
      checkedSerials = listOf(android),
      previousSelection = setOf(android, sim(simA), sim(simB)),
      visibleSerials = listOf(android, sim(simA), sim(simB)),
    )
    // The popup persists immediately, so the next reconcile reads the same set from both sides.
    val afterRefresh = reconcileDeviceSelection(afterPopup, afterPopup.toList(), listOf(android))
    assertEquals(afterPopup, afterRefresh)
    assertTrue(offlineSelectedTargets(afterRefresh, listOf(android)).isEmpty())
  }

  @Test fun `closing the popup without touching anything removes nothing`() {
    val selection = setOf(android, sim(simA))
    val rows = popupRowSerials(selection, listOf(android))
    assertEquals(
      selection,
      applyDeviceSelectionChoice(checkedSerials = rows, previousSelection = selection, visibleSerials = rows),
    )
  }

  @Test fun `a simulator the user KEEPS selected still joins the reload when it boots later`() {
    // The mid-session boot must not be a casualty of making the row removable: the 2.5s connection poll
    // attaches the log tail and pre-warm on its own once the simulator appears.
    val kept = setOf(android, sim(simA))
    val whileShutDown = reconcileDeviceSelection(kept, kept.toList(), listOf(android))
    assertEquals(kept, whileShutDown)
    assertTrue("the row says 'not booted', and that is all it says", planReloadTargets(whileShutDown).includeIos)

    val afterBoot = reconcileDeviceSelection(whileShutDown, kept.toList(), listOf(android, sim(simA)))
    assertEquals(kept, afterBoot)
    assertTrue("no synthetic row once it is really there", offlineSelectedTargets(afterBoot, listOf(android, sim(simA))).isEmpty())
    assertEquals(listOf(simA), planReloadTargets(afterBoot).iosUdids)
  }

  @Test fun `un-ticking the last iOS row leaves no iOS target at all`() {
    val afterPopup = applyDeviceSelectionChoice(
      checkedSerials = emptyList(),
      previousSelection = setOf(sim(simA)),
      visibleSerials = listOf(sim(simA)),
    )
    assertEquals(emptySet<String>(), afterPopup)
    assertFalse("nothing left for a save to consider on iOS", planReloadTargets(afterPopup).includeIos)
    // The now-empty selection keeps its legacy meaning ("Android, auto-detect"), which this does not
    // touch; pinned so removing the row can never be read as removing the Android leg too.
    assertTrue(planReloadTargets(afterPopup).includeAndroid)
  }

  // ─────────────────────── the wiring, not the function ───────────────────────

  /**
   * A row-builder the popup does not call is a false green. The popup is Swing and cannot be
   * constructed here, so its body is read off disk: it must derive its rows from [offlineSelectedTargets]
   * over exactly the two inputs this test feeds it, and no hand-rolled Desktop-only row may live
   * alongside.
   */
  @Test fun `the popup's rows come from offlineSelectedTargets`() {
    val body = memberBody("private fun showDeviceSelectionPopup()")
    assertTrue(
      "the popup no longer asks offlineSelectedTargets what to show: $body",
      body.contains("offlineSelectedTargets(selectedDeviceSerials, knownDevices.map { it.serial })"),
    )
    assertTrue(
      "the rows must be knownDevices PLUS the offline ones",
      body.contains("knownDevices + offline.map { DeviceInfo(it.serial, it.rowLabel) }"),
    )
    assertFalse(
      "a hand-rolled Desktop-only row came back — that asymmetry IS the bug",
      body.contains("DeviceInfo(DESKTOP_DEVICE_SERIAL"),
    )
  }

  @Test fun `every row the popup shows is a checkbox, and un-ticking one wins over the carry-over`() {
    val body = memberBody("private fun showDeviceSelectionPopup()")
    assertTrue("one checkbox per row", body.contains("val checkboxes = devices.map { device ->"))
    assertTrue(
      "the popup must tell applyDeviceSelectionChoice which serials it SHOWED — passing knownDevices " +
        "here would make the carry-over resurrect the row the user just un-ticked",
      body.contains("visibleSerials = devices.map { it.serial }"),
    )
    assertTrue(
      "the tooltip pinned above must actually reach the checkbox — the state has to be readable ON the row",
      body.contains("toolTipText = offlineTips[device.serial]"),
    )
  }

  @Test fun `the chip row is built from the same decision, so it cannot claim fewer targets`() {
    val body = memberBody("private fun updateDeviceChips()")
    assertTrue(
      body.contains("offlineSelectedTargets(selectedDeviceSerials, knownDevices.map { it.serial })"),
    )
    assertTrue("dimmed exactly for the unreachable ones", body.contains("dimmed = device.serial in offlineTips"))
    assertTrue("…and the chip explains itself on hover", body.contains("tooltip = offlineTips[device.serial]"))
    assertFalse("the Desktop-only special case must be gone here too", body.contains("val desktopOffline ="))
  }

  @Test fun `the tool window has no other source of device rows`() {
    val source = toolWindowSource()
    assertEquals(
      "both surfaces must derive rows from the one decision — a third, hand-rolled row source is how " +
        "the legs drifted apart in the first place",
      2,
      Regex(Regex.escape("offlineSelectedTargets(selectedDeviceSerials, knownDevices.map { it.serial })"))
        .findAll(source).count(),
    )
  }

  private fun toolWindowSource(): String {
    val file = sequenceOf(
      "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanToolWindow.kt",
      "src/main/kotlin/com/skydoves/compose/hotswan/HotSwanToolWindow.kt",
    ).map { java.io.File(it) }.firstOrNull { it.isFile }
    // Guard the guard: a scan that read nothing must fail loudly, not pass vacuously.
    requireNotNull(file) { "HotSwanToolWindow.kt not found from ${java.io.File(".").absolutePath}" }
    return file.readText()
  }

  /** The brace-balanced body of [signature] in the tool window, so a pin names the method, not the file. */
  private fun memberBody(signature: String): String {
    val source = toolWindowSource()
    val start = source.indexOf(signature)
    assertTrue("$signature no longer exists — this pin is stale, not passing", start >= 0)
    var i = source.indexOf('{', start)
    assertTrue("no body found for $signature", i >= 0)
    var depth = 0
    while (i < source.length) {
      if (source[i] == '{') depth++
      if (source[i] == '}' && --depth == 0) return source.substring(start, i + 1)
      i++
    }
    throw AssertionError("unbalanced braces after $signature")
  }

  @Test fun `the body reader really reads a body (guarding the guard)`() {
    val body = memberBody("private fun updateDeviceChips()")
    assertNotNull(body)
    assertTrue("a truncated read would make every wiring pin above vacuous", body.length > 400)
    assertTrue(body.trimEnd().endsWith("}"))
    assertFalse("it must stop at this member, not swallow the next one", body.contains("private fun createDeviceChip"))
  }
}
