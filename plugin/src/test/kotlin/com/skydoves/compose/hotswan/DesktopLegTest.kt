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
 * The desktop-leg preflight and honest skip ([decideDesktopLeg]), and app liveness with a desktop leg
 * ([decideAppLiveness]).
 *
 * The desktop leg must close two silent-stale holes without adding a false red:
 *  (a) simultaneous mode with every desktop module dropped must not stay `ok=true` behind a
 *      parenthetical;
 *  (b) an empty `desktopModuleGradlePaths` (HotReloadAction with no active editor file) produces no
 *      tasks and no dropped modules, and must still warn;
 *  (c) a user who selects Desktop and then closes the app must not see a red on every save: nothing
 *      is stale when nothing is running, which is what the reachability probe decides.
 *
 * Liveness must not read WATCHING just because the desktop server answered while the selected
 * Android device's app is dead, or the tool window shows WATCHING while every save fails.
 *
 * `DesktopLegDecision.affectsOk` may be `true` only for a desktop-only plan: applied to a mixed
 * reload it would turn a genuine Android success into a red "failed" every time the user saved an
 * Android-only file (`:app/MainActivity.kt` has no `jvm()` target, so the desktop module is dropped).
 * Mixed plans therefore assert `affectsOk == false` plus a still-loud log line, and the desktop-only
 * variants carry the red. See `DesktopFalseRedTest` for the full matrix.
 */
class DesktopLegTest {

  private val androidOnly = ReloadPlan(includeAndroid = true, includeDesktop = false)
  private val desktopOnly = ReloadPlan(includeAndroid = false, includeDesktop = true)
  private val both = ReloadPlan(includeAndroid = true, includeDesktop = true)

  // ── decideDesktopLeg ──────────────────────────────────────────────────────────────────────────

  @Test fun `desktop not selected — nothing to decide, nothing to say`() {
    val d = decideDesktopLeg(androidOnly, desktopTaskCount = 0, droppedModules = emptyList(), serverReachable = false)
    assertFalse(d.emitTasks)
    assertEquals("", d.note)
    assertEquals("", d.logLine)
    assertFalse(d.affectsOk)
  }

  @Test fun `a live desktop app with a resolved task runs clean and silent`() {
    val d = decideDesktopLeg(both, desktopTaskCount = 1, droppedModules = emptyList(), serverReachable = true)
    assertTrue(d.emitTasks)
    assertEquals("", d.note)
    assertFalse(d.affectsOk)
  }

  @Test fun `(a) a RUNNING desktop app with every module dropped must NOT be reported green`() {
    // A desktop-only plan carries the red; the module is not provably Android-only, so the stale
    // warning wording stays.
    val d = decideDesktopLeg(
      desktopOnly,
      desktopTaskCount = 0,
      droppedModules = listOf(":feature:home"),
      serverReachable = true,
    )
    assertFalse(d.emitTasks)
    assertTrue("the desktop app is live and stale — this cannot stay a green reload", d.affectsOk)
    assertTrue(d.note.contains("RUNNING"))
    assertTrue(d.note.contains(":feature:home"))
    assertTrue("a stale desktop must be shouted about, not whispered", d.logLine.startsWith("WARNING"))
  }

  @Test fun `(b) NO desktop module resolved at all still warns — the loudest silent-stale case`() {
    // HotReloadAction with no active editor file: desktopTasks and droppedModules are both empty, and
    // the reload must not report green while the desktop window goes stale.
    val d = decideDesktopLeg(desktopOnly, desktopTaskCount = 0, droppedModules = emptyList(), serverReachable = true)
    assertFalse(d.emitTasks)
    assertTrue(d.affectsOk)
    assertTrue(d.note.contains("no desktop module resolved"))
    assertTrue(d.logLine.startsWith("WARNING"))

    // …and in a mixed reload the same situation must not invert the (real) Android success: the
    // warning is still emitted, loudly, but `ok` is left alone.
    val mixed = decideDesktopLeg(both, desktopTaskCount = 0, droppedModules = emptyList(), serverReachable = true)
    assertFalse("an Android leg that applied classes must never be flipped to failed", mixed.affectsOk)
    assertTrue(mixed.note.contains("no desktop module resolved"))
    assertTrue("the staleness is still surfaced — loudly", mixed.logLine.startsWith("WARNING"))
  }

  @Test fun `(c) NO desktop app running — skip the leg INFORMATIONALLY, never red`() {
    val d = decideDesktopLeg(both, desktopTaskCount = 1, droppedModules = emptyList(), serverReachable = false)
    assertFalse("pushing to a server that isn't there just fails the whole invocation", d.emitTasks)
    assertFalse("a closed desktop app must not paint every save red", d.affectsOk)
    assertTrue(d.note.contains("no desktop app is running"))
    assertTrue(d.note.contains(DESKTOP_INTERPRETER_PORT.toString()))
    assertFalse("informational, not a warning", d.logLine.startsWith("WARNING"))
  }

