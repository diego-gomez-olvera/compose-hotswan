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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The pure functions are pinned elsewhere; this file pins the wiring.**
 *
 * Single-token edits at call sites can silently undo a whole fix while every pure test stays green:
 *
 *  1. `drainDeferred(terminalReloadState(outcome))` → `drainDeferred()`: [ReloadState.ERROR] unreachable,
 *     i.e. the badge can never go red.
 *  2. `drainDeferred(ReloadState.ERROR)` → `drainDeferred()`: the spawn/adb failure path stops parking red.
 *  3. `addLogEntry(LogEntry(…, severity = …))` → `log(…)`: back to keyword colouring.
 *  4. `outcomeForRequest(lastReloadResult, startTime)` → `lastReloadResult`: a stale outcome is reported.
 *  5. `put("success", …)` → `?: (state != ReloadState.ERROR)`: a constant-true success.
 *  6/7. `applyLegNotes(…, iosLegNoteStale)` → `…, true`, and `iosLegNoteStale` → `iosLegNote.isNotEmpty()`:
 *     the leg note's staleness asserted instead of computed.
 *
 * Two of the seven (4, 5) are closed structurally: the whole `/api/reload` body is one pure
 * [com.skydoves.compose.hotswan.bridge.reloadApiResponse] that does its own filtering, so there is no
 * separate call to drop; those are pinned behaviourally in `ReloadVerdictSurfaceTest`. The rest live
 * inside a coroutine that needs a real Gradle reload to reach, so they are pinned the way this repo pins
 * unreachable wiring: a comment-stripped source scan, as `DurableLogContractTest` does for the
 * `idea.log` mirror.
 *
 * This proves the call sites still pass the decisions, not that the IDE renders them.
 */
