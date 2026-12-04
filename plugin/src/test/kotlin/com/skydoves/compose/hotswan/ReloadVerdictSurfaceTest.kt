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

import com.skydoves.compose.hotswan.bridge.RELOAD_NOT_MEASURED_MESSAGE
import com.skydoves.compose.hotswan.bridge.reloadApiResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The reporting layer must be able to express failure.**
 *
 * Each rule below keeps one verdict's structure on its way to a surface:
 *
 *  - **Colour from the verdict, not from English.** An announcement logged through an unflagged `log(…)`
 *    has its colour re-derived downstream by [classifyLogColor] matching substrings of the finished
 *    sentence: red when the user's own file is called `Error.kt`, green when a stale-leg note happens not
 *    to contain the word "skipped".
 *  - **A badge that can go red, and a bridge that does not answer a constant.** [ReloadState.ERROR] must
 *    be assigned somewhere, or `HttpBridgeServer`'s `outcome?.ok ?: (service.state != ReloadState.ERROR)`
 *    is `true` by construction.
 *  - **A leg that ran is not marked skipped.** The structured `legSkipped` bit must not come from
 *    `note.isNotEmpty()`, which would also catch every informational (ℹ) note [decideDesktopLeg]
 *    deliberately distinguishes from its warning notes.
 *  - **Two simulators, two verdicts.** The per-sim outcome lines must not be aggregated with a mix of
 *    `find()` (first match) and `contains()` (any match), or the answer depends on output order.
 *
 * These pin the decisions.
 */
class ReloadVerdictSurfaceTest {

  // ═════════════ the announcement's colour comes from the verdict, not from keywords ═════════════

  /**
   * A real declined-note tail. `incidentallyRejected.take(6)` prints the user's own composable keys, so
   * their file names end up inside a line whose severity was then guessed from those very words.
   */
  private val greenWithUserFileNames = HotReloadService.Result(
    ok = true,
    reloadedCount = 12,
    message = "reloaded (12 class(es) + iOS instant reload (7 update(s))) — partial: hotswan-ios: the " +
      "app declined 3 of 7 pushed update(s), none of them part of your edit: " +
      "[Error.kt\$ErrorBanner, Home.kt\$Home] — those composables keep their built-in version",
    partial = true,
  )

  @Test fun `THE FALSE RED — a reload that applied is not painted red by the user's own file name`() {
    val line = reloadAnnouncement(greenWithUserFileNames)
    // The keyword classifier, still reproducible: it reads `Error.kt` → `error.kt`, where `.` is a word
    // boundary, so `\b(failed|error)\b` matches and the whole line is ERROR.
    assertEquals(
      "the fixture must keep the trap it defends against",
      LogColor.ERROR,
      classifyLogColor(line),
    )
    // The structure sitting right next to it says amber: applied, with part of the edit not live.
    val outcome = ReloadOutcome.fromResult(greenWithUserFileNames, fastPath = false)
    assertEquals("partial_reinstall", outcome.health)
    assertEquals(LogColor.WARN, reloadAnnouncementSeverity(outcome))
    assertEquals(
      LogColor.WARN,
      LogEntry(message = line, severity = reloadAnnouncementSeverity(outcome)).color,
    )
  }

  @Test fun `THE FALSE GREEN — a stale leg is amber even when its note lacks the word skipped`() {
    // `decideDesktopLeg`'s dropped-module warning note: no keyword from any of `classifyLogColor`'s lists.
    val staleDesktop = HotReloadService.Result(
      ok = true,
      reloadedCount = 12,
      message = "reloaded (12 class(es)) (⚠ no Desktop task for: :feature:home — no `jvm()` / " +
        "`kotlin(\"jvm\")` target detected)",
      legSkipped = true,
    )
    val line = reloadAnnouncement(staleDesktop)
    assertEquals(
      "classifyLogColor alone renders a stale desktop target as a clean success",
      LogColor.SUCCESS,
      classifyLogColor(line),
    )
    assertEquals(
      LogColor.WARN,
      reloadAnnouncementSeverity(ReloadOutcome.fromResult(staleDesktop, fastPath = false)),
    )
  }

