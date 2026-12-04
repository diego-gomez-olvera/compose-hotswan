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
import java.io.File

/**
 * A save aimed at a simulator whose app is closed is refused before any Gradle runs, with the remedy, instead of after
 * the build with an unrelated error about the debugger.
 */
class IosAppLivenessTest {

  private val bundle = "com.example.app"

  // `launchctl list` output captured on a simulator (the evidence files below hold the same captures).
  private val running = "PID\tStatus\tLabel\n" +
    "74632\t0\tUIKitApplication:com.example.app[e4ee][rb-legacy]\n" +
    "74615\t0\tUIKitApplication:com.apple.Spotlight[5670][rb-legacy]\n"
  private val terminated = "PID\tStatus\tLabel\n" +
    "74615\t0\tUIKitApplication:com.apple.Spotlight[5670][rb-legacy]\n" +
    "74608\t0\tUIKitApplication:com.apple.chrono.WidgetRenderer-Default[a51f][rb-legacy]\n"

  @Test fun `the simulator's own listing reads running and closed correctly`() {
    assertTrue(iosLaunchctlListsRunningApp(running, bundle))
    assertFalse(iosLaunchctlListsRunningApp(terminated, bundle))
  }

  @Test fun `a lookalike id, a job without a pid, a header and a blank id are all not running`() {
    val lookalike = "74632\t0\tUIKitApplication:com.example.app2[e4ee][rb-legacy]\n"
    assertFalse(iosLaunchctlListsRunningApp(lookalike, bundle))
    assertFalse(iosLaunchctlListsRunningApp("-\t0\tUIKitApplication:com.example.app[e4ee][rb-legacy]\n", bundle))
    assertFalse(iosLaunchctlListsRunningApp("PID\tStatus\tLabel\n", bundle))
    assertFalse(iosLaunchctlListsRunningApp(running, ""))
  }

  @Test fun `the evidence files are what the fixture above says they are`() {
    val dir = evidenceDir()
    assertTrue(iosLaunchctlListsRunningApp(File(dir, "launchctl-1-running.txt").readText(), bundle))
    assertFalse(iosLaunchctlListsRunningApp(File(dir, "launchctl-2-terminated.txt").readText(), bundle))
    assertFalse(iosLaunchctlListsRunningApp(File(dir, "launchctl-0-booted.txt").readText(), bundle))
  }

  private val plan = ReloadPlan(includeAndroid = false, includeDesktop = false, includeIos = true, iosUdids = listOf("SIM-A"))

  @Test fun `a closed app on every booted target withholds the leg as stale, with the remedy`() {
    val d = decideIosLeg(plan, iosTaskCount = 1, bootedUdids = listOf("SIM-A"), appNotRunning = listOf("SIM-A"))
    assertFalse(d.emitTasks)
    assertTrue("the next launch runs the installed build, without this edit", d.targetStale)
    assertTrue(d.logLine, d.logLine.contains("not running on SIM-A") && d.logLine.contains("Launch it, then save again"))
  }

  @Test fun `one live target of two keeps the leg, and a closed app on a shut-down simulator changes nothing`() {
    val two = plan.copy(iosUdids = listOf("SIM-A", "SIM-B"))
    assertTrue(decideIosLeg(two, 1, bootedUdids = listOf("SIM-A", "SIM-B"), appNotRunning = listOf("SIM-A")).emitTasks)
    val notBooted = decideIosLeg(plan, 1, bootedUdids = emptyList(), appNotRunning = listOf("SIM-A"))
    assertFalse(notBooted.emitTasks)
    assertFalse("a shut-down simulator shows nothing, so it stays benign", notBooted.targetStale)
  }

  @Test fun `the reason says what happened and what to do`() {
    assertEquals(
      "the iOS app is not running on SIM-A (its process is not in `launchctl list`), so nothing was reloaded. " +
        "Launch it, then save again: that save carries this edit too.",
      iosAppNotRunningReason("SIM-A"),
    )
  }

  @Test fun `the kill switch restores the Gradle-first path`() {
    val key = "hotswan.ios.appLiveness"
    val before = System.getProperty(key)
    try {
      assertTrue(iosAppLivenessEnabled())
      System.setProperty(key, "false")
      assertFalse(iosAppLivenessEnabled())
    } finally {
      if (before == null) System.clearProperty(key) else System.setProperty(key, before)
    }
  }

  @Test fun `the reload flow asks before any Gradle and refuses a pure-iOS save to a closed app`() {
    val src = File(repoRoot(), "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    val asked = src.indexOf("plan.iosUdids.filter { it in iosBooted && iosAppNotRunning(it, iosBundleIdFor(it, settings.iosBundleId)) }")
    val decided = src.indexOf("val iosLegDecision = decideIosLeg(plan, iosTasks.size, iosBooted, iosAppNotRunning)")
    // The first Gradle invocation is the resident attempt when one runs, then phase 1.
    val residentGradle = src.indexOf("val attempt = invokeGradleHotReload(")
    val phase1Gradle = src.indexOf("val firstResult = residentResult ?: invokeGradleHotReload(")
    assertTrue("both Gradle sites exist: $residentGradle $phase1Gradle", residentGradle > 0 && phase1Gradle > residentGradle)
    val firstGradle = residentGradle
    assertTrue("asked, then decided, then Gradle", asked in 1 until decided && decided < firstGradle)
    // The guard and the refusal together: a pin on the refusal alone would survive its guard being turned off.
    val guard = src.indexOf("if (plan.includeIos && iosAppNotRunning.isNotEmpty() && !iosLegDecision.emitTasks) {")
    val refusal = src.indexOf("false, 0, iosAppNotRunningReason(iosAppNotRunning.joinToString(\", \")),")
    assertTrue("the pure-iOS refusal is guarded by the closed-app decision", guard > 0 && refusal in guard until guard + 200)
    assertTrue("…and comes before any Gradle", refusal < firstGradle)
  }

  private fun repoRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      if (File(dir, "settings.gradle.kts").isFile && File(dir, "plugin").isDirectory) return dir
      dir = dir.parentFile
    }
    throw AssertionError("repo root not found from user.dir=${System.getProperty("user.dir")}")
  }

  private fun evidenceDir() = File(repoRoot(), "plugin/src/test/fixtures/ios-app-liveness")
}