class ReloadVerdictWiringTest {

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return stripComments(it.readText()) }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return stripComments(it.readText()) }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** A KDoc quoting the defect form must neither satisfy nor trip a scan. */
  private fun stripComments(src: String): String =
    src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
      .lines().joinToString("\n") { it.substringBefore("//") }

  /**
   * The same file, comment-stripped **line-wise**, for whole-file counts, where [stripComments]'
   * lossiness is a correctness bug rather than a nuisance.
   *
   * [stripComments] runs its block-comment regex over the raw bytes, so any slash-star opens a span,
   * including one inside a line comment. `HotSwanService.kt` contains exactly that: the `res/values` xml
   * glob in `onResourcesChanged`'s prose opens a fake block comment that swallows `onBuildConfigChanged`
   * whole. [memberBody]'s `anchors` parameter turns that into a red inside a slice; a whole-file
   * `findAll(...).count()` has no such guard and would count 0. Line-wise stripping cannot open a span at
   * all, which is why `PersistedSettingsHaveReadersTest` uses this shape for its own file-wide scans.
   *
   * (The regex is not spelled out here: a slash-star inside a KDoc nests and breaks compilation.)
   */
  private fun lineStripped(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }?.let { file ->
          return file.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** The body of `onFilesChanged`'s reload coroutine: the severity and park call sites live in it. */
  private fun reloadCoroutine(): String {
    val src = pluginSource("HotSwanService.kt")
    val from = src.indexOf("private fun onFilesChanged(")
    assertTrue("onFilesChanged must still exist", from > 0)
    val to = src.indexOf("private fun onResourcesChanged(", from)
    assertTrue("onResourcesChanged must still follow it", to > from)
    return src.substring(from, to)
  }

  // ═════════════ the announcement must be emitted with its stated severity ═════════════

  @Test fun `the announcement is not logged through the unflagged log()`() {
    val body = reloadCoroutine()
    assertTrue(
      "the terminal announcement must carry `severity = reloadAnnouncementSeverity(...)`; without it " +
        "LogEntry.color falls back to classifyLogColor, which guesses the colour from the prose",
      Regex("""addLogEntry\(\s*LogEntry\(\s*message = reloadAnnouncement\(result\),\s*severity = reloadAnnouncementSeverity\(""")
        .containsMatchIn(body),
    )
    assertFalse(
      "`log(reloadAnnouncement(result))` states no severity at all",
      body.contains("log(reloadAnnouncement("),
    )
  }

  @Test fun `the severity argument is derived from the SAME outcome the bridge reports`() {
    val body = reloadCoroutine()
    // One classification, two surfaces. Passing a freshly-built outcome (or a different one) here is how
    // the tool window and /api/reload would start disagreeing again.
    assertTrue(
      body.contains("val outcome = ReloadOutcome.fromResult(result, fastPath = false)") &&
        body.contains("lastReloadResult = outcome") &&
        body.contains("severity = reloadAnnouncementSeverity(outcome)"),
      )
  }

  // ═════════════ every terminal path must park where its verdict says ═════════════

  @Test fun `the terminal park argument is still the verdict's state`() {
    assertTrue(
      "`drainDeferred(terminalReloadState(outcome))` is the ONLY thing that makes ReloadState.ERROR " +
        "reachable; dropping the argument restores a badge that can never go red",
      reloadCoroutine().contains("drainDeferred(terminalReloadState(outcome))"),
    )
  }

  @Test fun `the spawn-failure path still parks red`() {
    assertTrue(
      "the `hot reload error:` catch records a failed outcome and must park to match it",
      reloadCoroutine().contains("drainDeferred(ReloadState.ERROR)"),
    )
  }

  @Test fun `the path that records a failure without a park argument keeps its invariant`() {
    val body = reloadCoroutine()
    // The outer catch writes `ReloadOutcome.failed(...)`; it must park via the same decision, or the badge
    // is green while the recorded outcome says failed.
    assertTrue(body.contains("returnToWatchingAndProcessDeferred(terminalReloadState(failure))"))
  }

  @Test fun `EVERY park in the reload coroutine is a decision, bar the ONE stuck-state recovery`() {
    // The generic guard behind the pins above: a future terminal path cannot quietly park green.
    // `drainDeferred()`'s default is WATCHING and is used by the literal fast path (a success), so the
    // default form is allowed exactly where the outcome is known-good.
    //
    // Exactly one unconditional `updateState(ReloadState.WATCHING)` is legitimate: the `finally`
    // last line of defence that recovers a job which ended while still in a busy state. There is no
    // verdict to consult there (that branch exists precisely because none was reached), and it already
    // announces itself with a logError. It is guarded by ownership and released first; the completion of
    // a job cancelled before its first dispatch (which runs no `finally`) parks through
    // `releaseAtCompletion`, outside this body and pinned in `ReloadOwnershipTest`. Each parks and
    // drains, so a queued save survives.
    val body = reloadCoroutine()
    val parks = Regex("""(updateState|returnToWatchingAndProcessDeferred)\(ReloadState\.WATCHING\)""").findAll(body).toList()
    assertEquals(
      "a terminal path parking WATCHING unconditionally would break `the badge is red iff the line is red`",
      1,
      parks.size,
    )
    val guard = body.substring(0, parks.single().range.first).takeLast(260)
    assertTrue(
      "the exception must be the owner's stuck-state recovery, not a terminal path: `$guard`",
      guard.contains("releaseBusyState(reloadId) && state != ReloadState.IDLE && !isArmedForReload(state)"),
    )
    assertTrue("…and it still says so: `$guard`", guard.contains("Reload ended in state"))
  }

  @Test fun `the arming gates all route through isArmedForReload — no literal WATCHING comparison`() {
    // If any gate reverts to `state != ReloadState.WATCHING`, parking in ERROR silently swallows the next
    // save onto a queue only a completing reload drains. This is the deadlock guard as a wiring pin.
    val src = pluginSource("HotSwanService.kt")
    val offenders = Regex("""if \([^)]*state != ReloadState\.WATCHING""").findAll(src).map { it.value }.toList()
    assertEquals("every arming gate must ask isArmedForReload(state)", emptyList<String>(), offenders)
    assertTrue(src.contains("if (!isArmedForReload(state))"))
    // …and the save gate, the one this test is about, asks the atomic `enterReloading()`
    // (→ `admitReload`, → `isArmedForReload`) so that the arm-check and the RELOADING publish cannot be
    // split. Without this line the assertion above would be satisfied entirely by
    // `maybePrewarmIosCompiler` and `requestInspectorTree` (neither of which is a save gate), because
    // `onResourcesChanged`'s copy sits inside the region this file's block-comment stripper swallows (an
    // `xml` glob in a `//` comment). Pinned in full by `DuplicateReloadAdmissionTest`.
    assertTrue(
      "the save path's arming gate must be the atomic admission",
      src.contains("if (!enterReloading())"),
    )
  }

  // ═════════════ the leg-note staleness argument must stay structured ═════════════

  @Test fun `the iOS leg note's staleness is computed, not asserted`() {
    val src = pluginSource("HotReloadService.kt")
    assertTrue(
      "withLegNotes must pass the computed bit; `true` here re-marks every informational note as a " +
        "skipped leg",
      src.contains("applyLegNotes(this, plan, desktopDecision, iosLegNote, iosLegNoteStale)"),
    )
    // …and the bit itself must be derived from the warning components, not from "is there any note at all".
    val definition = src.substringAfter("val iosLegNoteStale =").substringBefore("\n    val ")
    assertTrue(
      "iosLegNoteStale must read the structured decisions: `$definition`",
      definition.contains("iosSkipNote.isNotEmpty()") &&
        definition.contains("iosLegDecision.targetStale") &&
        definition.contains("iosFullRouting.refusal != null"),
    )
    assertFalse(
      "`iosLegNote.isNotEmpty()` is the wrong rule — an ℹ note is not a stale target",
      definition.contains("iosLegNote.isNotEmpty()"),
    )
  }

  @Test fun `applyLegNotes is the ONLY place legSkipped is set from a note`() {
    val src = pluginSource("HotReloadService.kt")
    // The local `withLegNotes` closure was extracted precisely so the rule could be tested; a second,
    // inline copy of the note-appending logic would drift away from it unnoticed.
    assertEquals(
      "the note-append rule must have exactly one implementation",
      1,
      Regex("""internal fun applyLegNotes\(""").findAll(src).count(),
    )
    assertEquals(1, Regex("""fun Result\.withLegNotes\(\)""").findAll(src).count())
  }

  // ═════════════ the bridge: the structural closures, re-checked at the seam ═════════════

  @Test fun `the bridge body comes from the pure response builder`() {
    val src = pluginSource("bridge/HttpBridgeServer.kt")
    assertTrue(
      "the response must be built by reloadApiResponse, which owns the freshness filter",
      src.contains("val reload = reloadApiResponse(service.lastReloadResult, startTime)"),
    )
    assertFalse(
      "the constant-true fallback must not come back",
      src.contains("service.state != ReloadState.ERROR"),
    )
    assertTrue(src.contains("""put("success", reload.success)"""))
  }

  @Test fun `THE BLOCKING RACE — startTime precedes the trigger and the loop waits for a START`() {
    val src = pluginSource("bridge/HttpBridgeServer.kt")
    val start = src.indexOf("val startTime = System.currentTimeMillis()")
    val trigger = src.indexOf("service.triggerReload(files)")
    assertTrue("both must still be there", start > 0 && trigger > 0)
    assertTrue(
      "startTime must be captured BEFORE triggerReload — after it, the freshness window opens inside " +
        "the race it is supposed to close",
      start < trigger,
    )
    assertTrue(
      "the loop must latch a START before it may accept a terminal state; without it the handler exits " +
        "on tick 1 in the WATCHING it was already in, and every agent reload answers unmeasured",
      src.contains("reloadHasStarted(state, outcomeIsFresh)") &&
        src.contains("reloadWaitIsOver(startObserved, state, outcomeIsFresh)"),
    )
    assertFalse(
      "a condition that accepts WATCHING immediately ends the wait before the reload starts",
      Regex("""if \(state == ReloadState\.WATCHING \|\| state == ReloadState\.IDLE""").containsMatchIn(src),
    )
  }

  @Test fun `the log exporter tags entries with what the user SAW`() {
    assertTrue(
      "isError/isWarning are the BALLOON flags; the reload path never sets them, so exporting them " +
        "tagged every hot-reload failure [INFO]",
      pluginSource("HotSwanToolWindow.kt").contains("logExportPrefix(entry)"),
    )
  }

  // ═══ a deferred save is drained or announced; it is never silently stranded ═══

  /**
   * One member of `HotSwanService.kt`, sliced between two signatures.
   *
   * [anchors] is a losslessness guard. [stripComments] runs its block-comment regex over the raw byte
   * stream, so its opener is any slash-star anywhere, including inside a `//` comment or a glob; when
   * that happens it eats to the next block close and can swallow the region under test. A negative
   * assertion over a swallowed region passes for the wrong reason. Asserting the anchors first turns
   * that silent green into a red.
   */
  private fun memberBody(from: String, to: String, vararg anchors: String): String {
    val src = pluginSource("HotSwanService.kt")
    val start = src.indexOf(from)
    assertTrue("$from must still exist", start > 0)
    val end = src.indexOf(to, start)
    assertTrue("$to must still follow it", end > start)
    val body = src.substring(start, end)
    for (a in anchors) {
      assertTrue("the comment stripper swallowed the region under test (missing `$a`)", body.contains(a))
    }
    return body
  }

  @Test fun `the discard notice is a count, is silent on an empty queue, and cannot be painted red`() {
    // Pure. The queue's file names were already named when they were queued (`deferredSaveNotice`), so
    // the count is the whole payload, and it keeps the sentence free of anything the user named.
    assertEquals(null, discardedDeferredNotice(0))
    assertEquals("a negative count is nonsense, not a notice", null, discardedDeferredNotice(-1))
    val one = discardedDeferredNotice(1)
    assertTrue("must state the count: $one", one!!.startsWith("1 queued save(s)"))
    assertTrue("must say the edits are NOT going: $one", one.contains("will not be reloaded"))
    assertTrue("must say what to do about it: $one", one.contains("Save them again"))
    assertTrue(discardedDeferredNotice(7)!!.startsWith("7 queued save(s)"))
  }

  @Test fun `stop() announces the queue it discards, with a STATED severity`() {
    // The wiring, which is the whole point: `discardedDeferredNotice` could round-trip perfectly and be
    // called by nothing. `stop()` clears the queue on purpose; what it must never do is clear it in
    // silence, one screenful below `deferredSaveNotice`'s promise that "this edit goes as soon as it
    // finishes".
    val body = memberBody("  fun stop() {", "  private fun ", "deferredChanges.clear()")
    // The ordering is safe to check on the slice: `deferredChanges.clear()` occurs only in `stop()`.
    assertTrue(
      "stop() must announce the discard BEFORE clearing — after the clear the count is always 0",
      body.indexOf("discardedDeferredNotice(deferredChanges.size)")
        .let { it > 0 && it < body.indexOf("deferredChanges.clear()") },
    )
    // The severity is not: `memberBody` runs to the next `  private fun `, swallowing
    // `onAppRunCompleted` / `toggle` / `isRunning` / `applyIosDiagnosticsSetting`, so any
    // `severity = LogColor.WARN` in that window would satisfy an unanchored `containsMatchIn`, even with
    // this call demoted to NEUTRAL. Match the whole statement as one regex, over the whole file, so the
    // severity is tied to this call and to no other.
    assertEquals(
      "the severity must be STATED on the discard notice itself — `log(it)` or any other LogColor here " +
        "hands the colour of a real data-loss line back to classifyLogColor's keyword guess",
      1,
      Regex(
        """discardedDeferredNotice\(deferredChanges\.size\)\s*""" +
          """\?\.let \{ addLogEntry\(LogEntry\(message = it, severity = LogColor\.WARN\)\) }""",
      ).findAll(pluginSource("HotSwanService.kt")).count(),
    )
  }

  @Test fun `drainDeferred removes with poll(), never toList() then clear()`() {
    val body = reloadCoroutine()
    assertTrue("drainDeferred must still exist", body.contains("fun drainDeferred(park: ReloadState"))
    // `toList()` + `clear()` is two operations on a queue with per-operation atomicity only. A save
    // arriving from the debounce timer thread (or HttpBridgeServer.triggerReload) in the gap is copied by
    // neither and deleted by the second. `poll()` removes atomically, so a racing `addAll` is either
    // collected here or stays queued for the next drain; it can never be dropped.
    assertEquals(
      "the drain must be the race-free poll() loop with the same dedupe as the other drain",
      1,
      Regex(
        """val deferred = mutableListOf<String>\(\)\s*while \(true\) \{\s*""" +
          """val f = deferredChanges\.poll\(\) \?: break\s*deferred\.add\(f\)\s*}\s*""" +
          """val deduplicated = deferred\.distinct\(\)""",
      ).findAll(body).count(),
    )
    assertFalse(
      "`deferredChanges.toList()` is the lost-update form, verbatim",
      body.contains("deferredChanges.toList()"),
    )
    assertFalse(
      "a blanket clear() on the drain path is what swallowed the racing save",
      body.contains("deferredChanges.clear()"),
    )
  }

  // ═══ the deferred build-config restart is consumed, not merely promised ═══

  @Test fun `the deferred build-config decision is pure and covers all three cases`() {
    assertEquals(DeferredBuildConfigAction.NONE, deferredBuildConfigAction(pending = false, autoRestart = false))
    assertEquals(
      "nothing was deferred, so the user's setting is irrelevant — a NONE that consulted it would fire a " +
        "restart nobody asked for on every single reload",
      DeferredBuildConfigAction.NONE,
      deferredBuildConfigAction(pending = false, autoRestart = true),
    )
    assertEquals(
      "the DEFAULT (`autoRestartOnBuildConfigChange = false`) balloons and restarts NOTHING — which is " +
        "why this branch needs no IDE end-to-end check",
      DeferredBuildConfigAction.BALLOON,
      deferredBuildConfigAction(pending = true, autoRestart = false),
    )
    assertEquals(
      DeferredBuildConfigAction.RESTART,
      deferredBuildConfigAction(pending = true, autoRestart = true),
    )
  }

  /** The consumer's body, anchored so the block-comment stripper cannot silently swallow it. */
  private fun consumerBody(): String = memberBody(
    "private fun processPendingBuildConfigRestart(): Boolean {",
    "private fun returnToWatchingAndProcessDeferred(",
    "deferredBuildConfigAction(",
    "DeferredBuildConfigAction.RESTART",
    "showBuildConfigChangedBalloon(\"build config\")",
  )

  @Test fun `BOTH drains consume the deferred restart, not just the near-dead one`() {
    // A wiring defect exactly like the seven above: if the coroutine's local `drainDeferred` did not carry
    // the build-config step that `returnToWatchingAndProcessDeferred` has, every normal reload would log
    // "Deferring build config restart until current operation completes" and never process it, a
    // user-visible feature that silently never fires. Deleting either call below would do that, and
    // nothing else goes red.
    val coroutine = reloadCoroutine()
    val from = coroutine.indexOf("fun drainDeferred(park: ReloadState")
    val to = coroutine.indexOf("val literalPlan = planReloadTargets(")
    assertTrue("both slice anchors must still exist (drainDeferred, then the literal fast path)", from in 1 until to)
    val drain = coroutine.substring(from, to)
    assertTrue(
      "the reload coroutine's own drain — the path EVERY normal reload takes — must consume the deferral",
      drain.contains("if (processPendingBuildConfigRestart()) return"),
    )
    assertTrue(
      "…and consume it BEFORE draining the save queue: `true` means a restart is coming, and `stop()` " +
        "clears that queue by design",
      drain.indexOf("processPendingBuildConfigRestart()") < drain.indexOf("deferredChanges.poll()"),
    )

    val outer = memberBody(
      "private fun returnToWatchingAndProcessDeferred(",
      "private fun bootstrapAndroidAppModule(",
      "deferredChanges.poll()",
    )
    assertTrue(
      "the outer catch's drain must consume it too — both drains must, not just one",
      outer.contains("if (processPendingBuildConfigRestart()) return"),
    )
    assertTrue(
      "…and it must park BEFORE consuming, or a restart lands on a state that still says RELOADING",
      outer.indexOf("updateState(park)") < outer.indexOf("processPendingBuildConfigRestart()"),
    )

    assertEquals(
      "exactly two consumers: a third copy of the decision is how this drifted apart the first time",
      2,
      Regex("""if \(processPendingBuildConfigRestart\(\)\) return""")
        .findAll(lineStripped("HotSwanService.kt")).count(),
    )
  }

  @Test fun `the restart is handed to the scope, never run inside the reload job`() {
    // `performBuildConfigRestart` is `stop(); start()`, and `stop()` cancels `reloadJob`, which, called
    // inline from `drainDeferred`, is the very coroutine doing the calling. `scope.launch` moves it off
    // that job, the same shape `onBuildConfigChanged` already ships on its armed branch. Un-wrapping it
    // is a one-token edit that reinstates the hazard.
    val body = consumerBody()
    assertTrue(
      "the restart must be launched on the service scope",
      body.contains("scope.launch { performBuildConfigRestart() }"),
    )
    assertEquals(
      "…and that must be the ONLY mention of it in this function — a bare `performBuildConfigRestart()` " +
        "here is `stop()` cancelling the job it is running inside",
      1,
      Regex("""performBuildConfigRestart""").findAll(body).count(),
    )
    val src = lineStripped("HotSwanService.kt")
    assertEquals(
      "the RESTART arm skips the drain (returns true); dropping that dispatches a reload into a service " +
        "that `stop()` is tearing down",
      1,
      Regex("""DeferredBuildConfigAction\.RESTART -> \{\s*scope\.launch \{ performBuildConfigRestart\(\) }\s*true\s*}""")
        .findAll(src).count(),
    )
    assertEquals(
      "the BALLOON arm must fall through (returns false) — it restarts NOTHING, so holding the user's " +
        "queued .kt saves behind a notification would strand them",
      1,
      Regex("""else -> \{\s*showBuildConfigChangedBalloon\("build config"\)\s*false\s*}""").findAll(src).count(),
    )
  }

  @Test fun `the latch is read once, cleared at once, and read nowhere else`() {
    val body = consumerBody()
    val read = body.indexOf("pending = pendingBuildConfigRestart")
    val clear = body.indexOf("pendingBuildConfigRestart = false")
    val balloon = body.indexOf("showBuildConfigChangedBalloon(\"build config\")")
    assertTrue("the decision must read the latch", read > 0)
    assertTrue(
      "…and clear it before anything that can throw, or one failed balloon strands it `true` and wedges " +
        "every later drain into re-deciding a restart that already happened",
      clear in (read + 1) until balloon,
    )
    val src = lineStripped("HotSwanService.kt")
    assertEquals(
      "the latch may be READ in exactly one place — the decision. A second reader is how the first one " +
        "ended up on a branch a normal reload never reaches.",
      1,
      Regex("""pending = pendingBuildConfigRestart\b""").findAll(src).count(),
    )
    // The lookbehind is load-bearing: the declaration is `@Volatile private var pendingBuildConfigRestart
    // = false`, so a bare count is 3 and an assertion tuned to 3 would keep passing after one of the two
    // real clears was deleted. Assert the declaration separately and count only assignments.
    assertTrue(
      "the latch must still be a field, and still start false",
      src.contains("private var pendingBuildConfigRestart = false"),
    )
    assertEquals(
      "…and cleared in exactly two places: here, and `stop()` (which discards the session's deferred work)",
      2,
      Regex("""(?<!var )pendingBuildConfigRestart = false""").findAll(src).count(),
    )
    assertEquals(
      "…and SET in exactly one: `onBuildConfigChanged`'s deferral",
      1,
      Regex("""pendingBuildConfigRestart = true""").findAll(src).count(),
    )
  }
}