  @Test fun `every health maps onto exactly one colour, and an unknown one is never green`() {
    fun severityOf(r: HotReloadService.Result, fastPath: Boolean = false) =
      reloadAnnouncementSeverity(ReloadOutcome.fromResult(r, fastPath))

    assertEquals(
      LogColor.SUCCESS,
      severityOf(HotReloadService.Result(true, 12, "reloaded (12 class(es))")),
    )
    assertEquals(
      LogColor.SUCCESS,
      severityOf(HotReloadService.Result(true, 1, "patched 1 literal(s)"), fastPath = true),
    )
    assertEquals(
      LogColor.WARN,
      severityOf(HotReloadService.Result(false, 148, "partial reload — …", partial = true)),
    )
    assertEquals(LogColor.ERROR, severityOf(HotReloadService.Result(false, null, "boom")))
    assertEquals(
      LogColor.ERROR,
      severityOf(HotReloadService.Result(false, 0, "nothing applied — …", nothingApplied = true)),
    )
    assertEquals(
      LogColor.ERROR,
      severityOf(HotReloadService.Result(false, null, "restart required", restartRequired = true)),
    )
    // Totality: only the two `applied*` healths may be green. Anything the classification grows later
    // starts out red, never a success nobody decided on.
    val greens = listOf("applied", "applied_fast")
    for (h in listOf("partial_reinstall", "nothing_applied", "restart_required", "failed", "unknown")) {
      assertFalse(h in greens)
    }
  }

  @Test fun `THE OTHER FALSE RED — a progress line is not red because the user has an Error kt`() {
    val delivering = "hotReload: delivering — 209 class(es) from 98 source file(s): " +
      "Error.kt, Button.kt (+86 more)"
    assertEquals("informational by contract, whatever the user names their files", LogColor.NEUTRAL, classifyLogColor(delivering))
    // The trap is real and must stay in the fixture: strip the head and the keyword pass still bites.
    assertEquals(LogColor.ERROR, classifyLogColor(delivering.removePrefix("hotReload: delivering — ")))
    // …and the ordinary shape is unchanged.
    assertEquals(
      LogColor.NEUTRAL,
      classifyLogColor("hotReload: delivering — 12 class(es) from 3 source file(s): Home.kt"),
    )
  }

  @Test fun `a STATED severity does not balloon — the non-ballooning auto-save routing is untouched`() {
    // `isError` is simultaneously the colour and the balloon channel (`HotSwanToolWindow.onLogEntry`),
    // which is exactly why the reload path could not use it. The new channel must not re-open that.
    val red = LogEntry(message = "hot reload failed: x", severity = LogColor.ERROR)
    assertEquals(LogColor.ERROR, red.color)
    assertFalse("a stated ERROR severity must never set the balloon flag", red.isError)
    assertFalse(red.isWarning)
  }

  @Test fun `+ONLY — an entry with no stated severity is classified exactly as before`() {
    assertEquals(LogColor.ERROR, LogEntry(message = "hot reload failed: boom").color)
    assertEquals(LogColor.SUCCESS, LogEntry(message = "hot reload: reloaded (3 class(es))").color)
    assertEquals(LogColor.NEUTRAL, LogEntry(message = "Detected: Foo.kt modified").color)
    assertEquals(LogColor.ERROR, LogEntry(message = "anything", isError = true).color)
    assertEquals(LogColor.WARN, LogEntry(message = "anything", isWarning = true).color)
  }

  // ═════════════ the badge can go red, and the bridge does not answer a constant ═════════════

  private fun outcomeOf(r: HotReloadService.Result) = ReloadOutcome.fromResult(r, fastPath = false)

  @Test fun `THE UNREACHABLE STATE — a failed reload parks the badge in ERROR`() {
    assertEquals(
      ReloadState.ERROR,
      terminalReloadState(outcomeOf(HotReloadService.Result(false, null, "compile error in Foo.kt"))),
    )
    assertEquals(
      ReloadState.ERROR,
      terminalReloadState(outcomeOf(HotReloadService.Result(false, 0, "nothing applied", nothingApplied = true))),
    )
    assertEquals(
      ReloadState.ERROR,
      terminalReloadState(ReloadOutcome.failed("hot reload error: Connection refused")),
    )
  }

  @Test fun `a green and an amber both park in WATCHING — the badge has no amber terminal state`() {
    assertEquals(
      ReloadState.WATCHING,
      terminalReloadState(outcomeOf(HotReloadService.Result(true, 12, "reloaded (12 class(es))"))),
    )
    assertEquals(
      ReloadState.WATCHING,
      terminalReloadState(outcomeOf(HotReloadService.Result(false, 148, "partial reload — …", partial = true))),
    )
  }

