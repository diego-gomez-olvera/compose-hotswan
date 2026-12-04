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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.logging.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The iOS honesty-signal level and head contract (the iOS counterpart of
 * [HotReloadMarkerContractTest]'s `-q` audit).
 *
 * The IDE invokes Gradle with `-q`, which shows only QUIET and ERROR output (Gradle's level order is
 * `DEBUG < INFO < LIFECYCLE < WARN < QUIET < ERROR`), so anything at `warn`/`lifecycle`/`info` is
 * silently dropped. These honesty signals of [HotReloadIosTask] must therefore be `logger.quiet`, or
 * the reload reads as a clean green over a stale or partially declined edit:
 *
 *  (a) the push-time ID-parity diagnostic note;
 *  (b) the incidental-declines line `hotswan-ios: the app declined N of M pushed update(s) ...`;
 *  (c) the full task's `hotswan-ios: instant reload rejected (...)` / `... not applicable (...)` lines;
 *  (d) the [unconsumedDeliveryReport] (delivered, but nothing will load it).
 *
 * The level assertions are a source-policy scan of `HotReloadIosTask.kt`, because a live task can't be
 * driven through `deliver()` in a unit-test JVM (the harness limit [HotReloadMarkerContractTest]
 * documents). The head assertions replicate the IDE's actual checks (`HotReloadService.parseIosLegSignals`
 * / `resolveIosGradleFailureReason`): `output.contains("hotswan-ios: delivered")` decides delivery
 * success, so the unconsumed report's head must never match it.
 */
class HotReloadIosSignalContractTest {

  // ── the root cause, stated against the real Gradle enum ─────────────────────────────────

  @Test fun `warn, lifecycle and info are all below QUIET, which is why -q dropped the signals`() {
    assertTrue(LogLevel.WARN.ordinal < LogLevel.QUIET.ordinal)
    assertTrue(LogLevel.LIFECYCLE.ordinal < LogLevel.QUIET.ordinal)
    assertTrue(LogLevel.INFO.ordinal < LogLevel.QUIET.ordinal)
  }

  // ── level contract (source-policy scan, mirrors HotReloadMarkerContractTest) ─────────────

  /**
   * The delta tier's own files must log at `quiet` too.
   *
   * The delta task and the declaration derivation live outside `HotReloadIosTask.kt`, and other messages
   * (`iosDeltaRouteFor`, `iosReloadDeltaRefusal`) point the user at "the line above" that these files
   * print. Every user-facing line in them is a refusal or its counterpart, so the rule is simply that
   * neither file may log below `quiet` at all, which also covers any line added later.
   */
  @Test fun `the delta tier's own refusals are emitted at quiet, in every file that makes one`() {
    for (source in deltaTierSources()) {
      val code = codeOf(source)
      for (call in listOf(".warn(", ".lifecycle(", ".info(")) {
        assertFalse(
          "${source.name} must not log below `quiet`: the IDE runs Gradle with `-q`, so a refusal at " +
            "`$call` is written to nobody — and two other messages point the reader at it. Offending " +
            "line(s):\n" + code.lines().filter { it.contains(call) }.joinToString("\n"),
          code.contains(call),
        )
      }
      assertTrue(
        "${source.name} must still SAY something — a file that logs nothing at all would pass the check " +
          "above vacuously",
        code.contains(".quiet("),
      )
    }
  }

  @Test fun `no honesty signal is emitted below quiet`() {
    val code = codeOf(iosTaskSource())
    for (call in listOf("logger.warn(", "logger.lifecycle(", "logger.info(")) {
      // (b) + (c): the head literals may only appear inside `logger.quiet(` argument lists. A window is
      // the text from the call up to the next `logger.` call. The last window runs to EOF, which is why
      // the report, signal (d), is checked by its exact call pattern below instead of a window token: its
      // function definition legitimately lives after the file's last logger call.
      for (window in callWindows(code, call)) {
        for (banned in SIGNAL_TOKENS) {
          assertFalse(
            "an iOS honesty signal must never be logged below `quiet` — the IDE's `-q` drops it and " +
              "the reload reads as a clean green over a stale edit. Offending `$call` call:\n$window",
            window.contains(banned),
          )
        }
      }
      // (d): the unconsumed-delivery report must never be routed through a below-quiet logger.
      assertFalse(
        "the unconsumed-delivery report must never be logged below `quiet`",
        code.contains("${call}unconsumedDeliveryReport("),
      )
    }
  }

