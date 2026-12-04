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
 * **The last hop: where a correct signal is rendered, routed or read.**
 *
 * The machinery underneath (the `-q`-surviving marker family, the five-level failure-reason chain, the
 * unconditional `idea.log` mirror, the delivery ledger) is only as good as its final step, pinned here
 * three ways:
 *
 *  1. **Rendering.** Severity must not be guessed from prose. `\b(failed|error)\b` matches the `error(`
 *     inside `0 caught error(s)`, which would paint the flagship success line in the error colour and,
 *     because `LogColor.ERROR` is the one severity `HotSwanPluginLog` mirrors at `LOG.warn`, write a
 *     warning into the durable support log on every healthy reload. Conversely `not-rendered`, the
 *     strongest "your edit is NOT on screen" signal in the system, contains no matching keyword and
 *     would render neutral grey.
 *  2. **Routing.** A failure must reach the user on the default auto-save path. It does so through the
 *     line, not through popups: a recoverable failure in a red banner reads as *something is badly
 *     wrong*, and item 1's structured severity makes the failure a red line whose colour comes from the
 *     verdict, not from prose. Only `RESTART_REQUIRED` balloons, because it reports an action taken on
 *     the user's process (a force-stop and relaunch) rather than an edit that did not land. The absence
 *     is pinned here and in `ReloadFailureBalloonContractTest`.
 *  3. **Reading.** The `0x0F` fast path's `patched` is a receipt for map insertions, so the IDE's
 *     `applied >= changes.size` gate is always satisfied. The device answers what its recompose actually
 *     read, and this is where that answer becomes words.
 */
class HonestSurfaceTest {

  // ── 1. rendering ──────────────────────────────────────────────────────────────────────────

  private val renderedLine =
    "hotReload: rendered — the app re-composed and its composition settled in 3893ms " +
      "with 0 caught throwable(s)"

  @Test fun `THE FALSE RED — the flagship success line renders GREEN, not ERROR`() {
    assertEquals(LogColor.SUCCESS, classifyLogColor(renderedLine))
  }

  @Test fun `a line worded with error(s) still renders green — head, not prose`() {
    // The reword (`error(s)` → `throwable(s)`) is belt; this is braces. A test that only pinned the
    // new noun would pass while leaving the next message one word away from the same defect.
    val oldWording =
      "hotReload: rendered — the app re-composed and its composition settled in 3893ms " +
        "with 0 caught error(s)"
    assertTrue(
      "that wording trips the keyword pass — so the head match is what keeps it green",
      Regex("""\b(failed|error)\b""").containsMatchIn(oldWording.lowercase()),
    )
    assertEquals(LogColor.SUCCESS, classifyLogColor(oldWording))
  }

  @Test fun `a cap-ended rendered line is green too — the shape a slow device produces`() {
    assertEquals(
      LogColor.SUCCESS,
      classifyLogColor(
        "hotReload: rendered — the app re-composed and its composition ran (it had not gone " +
          "quiescent when the app stopped waiting) in 2520ms with 0 caught throwable(s)",
      ),
    )
  }

  @Test fun `NOT-RENDERED is amber, never NEUTRAL grey`() {
    val line = "hotReload: not-rendered — the class(es) were applied but the app's composition " +
      "THREW while re-composing them: java.lang.ClassCastException — Fn1. Your edit did NOT reach " +
      "the screen; the app is showing the pre-reload UI (or a blank one). " +
      "Check `adb logcat -s ComposeInternal:E`."
    assertFalse(
      "it matches no keyword at all, so the keyword pass alone would render it NEUTRAL",
      Regex("""\b(failed|error)\b""").containsMatchIn(line.lowercase()),
    )
    assertEquals("the strongest stale signal in the product must not be a grey footnote", LogColor.WARN, classifyLogColor(line))
  }