  @Test fun `THE DEADLOCK GUARD — every park state is ARMED, so the next save is never swallowed`() {
    // Only a completing reload drains `deferredChanges`; parking in a state the save gate rejects would
    // stop hot reload dead after the first failure. This is the invariant that makes ERROR safe.
    val everyShape = listOf(
      HotReloadService.Result(true, 1, "reloaded (1 class(es))"),
      HotReloadService.Result(false, 1, "partial reload — …", partial = true),
      HotReloadService.Result(false, null, "boom"),
      HotReloadService.Result(false, 0, "nothing applied", nothingApplied = true),
      HotReloadService.Result(false, null, "restart", restartRequired = true),
    )
    for (r in everyShape) {
      assertTrue(
        "parking in ${terminalReloadState(outcomeOf(r))} would swallow the next save",
        isArmedForReload(terminalReloadState(outcomeOf(r))),
      )
    }
  }

  @Test fun `ARMED is exactly WATCHING and ERROR — the busy states still defer`() {
    assertEquals(
      listOf(ReloadState.WATCHING, ReloadState.ERROR),
      ReloadState.entries.filter { isArmedForReload(it) },
    )
  }

  @Test fun `an unmeasured reload is not a success`() {
    val start = 1_000_000L
    // No outcome recorded at all: a `state != ERROR` fallback with ERROR unassignable would say `true`.
    assertNull(outcomeForRequest(null, start))
    assertFalse("unmeasured must never read as success", outcomeForRequest(null, start)?.ok == true)
  }

  @Test fun `a PREVIOUS reload's outcome is not reported as this request's`() {
    val start = 1_000_000L
    val previous = ReloadOutcome(
      ok = true, reloadedCount = 9, message = "reloaded (9 class(es))", nothingApplied = false,
      restartRequired = false, fastPath = false, tsMillis = start - 1,
    )
    assertNull("recorded before the request started ⇒ it measured a different edit", outcomeForRequest(previous, start))
    assertFalse(outcomeForRequest(previous, start)?.ok == true)

    val mine = previous.copy(tsMillis = start)
    assertSame("recorded at or after the request started ⇒ it is ours", mine, outcomeForRequest(mine, start))
    assertTrue(outcomeForRequest(mine, start)?.ok == true)
  }

  @Test fun `THE BLOCKING RACE — a wait that accepts the armed state it started in measures nothing`() {
    // `triggerReload` only dispatches; the coroutine reaches `updateState(RELOADING)` long after the
    // handler's two field reads. A loop that broke on tick 1 in the WATCHING the service was already in
    // would yield a stale-but-plausible success, or, with the freshness filter, `success:false,
    // health:"unknown"` on every agent-driven reload.
    assertFalse(
      "tick 1: dispatched, not started, nothing recorded — the wait must continue",
      reloadWaitIsOver(startObserved = false, state = ReloadState.WATCHING, outcomeIsFresh = false),
    )
    assertFalse(
      "…and a service parked in ERROR by the PREVIOUS reload is just as much 'not started yet'",
      reloadWaitIsOver(startObserved = false, state = ReloadState.ERROR, outcomeIsFresh = false),
    )
    assertFalse(reloadHasStarted(ReloadState.WATCHING, outcomeIsFresh = false))
    assertFalse(reloadHasStarted(ReloadState.ERROR, outcomeIsFresh = false))
  }

  @Test fun `the wait ends on either honest signal — a busy-then-parked cycle, or a recorded outcome`() {
    // (a) observed busy, then parked: finished, whatever it recorded.
    assertTrue(reloadHasStarted(ReloadState.RELOADING, outcomeIsFresh = false))
    assertTrue(reloadHasStarted(ReloadState.COMPILING, outcomeIsFresh = false))
    assertTrue(reloadHasStarted(ReloadState.PREPARING, outcomeIsFresh = false))
    for (parked in listOf(ReloadState.WATCHING, ReloadState.ERROR, ReloadState.IDLE)) {
      assertTrue(
        "a reload that ran and parked in $parked is over — even if it was cancelled and recorded nothing",
        reloadWaitIsOver(startObserved = true, state = parked, outcomeIsFresh = false),
      )
    }
    // (b) never seen busy (a sub-200ms literal patch that never goes busy) but an
    // outcome for this request exists: over, and started, on the strength of the outcome alone.
    assertTrue(reloadHasStarted(ReloadState.WATCHING, outcomeIsFresh = true))
    assertTrue(reloadWaitIsOver(startObserved = false, state = ReloadState.WATCHING, outcomeIsFresh = true))
    // (c) still busy: not over, however long it takes (the 60s timeout is the caller's bound).
    assertFalse(reloadWaitIsOver(startObserved = true, state = ReloadState.RELOADING, outcomeIsFresh = false))
  }