  @Test fun `every honesty signal is emitted at logger-quiet`() {
    val code = codeOf(iosTaskSource())
    // (b) + (c): each head literal must sit inside a `logger.quiet(` argument list.
    for (head in listOf(
      "hotswan-ios: the app declined",
      "hotswan-ios: instant reload rejected",
      "hotswan-ios: instant reload not applicable",
    )) {
      var at = code.indexOf(head)
      assertTrue("signal head `$head` not found in HotReloadIosTask.kt — was it renamed?", at >= 0)
      while (at >= 0) {
        val lead = code.substring(maxOf(0, at - 160), at)
        assertTrue(
          "`$head` must be emitted at `logger.quiet` (the only level that survives `-q`). Context:\n$lead$head",
          lead.contains("logger.quiet("),
        )
        at = code.indexOf(head, at + head.length)
      }
    }
    // (d): the unconsumed / unproven report call site. Every refusal arrives as [IosDeliveryProof]'s
    // `NotProven.message` (built by `unconsumedDeliveryReport` or `unprovenDeliveryReport`, chosen by the
    // pure `iosDeliveryProof`). The one branch that prints a refusal must print it at `quiet`, and the
    // success head must be reachable only from the `Consumed` branch.
    assertTrue(
      "every delivery refusal must be emitted at `logger.quiet`",
      code.contains("is IosDeliveryProof.NotProven -> logger.quiet(proof.message)"),
    )
    assertFalse(code.contains("logger.warn(proof.message"))
    assertFalse(code.contains("logger.lifecycle(proof.message"))
    assertTrue(
      "the `delivered` success head must sit in the Consumed branch and nowhere else — it IS the IDE's " +
        "definition of `the iOS reload succeeded`",
      code.contains("is IosDeliveryProof.Consumed -> logger.quiet(") &&
        code.indexOf("hotswan-ios: delivered {}.framework") > code.indexOf("is IosDeliveryProof.Consumed"),
    )
    assertEquals(
      "exactly one emission of the delivered success head",
      1,
      Regex(Regex.escape("hotswan-ios: delivered {}.framework")).findAll(code).count(),
    )
    // (a): the ID-parity note sink the task hands to the push.
    assertTrue(
      "the push's diagnostic-note sink must log at `quiet`",
      code.contains("note = { logger.quiet(it) }"),
    )
    assertFalse(code.contains("note = { logger.warn"))
  }

  // ── head contract: replicating the IDE's contains-checks and regexes ─────────────────────

  @Test fun `the unconsumed report head is delivery-NOT-consumed and never matches the delivered success check`() {
    val report = unconsumedDeliveryReport("hotswanreload7", "com.x.app", "SIM-UDID-1234")
    assertTrue(
      "the IDE keys the stale outcome on this exact head",
      report.startsWith("hotswan-ios: delivery NOT consumed — "),
    )
    // The IDE decides iOS delivery success via `output.contains("hotswan-ios: delivered")`, so a report
    // head starting that way would count a stale edit as success. The report must never contain any
    // success/fallback machine head.
    assertFalse("must never match the delivered success check", report.contains("hotswan-ios: delivered"))
    assertFalse("must never match the instant-reload success check", report.contains("hotswan-ios: reloaded"))
    assertFalse("must never match the fast-miss check", report.contains("hotswan-ios: instant reload unavailable"))
    // Single line: the IDE extracts the reason with the line-scoped regex below.
    assertFalse("must be a single line", report.contains('\n'))
    assertEquals(
      "the IDE's extraction regex must capture the WHOLE report as the outcome reason",
      report,
      Regex("hotswan-ios: delivery NOT consumed[^\\n]*").find("before\n$report\nafter")?.value,
    )
  }

