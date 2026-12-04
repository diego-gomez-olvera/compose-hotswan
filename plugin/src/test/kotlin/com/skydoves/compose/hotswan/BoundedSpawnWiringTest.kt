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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The wiring half of the bounded spawn and cancel rules, proved against the source, because it is not
 * reachable from a unit test.**
 *
 * `BoundedCommandTest` and `ProcessCancelBoundTest` prove the two primitives behave. Nothing they assert
 * can tell whether the spawn sites and the two cancel entry points actually use them: every one of those
 * lives on an IntelliJ project service, and each is independently revertible to the defect with both of
 * those classes still green. A correct drain-then-wait pattern on the Gradle path does nothing for an
 * `xcrun` site that keeps the broken ordering next to it.
 *
 * Same source-scan idiom as `IdleAndPerSaveCostTest` / `ReloadVerdictWiringTest`; comments are stripped
 * first, so a KDoc quoting the defect form can neither satisfy nor trip a scan.
 */
class BoundedSpawnWiringTest {

  // ── every `xcrun` spawn goes through the bounded runner ────────────────────────────────────────

  /**
   * The one `xcrun` spawn that must not go through [runCommandBounded], with its argument.
   *
   * `IosDeviceLogTail` runs `xcrun simctl spawn <udid> log stream`, a deliberately long-lived tail, not
   * a query. It has no answer to wait for and no deadline to enforce: it is read by a generation-checked
   * daemon reader and destroyed by `stop()`. Bounding it would kill the device log 15 s into every
   * session. Every other `xcrun` in the plugin asks a question and waits for the answer, which is the
   * shape that must be bounded.
   */
  private val unboundedXcrunByDesign = setOf("IosDeviceLogTail.kt")

