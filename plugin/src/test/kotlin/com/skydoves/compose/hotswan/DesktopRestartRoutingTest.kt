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
 * **A `RESTART_REQUIRED` must be attributed to the leg that demanded it, and only an Android-attributed
 * one may touch adb.**
 *
 * `performAppRestart` is pure adb: `am force-stop <pkg>` + a LAUNCHER `monkey` relaunch of the configured
 * **Android** package. Both `RESTART_REQUIRED` emission points (`HotReloadTask`'s build-time marker gate
 * and its server reply) are platform-neutral, so the desktop leg produces the identical text. Routing on
 * `androidLegRan` alone breaks in both directions:
 *
 *  - **Direction A (destructive):** desktop leg latches the restart, Android leg applied 12 classes ⇒
 *    the Android app would be force-stopped and relaunched (state lost, applied classes discarded) for a
 *    signal that came from the other runtime.
 *  - **Direction B (dropped):** under `--continue` two `hotReload:` failure lines coexist in one stdout
 *    and [resolveGradleFailureReason] takes the leftmost match, so with `org.gradle.parallel=true` a
 *    genuinely needed Android restart would be silently dropped whenever the desktop leg's ordinary
 *    failure happened to print first.
 *
 * Attribution runs per failure block ([failureBlocksByTask] + [legForFailedTask]).
 */
class DesktopRestartRoutingTest {

  // The stable text channel HotReloadTask throws; [isRestartRequiredMessage] keys on it.
  private val androidRestartLine =
    "hotReload: server replied RESTART_REQUIRED — relaunch the app (an existing class changed " +
      "superclass) reason: com.x.HomeViewModel superclass changed"
  private val desktopRestartLine =
    "hotReload: server replied RESTART_REQUIRED — relaunch the app (an existing class changed " +
      "superclass) reason: com.x.DesktopMainKt interface removed"
  private val desktopConnectFailure =
    "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8621 — is the desktop app running?"

  private val androidTask = ":app:androidApp:hotReloadDebug"
  private val desktopTask = ":app:shared:hotswanReloadDesktopMain"

  /** One Gradle failure block, exactly the shape `--continue` prints per failed task. */
  private fun block(task: String, cause: String): String = """
    * What went wrong:
    Execution failed for task '$task'.
    > $cause

    * Try:
    > Run with --stacktrace option to get the stack trace.
  """.trimIndent()

  private fun route(output: String, android: Boolean, desktop: Boolean): RestartRouting =
    // `failureText` is derived exactly as the caller derives it, so the leftmost-match confound of
    // Direction B is reproduced rather than assumed away.
    routeRestartRequired(resolveGradleFailureReason(output, 1), output, android, desktop)

  // ── the routing itself ────────────────────────────────────────────────────────────────────────

  @Test fun `an android leg restarts the app via adb (unchanged behaviour)`() {
    val routing = route(block(androidTask, androidRestartLine), android = true, desktop = false)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertEquals("com.x.HomeViewModel superclass changed", routing.reason)
    assertFalse(routing.desktopNeedsManualRestart)
  }

  @Test fun `a DESKTOP-ONLY reload must never touch adb`() {
    val routing = route(block(desktopTask, desktopRestartLine), android = false, desktop = true)
    assertEquals(
      "adb would force-stop an unrelated Android app that is not part of this reload",
      RestartAction.ASK_USER_TO_RESTART_DESKTOP,
      routing.action,
    )
    assertEquals("com.x.DesktopMainKt interface removed", routing.reason)
  }