  @Test fun `not-rendered stays amber whatever the device's throwable text happens to say`() {
    // Its tail is data (a class name and a message from the app). The colour may not depend on it.
    for (tail in listOf("java.lang.Error", "MyFailedThing", "boom", "", "an error occurred")) {
      assertEquals(
        "tail=$tail",
        LogColor.WARN,
        classifyLogColor("hotReload: not-rendered — the class(es) were applied but … $tail"),
      )
    }
  }

  @Test fun `RENDER-UNCONFIRMED is neutral — unproven is neither a pass nor a failure`() {
    assertEquals(
      LogColor.NEUTRAL,
      classifyLogColor(
        "hotReload: render-unconfirmed — the app did not report what its composition did with " +
          "this reload (an older HotSwan runtime, a backgrounded or frozen app, or a newer reload " +
          "overtook this one), so whether your edit reached the screen is UNKNOWN",
      ),
    )
  }

  @Test fun `the head match does not swallow the real outcome markers`() {
    // `hotReload: rendered` must not shadow anything the outcome family owns.
    assertEquals(LogColor.WARN, classifyLogColor("hotReload: partial — reinstall for a/Foo"))
    assertEquals(LogColor.ERROR, classifyLogColor("hot reload failed: nothing applied — reinstall"))
    assertEquals(LogColor.ERROR, classifyLogColor("hot reload: RESTART_REQUIRED — relaunching"))
  }

  @Test fun `the two 0x0F fast paths finally agree on their colour`() {
    // `literal hot reload` and `resource hot reload` ride the very same frame, so both belong in the
    // success set, or a resource patch renders neutral grey next to a green literal one.
    assertEquals(LogColor.SUCCESS, classifyLogColor("literal hot reload: patched 3 literal(s) via 0x0F"))
    assertEquals(LogColor.SUCCESS, classifyLogColor("resource hot reload: patched 3 literal(s) via 0x0F"))
  }

  // ── 2. routing ────────────────────────────────────────────────────────────────────────────

  private fun result(
    ok: Boolean = false,
    message: String = "",
    nothingApplied: Boolean = false,
    restartRequired: Boolean = false,
  ) = HotReloadService.Result(
    ok = ok,
    reloadedCount = null,
    message = message,
    nothingApplied = nothingApplied,
    restartRequired = restartRequired,
  )

  @Test fun `RESTART_REQUIRED reaches the user — it force-stopped and relaunched their app`() {
    val notice = restartRequiredNotice(
      result(message = "restart required — app relaunched (reason: superclass changed)", restartRequired = true),
    )
    assertNotNull("the one outcome that TOOK AN ACTION on the user's behalf must be surfaced", notice)
    assertTrue(notice!!.contains("restarted your app"))
  }

  /**
   * **A reload failure never balloons, in any of its shapes.**
   *
   * Each case is a reload failure ("your edit is not live", said four ways) and each returns `null`. A
   * failure with no other surface must still be said: [reloadAnnouncementSeverity] paints the
   * announcement line red from the structured verdict. `the failure is still a RED line` below is the
   * other half of this test and must be read with it: this pins that nothing pops, that one pins that
   * something is still said.
   */
  @Test fun `+ONLY — a reload FAILURE never balloons, in any of its shapes`() {
    val silent = listOf(
      result(message = "nothing applied — reinstall the APK to pick up: a/Foo", nothingApplied = true),
      result(message = "Gradle exited 0 but the reload printed NO outcome marker, so nothing reached the app. …"),
      result(message = "the app answered with an UNRECOGNIZED response, so NOTHING was applied — …"),
      result(message = "hotReload: wrong-app — REFUSED to deliver: the app on the device is com.other"),
      result(
        message = "nothing was pushed because the pusher WITHHELD every class it meant to send, " +
          "so your edit is NOT live: Home.kt",
      ),
      result(message = "compile error — /src/Home.kt:142:25 Unresolved reference 'x'"),
      result(message = "hot reload error: Connection refused"),
      result(ok = true, message = "reloaded (3 class(es))"),
      result(ok = true, message = "reloaded (3 class(es)) — partial: reinstall for a/Foo"),
    )
    for (r in silent) {
      assertNull("a reload failure must not pop a balloon: ${r.message}", restartRequiredNotice(r))
    }
  }

