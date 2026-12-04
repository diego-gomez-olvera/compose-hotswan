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
import org.junit.Test

/**
 * **Multi-platform reload verdicts.**
 *
 * Three independent rules, all decided by pure functions, with fixtures copied from real IDE log
 * captures (not invented):
 *
 *  - **The partial reload's terminal verdict.** Android applied 148 classes and the iOS framework was
 *    delivered; only the desktop socket at `127.0.0.1:8640` was dead. Announcing that as
 *    `hot reload failed: partial reload …, but a leg FAILED: …` is a headline that contradicts its own
 *    sentence, and reporting `health = "failed"` to the MCP/agent surface is wrong.
 *  - **Two invocations, two causes.** The phase-2 iOS full reload's failure text must not replace
 *    phase 1's, or the Android leg's independent `8640` failure is destroyed and the user is left with a
 *    bare `Execution failed for task ':app:shared:hotswanReloadIosSimulatorArm64'`.
 *  - **Each line printed once.** The live reader echoes each line as it arrives, so the post-drain pass
 *    must not re-derive and re-log the same lines from the accumulated output (identical blocks, same
 *    `reloadedCount=148`, same `settled in 414ms`).
 *
 * These pin the decisions; the rendering is unchanged plumbing.
 */
class MultiPlatformReloadVerdictTest {

  // ═══════════════ the terminal verdict of a partial reload ═════════════════

  /** The exact Result `composeMixedLegReloadResult` built for the captured partial reload. */
  private val realPartial = HotReloadService.Result(
    ok = false,
    reloadedCount = 148,
    message = "partial reload — 148 class(es) + iOS framework applied, but a leg FAILED: " +
      "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running and is " +
      "`adb forward tcp:8640 tcp:8601` active? (ConnectException: Connection refused)",
    partial = true,
  )