  @Test fun `DIRECTION A — a DESKTOP-demanded restart in a MIXED reload must NOT force-stop android`() {
    // The Android leg applied 12 classes and never failed; only the desktop leg demanded a restart.
    // Answering RESTART_ANDROID_APP here would force-stop the user's Android app and throw away the
    // classes that had just applied.
    val output = """
      ${HotReloadOutcomeMarkers.APPLIED}12
      FAILURE: Build completed with 1 failure.

      ${block(desktopTask, desktopRestartLine)}
    """.trimIndent()
    val routing = route(output, android = true, desktop = true)
    assertEquals(
      "the restart was demanded by the DESKTOP runtime — adb must stay out of it",
      RestartAction.ASK_USER_TO_RESTART_DESKTOP,
      routing.action,
    )
    assertEquals("com.x.DesktopMainKt interface removed", routing.reason)
    val result = buildRestartResult(routing.reason, routing.action, routing.desktopNeedsManualRestart)
    assertTrue(result.message.contains("restart the Desktop app manually"))
    assertFalse("it must not claim an adb relaunch happened", result.message.contains("app relaunched"))
    assertTrue("and it must say the android app was left alone", result.message.contains("NOT force-stopped"))
  }

  @Test fun `DIRECTION B — a genuinely needed ANDROID restart survives a desktop failure printed FIRST`() {
    // `--continue` + `org.gradle.parallel=true`: the desktop leg's ordinary failure lands in the output
    // before the Android leg's RESTART_REQUIRED, so `resolveGradleFailureReason`'s leftmost match is the
    // desktop connect failure, and a router reading only that would conclude "not a restart at all".
    val output = """
      FAILURE: Build completed with 2 failures.

      ${block(desktopTask, desktopConnectFailure)}
      ==============================================================================

      ${block(androidTask, androidRestartLine)}
    """.trimIndent()
    assertFalse(
      "the confound this test exists for: the leftmost failure is NOT the restart one",
      isRestartRequiredMessage(resolveGradleFailureReason(output, 1)),
    )
    val routing = route(output, android = true, desktop = true)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertEquals(
      "the reason must come from the ANDROID block, not from whatever printed first",
      "com.x.HomeViewModel superclass changed",
      routing.reason,
    )
  }

  @Test fun `BOTH legs demanding a restart restarts android and says the desktop needs a manual one`() {
    val output = block(androidTask, androidRestartLine) + "\n" + block(desktopTask, desktopRestartLine)
    val routing = route(output, android = true, desktop = true)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertTrue(routing.desktopNeedsManualRestart)
    val result = buildRestartResult(routing.reason, routing.action, routing.desktopNeedsManualRestart)
    assertTrue(result.message.contains("restart it manually too"))
  }

  @Test fun `an android-only restart inside a MIXED reload does not invent a desktop instruction`() {
    // Keyed on `multiLeg`, that sentence would tell the user to restart a desktop app whose leg had
    // reported no problem at all.
    val output = "${HotReloadOutcomeMarkers.APPLIED}3\n" + block(androidTask, androidRestartLine)
    val routing = route(output, android = true, desktop = true)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertFalse("the desktop leg never demanded a restart", routing.desktopNeedsManualRestart)
    val result = buildRestartResult(routing.reason, routing.action, routing.desktopNeedsManualRestart)
    assertEquals("restart required — app relaunched (reason: com.x.HomeViewModel superclass changed)", result.message)
  }

  @Test fun `an ordinary failure is NOT a restart`() {
    val output = block(desktopTask, desktopConnectFailure)
    assertEquals(RestartAction.NONE, route(output, android = true, desktop = true).action)
    assertEquals(
      RestartAction.NONE,
      routeRestartRequired(null, "", androidLegRan = true, desktopLegRan = true).action,
    )
    assertEquals(
      RestartAction.NONE,
      routeRestartRequired("", "", androidLegRan = true, desktopLegRan = false).action,
    )
  }

  @Test fun `a reload that ran no leg never claims a restart`() {
    val routing = route(block(androidTask, androidRestartLine), android = false, desktop = false)
    assertEquals(RestartAction.NONE, routing.action)
  }

  @Test fun `a block-less RESTART_REQUIRED falls back to restarting the leg that ran`() {
    // Defensive: every real Gradle failure prints `Execution failed for task …`, even under `-q`. If one
    // ever doesn't, the text channel must still restart the leg that ran (never nothing).
    val routing = routeRestartRequired(androidRestartLine, androidRestartLine, true, false)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertEquals("com.x.HomeViewModel superclass changed", routing.reason)
  }