  @Test fun `the failure is still a RED line — the substitute the balloons were traded for`() {
    // The bar for silencing a channel: every shape above must still say something, in red. The colour
    // comes from the structured verdict (`ReloadOutcome.health`), never from the prose, which is what
    // makes this a real substitute rather than a hope about keyword matching.
    val failures = listOf(
      result(message = "nothing applied — reinstall the APK to pick up: a/Foo", nothingApplied = true),
      result(message = "Gradle exited 0 but the reload printed NO outcome marker, so nothing reached the app."),
      result(message = "the app answered with an UNRECOGNIZED response, so NOTHING was applied"),
      result(message = "hotReload: wrong-app — REFUSED to deliver: the app on the device is com.other"),
      result(message = "restart required — app relaunched (reason: superclass changed)", restartRequired = true),
    )
    for (r in failures) {
      val outcome = ReloadOutcome.fromResult(r, fastPath = false)
      assertEquals(
        "silencing the balloon is only honest while this stays RED: ${r.message}",
        LogColor.ERROR,
        reloadAnnouncementSeverity(outcome),
      )
      // …and the line the user reads is that announcement, at that severity.
      assertEquals(
        LogColor.ERROR,
        LogEntry(message = reloadAnnouncement(r), severity = reloadAnnouncementSeverity(outcome)).color,
      )
    }
  }