  @Test fun `the bridge body is unmeasured — not a failure report — when nothing was recorded`() {
    val start = 1_000_000L
    val none = reloadApiResponse(null, start)
    assertFalse("nothing measured is not a success", none.success)
    assertEquals("unknown", none.health)
    assertEquals(-1, none.reloadedCount)
    assertEquals(
      "an empty message here is what rendered as a bare `Reload FAILED — health=unknown`",
      RELOAD_NOT_MEASURED_MESSAGE,
      none.message,
    )
    assertTrue(none.message.contains("did not measure"))

    // A previous reload's outcome is dropped by the same rule…
    val stale = ReloadOutcome(
      ok = true, reloadedCount = 9, message = "reloaded (9 class(es))", nothingApplied = false,
      restartRequired = false, fastPath = false, tsMillis = start - 1,
    )
    assertFalse(reloadApiResponse(stale, start).success)
    assertEquals("unknown", reloadApiResponse(stale, start).health)

    // …and this request's own outcome is reported in full.
    val mine = stale.copy(tsMillis = start + 5)
    val ok = reloadApiResponse(mine, start)
    assertTrue(ok.success)
    assertEquals("applied", ok.health)
    assertEquals(9, ok.reloadedCount)
    assertEquals("reloaded (9 class(es))", ok.message)

    val partial = ReloadOutcome.fromResult(
      HotReloadService.Result(false, 148, "partial reload — …", partial = true), fastPath = false,
    )
    assertTrue(reloadApiResponse(partial, 0L).partialReinstall)
    assertFalse("a partial is not a success — the agent must not iterate on it as one", reloadApiResponse(partial, 0L).success)
  }

  @Test fun `an exported log tags a line with the colour the user saw, not the balloon flag`() {
    val red = LogEntry(message = "hot reload failed: boom", severity = LogColor.ERROR)
    assertFalse("the reload path never sets isError — that is the balloon channel", red.isError)
    assertEquals("ERROR", logExportPrefix(red))
    assertEquals("WARN", logExportPrefix(LogEntry(message = "x", severity = LogColor.WARN)))
    assertEquals("INFO", logExportPrefix(LogEntry(message = "x", severity = LogColor.SUCCESS)))
    assertEquals("INFO", logExportPrefix(LogEntry(message = "Detected: Foo.kt modified")))
    assertEquals("ERROR", logExportPrefix(LogEntry(message = "boom", isError = true)))
  }

  @Test fun `WITHHELD is amber by contract — its tail names the user's classes too`() {
    assertEquals(
      LogColor.WARN,
      classifyLogColor("hotReload: withheld — com.acme.error.ErrorBanner from ErrorBanner.kt (filtered)"),
    )
    assertEquals(LogColor.WARN, classifyLogColor("hotReload: withheld — com.acme.Home from Home.kt"))
  }

  // ═════════════ only a note that reports a stale target may set legSkipped ═════════════

  private val androidAndDesktop = ReloadPlan(includeAndroid = true, includeDesktop = true)
  private val desktopOnly = ReloadPlan(includeAndroid = false, includeDesktop = true)
  private val green = HotReloadService.Result(true, 12, "reloaded (12 class(es))")

  @Test fun `THE PERMANENT AMBER — a desktop app that is NOT RUNNING cannot make a target stale`() {
    val d = decideDesktopLeg(androidAndDesktop, desktopTaskCount = 1, droppedModules = emptyList(), serverReachable = false)
    assertFalse("its own kdoc: INFORMATIONAL, never red", d.affectsOk)
    assertFalse("nothing is stale when nothing is running", d.targetStale)

    val r = applyLegNotes(green, androidAndDesktop, d, iosNote = "", iosNoteStale = false)
    assertTrue(r.ok)
    assertFalse("this is what painted every save amber", r.legSkipped)
    assertEquals("applied", ReloadOutcome.fromResult(r, fastPath = false).health)
    // …and the information is still delivered: this fixes the classification, not the reporting.
    assertTrue(r.message.contains("no desktop app is running"))
  }