  @Test fun `(c) nothing answering also names an app built without HotSwan, and the restart that fixes it`() {
    // The Gradle plugin instruments the JVM target only in a build that runs the app on its own, so a
    // running app started by `./gradlew build run` answers nothing too.
    val d = decideDesktopLeg(both, desktopTaskCount = 1, droppedModules = emptyList(), serverReachable = false)
    assertTrue(d.note, d.note.contains("built without HotSwan"))
    assertTrue(d.logLine, d.logLine.contains("built without HotSwan"))
    assertTrue(d.logLine, d.logLine.contains("`./gradlew build run`"))
    assertTrue(d.logLine, d.logLine.contains("Restart the desktop app with Run in the IDE or `./gradlew run` on its own"))
    assertFalse("the old claim was wrong for that app: ${d.logLine}", d.logLine.contains("nothing there can be stale"))
    assertFalse("new text carries no em dash past the head", d.logLine.substringAfter("SKIPPED \u2014 ").contains("\u2014"))
    assertFalse("never painted red by the log colour rule", classifyLogColor(d.logLine) == LogColor.ERROR)
  }

  @Test fun `(c) beats (a) - nothing can be stale when nothing is running`() {
    val d = decideDesktopLeg(desktopOnly, desktopTaskCount = 0, droppedModules = listOf(":shared"), serverReachable = false)
    assertFalse(d.emitTasks)
    assertFalse(d.affectsOk)
    assertTrue(d.note.contains("no desktop app is running"))
  }

  @Test fun `a partially-dropped module still runs the resolved task and only warns`() {
    // `:app:androidApp` (android-only) legitimately has no jvm() target while `:app:shared` does:
    // the desktop leg did reload, so this must not fail the reload.
    val d = decideDesktopLeg(
      both,
      desktopTaskCount = 1,
      droppedModules = listOf(":app:androidApp"),
      serverReachable = true,
    )
    assertTrue(d.emitTasks)
    assertFalse("one legitimately android-only module must not turn a real reload red", d.affectsOk)
    assertTrue(d.note.contains(":app:androidApp"))
  }

  // ── decideAppLiveness ─────────────────────────────────────────────────────────────────────────

  @Test fun `desktop-only — liveness IS the desktop server probe`() {
    val up = decideAppLiveness(desktopOnly, desktopReachable = true, androidRunningSerial = null)
    assertTrue(up.running)
    assertEquals(DESKTOP_DEVICE_SERIAL, up.serial)
    assertEquals("", up.deadLeg)

    val down = decideAppLiveness(desktopOnly, desktopReachable = false, androidRunningSerial = null)
    assertFalse(down.running)
    assertEquals("", down.serial)
    assertEquals("desktop", down.deadLeg)
  }

  @Test fun `desktop up but the selected android app is DEAD is not WATCHING`() {
    val d = decideAppLiveness(both, desktopReachable = true, androidRunningSerial = null)
    assertFalse("a live desktop alone must not read as running, or every save fails on the android leg", d.running)
    assertEquals("", d.serial)
    assertEquals("android", d.deadLeg)
  }

  @Test fun `both legs up — the serial names the android device, not the desktop pseudo-device`() {
    val d = decideAppLiveness(both, desktopReachable = true, androidRunningSerial = "emulator-5554")
    assertTrue(d.running)
    assertEquals("emulator-5554", d.serial)
    assertEquals("", d.deadLeg)
  }

  @Test fun `android up, desktop down — still WATCHING (the desktop leg is skipped benignly) but named`() {
    val d = decideAppLiveness(both, desktopReachable = false, androidRunningSerial = "R5CT1234")
    assertTrue("the android reload keeps working, so the indicator must stay green", d.running)
    assertEquals("R5CT1234", d.serial)
    assertEquals("desktop", d.deadLeg)
  }

  @Test fun `both legs dead names both`() {
    assertEquals("android+desktop", decideAppLiveness(both, false, null).deadLeg)
  }

  @Test fun `android-only liveness follows the android app alone`() {
    val up = decideAppLiveness(androidOnly, desktopReachable = false, androidRunningSerial = "emulator-5554")
    assertTrue(up.running)
    assertEquals("emulator-5554", up.serial)
    assertEquals("", up.deadLeg)

    val down = decideAppLiveness(androidOnly, desktopReachable = false, androidRunningSerial = null)
    assertFalse(down.running)
    assertEquals("", down.serial)
    assertEquals("android", down.deadLeg)
  }
}