  @Test fun `the ONE shape that trades red for amber — and it is the more accurate colour`() {
    // Stated rather than glossed. A mixed reload (one leg applied, another answered `wrong-app`) is
    // `partial_reinstall` ⇒ amber, not red: "your edit is NOT live" would be a flat lie about a leg that
    // did apply. The surviving red set above is unaffected because `nothingApplied` and
    // `restartRequired` are decided above the partial branch in `ReloadOutcome.health`.
    val mixed = HotReloadService.Result(
      ok = false,
      reloadedCount = 148,
      message = "partial reload — hotReload: wrong-app — REFUSED to deliver on one leg",
      partial = true,
    )
    assertEquals(LogColor.WARN, reloadAnnouncementSeverity(ReloadOutcome.fromResult(mixed, fastPath = false)))
    assertNull("…and it must not balloon either", restartRequiredNotice(mixed))
    // The stronger states still win over `partial`, so nothing above went amber by accident.
    val alsoPartial = HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "nothing applied — reinstall the APK",
      nothingApplied = true,
      partial = true,
    )
    assertEquals(
      LogColor.ERROR,
      reloadAnnouncementSeverity(ReloadOutcome.fromResult(alsoPartial, fastPath = false)),
    )
  }

  @Test fun `the restart balloon throttle is still 5s`() {
    // A save-storm of shape-changing edits must produce one notification, not twenty.
    assertEquals(5_000L, HotSwanService.RESTART_BALLOON_THROTTLE_MS)
  }

  // ── 3. reading: the 0x0F fast path's verdict ──────────────────────────────────────────────

  private fun confirm(
    settled: Boolean = true,
    caught: Int = 0,
    patched: Int = -1,
    observed: Int = -1,
    invalidationError: String = "",
    firstErrorClass: String = "",
  ) = """{"generation":4,"settled":$settled,"recomposerIdle":true,"settleMs":90,""" +
    """"caughtCount":$caught,"firstErrorClass":"$firstErrorClass","firstErrorMessage":"",""" +
    """"invalidationError":"$invalidationError","literalKeysPatched":$patched,""" +
    """"literalKeysObserved":$observed}"""

  @Test fun `THE POINT — a patch nothing read SAYS SO`() {
    // Without the read probe the device reply would be `ok:true, patched:2` and the IDE would print
    // `literal hot reload: patched 2` green over an unchanged screen. The finding itself is the fix;
    // its severity is settled separately (see `an ambiguous observed=0 is INFORMATIONAL`).
    val v = literalPatchVerdict(confirm(patched = 2, observed = 0))
    assertTrue("the fast path must not be silent about it: $v", v.isNotEmpty())
    assertTrue("must name the count: $v", v.contains("2 patched literal(s)"))
    assertTrue("must state that nothing read them: $v", v.contains("none of the 2"))
  }

  @Test fun `a patch that WAS read reports it as measured, and is not a warning`() {
    val v = literalPatchVerdict(confirm(patched = 2, observed = 2))
    assertTrue("$v", v.contains("all 2 read by the running composition"))
    assertFalse("a proven patch must not be painted amber: $v", literalPatchVerdictIsWarning(v))
  }

  @Test fun `a PARTIALLY read patch states the ratio and is not an alarm`() {
    // On a real app only some of the wrapped literals are in the composition at any moment; that is the
    // ordinary case and may not be painted amber.
    val v = literalPatchVerdict(confirm(patched = 3, observed = 1))
    assertTrue("$v", v.contains("1 of 3"))
    assertFalse("some read + some off-screen is ordinary: $v", literalPatchVerdictIsWarning(v))
  }

  @Test fun `HotSwan's own recompose throwing is reported, not left to logcat`() {
    val v = literalPatchVerdict(
      confirm(patched = 1, observed = 0, invalidationError = "java.lang.IllegalStateException: boom"),
    )
    assertTrue(literalPatchVerdictIsWarning(v))
    assertTrue("must name it: $v", v.contains("boom"))
    assertTrue("must attribute it to HotSwan: $v", v.contains("HotSwan's own recompose THREW"))
  }

  @Test fun `a composition that threw wins over the observed count`() {
    val v = literalPatchVerdict(confirm(caught = 1, patched = 1, observed = 0, firstErrorClass = "java.lang.ClassCastException"))
    assertTrue(literalPatchVerdictIsWarning(v))
    assertTrue("$v", v.contains("java.lang.ClassCastException"))
  }

  @Test fun `every unmeasurable shape says NOTHING — except the one the device attributes to THIS push`() {
    // The fixtures below all use the default `expectedGeneration = -1L`, which is what keeps them silent.
    // With a real generation, `generation:-1 settled:false` is the runtime's own "I have no record of
    // what you asked about" and is reported by name (see `PerSavePrepMemoTest`). Everything here is
    // silent because an answer that cannot be attributed to a push may not be spoken about as if it could.
    // An older runtime, a device that never answered, a truncated frame, a superseded settle: all of
    // these must leave `literal hot reload: patched N literal(s) via 0x0F` exactly as it is.
    for (json in listOf(
      "",
      "{}",
      """{"type":"failed","message":"unknown frame type 0x1b"}""",
      confirm(settled = false, caught = -1),
      confirm(patched = -1, observed = -1),
      confirm(patched = 2, observed = -1),
    )) {
      assertEquals("must add nothing: $json", "", literalPatchVerdict(json))
    }
  }

  @Test fun `a verdict about a DIFFERENT generation is not attributed to this patch`() {
    // The fast path takes generations from the same counter as the reload path, so a second save
    // landing during this patch's drain would otherwise hand us its verdict. The confirm body above
    // always reports generation 4.
    assertEquals("", literalPatchVerdict(confirm(patched = 2, observed = 2), expectedGeneration = 9))
    assertTrue(
      "…and the matching one still gets through, or the feature goes dark",
      literalPatchVerdict(confirm(patched = 2, observed = 2), expectedGeneration = 4).isNotEmpty(),
    )
    // `-1` = "do not check" (a diagnostic caller); it must not accidentally reject everything.
    assertTrue(literalPatchVerdict(confirm(patched = 2, observed = 2)).isNotEmpty())
  }

  @Test fun `the verdict never claims a pixel — the SAME discipline the reload line is held to`() {
    // The evidence is "a wrapper read the key during the settle", which is strictly more than `patched`
    // proves and strictly less than a pixel, so the verdict may not claim the screen any more than the
    // reload line may (the rule `RenderConfirmationTest`'s sibling holds that line to).
    for (v in listOf(
      literalPatchVerdict(confirm(patched = 1, observed = 1)),
      literalPatchVerdict(confirm(patched = 3, observed = 1)),
      literalPatchVerdict(confirm(patched = 1, observed = 0)),
    )) {
      assertFalse("must not promise a pixel: $v", v.contains("on screen") && !v.contains("NOT on screen"))
    }
    assertTrue(
      "…and it must still say what WAS measured",
      literalPatchVerdict(confirm(patched = 1, observed = 1)).contains("read by the running composition"),
    )
  }

  @Test fun `an ambiguous observed=0 is INFORMATIONAL, never an alarm`() {
    // `observed == 0` means either "the compiler never wrapped these" (the real silent-stale family) or
    // "this screen is not the one on display", indistinguishable from the device, and the second is
    // completely healthy. Painting this amber would be a false alarm on the majority of literal edits.
    val v = literalPatchVerdict(confirm(patched = 2, observed = 0))
    assertFalse("must NOT be a warning: $v", literalPatchVerdictIsWarning(v))
    assertTrue("but it must still state the finding: $v", v.contains("none of the 2 patched literal(s)"))
    assertTrue("…and name both causes: $v", v.contains("off-screen") && v.contains("never wrapped"))
  }

  // ── 4. the wiring: the seam a dead signal hides behind ───────────────────────────────────────

  // The leg carries the confirm evidence and derives its verdict from it (a hand-written `verdict`
  // string is not expressible, which is the point: the prose and the structured facts are the same
  // parse). A leg with no confirm renders `""`.
  private fun leg(label: String, patched: Int, confirmJson: String? = null, ok: Boolean = true) =
    label to LiteralLegPush(
      HotReloadService.Result(ok = ok, reloadedCount = patched, message = "patched $patched literal(s) via 0x0F"),
      confirm = confirmJson?.let { literalPatchEvidence(it) },
    )

  @Test fun `THE DEAD SIGNAL — the aggregate must CARRY each leg's verdict, not rebuild past it`() {
    // If `pushTo` put the verdict in `Result.message` and the aggregate rebuilt its text from
    // `reloadedCount`, the read-probe signal would be computed, paid for with a second socket round-trip,
    // and never shown. The verdict travels in its own field, and this test makes losing it impossible.
    val out = aggregateLiteralPatchResults(
      listOf(leg("Android", 2, confirmJson = confirm(patched = 2, invalidationError = "boom"))),
    )
    assertTrue(out.ok)
    assertTrue("the verdict must survive the aggregate: ${out.message}", out.message.contains("NOT on screen"))
    assertTrue(
      "…and it must still be recognised as a warning downstream",
      literalPatchVerdictIsWarning(out.message),
    )
  }

  @Test fun `the aggregate keeps its pre-existing rules — ok=ALL, count=MIN`() {
    val mixed = aggregateLiteralPatchResults(listOf(leg("Android", 3), leg("Desktop", 1)))
    assertTrue(mixed.ok)
    assertEquals("MIN, never the sum: the caller gates `applied >= changes.size`", 1, mixed.reloadedCount)

    val oneDead = aggregateLiteralPatchResults(
      listOf(leg("Android", 3), leg("Desktop", 0, ok = false)),
    )
    assertFalse("a single dead leg must fall through to the Gradle path", oneDead.ok)
    assertTrue(oneDead.message.startsWith("literal patch incomplete — "))
    assertTrue("and it must name the leg that failed: ${oneDead.message}", oneDead.message.contains("Desktop: FAILED"))
  }

  @Test fun `a healthy leg with an empty verdict is byte-identical to the pre-change text`() {
    assertEquals(
      "Android: patched 2",
      aggregateLiteralPatchResults(listOf(leg("Android", 2))).message,
    )
  }

  @Test fun `the confirm budget EXCEEDS the device's own literal drain floor`() {
    // A budget below the device's drain floor means a cap-ended literal settle can never be read: the IDE
    // stops waiting just before the answer exists, blocks the sub-second path for the full budget, and
    // renders `""`. The relation is pinned here because it is a cross-module invariant no compiler checks.
    //
    // Device ceiling = `HotSwanV2Server.LITERAL_DRAIN_DEADLINE_MS` (a deadline in milliseconds, not a
    // poll count times a cadence, which would silently re-scale when the cadence changed). Mirrored,
    // because `:protocol` and the runtime are deliberately off this module's classpath.
    val deviceLiteralDrainFloorMs = 840L
    assertTrue(
      "the IDE must outlive the device's worst-case literal settle: " +
        "$LITERAL_CONFIRM_WAIT_MS vs ${deviceLiteralDrainFloorMs}ms",
      LITERAL_CONFIRM_WAIT_MS > deviceLiteralDrainFloorMs,
    )
    assertTrue(
      "…and must stay small enough not to turn a sub-second fast path into a multi-second one",
      LITERAL_CONFIRM_WAIT_MS <= 3_000L,
    )
  }

  @Test fun `the throttle is a RULE, not a constant — a save-storm produces ONE balloon`() {
    // The claim worth pinning is behavioural. Pinning only the constant left the rule untested, and
    // an inline `System.currentTimeMillis()` comparison cannot be tested at all.
    assertTrue("the very first restart must always be surfaced", restartBalloonDue(0L, 1_000L))
    assertFalse("a second restart 200ms later must be swallowed", restartBalloonDue(1_000L, 1_200L))
    assertFalse("…and at 4999ms", restartBalloonDue(1_000L, 5_999L))
    assertTrue("…but not at 5000ms", restartBalloonDue(1_000L, 6_000L))
    // A save-storm: twenty restarts inside one throttle window ⇒ exactly one balloon.
    var last = 0L
    var balloons = 0
    for (t in 1..20) {
      val now = 1_000L + t * 100L
      if (restartBalloonDue(last, now)) { balloons++; last = now }
    }
    assertEquals("one notification, not twenty", 1, balloons)
  }

  @Test fun `the RESTART balloon does not claim a restart that did not happen`() {
    // `restartRequired` covers three shapes and only the Android one relaunches anything. Saying
    // "HotSwan restarted your app" for the desktop shape would contradict the router's own "Your Android
    // app was NOT force-stopped" beside it.
    val android = restartRequiredNotice(
      result(message = "restart required — app relaunched (reason: superclass changed)", restartRequired = true),
    )!!
    assertTrue(android.startsWith("HotSwan restarted your app"))

    val desktop = restartRequiredNotice(
      result(
        message = "restart required — restart the Desktop app manually to pick this change up " +
          "(reason: x). Your Android app was NOT force-stopped (the restart was demanded by the " +
          "Desktop leg only).",
        restartRequired = true,
      ),
    )!!
    assertFalse("must not claim a restart it did not perform: $desktop", desktop.contains("restarted your app"))
    assertTrue(desktop.contains("needs a restart"))
  }

  @Test fun `a warning verdict makes the fast-path log entry AMBER, not the green it rides on`() {
    // `literal hot reload: …` is in `classifyLogColor`'s success set, so appending an honest
    // "your edit is NOT on screen" finding to it would have rendered the finding bright green.
    val message = "literal hot reload: patched 1 literal(s) via 0x0F" +
      literalPatchVerdict(confirm(patched = 1, observed = 0, invalidationError = "java.lang.IllegalStateException: boom"))
    assertEquals(
      LogColor.WARN,
      LogEntry(message = message, isWarning = literalPatchVerdictIsWarning(message)).color,
    )
    val healthy = "literal hot reload: patched 1 literal(s) via 0x0F" +
      literalPatchVerdict(confirm(patched = 1, observed = 1))
    assertEquals(
      LogColor.SUCCESS,
      LogEntry(message = healthy, isWarning = literalPatchVerdictIsWarning(healthy)).color,
    )
  }
}
