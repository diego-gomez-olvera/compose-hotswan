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
 * **What may turn a reload that really applied classes into a failure.** Three rules, pinned together
 * because they answer the same question:
 *
 *  - **A desktop-leg note never fails a mixed reload.** With an Android device and Desktop both
 *    selected and a desktop app running, saving an Android-only file (`:app/MainActivity.kt`, no
 *    `jvm()`) drops the desktop module. Setting `affectsOk` there would turn a genuine
 *    `Result(true, 12, "reloaded (12 class(es))")` into a red "failed" through `run`'s
 *    `withDesktopNote`, and not only cosmetically: `HotSwanService`'s `if (result.ok)` gate would stop
 *    re-anchoring `LiteralDiffAnalyzer`'s baseline (degrading the sub-second literal path),
 *    `ReloadOutcome.health` would report `failed` to the MCP bridge, and the balloon would contradict
 *    itself.
 *  - **Capability handshake.** "exit 0 + no outcome marker ⇒ red" is correct only for a Gradle plugin
 *    that emits the whole marker family. Older Gradle plugins log their benign outcomes at
 *    `logger.warn`, which the IDE's `-q` drops, and users pin the IDE and Gradle plugins
 *    independently; without the handshake a newer IDE would paint every comment-only save red.
 *  - **An applied leg plus a `nothing-applied` leg is a warning, not a plain success**, because
 *    `nothing-applied` means "that half of your edit is not live".
 */
class DesktopFalseRedTest {

  private val androidOnly = ReloadPlan(includeAndroid = true, includeDesktop = false)
  private val desktopOnly = ReloadPlan(includeAndroid = false, includeDesktop = true)
  private val both = ReloadPlan(includeAndroid = true, includeDesktop = true)

  private val applied = HotReloadOutcomeMarkers.APPLIED
  private val nothing = HotReloadOutcomeMarkers.NOTHING_APPLIED
  private val capability = HotReloadOutcomeMarkers.CAPABILITY

  // ── a mixed reload must never be inverted by a desktop-leg note ──────────────────────────────

  @Test fun `mixed reload, live desktop, android-only edit is NOT allowed to fail the reload`() {
    // The user-facing case: `:app` applies com.android.application, has no jvm target, so it is dropped.
    val decision = decideDesktopLeg(
      both,
      desktopTaskCount = 0,
      droppedModules = listOf(":app"),
      serverReachable = true,
      androidOnlyDroppedModules = listOf(":app"),
    )
    assertFalse("12 classes really applied on the device — this cannot be reported as failed", decision.affectsOk)
    assertFalse(decision.emitTasks)
    assertTrue("and the skip is still surfaced", decision.note.isNotEmpty())
  }

  @Test fun `a mixed reload with a NOT-provably-android module still warns loudly but keeps ok`() {
    val decision = decideDesktopLeg(
      both,
      desktopTaskCount = 0,
      droppedModules = listOf(":feature:home"),
      serverReachable = true,
    )
    assertFalse("inverting a real Android success is strictly worse than a loud warning", decision.affectsOk)
    assertTrue(decision.note.contains("RUNNING"))
    assertTrue("the residual trade-off is paid with a WARNING", decision.logLine.startsWith("WARNING"))
    assertTrue(decision.logLine.contains(":feature:home"))
  }

  @Test fun `a DESKTOP-ONLY reload keeps the red — nothing else can tell the user`() {
    val decision = decideDesktopLeg(
      desktopOnly,
      desktopTaskCount = 0,
      droppedModules = listOf(":feature:home"),
      serverReachable = true,
    )
    assertTrue("no Android leg exists to be harmed, and the desktop IS stale", decision.affectsOk)
    assertTrue(decision.logLine.startsWith("WARNING"))
  }

  @Test fun `affectsOk is never set while an android leg is part of the plan, for any input`() {
    for (taskCount in 0..1) {
      for (dropped in listOf(emptyList(), listOf(":x"), listOf(":x", ":y"))) {
        for (reachable in listOf(true, false)) {
          for (androidOnlyDropped in listOf(emptyList(), dropped)) {
            val decision =
              decideDesktopLeg(both, taskCount, dropped, reachable, androidOnlyDropped)
            assertFalse(
              "affectsOk=true with an android leg present (tasks=$taskCount dropped=$dropped " +
                "reachable=$reachable androidOnly=$androidOnlyDropped) would flip a real reload red",
              decision.affectsOk,
            )
          }
        }
      }
    }
    // …and the android-only plan says nothing at all about the desktop.
    assertEquals("", decideDesktopLeg(androidOnly, 0, listOf(":app"), true).note)
  }

  // ── the two dropped-module cases must not read the same ──────────────────────────────────────

  @Test fun `an ANDROID-ONLY dropped module is informational — nothing of it runs on the desktop`() {
    val decision = decideDesktopLeg(
      both,
      desktopTaskCount = 0,
      droppedModules = listOf(":app"),
      serverReachable = true,
      androidOnlyDroppedModules = listOf(":app"),
    )
    assertTrue("an Android-only module cannot leave the desktop app stale", decision.note.startsWith("ℹ"))
    assertFalse("…so claiming stale code is simply false", decision.note.contains("stale"))
    assertFalse("and it must not shout", decision.logLine.startsWith("WARNING"))
    assertTrue(decision.note.contains(":app"))
  }