  @Test fun `the incidental-declines head matches the IDE's fold regex`() {
    // The literal the task formats (Gradle `{}` placeholders), pinned so a re-spelling here fails
    // loudly instead of silently un-matching the IDE's `hotswan-ios: the app declined[^\n]*` fold.
    val code = codeOf(iosTaskSource())
    assertTrue(
      code.contains("hotswan-ios: the app declined {} of {} pushed update(s), none of them part of your edit: {}"),
    )
    val rendered = "hotswan-ios: the app declined 2 of 5 pushed update(s), none of them part of your " +
      "edit: [com.x.Chart] — those composables keep their built-in version; editing one falls back to " +
      "the full reload."
    assertEquals(rendered, Regex("hotswan-ios: the app declined[^\\n]*").find("x\n$rendered\ny")?.value)
  }

  @Test fun `the device's decline REASON is appended, leaving the head and the sentence intact`() {
    // The reason clause is a trailing `{}` fed by `Applied.incidentallyRejectedReasons`. Appending is the
    // only safe shape: the head `hotswan-ios: the app declined` is the IDE's fold key and is on its
    // never-a-failure-reason list, so it must not move; and the clause is `""` on every runtime with no
    // reason trailer, which keeps the base sentence byte-identical (the assertion above renders that case).
    val code = codeOf(iosTaskSource())
    assertTrue(
      "the reason clause must be APPENDED to the existing sentence, not spliced into it",
      code.contains("editing one falls back to the \" +\n              \"full reload.{}\"") ||
        code.contains("full reload.{}"),
    )
    assertTrue(
      "the incidental branch must render the reasons through the SAME helper the blocking branch uses",
      // Whitespace-insensitive on purpose, so a formatting-only change cannot fail a test about which
      // helper the branch calls. Pin the property, not the layout.
      Regex("""incidentallyRejectedReasons\s*=\s*deviceRejectionReasons\(""").containsMatchIn(code),
    )
    // ...and the fold still swallows the whole line, reason clause included. Rendered from the real
    // producer, not hand-written, so a collision between the clause's leading "." and the period the
    // sentence already ends in ("full reload.. The app's reason(s)") is visible.
    val clause = deviceRejectionReasons(
      blocking = listOf(9),
      nameOf = { "ui.Chart()" },
      reasonOf = { "op #9: unregistered EXIT id 4410" },
    ).removePrefix(".")
    val rendered = "hotswan-ios: the app declined 1 of 3 pushed update(s), none of them part of your " +
      "edit: [ui.Chart()] — those composables keep their built-in version; editing one falls back to " +
      "the full reload.$clause"
    assertTrue("the sentence must not end in a double period, got: $rendered", !rendered.contains(".."))
    assertTrue("the reason must actually be in the line, got: $rendered", rendered.contains("op #9"))
    assertTrue("must stay a single line for the line-scoped fold", !rendered.contains('\n'))
    assertEquals(rendered, Regex("hotswan-ios: the app declined[^\\n]*").find("x\n$rendered\ny")?.value)
  }

  @Test fun `a device reason containing a newline cannot truncate the line-scoped fold`() {
    // The reason text is device-authored and every host consumer is line-scoped. A newline would cut the
    // IDE's `[^\n]*` fold mid-sentence and spill the tail into the log unattributed, so the renderer
    // flattens it; pinned here because the runtime cannot be relied on to keep it single-line.
    val clause = deviceRejectionReasons(
      blocking = listOf(9),
      nameOf = { "ui.Chart()" },
      reasonOf = { "op #9: crashed\nat frame 3\r\nand again" },
    )
    assertTrue("no newline may survive the renderer, got: $clause", !clause.contains('\n') && !clause.contains('\r'))
    assertTrue("…and the text itself must survive, got: $clause", clause.contains("at frame 3"))
  }