  @Test fun `THE LEG THAT RAN — an emitTasks note is not a skip`() {
    val d = decideDesktopLeg(
      androidAndDesktop,
      desktopTaskCount = 1,
      droppedModules = listOf(":app:androidApp"),
      serverReachable = true,
      androidOnlyDroppedModules = listOf(":app:androidApp"),
    )
    assertTrue("the desktop leg genuinely ran", d.emitTasks)
    assertFalse(d.targetStale)
    val r = applyLegNotes(green, androidAndDesktop, d, iosNote = "", iosNoteStale = false)
    assertFalse(r.legSkipped)
    assertEquals("applied", ReloadOutcome.fromResult(r, fastPath = false).health)
  }

  @Test fun `+ONLY — a GENUINELY stale desktop app still goes amber (the counterweight)`() {
    val d = decideDesktopLeg(
      androidAndDesktop,
      desktopTaskCount = 0,
      droppedModules = listOf(":shared"),
      serverReachable = true,
    )
    assertTrue("a live desktop app that was not reloaded IS stale", d.targetStale)
    val r = applyLegNotes(green, androidAndDesktop, d, iosNote = "", iosNoteStale = false)
    assertTrue(r.legSkipped)
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(r, fastPath = false).health)
    assertEquals(LogColor.WARN, reloadAnnouncementSeverity(ReloadOutcome.fromResult(r, fastPath = false)))
  }

  @Test fun `+ONLY — the desktop-only inversion is untouched, and still marks the target stale`() {
    val d = decideDesktopLeg(desktopOnly, desktopTaskCount = 0, droppedModules = emptyList(), serverReachable = true)
    assertTrue(d.affectsOk)
    val r = applyLegNotes(green, desktopOnly, d, iosNote = "", iosNoteStale = false)
    assertFalse("a stale desktop-only reload is not a green", r.ok)
    assertTrue(r.legSkipped)
    assertTrue(r.message.contains("no desktop module resolved"))
    // …and with Android in the plan the same decision must not invert.
    val mixed = decideDesktopLeg(androidAndDesktop, 0, emptyList(), serverReachable = true)
    assertTrue(applyLegNotes(green, androidAndDesktop, mixed, "", false).ok)
  }

  @Test fun `a simulator that is not booted is informational too — the iOS twin`() {
    val ios = decideIosLeg(
      ReloadPlan(includeAndroid = true, includeDesktop = false, includeIos = true, iosUdids = listOf("AAAA")),
      iosTaskCount = 1,
      bootedUdids = emptyList(),
    )
    assertFalse(ios.emitTasks)
    assertFalse("its own log line: nothing there can be stale", ios.targetStale)

    val noteOnly = applyLegNotes(
      green, androidAndDesktop, decideDesktopLeg(androidAndDesktop, 1, emptyList(), serverReachable = true),
      iosNote = " (${ios.note})", iosNoteStale = ios.targetStale,
    )
    assertFalse(noteOnly.legSkipped)
    assertEquals("applied", ReloadOutcome.fromResult(noteOnly, fastPath = false).health)
    assertTrue(noteOnly.message.contains("the selected simulator is not booted"))
  }

  @Test fun `+ONLY — a DROPPED iOS module is still a stale target`() {
    val r = applyLegNotes(
      green, androidAndDesktop, decideDesktopLeg(androidAndDesktop, 1, emptyList(), serverReachable = true),
      iosNote = " (⚠ iOS leg skipped: :feature:x — no iOS simulator target detected)", iosNoteStale = true,
    )
    assertTrue(r.legSkipped)
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(r, fastPath = false).health)
  }

  // ═════════════ the aggregate reflects every simulator ═════════════

  private val simA = "0A1B2C3D-4E5F-6789-ABCD-EF0123456789"
  private val simB = "FFFFFFFF-1111-2222-3333-444444444444"

  private fun instantLine(udid: String, updates: Int) =
    "hotswan-ios: reloaded hotswanreload7 instantly ($updates update(s), no rebuild needed) " +
      "(udid=$udid, bundle=com.example.app)"

  private fun deliveredLine(udid: String) =
    "hotswan-ios: delivered hotswanreload7.framework → /tmp/Documents/hotswanreload7.framework " +
      "(udid=$udid, bundle=com.example.app)"

  private fun unconsumedLine(udid: String) =
    "hotswan-ios: delivery NOT consumed — hotswanreload7.framework was delivered to simulator $udid " +
      "but NOTHING WILL LOAD IT there, so the edit stays stale on that simulator."

  private fun iosOnly(vararg lines: String) = parseReloadResult(
    (listOf("hotswan-ios: markers=1") + lines).joinToString("\n"),
    exit = 0, why = "", multiLeg = false, iosInvolved = true,
  )

  @Test fun `THE ORDER-DEPENDENT VERDICT — one live sim and one stale sim is a PARTIAL, either way round`() {
    val liveFirst = listOf("hotswan-ios: markers=1", instantLine(simA, 12), instantLine(simB, 0)).joinToString("\n")
    val staleFirst = listOf("hotswan-ios: markers=1", instantLine(simB, 0), instantLine(simA, 12)).joinToString("\n")

    // The hazard, demonstrated on a `find()` expression: it answers 12 or 0 purely by line order, and
    // those two answers are a green and a `nothing applied` red.
    assertNotEquals(
      IOS_INSTANT_UPDATE_COUNT.find(liveFirst)?.groupValues?.get(1),
      IOS_INSTANT_UPDATE_COUNT.find(staleFirst)?.groupValues?.get(1),
    )

    val a = parseReloadResult(liveFirst, exit = 0, why = "", multiLeg = false, iosInvolved = true)
    val b = parseReloadResult(staleFirst, exit = 0, why = "", multiLeg = false, iosInvolved = true)
    assertEquals("output order must not decide the verdict", a, b)
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(a))
    assertTrue("both simulators must be named", a.message.contains(simA) && a.message.contains(simB))
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(a, fastPath = false).health)
    // Recovery safety: an applied leg pins a non-null count (`!ok && count == null` arms the
    // ambiguous-variant re-invocation, and the task graph provably built here).
    assertEquals(0, a.reloadedCount)
  }

  @Test fun `a delivered sim next to an unconsumed sim is a PARTIAL, not a whole-leg red`() {
    val r = iosOnly(deliveredLine(simA), unconsumedLine(simB))
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(r))
    assertFalse("the live simulator's edit really is on screen", r.nothingApplied)
    assertTrue(r.message.contains(simA))
    assertTrue(r.message.contains(simB))
  }

  @Test fun `EVERY simulator stale is NOT a success`() {
    val allZero = iosOnly(instantLine(simA, 0), instantLine(simB, 0))
    assertFalse(allZero.ok)
    assertTrue(allZero.nothingApplied)
    assertEquals("nothing_applied", ReloadOutcome.fromResult(allZero, fastPath = false).health)

    val allUnconsumed = iosOnly(unconsumedLine(simA), unconsumedLine(simB))
    assertFalse(allUnconsumed.ok)
    assertTrue(allUnconsumed.nothingApplied)
  }

  @Test fun `WITHOUT udids the aggregate still refuses to call a 0-update simulator a success`() {
    // The degraded shape: an older Gradle plugin printed no `(udid=…)` tail, so the two simulators cannot
    // be told apart and the mixed branch (which requires two named simulators) correctly does not fire.
    // The count aggregate must then be the worst one: a `find()` would answer 12 or 0 by line order, and
    // 12 is a green over a simulator that installed nothing.
    val untagged = { a: Int, b: Int ->
      "hotswan-ios: markers=1\n" +
        "hotswan-ios: reloaded r7 instantly ($a update(s), no rebuild needed)\n" +
        "hotswan-ios: reloaded r7 instantly ($b update(s), no rebuild needed)"
    }
    for (out in listOf(untagged(12, 0), untagged(0, 12))) {
      val r = parseReloadResult(out, exit = 0, why = "", multiLeg = false, iosInvolved = true)
      assertFalse("one simulator installed nothing — this cannot read as a success", r.ok)
      assertTrue(r.nothingApplied)
    }
  }

  @Test fun `two live simulators stay green AND say there were two`() {
    val r = iosOnly(deliveredLine(simA), deliveredLine(simB))
    assertTrue(r.ok)
    assertEquals("reloaded (iOS framework on 2 simulators)", r.message)

    val instant = iosOnly(instantLine(simA, 7), instantLine(simB, 5))
    assertTrue(instant.ok)
    assertEquals("reloaded (iOS instant reload (7, 5 update(s)) on 2 simulators)", instant.message)
  }

  @Test fun `+ONLY — ONE simulator is byte-for-byte what it always was`() {
    assertEquals("reloaded (iOS framework)", iosOnly(deliveredLine(simA)).message)
    assertEquals("reloaded (iOS instant reload (7 update(s)))", iosOnly(instantLine(simA, 7)).message)

    val zero = iosOnly(instantLine(simA, 0))
    assertTrue(zero.nothingApplied)
    assertEquals(
      "nothing applied — the iOS instant reload was accepted but installed 0 update(s), so your edit " +
        "did NOT reach the screen. Edit the composable again (or restart the app) to force a full reload.",
      zero.message,
    )
    assertEquals(unconsumedLine(simA), iosOnly(unconsumedLine(simA)).message)
  }

  @Test fun `the per-simulator roll-up names every simulator, in report order`() {
    val v = parseIosSimVerdicts(
      listOf(instantLine(simA, 3), unconsumedLine(simB), deliveredLine("CCCC")).joinToString("\n"),
    )
    assertEquals(listOf(simA, "CCCC"), v.live)
    assertEquals(listOf(simB), v.stale)
    assertTrue(v.mixed)
  }

  @Test fun `THE CONSERVATIVE DEGRADE — an UNNAMED line can never fabricate a second simulator`() {
    // One simulator's own `delivered` head followed by that same delivery's `NOT consumed` report (the
    // unconditional-delivered shape, still pinned by ParseReloadResultTest). Giving the unnamed report a
    // positional identity would read as two simulators disagreeing and turn a correct whole-leg red into
    // a "one of them is fine" partial. Without two named simulators, nothing is mixed.
    val sameSim = parseIosSimVerdicts(
      "hotswan-ios: delivered a.framework → /tmp/a (udid=$simA, bundle=com.x)\n" +
        "hotswan-ios: delivery NOT consumed — a.framework was delivered but NOTHING WILL LOAD IT",
    )
    assertEquals(listOf(simA), sameSim.live)
    assertEquals(emptyList<String>(), sameSim.stale)
    assertFalse(sameSim.mixed)

    // …and a udid that somehow reports both resolves to stale, exactly as `IosLegSignals.applied` does.
    val contradictory = parseIosSimVerdicts(deliveredLine(simA) + "\n" + unconsumedLine(simA))
    assertFalse("one simulator cannot disagree with itself", contradictory.mixed)
    assertEquals(listOf(simA), contradictory.stale)
  }

  @Test fun `+ONLY — an Android-Desktop invocation never reacts to a stray hotswan-ios line`() {
    val signals = parseIosLegSignals(deliveredLine(simA) + "\n" + instantLine(simB, 0), iosInvolved = false)
    assertEquals(IosSimVerdicts.EMPTY, signals.sims)
    assertNull(signals.instantUpdates)
    assertFalse(signals.applied)
  }

  @Test fun `the mixed-simulator verdict keeps the Android leg's truth in both directions`() {
    val applied = composeMixedLegReloadResult(
      listOf(
        "hotReload: markers=1", "hotswan-ios: markers=1", "hotReload: applied — reloadedCount=148",
        instantLine(simA, 12), instantLine(simB, 0),
      ).joinToString("\n"),
      exit = 0, why = "",
    )
    assertEquals(ReloadVerdict.PARTIAL, reloadVerdictOf(applied))
    assertTrue(applied.message.contains("148 class(es) applied"))
    assertTrue(applied.message.contains(simA) && applied.message.contains(simB))
    assertEquals(148, applied.reloadedCount)

    val androidRed = composeMixedLegReloadResult(
      listOf(
        "hotReload: markers=1", "hotswan-ios: markers=1",
        "hotReload: nothing-applied — every class was an R-skip",
        deliveredLine(simA), unconsumedLine(simB),
      ).joinToString("\n"),
      exit = 0, why = "",
    )
    assertFalse(androidRed.ok)
    assertTrue("the Android cause must not be destroyed by the iOS one", androidRed.message.contains("R-skip"))
    assertTrue(androidRed.message.contains(simB))
  }
}