  @Test fun `no xcrun ProcessBuilder is started by hand anywhere in the plugin`() {
    // The defect is `ProcessBuilder("xcrun", …)…start()` followed by a read to EOF. Forbidding `.start()`
    // on an `xcrun` builder forbids the whole shape at the root: without a raw `Process` there is no
    // stream to read ahead of a wait, and no un-enforced deadline to declare.
    //
    // Scanned over the whole main source set, not a list of files that happen to have the defect today:
    // a new `xcrun` query in a new file is exactly the regression this exists for.
    val offenders = mutableListOf<String>()
    var spawnSites = 0
    for (file in pluginMainSources()) {
      if (file.name in unboundedXcrunByDesign) continue
      val src = normalize(stripComments(file.readText()))
      spawnSites += Regex("""ProcessBuilder\(\s*"xcrun"""").findAll(src).count()
      Regex("""ProcessBuilder\(\s*"xcrun".{0,240}?\.start\(\)""").findAll(src).forEach {
        offenders += "${file.name}: ${it.value.take(160)}"
      }
    }
    assertEquals(
      "an `xcrun` spawn is starting its own process again — it must be handed to `runCommandBounded`, " +
        "which drains on a daemon thread so the deadline is enforceable. See BoundedProcess.kt.",
      emptyList<String>(),
      offenders,
    )
    // …and the scan must not be vacuously green because the spawns moved somewhere it does not look.
    // The floor is 4: `simctl get_app_container` and `simctl listapps` are each one file-level spawn
    // that the other call sites delegate to, and those two are pinned by name in the test below.
    assertTrue("expected the plugin to still fork `xcrun`; found $spawnSites sites", spawnSites >= 4)
  }

  @Test fun `every simctl helper hands its builder to the bounded runner`() {
    // Members that spawn `xcrun` themselves: each must hand its builder to the bounded runner. The two
    // shared spawns are in this list because they are the ones that actually fork; pinning only their
    // callers would leave the forks themselves uncovered.
    val spawners = listOf(
      "HotReloadService.kt" to "internal fun simctlIosAppDataContainer(",
      "HotReloadService.kt" to "internal fun simctlIosListApps(",
      "HotReloadService.kt" to "private fun simulatorStatus(",
      "bridge/HttpBridgeServer.kt" to "private fun captureIosSimScreenshot(",
      // `/api/device-logs`' only fork. It is the one `xcrun` site written outside `IosDeviceLogTail.kt`
      // on purpose: that file is exempted above by name for its never-exiting `log stream`, and a
      // one-shot `log show` beside it would inherit an exemption written for the opposite shape, an
      // unbounded query on the bridge's HTTP executor.
      "bridge/DeviceLogs.kt" to "internal object BoundedDeviceLogRunner",
      "HotSwanService.kt" to "private fun armIosSimulatorEnvForLaterLaunches(",
      "HotSwanService.kt" to "private fun runIosRelaunch(",
      "HotSwanService.kt" to "private fun simctlBootIosSimulator(",
    )
    // …and the members that no longer fork at all: they must delegate to one of the two shared spawns,
    // which is how the bound reaches them. Asserted as strictly as the spawners, because a delegator
    // that quietly grows its own ProcessBuilder again is exactly the regression this file exists for.
    val delegators = listOf(
      "HotReloadService.kt" to "private fun resolveIosServerPort(",
      "HotReloadService.kt" to "private fun simctlListApps(",
      "bridge/HttpBridgeServer.kt" to "private fun simctlAppDataContainer(",
      "bridge/HttpBridgeServer.kt" to "private fun simctlListAppsForHealth(",
    )
    for ((file, signature) in delegators) {
      val body = memberBody(file, signature)
      assertTrue(
        "$signature must reach a BOUNDED spawn — either directly or through the shared pair",
        body.contains("simctlIosAppDataContainer(") || body.contains("simctlIosListApps("),
      )
      assertFalse("$signature must not fork `xcrun` on its own again", body.contains("ProcessBuilder("))
      assertFalse("$signature starts its own process", body.contains(".start()"))
      assertFalse("$signature touches a process stream by hand", body.contains(".inputStream"))
    }
    for ((file, signature) in spawners) {
      val body = memberBody(file, signature)
      assertTrue("$signature must go through runCommandBounded", body.contains("runCommandBounded("))
      assertFalse(
        "$signature starts its own process again — the deadline stops being enforceable the moment it does",
        body.contains(".start()"),
      )
      assertFalse(
        "$signature touches a process stream by hand; a read to EOF returns only when the child exits, " +
          "which is what made the declared timeout unreachable",
        body.contains(".inputStream"),
      )
    }
  }

  @Test fun `the shared adb-and-simctl fork in DeviceBridge is bounded too`() {
    // `listBootedSimulators` runs `xcrun simctl list devices booted` through `runCommand`, on the tool
    // window's 3s device poll. A wedge there would take the device list down for the session.
    val body = memberBody("device/DeviceBridge.kt", "private fun runCommand(")
    assertTrue(body.contains("runCommandBounded("))
    assertFalse("runCommand must not start its own process", body.contains(".start()"))
    assertFalse("runCommand must not read to EOF ahead of the wait", body.contains("readText()"))
  }

  @Test fun `the session-start env arming cannot wait without a deadline`() {
    val body = memberBody("HotSwanService.kt", "private fun armIosSimulatorEnvForLaterLaunches(")
    // `p.inputStream.readBytes(); p.waitFor()` is a bare, unbounded wait on every iOS session Start. A
    // bare `waitFor()` must never appear here.
    assertFalse(
      "a bare `waitFor()` with no timeout is back on the session-start path",
      Regex("""waitFor\(\s*\)""").containsMatchIn(body),
    )
  }

  // ── cancel reaches the child, and the wait can observe it ──────────────────────────────────────

  @Test fun `the Gradle wait is polled, not one blocking waitFor that a cancel cannot reach`() {
    val body = memberBody("HotReloadService.kt", "private fun invokeGradleHotReload(")
    assertTrue(
      "invokeGradleHotReload must poll its wait — a blocking `waitFor` is precisely what `Job.cancel()` " +
        "cannot interrupt",
      body.contains("awaitProcessOrCancel("),
    )
    assertFalse(
      "the blocking `process.waitFor(timeoutSec, …)` is back; the cancel would again be observed only " +
        "after the build finished on its own",
      body.contains("process.waitFor(timeoutSec"),
    )
    assertTrue(
      "the child must be registered, or `cancelActiveGradleInvocation` has nothing to aim at",
      body.contains("registerGradleProcess(process, sessionOwned = ReloadJobOfThread.onReloadThread())"),
    )
  }

  @Test fun `cancelCurrentReload kills the build BEFORE it re-arms the gate`() {
    val body = memberBody("HotSwanService.kt", "fun cancelCurrentReload(")
    val kill = body.indexOf("cancelActiveGradleInvocation()")
    // The re-arm drains the saves queued behind the cancelled reload too.
    val rearm = body.indexOf("returnToWatchingAndProcessDeferred(ReloadState.WATCHING)")
    assertNotEquals(
      "cancelCurrentReload must stop the Gradle build; `reloadJob?.cancel()` alone cannot touch a " +
        "blocking `process.waitFor`",
      -1,
      kill,
    )
    assertNotEquals(-1, rearm)
    assertTrue(
      "the gate is re-armed before the rival build is told to stop — that ordering is the door a real " +
        "user session went through (two Gradle builds, one incremental-compile cache)",
      kill < rearm,
    )
  }

  @Test fun `stop also stops the build the session was running`() {
    val body = memberBody("HotSwanService.kt", "fun stop(")
    assertTrue(
      "Stop must not leave a Kotlin/Native link running for minutes after the session it belonged to",
      body.contains("cancelActiveGradleInvocation()"),
    )
  }

  @Test fun `a cancelled reload does not fall through into the phase-2 iOS build`() {
    val body = memberBody("HotReloadService.kt", "fun run(")
    // Both cancels: a build stopped, and one never started because its reload was cancelled first.
    val guard = body.indexOf("if (reloadWasCancelled(phase1.message)) {")
    val phase2 = body.indexOf("phase1.iosFastMissed && iosFullTasks.isNotEmpty()")
    assertNotEquals(
      "a cancel must not be answered by starting the LONGER build: phase 1 can already have printed " +
        "`instant reload unavailable` before it was stopped, which is all the phase-2 gate looks at",
      -1,
      guard,
    )
    assertNotEquals(-1, phase2)
    assertTrue("the cancel guard must come before the phase-2 gate", guard < phase2)
  }

  // ─── source-scan plumbing, same idiom as `IdleAndPerSaveCostTest` ───

  private fun rawPluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Line-wise comment stripping: a KDoc quoting the defect must neither satisfy nor trip a scan. */
  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  private fun pluginSource(relative: String): String = stripComments(rawPluginSource(relative))

  /** Every `.kt` under the plugin's main source set. */
  private fun pluginMainSources(): List<File> {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        val root = File(dir, candidate)
        if (root.isDirectory) {
          return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
      }
      dir = dir.parentFile
    }
    fail("plugin main sources not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Collapse formatting so a scan pins the call, not the line breaks ktlint happens to choose. */
  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private val memberBoundary = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")

  private fun memberBody(file: String, signature: String): String {
    val src = pluginSource(file)
    val from = src.indexOf(signature)
    assertNotEquals("$signature must still exist in $file", -1, from)
    val to = memberBoundary.find(src, from + signature.length)?.range?.first ?: src.length
    return normalize(src.substring(from, to))
  }
}