  @Test fun `the diagnostic note head is stable and in the hotswan-ios family`() {
    assertEquals("hotswan-ios: note — ", IOS_DIAGNOSTIC_NOTE_HEAD)
    assertTrue(IOS_DIAGNOSTIC_NOTE_HEAD.startsWith("hotswan-ios: "))
    // Must not collide with the machine outcome heads the IDE parses.
    for (outcome in listOf("hotswan-ios: delivered", "hotswan-ios: reloaded", "hotswan-ios: instant reload")) {
      assertFalse(IOS_DIAGNOSTIC_NOTE_HEAD.startsWith(outcome))
    }
  }

  @Test fun `the full-task fallback heads never collide with the fast-miss machine head`() {
    // `instant reload rejected` / `not applicable` (informational: the full reload still runs in the
    // same task) must never read as the fast task's `instant reload unavailable` head, which the IDE
    // keys the phase-2 fallback on. A collision would fire a second, useless full reload.
    for (head in listOf(
      "hotswan-ios: instant reload rejected (reason) — doing the full reload instead.",
      "hotswan-ios: instant reload not applicable (reason) — doing the full reload instead.",
    )) {
      assertFalse(head.contains("instant reload unavailable"))
      assertFalse(head.contains("hotswan-ios: delivered"))
      assertFalse(head.contains("hotswan-ios: reloaded"))
    }
  }

  @Test fun `the existing report-content pins survive the head change`() {
    // The head must not weaken the report's substance (IosSimulatorReloadGateTest pins more).
    val report = unconsumedDeliveryReport("hotswanreload7", "com.x.app", "SIM-UDID-1234")
    assertTrue(report.contains("NOTHING WILL LOAD IT"))
    assertTrue(report.contains("the edit stays stale"))
    assertTrue(report.contains("hotswanreload7.framework"))
    assertTrue(report.contains("com.x.app"))
  }

  // ── the capability handshake ──────────────────────────────────────────────────────────────
  //
  // `IosOutcomeMarkers` / `parseIosLegSignals` / `iosReportedNothing` on the IDE side refuse to synthesize
  // a green out of an iOS run that exited 0 having printed no recognizable outcome, but only for a run
  // that announced the handshake. Absence has to keep meaning "pre-handshake Gradle plugin, stay lenient",
  // because the Gradle plugin is pinned per project while the IDE plugin updates independently.

  /**
   * The frozen wire contract. Matched verbatim-by-prefix on the IDE side; re-spelling it makes this
   * plugin look pre-handshake to every shipped IDE build and silently re-opens the false green. Pure
   * ASCII by construction, because a charset round-trip can mangle non-ASCII characters such as U+2014.
   */
  @Test fun `the iOS capability handshake line is frozen at hotswan-ios markers=1`() {
    assertEquals("hotswan-ios: markers=1", HotReloadIosMarkers.CAPABILITY)
    assertTrue(
      "the marker must be in the `hotswan-ios: ` family the IDE's live log echo forwards",
      HotReloadIosMarkers.CAPABILITY.startsWith("hotswan-ios: "),
    )
    assertTrue(
      "pure ASCII — no em-dash, no arrow",
      HotReloadIosMarkers.CAPABILITY.all { it.code in 0x20..0x7E },
    )
    // The IDE reads it generation-agnostically (`hotswan-ios: markers=(\d+)`, any capture >= 1 is capable),
    // so a future `markers=2` is a superset. Replicate that exact parse here.
    val generation = Regex("""hotswan-ios: markers=(\d+)""")
      .find(HotReloadIosMarkers.CAPABILITY)?.groupValues?.get(1)?.toIntOrNull()
    assertEquals(1, generation)
    // `markers=0` reads as not capable on the IDE side: never renumber downwards.
    assertTrue((generation ?: 0) >= 1)
  }

