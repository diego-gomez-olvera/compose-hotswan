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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **Cross-leg attribution for a simultaneous Android+Desktop reload.**
 *
 * One Gradle invocation carries both legs' tasks, so one stdout carries several outcome markers. Read as
 * if it came from a single leg:
 *
 *  - `nothing-applied` matched with `.find()` (the first match anywhere) would turn the whole reload
 *    into `ok=false, nothingApplied=true`, so a desktop leg with nothing to apply would mask a perfectly
 *    healthy Android leg (and vice-versa);
 *  - summed applied counts would report a 12-class edit pushed to two runtimes as
 *    "reloaded (24 class(es))", a number matching nothing the user did;
 *  - keeping only the first `partial` message would drop the other leg's reinstall hint;
 *  - an exit-0 run with no marker at all would read as a green `reloaded (0 class(es))`.
 *
 * Fixtures below are shaped like real `./gradlew -q` output (the IDE always passes `-q`, so only
 * `logger.quiet` markers and Gradle's own `Execution failed for task …` lines appear).
 */
class DesktopReloadAttributionTest {

  private val applied = HotReloadOutcomeMarkers.APPLIED
  private val nothing = HotReloadOutcomeMarkers.NOTHING_APPLIED
  private val partial = HotReloadOutcomeMarkers.PARTIAL
  private val noClasses = HotReloadOutcomeMarkers.NO_CLASSES

  // ── Two healthy legs of one edit. ───────────────────────────────────────────────────────────────

  @Test fun `both legs applied the same edit — the count is the MAX, never the sum`() {
    val out = """
      hotReload: pushing 12 class file(s) to 127.0.0.1:8601
      ${applied}12
      hotReload: pushing 12 class file(s) to 127.0.0.1:8621
      ${applied}12
    """.trimIndent()
    val result = parseReloadOutcome(out, 0)
    assertTrue(result.ok)
    // Not 24: each leg applies the same edit, so summing invents classes.
    assertEquals(12, result.reloadedCount)
    assertEquals("reloaded (12 class(es))", result.message)
  }

  @Test fun `legs that applied different counts report the max, not the sum`() {
    val out = "${applied}9\n${applied}4\n"
    assertEquals(9, parseReloadOutcome(out, 0).reloadedCount)
  }

  // ── Masking, both directions. ──────────────────────────────────────────────────────────────────

  @Test fun `a nothing-applied leg must NOT mask the leg that DID apply`() {
    // Desktop leg is listed first: the ordering that makes a `.find()` return nothing-applied and report
    // the whole (healthy) reload as "your edit did not apply".
    val out = """
      ${nothing}no class was reloaded; reinstall the APK to pick up: com.x.R${'$'}string.
      ${applied}7
    """.trimIndent()
    val result = parseReloadOutcome(out, 0)
    assertTrue("a leg applied 7 classes — this is a success", result.ok)
    assertEquals(7, result.reloadedCount)
    assertFalse("nothingApplied is reserved for 'NOTHING anywhere applied'", result.nothingApplied)
    assertTrue("the stale leg must still be visible", result.message.contains("applied NOTHING"))
    assertTrue(result.message.startsWith("reloaded (7 class(es))"))
  }

  @Test fun `nothing-applied on EVERY leg keeps the distinct nothingApplied outcome`() {
    val out = "${nothing}no class was reloaded; reinstall the APK to pick up: com.x.R${'$'}id."
    val result = parseReloadOutcome(out, 0)
    assertFalse(result.ok)
    assertTrue(result.nothingApplied)
    assertEquals(0, result.reloadedCount)
    assertTrue(result.message.startsWith("nothing applied — "))
  }

  @Test fun `EVERY partial message is folded in, not just the first`() {
    val out = """
      ${applied}5
      ${partial}reinstall for: com.x.HomeScreenKt
      ${applied}5
      ${partial}reinstall for: com.x.DesktopMainKt
    """.trimIndent()
    val result = parseReloadOutcome(out, 0)
    assertTrue(result.ok)
    assertEquals(5, result.reloadedCount)
    assertTrue(result.message.contains("com.x.HomeScreenKt"))
    assertTrue("the SECOND leg's reinstall hint must survive", result.message.contains("com.x.DesktopMainKt"))
  }

  // ── The benign no-classes leg (a comment-only edit) must stay green. ───────────────────────────

  @Test fun `only no-classes markers is a green zero-class reload, never a red`() {
    val out = "${noClasses}no .class files under /p/build/hotswan-v2/interp/debug — did " +
      "`extract<Variant>InterpClasses` run? (this module may also simply have no rewritten classes)"
    val result = parseReloadOutcome(out, 0)
    assertTrue("editing a comment legitimately pushes nothing — it is green today and must stay green", result.ok)
    assertEquals(0, result.reloadedCount)
    assertTrue(result.message.contains("no changed classes to push"))
    assertFalse(result.nothingApplied)
  }

  @Test fun `a no-classes leg alongside an applied leg reports the applied count`() {
    val out = "${noClasses}no .class files under /p/desktop\n${applied}3"
    val result = parseReloadOutcome(out, 0)
    assertTrue(result.ok)
    assertEquals(3, result.reloadedCount)
  }

  // ── The silent-green hole. ─────────────────────────────────────────────────────────────────────

  @Test fun `exit 0 with NO marker at all is NOT green`() {
    // The strict rule applies only to a Gradle plugin that announced the marker family, so the fixture
    // carries the capability line. Without it (an older published plugin) the legacy green is the correct
    // answer; see `DesktopFalseRedTest`.
    val result = parseReloadOutcome("${HotReloadOutcomeMarkers.CAPABILITY}\nStarting a Gradle Daemon\n", 0)
    assertFalse("nothing reached the app — reporting green is the silent-stale bug", result.ok)
    assertNull("not an ambiguous-variant failure, so recovery must not arm on it either", result.reloadedCount)
    assertTrue(result.message.contains("NO outcome marker"))
  }

  @Test fun `an unrecognized server response is NOT green and names the skew`() {
    val result = parseReloadOutcome("hotReload: unrecognized server response: {\"kind\":\"???\"}", 0)
    assertFalse(result.ok)
    assertNull(result.reloadedCount)
    assertTrue(result.message.contains("UNRECOGNIZED"))
  }

  // ── exit != 0 (only reachable with `--continue`). ──────────────────────────────────────────────

  @Test fun `a failed leg alongside an applied leg is an honest PARTIAL failure`() {
    val out = """
      ${applied}9
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:shared:hotswanReloadDesktopMain'.
      > hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8621 — is the app running?
    """.trimIndent()
    val result = parseReloadOutcome(out, 1)
    assertFalse("a leg died — this is not a clean green", result.ok)
    assertEquals("but 9 classes really did apply; say so", 9, result.reloadedCount)
    assertTrue(result.message.contains("9 class(es) applied"))
    assertTrue(
      "name the leg that failed so `--continue` output is actionable",
      result.message.contains(":app:shared:hotswanReloadDesktopMain"),
    )
  }

  @Test fun `a total failure keeps reloadedCount NULL so ambiguous-variant recovery still arms`() {
    // Real Gradle phrasing. Task-name ambiguity fails at task-graph-build time, so no leg ran and no
    // marker was printed; [HotReloadService.run] keys recovery on `!ok && count == null`.
    val out = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Cannot locate tasks that match ':app:hotReloadDebug' as task 'hotReloadDebug' is ambiguous in project ':app'. Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'.
    """.trimIndent()
    val result = parseReloadOutcome(out, 1)
    assertFalse(result.ok)
    assertNull("a non-null count here would silently disable variant auto-detection", result.reloadedCount)
    assertTrue(parseAmbiguousHotReloadCandidates(result.message).isNotEmpty())
  }

  @Test fun `a failed build that applied nothing keeps the plain failure message`() {
    val out = "FAILURE: Build failed with an exception.\n\n* What went wrong:\n" +
      "Execution failed for task ':app:compileDebugKotlin'.\n> Compilation error. See log for more details"
    val result = parseReloadOutcome(out, 1)
    assertFalse(result.ok)
    assertNull(result.reloadedCount)
    assertTrue(result.message.contains("Compilation error"))
    assertFalse("no leg applied, so never call it a partial reload", result.message.contains("partial reload"))
  }

  // ── Zero regression for the single-leg (Android-only / Desktop-only) shapes. ───────────────────

  @Test fun `single-leg success message is pinned word for word`() {
    assertEquals("reloaded (5 class(es))", parseReloadOutcome("${applied}5", 0).message)
  }

  @Test fun `single-leg partial success message is pinned word for word`() {
    val out = "${applied}5\n${partial}reinstall for: com.x.HomeScreenKt"
    val result = parseReloadOutcome(out, 0)
    assertTrue(result.ok)
    assertEquals("reloaded (5 class(es)) — partial: reinstall for: com.x.HomeScreenKt", result.message)
    // ReloadOutcome (the MCP/AI-facing classification) still reads this as partial_reinstall.
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(result, fastPath = false).health)
  }

  @Test fun `applied with reloadedCount=0 deliberately stays the legacy green (documented non-change)`() {
    // The server answered `ok` with zero registrations and no skips. Turning it red would be a false
    // red, so it stays as it is.
    val result = parseReloadOutcome("${applied}0", 0)
    assertTrue(result.ok)
    assertEquals(0, result.reloadedCount)
    assertEquals("reloaded (0 class(es))", result.message)
  }

  // ── Two Gradle-side lines the parser must not notice. ─────────────────────────────────────────
  //
  // `HotReloadTask` (a) prints `[app-detected]` / `[client-forced]` in the pre-send `hotReload → …` line
  // (printed before the socket round-trip, so a group-key count there is the client's always-empty
  // `changedGroupKeys` and could not back a `[state-preserving]` claim), and (b) emits a
  // `hotReload: device-verdict` line carrying the app's own counters. Both are `quiet`-level and both
  // start with `hotReload`, so `HotReloadService.run` echoes them into the user's tool window, but
  // neither may reach [parseReloadOutcome]'s marker family, or a purely additive honesty line would
  // silently change what "reloaded (N)" means.

  @Test fun `the new device-verdict and push lines leave every outcome unchanged`() {
    val push = "hotReload → 127.0.0.1:8601  3 class(es), 0 group key(s) [app-detected], buildId=hotswan-gradle-dev"
    val verdict = "hotReload: device-verdict — the app itself reports 1 structural + 10 body-only " +
      "@Composable key(s) changed, and NO remember{} slot re-initialised"
    val baseline = parseReloadOutcome("${applied}3", 0)
    val withNewLines = parseReloadOutcome("$push\n${applied}3\n$verdict", 0)
    assertEquals("the success message may not drift: ", baseline.message, withNewLines.message)
    assertEquals(baseline.reloadedCount, withNewLines.reloadedCount)
    assertTrue(withNewLines.ok)

    val signals = parseReloadSignals("$push\n${applied}3\n$verdict")
    assertEquals("exactly one applied marker, from the applied line only", listOf(3), signals.appliedCounts)
    assertTrue(signals.nothingApplied.isEmpty())
    assertTrue(signals.partial.isEmpty())
    assertTrue(signals.noClasses.isEmpty())
    assertTrue(signals.unrecognized.isEmpty())
  }

  @Test fun `a device-verdict line alone is still NOT an outcome marker`() {
    // It must not license the strict "exit 0 + no marker" rule to pass, and it must not fabricate a
    // green: the verdict describes what the app changed, never whether the push succeeded.
    val verdict = "hotReload: device-verdict — the app diffed the pushed class(es) and found NO " +
      "@Composable body different, so nothing on screen can have changed"
    assertFalse("a verdict is not an outcome", parseReloadSignals(verdict).anyMarker)
  }

  @Test fun `the device-verdict line renders neutral, never a false red or amber`() {
    // It is echoed verbatim into the tool window, so `classifyLogColor` sees it. None of its three
    // shapes may trip the ERROR/WARN keyword sets ("failed", "error", "partial", "skipped", …): a
    // reload that worked must not paint red because the app told the truth about it.
    for (line in listOf(
      "hotReload: device-verdict — the app itself reports 1 structural + 10 body-only @Composable key(s) changed, and NO remember{} slot re-initialised",
      "hotReload: device-verdict — the app itself reports 0 structural + 6 body-only @Composable key(s) changed, and 5 remember{} slot(s) re-initialised",
      "hotReload: device-verdict — the app diffed the pushed class(es) and found NO @Composable body different, so nothing on screen can have changed",
      "hotReload: device-verdict — this app's HotSwan runtime did not report one (it is older than the Gradle plugin that pushed to it), so what happened to your remember{} state is UNKNOWN",
      "hotReload → 127.0.0.1:8601  3 class(es), 0 group key(s) [app-detected], buildId=hotswan-gradle-dev",
      "hotReload → 127.0.0.1:8601  8 class(es), 11 group key(s) [client-forced], buildId=hotswan-gradle-dev",
    )) {
      assertEquals("must stay neutral: $line", LogColor.NEUTRAL, classifyLogColor(line))
    }
  }

  // ── Signal collection itself. ─────────────────────────────────────────────────────────────────

  @Test fun `signals collect ALL occurrences and DISTINCT failed task paths`() {
    val out = """
      ${applied}3
      ${applied}3
      ${nothing}reinstall A
      ${partial}reinstall B
      ${noClasses}nothing here
      Execution failed for task ':app:androidApp:hotReloadDebug'.
      Execution failed for task ':app:androidApp:hotReloadDebug'.
      Execution failed for task ':app:shared:hotswanReloadDesktopMain'.
    """.trimIndent()
    val signals = parseReloadSignals(out)
    assertEquals(listOf(3, 3), signals.appliedCounts)
    assertEquals(3, signals.appliedClasses)
    assertTrue(signals.anyApplied)
    assertTrue(signals.anyMarker)
    assertEquals(1, signals.nothingApplied.size)
    assertEquals(1, signals.partial.size)
    assertEquals(1, signals.noClasses.size)
    assertEquals(
      listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadDesktopMain"),
      signals.failedTasks,
    )
  }

  @Test fun `an empty output has no markers at all`() {
    val signals = parseReloadSignals("")
    assertFalse(signals.anyMarker)
    assertFalse(signals.anyApplied)
    assertEquals(0, signals.appliedClasses)
  }
}