  // ── the leg-attribution primitives ────────────────────────────────────────────────────────────

  @Test fun `task names map to their reload leg`() {
    assertEquals(ReloadLeg.ANDROID, legForFailedTask(":app:hotReloadDebug"))
    assertEquals(ReloadLeg.ANDROID, legForFailedTask(":app:androidApp:hotReloadDemoDebug"))
    assertEquals(ReloadLeg.ANDROID, legForFailedTask(":lib:hotReloadMain"))
    assertEquals(ReloadLeg.DESKTOP, legForFailedTask(":app:shared:hotswanReloadDesktopMain"))
    assertEquals(ReloadLeg.DESKTOP, legForFailedTask(":desktopApp:hotswanReloadMain"))
    // `hotswanReload…` is namespaced precisely so it is not read as the android `hotReload…`.
    assertEquals(ReloadLeg.UNKNOWN, legForFailedTask(":app:compileDebugKotlin"))
    assertEquals(ReloadLeg.UNKNOWN, legForFailedTask(":app:verifyDebugComposableSiblingShape"))
  }

  /**
   * **The iOS branch.** The iOS reload tasks live in the same `hotswanReload…` namespace as the desktop
   * leg, so without the dedicated branch they would be attributed to Desktop and route a KN failure into
   * the "restart your desktop app" path. They are UNKNOWN on purpose: a warm restart absorbs a schema
   * change, so the iOS leg never legitimately demands a restart of anything.
   */
  @Test fun `iOS reload tasks are UNKNOWN — never the desktop leg, never the android leg`() {
    assertEquals(ReloadLeg.UNKNOWN, legForFailedTask(":shared:hotswanReloadIosSimulatorArm64"))
    assertEquals(ReloadLeg.UNKNOWN, legForFailedTask(":app:shared:hotswanReloadIosSimulatorArm64Fast"))
    assertTrue(isIosReloadTaskPath(":shared:hotswanReloadIosSimulatorArm64"))
    assertTrue(isIosReloadTaskPath(":app:shared:hotswanReloadIosSimulatorArm64Fast"))
    // Ordinary iOS build tasks are not the reload leg: their failure is an ordinary build failure.
    assertFalse(isIosReloadTaskPath(":shared:compileKotlinIosSimulatorArm64"))
    assertFalse(isIosReloadTaskPath(":shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64"))
    assertFalse(isIosReloadTaskPath(":app:shared:hotswanReloadDesktopMain"))
  }

  // ── the iOS dimension of the un-attributed restart ─────────────────────────────────────────────

  private val iosTask = ":shared:hotswanReloadIosSimulatorArm64"

  @Test fun `an un-attributed restart in an iOS-inclusive session must NOT force-stop the android app`() {
    // The destructive misroute: an iOS task's restart-shaped block is UNKNOWN by design, so it falls into
    // the un-attributed branch, where `androidLegRan` alone must not reach adb: that would force-stop the
    // Android app (state gone, applied classes gone) for a signal that may have come from the simulator,
    // which is Direction A again.
    val output = block(iosTask, androidRestartLine)
    val routing = routeRestartRequired(
      resolveIosGradleFailureReason(output, 1), output,
      androidLegRan = true, desktopLegRan = false, iosLegRan = true,
    )
    assertEquals(RestartAction.ASK_USER_TO_RESTART_UNATTRIBUTED, routing.action)
    assertTrue("the demand itself is never dropped", routing.reason.isNotEmpty())
  }

  @Test fun `an ANDROID-ATTRIBUTED restart still restarts, even with an iOS leg co-running`() {
    // The counterweight: attribution is proof, so a co-running iOS leg must not suppress a genuinely
    // needed Android relaunch (that would be Direction B again).
    val output = block(androidTask, androidRestartLine) + "\n" + block(iosTask, "hotswan-ios: something else")
    val routing = routeRestartRequired(
      resolveGradleFailureReason(output, 1), output,
      androidLegRan = true, desktopLegRan = false, iosLegRan = true,
    )
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
    assertEquals("com.x.HomeViewModel superclass changed", routing.reason)
  }