  /**
   * The handshake is worthless unless it is unconditional. [HotReloadIosTask.deliver] throws on a missing
   * UDID, a missing bundle id and a missing linked framework; if any of those could pre-empt the line the
   * IDE could not tell "old plugin, be lenient" from "new plugin that bailed early", the very ambiguity
   * the token removes. Pinned structurally: the emission must be the first statement of the task action.
   */
  @Test fun `the iOS capability handshake is emitted at quiet before every early exit in deliver`() {
    val code = codeOf(iosTaskSource())
    val deliverAt = code.indexOf("internal fun deliver() {")
    assertTrue("the @TaskAction `deliver()` was not found — did it get renamed?", deliverAt > 0)
    val emitAt = code.indexOf("logger.quiet(HotReloadIosMarkers.CAPABILITY)", deliverAt)
    assertTrue(
      "the iOS capability handshake must be emitted from inside deliver() at `logger.quiet` — the only " +
        "level that survives the IDE's `-q`, and the ONLY thing that arms `iosReportedNothing`",
      emitAt > deliverAt,
    )
    val prologue = code.substring(deliverAt + "internal fun deliver() {".length, emitAt)
    for (exit in listOf("return", "throw ")) {
      assertFalse(
        "nothing may exit deliver() before the capability handshake. Offending prologue:\n$prologue",
        prologue.contains(exit),
      )
    }
    // One home for the literal: a call site must not be able to re-introduce an ad-hoc, mis-levelled copy.
    assertEquals(
      "the `hotswan-ios: markers=` literal may only be constructed inside HotReloadIosMarkers",
      1,
      Regex(Regex.escape("\"hotswan-ios: markers=")).findAll(code).count(),
    )
    // ...and never from the stub task, which is not a reload-task execution: the line is a promise that a
    // terminal outcome follows it.
    val stubAt = code.indexOf("internal fun generate() {")
    assertTrue(stubAt > 0)
    assertFalse(
      "the stub generator must not announce the handshake",
      code.substring(stubAt, deliverAt).contains("HotReloadIosMarkers.CAPABILITY"),
    )
  }

  /** Every terminal outcome the task can print must be one the IDE recognises, or it reads as silence. */
  @Test fun `each recognizable outcome head is still emitted by the task`() {
    val code = codeOf(iosTaskSource())
    // Mirrors `IosOutcomeMarkers.OUTCOME_HEADS` + the fast-miss regex on the IDE side.
    for (head in listOf(
      "hotswan-ios: delivered {}.framework",
      "hotswan-ios: reloaded {} instantly",
      "hotswan-ios: instant reload unavailable",
    )) {
      assertTrue("outcome head `$head` disappeared — the IDE would read this run as silence", code.contains(head))
    }
    assertTrue(
      "the unconsumed report is the fourth recognizable outcome",
      unconsumedDeliveryReport("b", "i", "u").startsWith("hotswan-ios: delivery NOT consumed"),
    )
  }

  // ── a latched device revert is not a rejection of this push ───────────────────────────────
  //
  // `HotSwanBlocks.finishReloadGate` can revert an op-stream install the socket already replied `Ok` to.
  // That verdict has no reply to ride on, so the runtime latches it and returns `RestartRequired(reason)`
  // at the top of the next reload; `sendOpStreamReload` wraps it as `Failed("restart required: ...")` and
  // `fastPathDecision` routes it to COPY (the full reload, the correct remedy). The head must say that a
  // previous push was applied and then thrown away, not that this push was rejected.

  @Test fun `the device's real latch sentence is recognised as a previous-push revert`() {
    // Verbatim from `hotswan-ios`'s HotSwanBlocks.finishReloadGate, wrapped as sendOpStreamReload wraps it.
    val deviceReason = "restart required: HotSwan: the reload of the composable with funKey=27181 was " +
      "applied and then REVERTED on device — its interpreted body wrote a different slot sequence than " +
      "the compiled one (own-slot #4 diverges), which would silently corrupt the composition's remembered " +
      "state, so HotSwan discarded it and put the compiled body back. Your edit did NOT take effect. This " +
      "build does a full reload instead, which applies it."
    assertTrue(isLatchedDeviceRevert(deviceReason))
  }

  @Test fun `an ordinary push failure keeps the original rejected head`() {
    // Every other `Failed` reason this task can carry: none may be mistaken for a latched revert, or the
    // head would blame a previous push for a rejection that happened right now.
    for (reason in listOf(
      "restart required: schema change",
      "the app installed 2 of 5 pushed update(s); your edit's [com.x.Home()] was refused",
      "unrecognized server response",
      "no instant-reload data (build the app once)",
    )) {
      assertFalse("`$reason` must not read as a latched revert", isLatchedDeviceRevert(reason))
    }
  }