  @Test fun `the reload that applied 148 classes is PARTIAL, not FAILED`() {
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(realPartial))
    assertFalse(
      "a reload that pushed 148 classes must not be announced as an outright failure",
      reloadAnnouncement(realPartial).startsWith("hot reload failed:"),
    )
    assertEquals(
      "hot reload partially applied — 148 class(es) + iOS framework applied, but a leg FAILED: " +
        "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running and is " +
        "`adb forward tcp:8640 tcp:8601` active? (ConnectException: Connection refused)",
      reloadAnnouncement(realPartial),
    )
  }

  @Test fun `a partial message without the composers' prefix is announced verbatim after the head`() {
    val m = mergeIosFallback(
      HotReloadService.Result(false, null, "compile error in Foo.kt", iosFastMissed = true),
      HotReloadService.Result(true, 0, "reloaded (iOS framework)"),
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(m))
    assertEquals("$RELOAD_PARTIAL_HEAD — ${m.message}", reloadAnnouncement(m))
    assertEquals(LogColor.WARN, classifyLogColor(reloadAnnouncement(m)))
  }

  @Test fun `the partial verdict line renders AMBER even though its text quotes a FAILED leg`() {
    val line = reloadAnnouncement(realPartial)
    assertTrue("the fixture must keep the trap it defends against", line.contains("FAILED"))
    assertTrue(line.contains("failed to talk"))
    assertEquals(LogColor.WARN, classifyLogColor(line))
  }

  @Test fun `a clean green and a hard red keep their byte-identical announcements`() {
    val green = HotReloadService.Result(true, 12, "reloaded (12 class(es))")
    assertEquals(ReloadVerdict.APPLIED, reloadVerdictOf(green))
    assertEquals("hot reload: reloaded (12 class(es))", reloadAnnouncement(green))

    val red = HotReloadService.Result(false, null, "Execution failed for task ':app:compileDebugKotlin'.")
    assertEquals(ReloadVerdict.FAILED, reloadVerdictOf(red))
    assertEquals(
      "hot reload failed: Execution failed for task ':app:compileDebugKotlin'.",
      reloadAnnouncement(red),
    )
    assertEquals(LogColor.ERROR, classifyLogColor(reloadAnnouncement(red)))
  }

  @Test fun `the two stronger not-live states stay FAILED even if a partial bit rides along`() {
    // Each of these is a statement about the screen that outranks "some leg applied".
    val restart = HotReloadService.Result(
      false, null, "restart required — app relaunched (reason: X)", restartRequired = true, partial = true,
    )
    val nothing = HotReloadService.Result(
      false, 0, "nothing applied — reinstall", nothingApplied = true, partial = true,
    )
    assertEquals(ReloadVerdict.FAILED, reloadVerdictOf(restart))
    assertEquals(ReloadVerdict.FAILED, reloadVerdictOf(nothing))
  }

  @Test fun `a SKIPPED leg is not a partial — a stale target must stay a red`() {
    // `withLegNotes`'s desktop `affectsOk` inversion: the desktop app is running and was not touched.
    // Nothing "partly applied" there; treating it as amber would be the silent-stale bug in a new coat.
    val skipped = HotReloadService.Result(
      false, 12, "reloaded (12 class(es)) (the desktop app is RUNNING and was NOT touched)", legSkipped = true,
    )
    assertEquals(ReloadVerdict.FAILED, reloadVerdictOf(skipped))
  }

  @Test fun `health stops calling a partial reload a hard failure`() {
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(realPartial, fastPath = false).health)
    // …and every other health value is exactly where it was.
    assertEquals(
      "failed",
      ReloadOutcome.fromResult(
        HotReloadService.Result(false, null, "boom"),
        fastPath = false,
      ).health,
    )
    assertEquals(
      "nothing_applied",
      ReloadOutcome.fromResult(
        HotReloadService.Result(false, 0, "nothing applied — x", nothingApplied = true, partial = true),
        fastPath = false,
      ).health,
    )
    assertEquals(
      "restart_required",
      ReloadOutcome.fromResult(
        HotReloadService.Result(false, null, "restart", restartRequired = true, partial = true),
        fastPath = false,
      ).health,
    )
    assertEquals(
      "applied",
      ReloadOutcome.fromResult(HotReloadService.Result(true, 3, "reloaded (3 class(es))"), fastPath = false).health,
    )
    assertEquals(
      "applied_fast",
      ReloadOutcome.fromResult(HotReloadService.Result(true, 3, "literal"), fastPath = true).health,
    )
  }

  @Test fun `every partial producer in the reload path lands on the PARTIAL verdict`() {
    // The four pure composers that can emit `ok=false, partial=true`, each driven through its own
    // real-shaped stdout, so the verdict rule cannot drift away from the things that construct it.
    val androidPartial = parseReloadOutcome(
      "hotReload: markers=1\nhotReload: applied — reloadedCount=7\n" +
        "* What went wrong:\nExecution failed for task ':app:hotswanReloadJvmMain'.",
      exit = 1,
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(androidPartial))

    val iosAwarePartial = parseReloadResult(
      "hotReload: applied — reloadedCount=4\nhotswan-ios: delivered a.framework → /tmp/a\n" +
        "Execution failed for task ':app:hotReloadDebug'.",
      exit = 1, why = "Execution failed for task ':app:hotReloadDebug'.",
      multiLeg = true, iosInvolved = true,
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(iosAwarePartial))

    val mixedPartial = composeMixedLegReloadResult(
      "hotReload: markers=1\nhotswan-ios: markers=1\nhotReload: applied — reloadedCount=148\n" +
        "hotswan-ios: delivered hotswanreload6.framework → /tmp/x\n" +
        "Execution failed for task ':app:hotswanReloadJvmMain'.",
      exit = 1,
      why = "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640",
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(mixedPartial))

    val merged = mergeIosFallback(
      HotReloadService.Result(true, 2, "reloaded (2 class(es))", iosFastMissed = true),
      HotReloadService.Result(false, null, "hotswan-ios: could not resolve the app container"),
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(merged))
  }

  // ═══════════════ two Gradle invocations, two causes, one of them discarded ═════════════════

  @Test fun `both halves failing names BOTH causes, not just the iOS one`() {
    // A captured reload, exactly: phase 1's Android leg could not reach 8640 and the iOS fast leg
    // missed; the phase-2 warm restart then died on a Shutdown simulator.
    val phase1 = HotReloadService.Result(
      false, null,
      "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running and is " +
        "`adb forward tcp:8640 tcp:8601` active? (ConnectException: Connection refused)",
      iosFastMissed = true,
    )
    val iosFull = HotReloadService.Result(
      false, null,
      "Execution failed for task ':app:shared:hotswanReloadIosSimulatorArm64'.\n" +
        "> hotswan-ios: could not resolve the app container for bundle `com.example.app` … " +
        "Unable to lookup in current state: Shutdown",
    )
    val m = mergeIosFallback(phase1, iosFull)
    assertFalse(m.ok)
    assertTrue("the Android cause must survive beside the iOS one", m.message.contains("127.0.0.1:8640"))
    assertTrue(m.message.contains("Unable to lookup in current state: Shutdown"))
    assertNotEquals("the merge must not keep only the phase-2 message", iosFull.message, m.message)
  }

  @Test fun `a phase 1 that applied classes AND failed a leg keeps its own count-bearing text`() {
    val phase1 = HotReloadService.Result(
      false, 9, "partial reload — 9 class(es) applied, but a leg FAILED: desktop socket refused",
      iosFastMissed = true, partial = true,
    )
    val m = mergeIosFallback(phase1, HotReloadService.Result(false, null, "hotswan-ios: no simulator UDID"))
    assertTrue(m.message.contains("9 class(es) applied"))
    assertTrue(m.message.contains("desktop socket refused"))
    assertTrue(m.message.contains("no simulator UDID"))
    assertEquals("the phase-1 classes really are live", ReloadVerdict.PARTIAL, reloadVerdictOf(m))
  }

  @Test fun `the four merge shapes whose phase 1 was green are byte-for-byte unchanged`() {
    val greenNoClasses = HotReloadService.Result(true, 0, "reloaded (0 class(es))", iosFastMissed = true)
    val greenWithClasses = HotReloadService.Result(true, 2, "reloaded (2 class(es))", iosFastMissed = true)
    val iosOk = HotReloadService.Result(true, 0, "reloaded (iOS framework)")
    val iosBad = HotReloadService.Result(false, null, "hotswan-ios: no simulator UDID — …")

    assertEquals(
      "reloaded (2 class(es) + iOS via full reload)",
      mergeIosFallback(greenWithClasses, iosOk).message,
    )
    assertEquals("reloaded (iOS via full reload)", mergeIosFallback(greenNoClasses, iosOk).message)
    assertEquals(
      "partial reload — 2 class(es) applied, but the iOS full reload FAILED: hotswan-ios: no simulator UDID — …",
      mergeIosFallback(greenWithClasses, iosBad).message,
    )
    assertEquals(
      "an iOS-only reload's phase-2 failure IS the whole story — no second cause to join",
      "hotswan-ios: no simulator UDID — …",
      mergeIosFallback(greenNoClasses, iosBad).message,
    )
  }

  // ═══════════════ each reload's output printed once ═══════════════════

  /** A captured reload block, trimmed to the shapes that matter. */
  private val realReloadStdout = """
    hotReload: markers=1
    hotswan-ios: markers=1
    hotReload → 127.0.0.1:8601  209 class(es), 0 group key(s) [app-detected], buildId=hotswan-gradle-dev
    hotReload: delivering — 209 class(es) from 98 source file(s): Action.kt, Button.kt (+86 more)
    hotReload: applied — reloadedCount=148
    hotReload: device-verdict — the app itself reports 4 structural + 12 body-only @Composable key(s) changed
    hotReload: rendered — the app re-composed and its composition settled in 414ms with 0 caught throwable(s)
    hotReload: partial — 56 class(es) could not be swapped … rebuild + reinstall to apply
    hotswan-ios: delivered hotswanreload6.framework → /tmp/Documents/hotswanreload6.framework
    > hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — (ConnectException: Connection refused)
    BUILD FAILED in 14s
  """.trimIndent()

  /** What the reader thread live-echoes, by definition: the production rule, not a copy of it. */
  private fun liveEcho(output: String): List<String> =
    output.lineSequence().map { it.trim() }.filter { shouldEchoGradleLine(it) }.toList()

  @Test fun `the post-drain pass never re-prints a line the live reader already logged`() {
    val echoed = liveEcho(realReloadStdout)
    assertTrue("the fixture must actually exercise the live echo", echoed.size >= 8)

    val before = selectGradleLinesForToolWindow(realReloadStdout, buildFailed = true)
    assertTrue(
      "without liveEchoed, the marker block would be logged a second time",
      before.any { it in echoed },
    )

    val after = selectGradleLinesForToolWindow(realReloadStdout, buildFailed = true, liveEchoed = true)
    assertTrue("no line may be printed twice", after.none { it in echoed })
    assertTrue("…and with no compile error there is nothing left to say at all", after.isEmpty())
  }

  @Test fun `a healthy reload's tool window gains exactly zero second-pass lines`() {
    val healthy = "hotReload: markers=1\nhotReload: applied — reloadedCount=7\nBUILD SUCCESSFUL in 1s"
    assertTrue(selectGradleLinesForToolWindow(healthy, buildFailed = false, liveEchoed = true).isEmpty())
  }

  @Test fun `the compile diagnostics — the only thing the live echo cannot produce — still survive`() {
    val failed = "hotReload: applied — reloadedCount=1\n" +
      "e: file:///Users/dev/proj/app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName\n" +
      "Execution failed for task ':app:compileDebugKotlin'."
    val lines = selectGradleLinesForToolWindow(
      failed, buildFailed = true, basePath = "/Users/dev/proj", liveEchoed = true,
    )
    assertEquals(
      listOf("compile error — app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName"),
      lines,
    )
  }

  @Test fun `the de-dup can never swallow a line the reader did not print (containment)`() {
    // The whole safety argument in one assertion: everything `selectGradleLinesForToolWindow` keeps is
    // something `shouldEchoGradleLine` accepts, so subtracting the echoed set drops nothing else. Driven
    // over every shape either rule reasons about, including the two machine-only capability handshakes
    // and the leading-whitespace / `> ` prefixed forms Gradle really emits.
    val corpus = listOf(
      "hotReload: applied — reloadedCount=3",
      "  hotReload: applied — reloadedCount=3",
      "> hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640",
      "hotswan-ios: delivered a.framework → /tmp/a",
      "hotswan-ios: instant reload unavailable — falling back",
      "hotReload: markers=1",
      "hotswan-ios: markers=1",
      "some line mentioning HotSwanV2Server in the middle",
      "BUILD FAILED in 14s",
      "e: file:///x/A.kt:1:1 boom",
      "",
    )
    val kept = selectGradleLinesForToolWindow(corpus.joinToString("\n"), buildFailed = false)
    val echoed = liveEcho(corpus.joinToString("\n"))
    assertTrue("select() must stay a SUBSET of the live echo", echoed.containsAll(kept))
    assertTrue(
      selectGradleLinesForToolWindow(corpus.joinToString("\n"), buildFailed = false, liveEchoed = true).isEmpty(),
    )
    // Both capability handshakes stay machine-only on both paths (they were never user-facing).
    assertTrue(kept.none { it.startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) })
    assertTrue(echoed.none { it.startsWith(IosOutcomeMarkers.CAPABILITY_PREFIX) })
  }
}