  @Test fun `a DESKTOP-attributed restart is unaffected by a co-running iOS leg`() {
    val output = block(desktopTask, desktopRestartLine)
    val routing = routeRestartRequired(
      resolveGradleFailureReason(output, 1), output,
      androidLegRan = true, desktopLegRan = true, iosLegRan = true,
    )
    assertEquals(RestartAction.ASK_USER_TO_RESTART_DESKTOP, routing.action)
  }

  @Test fun `WITHOUT an iOS leg the un-attributed routing restarts the android app`() {
    val routing = routeRestartRequired(androidRestartLine, androidRestartLine, true, false, iosLegRan = false)
    assertEquals(RestartAction.RESTART_ANDROID_APP, routing.action)
  }

  @Test fun `the un-attributed message says nothing was force-stopped and why`() {
    val result = buildRestartResult(
      "com.x.Foo superclass changed",
      RestartAction.ASK_USER_TO_RESTART_UNATTRIBUTED,
      desktopNeedsManualRestart = false,
    )
    assertFalse(result.ok)
    assertTrue(result.restartRequired)
    assertTrue(result.message.contains("Nothing was force-stopped"))
    assertTrue(result.message.contains("iOS simulator leg"))
    assertEquals("restart_required", ReloadOutcome.fromResult(result, fastPath = false).health)
  }

  @Test fun `failure blocks are split per failing task, keeping each cause with its own task`() {
    val output = block(androidTask, androidRestartLine) + "\n" + block(desktopTask, desktopConnectFailure)
    val blocks = failureBlocksByTask(output)
    assertEquals(listOf(androidTask, desktopTask), blocks.map { it.first })
    assertTrue(blocks[0].second.contains("RESTART_REQUIRED"))
    assertFalse("a cause must never leak into the other leg's block", blocks[1].second.contains("RESTART_REQUIRED"))
    assertTrue(blocks[1].second.contains("failed to talk"))
  }

  // ── the user-facing text ──────────────────────────────────────────────────────────────────────

  @Test fun `the single-leg android restart message is pinned word for word`() {
    val result = buildRestartResult(
      "com.x.Foo superclass changed",
      RestartAction.RESTART_ANDROID_APP,
      desktopNeedsManualRestart = false,
    )
    assertEquals(
      "restart required — app relaunched (reason: com.x.Foo superclass changed)",
      result.message,
    )
    assertFalse(result.ok)
    assertTrue(result.restartRequired)
    assertEquals("restart_required", ReloadOutcome.fromResult(result, fastPath = false).health)
  }

  @Test fun `a both-legs restart warns that the desktop app needs a manual one`() {
    val result = buildRestartResult("x", RestartAction.RESTART_ANDROID_APP, desktopNeedsManualRestart = true)
    assertTrue(result.message.startsWith("restart required — app relaunched"))
    assertTrue(result.message.contains("restart it manually"))
  }

  @Test fun `the desktop message asks the user to restart and says android was NOT force-stopped`() {
    val result = buildRestartResult(
      "com.x.Screen interface changed",
      RestartAction.ASK_USER_TO_RESTART_DESKTOP,
      desktopNeedsManualRestart = true,
    )
    assertTrue(result.message.contains("restart the Desktop app manually"))
    assertTrue(
      "a user must not think their phone app was restarted — and in a MIXED reload it is wrong to say " +
        "android 'is not part of this reload'",
      result.message.contains("NOT force-stopped"),
    )
    assertFalse("the message must not claim an adb relaunch happened", result.message.contains("app relaunched"))
    assertTrue(result.restartRequired)
    assertEquals("restart_required", ReloadOutcome.fromResult(result, fastPath = false).health)
  }
}