  @Test fun `the latched-revert head is emitted at quiet and never collides with a machine head`() {
    val code = codeOf(iosTaskSource())
    assertTrue(
      "the COPY branch must branch on the latched-revert predicate, not print one head for both cases",
      code.contains("if (isLatchedDeviceRevert(push.reason)) {"),
    )
    val head = "hotswan-ios: a previous instant reload was REVERTED on device"
    val at = code.indexOf(head)
    assertTrue("the latched-revert head is missing — a latched revert would be misattributed to THIS push", at > 0)
    assertTrue(
      "it must be `quiet`; the IDE's `-q` drops anything lower",
      code.substring(maxOf(0, at - 160), at).contains("logger.quiet("),
    )
    // It is informational (the full reload still runs in the same task), so it must not read as any
    // machine head the IDE keys a decision on.
    val rendered = "$head (restart required: …) — doing the full reload instead."
    assertFalse(rendered.contains("hotswan-ios: delivered"))
    assertFalse(rendered.contains("hotswan-ios: reloaded"))
    assertFalse("must never fire the IDE's phase-2 fall-back", rendered.contains("instant reload unavailable"))
    assertFalse("…and must not read as the OTHER full-task head either", rendered.contains("instant reload rejected"))
    // The original head survives for every non-revert failure: `resolveIosGradleFailureReason` and the
    // IDE's `parseReloadResult` stay in lockstep with it.
    assertTrue(code.contains("hotswan-ios: instant reload rejected ({}) — doing the full reload instead."))
  }

  // ── helpers (mirrors HotReloadMarkerContractTest) ────────────────────────────────────────

  private companion object {
    /**
     * The honesty-signal head literals. These only ever occur inside logger-call string
     * literals, so a window scan is sound for them. Signal (d)'s call and (a)'s note sink are checked
     * structurally instead (their identifiers legitimately appear outside logger calls).
     */
    val SIGNAL_TOKENS = listOf(
      "hotswan-ios: the app declined",
      "hotswan-ios: instant reload rejected",
      "hotswan-ios: instant reload not applicable",
      "hotswan-ios: a previous instant reload was REVERTED on device",
      // Not `hotswan-ios: markers=`: its literal lives in the `HotReloadIosMarkers` object, which sits
      // after the file's last `logger.lifecycle(` call and would therefore fall inside that call's
      // scan window. Its level is pinned structurally instead; see
      // `the iOS capability handshake is emitted at quiet before every early exit in deliver`.
    )

    /**
     * The delta tier's own sources: the delta task (its refusal, its build-failure fall-back and its
     * success line) and the declaration derivation (the "no reload delta will be built" reason). Both are
     * outside [TASK_SOURCE_REL], so they need their own level audit.
     */
    fun deltaTierSources(): List<File> = listOf(
      "HotSwanIosReloadDeltaTask.kt",
      "IosDeltaDeclsDerivation.kt",
    ).map { name -> sourceNamed("src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$name") }

    private fun sourceNamed(rel: String): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, rel).takeIf { it.isFile }?.let { return it }
        File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      fail("$rel not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    private const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"

    fun iosTaskSource(): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, TASK_SOURCE_REL).takeIf { it.isFile }?.let { return it }
        File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      fail("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    /** The file's code with comments removed, so a doc comment quoting a head can't false-positive. */
    fun codeOf(file: File): String = buildString {
      for (raw in file.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        val line = if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw
        append(line).append('\n')
      }
    }

    /** For every `<call>` occurrence, the text up to the next `logger.` call (or EOF). */
    fun callWindows(code: String, call: String): List<String> {
      val windows = ArrayList<String>()
      var at = code.indexOf(call)
      while (at >= 0) {
        val after = at + call.length
        val next = code.indexOf("logger.", after)
        windows += code.substring(at, if (next >= 0) next else code.length)
        at = code.indexOf(call, after)
      }
      return windows
    }
  }
}