  @Test fun `a dropped module we could NOT prove android-only keeps the stale warning`() {
    val decision = decideDesktopLeg(
      both,
      desktopTaskCount = 0,
      droppedModules = listOf(":app", ":shared"),
      serverReachable = true,
      androidOnlyDroppedModules = listOf(":app"),
    )
    assertTrue(decision.note.startsWith("⚠"))
    assertTrue("the unknown one is what the user must act on", decision.note.contains(":shared"))
    assertFalse("naming the harmless android module here is noise", decision.note.contains(":app,"))
    assertTrue(decision.logLine.startsWith("WARNING"))
  }

  @Test fun `an android-only module dropped ALONGSIDE a running desktop task is informational too`() {
    val decision = decideDesktopLeg(
      both,
      desktopTaskCount = 1,
      droppedModules = listOf(":app:androidApp"),
      serverReachable = true,
      androidOnlyDroppedModules = listOf(":app:androidApp"),
    )
    assertTrue(decision.emitTasks)
    assertTrue(decision.note.startsWith("ℹ"))
    assertFalse(decision.logLine.startsWith("WARNING"))
  }

  // ── the capability handshake ─────────────────────────────────────────────────────────────────

  @Test fun `an OLD gradle plugin's marker-less exit 0 stays the legacy green`() {
    // Older Gradle plugins log "nothing to push" at logger.warn, which `-q` drops; one path prints
    // nothing at all. Reading that as "nothing reached the app" would paint every comment-only save red.
    val result = parseReloadOutcome("Starting a Gradle Daemon (subsequent builds will be faster)\n", 0)
    assertTrue("a new IDE must not paint an old-but-working Gradle plugin red", result.ok)
    assertEquals(0, result.reloadedCount)
    assertEquals("reloaded (0 class(es))", result.message)
    assertFalse(result.nothingApplied)
  }

  @Test fun `a marker-CAPABLE plugin that prints no outcome IS a failure (the silent-green hole)`() {
    val result = parseReloadOutcome("$capability\nStarting a Gradle Daemon\n", 0)
    assertFalse("this plugin promised a marker and produced none — nothing reached the app", result.ok)
    assertNull("not an ambiguous-variant failure, so recovery must not arm on it either", result.reloadedCount)
    assertTrue(result.message.contains("NO outcome marker"))
  }

  @Test fun `the capability line does not disturb any outcome that HAS a marker`() {
    assertEquals("reloaded (5 class(es))", parseReloadOutcome("$capability\n${applied}5", 0).message)
    assertEquals(5, parseReloadOutcome("$capability\n${applied}5", 0).reloadedCount)
    val stale = parseReloadOutcome("$capability\n${nothing}reinstall the APK to pick up: com.x.R\$id.", 0)
    assertTrue(stale.nothingApplied)
    assertFalse(stale.ok)
  }

  @Test fun `a future marker generation still counts as capable (superset contract)`() {
    val signals = parseReloadSignals("hotReload: markers=2\n")
    assertTrue("markers=2 emits everything markers=1 pins", signals.markersCapable)
    assertFalse(parseReloadSignals("hotReload: markers=0\n").markersCapable)
    assertFalse(parseReloadSignals("BUILD SUCCESSFUL in 1s\n").markersCapable)
  }

  // ── an applied leg + a nothing-applied leg is a warning, not a success ───────────────────────

  @Test fun `a nothing-applied leg beside an applied leg is surfaced as PARTIAL, not green`() {
    val out = """
      ${applied}7
      ${nothing}no class was reloaded; reinstall the APK to pick up: com.x.R${'$'}string.
    """.trimIndent()
    val result = parseReloadOutcome(out, 0)
    // The applied leg really applied: `ok` must stay true (inverting it would repeat the mixed-reload
    // inversion above, and would stop HotSwanService from re-anchoring the literal fast-path baseline).
    assertTrue(result.ok)
    assertEquals(7, result.reloadedCount)
    assertFalse("nothingApplied stays reserved for 'NOTHING anywhere applied'", result.nothingApplied)
    // …but the outcome is not a plain success in either surface the user actually sees:
    assertEquals(
      "an AI/MCP caller must not read this as a clean apply",
      "partial_reinstall",
      ReloadOutcome.fromResult(result, fastPath = false).health,
    )
    assertEquals(
      "the tool-window line must be amber, not green",
      LogColor.WARN,
      classifyLogColor("hot reload: ${result.message}"),
    )
    assertTrue(result.message.contains("applied NOTHING"))
    assertTrue("and it must say what to do about it", result.message.contains("reinstall"))
  }

  @Test fun `an applied leg with BOTH a partial and a nothing-applied leg keeps both messages`() {
    val out = """
      ${applied}5
      ${HotReloadOutcomeMarkers.PARTIAL}reinstall for: com.x.HomeScreenKt
      ${nothing}no class was reloaded; reinstall the APK to pick up: com.x.R${'$'}id.
    """.trimIndent()
    val result = parseReloadOutcome(out, 0)
    assertTrue(result.ok)
    assertTrue(result.message.contains("com.x.HomeScreenKt"))
    assertTrue(result.message.contains("applied NOTHING"))
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(result, fastPath = false).health)
  }

  @Test fun `a clean single-leg success is still a plain green (no partial creep)`() {
    val result = parseReloadOutcome("${applied}12", 0)
    assertEquals("reloaded (12 class(es))", result.message)
    assertEquals("applied", ReloadOutcome.fromResult(result, fastPath = false).health)
    assertEquals(LogColor.SUCCESS, classifyLogColor("hot reload: ${result.message}"))
  }
}
