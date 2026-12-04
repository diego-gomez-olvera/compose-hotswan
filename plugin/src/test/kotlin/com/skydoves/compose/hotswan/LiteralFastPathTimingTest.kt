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
 * **Where a literal-only save's seconds go.**
 *
 * One literal save, broken down from device logcat:
 *
 * | step | cost | share |
 * |---|---|---|
 * | confirm: waiting for the device settle | ~1.5 s | 78 % |
 * | `xcrun simctl` ×4 (two shut-down simulators × 2 spawns each) | ~0.3 s | 16 % |
 * | adb + all sockets | ~54 ms | 3 % |
 *
 * Both large terms must be visible in what the IDE prints:
 *  1. the device reports `settleMs` and `idle` **in the reply the fast path already parses** for
 *     `literalKeysPatched` / `literalKeysObserved`, and the full-reload path reports the same thing
 *     (`… its composition settled in 3033ms`), so the fast path must not throw them away;
 *  2. the literal fast path must log its own segments, or `simctl` spawns against simulators that are
 *     not running stay invisible while being paid on every save, for a leg [planIosLiteralLegs] then
 *     skips.
 *
 * ### What is pinned here
 *  - **1.** [literalSettleNote]: the decision table, both `idle` directions, and the two mutations that
 *    matter: dropping the field again, and letting it change a verdict.
 *  - **2.** [literalFastPathTimingLine]: the four segments, its neutrality under `classifyLogColor`, and
 *    the wiring (marks in order, logged above the aggregate so it prints on the fallback path too,
 *    the prep clock started before the work it measures, confirm measured at its own call site).
 *  - **3.** the booted-simulator gate: that it is the same predicate the tail / pre-warm / reload leg
 *    decide with, that a gated simulator's contribution is exactly the push path's, and (the two ways
 *    to get this wrong) that neither an unanswerable `simctl` nor a simulator booted inside the memo's
 *    TTL is quietly converted into a skip.
 */
class LiteralFastPathTimingTest {

  // ══ 1. the device's own settle ════════════════════════════════════════════════════════════════

  /** The confirm body a healthy save produces, with representative numbers by default. */
  private fun confirm(
    generation: Long = 7,
    settled: Boolean = true,
    idle: Boolean = false,
    settleMs: Long = 1551,
    caught: Int = 0,
    firstErrorClass: String = "",
    invalidationError: String = "",
    patched: Int = 1,
    observed: Int = 1,
  ) = """{"generation":$generation,"settled":$settled,"recomposerIdle":$idle,"settleMs":$settleMs,""" +
    """"caughtCount":$caught,"firstErrorClass":"$firstErrorClass","firstErrorMessage":"",""" +
    """"invalidationError":"$invalidationError","literalKeysPatched":$patched,"literalKeysObserved":$observed}"""

  @Test fun `THE POINT — the settle the device measured is reported, not thrown away`() {
    // The reply shape a device sends: `settled=true idle=false settleMs=1551`. Without the settle note the
    // line would end at "all 1 read by the running composition" and most of the save would be unnamed.
    val v = literalPatchVerdict(confirm(), expectedGeneration = 7)
    assertTrue("the device's own measurement must reach the user: $v", v.contains("1551ms"))
    assertTrue("…and the read count it is a suffix of must survive: $v", v.contains("all 1 read"))
  }

  @Test fun `dropping settleMs leaves the fast path silent about its own cost`() {
    // The tripwire for a change that stops reading the field. Asserted as an equality against the full
    // string, so "it still says something" cannot pass for "it says the number".
    val v = literalPatchVerdict(confirm(idle = true, settleMs = 471, patched = 2, observed = 2), 7)
    assertEquals(" — all 2 read by the running composition (settled in 471ms)", v)
    assertNotEquals(" — all 2 read by the running composition", v)
  }

  @Test fun `an unknown settleMs is never rendered as a duration`() {
    // `-1` is the protocol's "unknown", the same rule the reload line is held to
    // (`RenderConfirmationTest.an unknown settleMs is not rendered as a duration`). A runtime older than
    // the field must produce the wording without a settle, not `(settled in -1ms)`.
    assertEquals("", literalSettleNote(settleMs = -1, recomposerIdle = true))
    assertEquals("", literalSettleNote(settleMs = -1, recomposerIdle = false))
    val v = literalPatchVerdict(confirm(settleMs = -1, idle = true), 7)
    assertEquals(" — all 1 read by the running composition", v)
    assertFalse("no `-1` may reach the user: $v", v.contains("-1"))
  }

  @Test fun `idle=false says the composition had not gone quiescent — which is what the evidence showed`() {
    // `idle=false` signals that the drain ended at the poll cap, i.e. 1551 ms is a floor and the
    // recompose was still running. Reporting it as "settled in 1551ms" would overstate what was measured.
    val capped = literalSettleNote(settleMs = 1551, recomposerIdle = false)
    val quiescent = literalSettleNote(settleMs = 1551, recomposerIdle = true)
    assertNotEquals("the two drains must not read identically", capped, quiescent)
    assertTrue(capped, capped.contains("1551ms"))
    assertTrue("it must say what the reload line says for the same state: $capped",
      capped.contains("had not gone quiescent when the app stopped waiting"))
    assertEquals(" (settled in 1551ms)", quiescent)
  }

  @Test fun `every verdict built from a settle record carries the timing — and the timeout one cannot`() {
    val shapes = listOf(
      "HotSwan's own invalidation threw" to confirm(invalidationError = "java.lang.IllegalStateException: boom"),
      "the composition threw" to confirm(caught = 1, firstErrorClass = "java.lang.ClassCastException"),
      "nothing read the patch" to confirm(patched = 2, observed = 0),
      "some read" to confirm(patched = 3, observed = 1),
      "all read" to confirm(patched = 2, observed = 2),
    )
    for ((name, json) in shapes) {
      val v = literalPatchVerdict(json, 7)
      assertTrue("$name must state the settle it was measured over: $v", v.contains("1551ms"))
    }
    // The timeout verdict is the one shape where the device says it has no settle record for this push,
    // so there is nothing it could honestly time, and it must not invent one.
    val timeout = literalPatchVerdict(confirm(generation = -1, settled = false, settleMs = -1, caught = -1), 7)
    assertTrue("the timeout must still be reported: $timeout", timeout.contains("did not report this patch's settle"))
    assertFalse("…and must not carry a settle note: $timeout", timeout.contains("settled in"))
  }

  @Test fun `the timing never changes a verdict, only lengthens it`() {
    // The verdict is a suffix that never flips `ok` (its KDoc's own rule). The way a "purely additive"
    // change breaks that is by making a previously silent shape speak, or a silent shape's caller read
    // an empty string as a signal. Every shape that said nothing must still say nothing, whatever the
    // device reports about timing.
    for (silent in listOf(
      "",
      "{}",
      """{"type":"failed","message":"unknown frame type 0x1b"}""",
      confirm(settled = false, caught = -1, settleMs = 900, idle = true),
      confirm(patched = -1, observed = -1, settleMs = 900, idle = true),
      confirm(patched = 2, observed = -1, settleMs = 900, idle = true),
    )) {
      assertEquals("a silent shape must stay silent: $silent", "", literalPatchVerdict(silent))
    }
    // …and a verdict about a different generation stays unattributable, timing or no timing.
    assertEquals("", literalPatchVerdict(confirm(generation = 4, settleMs = 900), expectedGeneration = 9))
    // The severity channel is unchanged in both directions: healthy stays green, not-on-screen stays amber.
    assertFalse(literalPatchVerdictIsWarning(literalPatchVerdict(confirm(patched = 2, observed = 2), 7)))
    assertTrue(literalPatchVerdictIsWarning(literalPatchVerdict(confirm(invalidationError = "boom"), 7)))
  }

  @Test fun `the settle note keeps the fast-path line out of the red and the amber channel`() {
    // `classifyLogColor` paints `failed|error|timed out|not found` RED and `partial|skipped|ignored`
    // amber. A slow-but-correct save must stay green: the cost of a save is not a failure of it.
    for (note in listOf(
      literalSettleNote(1551, recomposerIdle = false),
      literalSettleNote(471, recomposerIdle = true),
    )) {
      val line = "literal hot reload: Android: patched 2 — all 2 read by the running composition$note"
      assertEquals("a healthy save must stay green: $line", LogColor.SUCCESS, classifyLogColor(line))
      assertFalse("…and must not be amber either: $line", literalPatchVerdictIsWarning(line))
      assertFalse("a duration is not a pixel claim: $note", note.contains("on screen"))
    }
  }

  // ══ 2. the segment-timing line ════════════════════════════════════════════════════════════════

  @Test fun `THE POINT — one line attributes a save to its four segments`() {
    // The breakdown as one line: adb+sockets split across prep/push, the simctl spawns, and the device
    // settle.
    assertEquals(
      "literal fast path: prep=48ms ios=316ms push=6ms confirm=1551ms total=1921ms",
      literalFastPathTimingLine(prepMs = 48, iosMs = 316, pushMs = 6, confirmMs = 1551, totalMs = 1921),
    )
  }

  @Test fun `the timing line is neutral and cannot be mistaken for the verdict it precedes`() {
    val line = literalFastPathTimingLine(48, 316, 6, 1551, 1921)
    assertEquals("a diagnostic line must not colour itself", LogColor.NEUTRAL, classifyLogColor(line))
    assertFalse("…nor claim the amber channel", literalPatchVerdictIsWarning(line))
    assertFalse(
      "…nor wear the verdict line's head, or a reader cannot tell the two apart",
      line.contains("literal hot reload"),
    )
    for (word in listOf("failed", "error", "timed out", "not found", "skipped", "partial", "incomplete")) {
      assertFalse("`$word` would recolour a healthy save's diagnostics: $line", line.lowercase().contains(word))
    }
  }

  @Test fun `WIRING — the four marks exist inside runLiteralPatch, in order`() {
    val body = literalPatchBody()
    var at = -1
    for (mark in listOf("val t0 = System.nanoTime()", "val tPrep = System.nanoTime()",
      "val tIos = System.nanoTime()", "val tEnd = System.nanoTime()")) {
      val next = body.indexOf(mark)
      assertTrue("`$mark` must exist in runLiteralPatch", next > 0)
      assertTrue("`$mark` is out of order — the segments would be negative or overlapping", next > at)
      at = next
    }
  }

  @Test fun `WIRING — the line is logged on BOTH outcomes, above the aggregate`() {
    // The slow saves are exactly the ones that fall back, so a timing line printed only on the green
    // path would miss every save worth reading it for. Logging above `results` covers all three exits:
    // the green one, `literal patch incomplete`, and `no reachable literal-patch target`.
    val body = literalPatchBody()
    val logAt = body.indexOf("log( literalFastPathTimingLine(")
    val resultsAt = body.indexOf("val results = pushes.map")
    val allOkAt = body.indexOf("val allOk = results.all")
    assertTrue("the timing line must be logged from runLiteralPatch", logAt > 0)
    assertTrue("the results-building line must still exist", resultsAt > 0)
    assertTrue("logging it after the aggregate would skip the two red exits", logAt < resultsAt)
    assertTrue(logAt < allOkAt)
    // …and it must not be gated on anything: a conditional here is the same defect one `if` later.
    val prelude = body.substring(body.indexOf("val pushes = targets.map"), logAt)
    assertFalse("the timing line must be unconditional: $prelude", prelude.contains("if ("))
  }

  @Test fun `WIRING - the prep clock starts before the plan and the adb forward it measures`() {
    // `prep` is `tPrep - t0` and is documented as the plan, the device-port discovery plus `adb forward`,
    // and the frame encode. A `t0` read after any of them would hide that cost from the timing line.
    val body = literalPatchBody()
    val t0 = body.indexOf("val t0 = System.nanoTime()")
    val plan = body.indexOf("val plan = planReloadTargets(")
    val forward = body.indexOf("adbForward(")
    assertTrue("`val t0 = System.nanoTime()` must exist in runLiteralPatch", t0 > 0)
    assertTrue("the plan must still be computed in runLiteralPatch", plan > 0)
    assertTrue("the adb forward must still happen in runLiteralPatch", forward > 0)
    assertTrue("the prep clock must start before the plan it measures", t0 < plan)
    assertTrue("the prep clock must start before the adb forward it measures", t0 < forward)
  }

  @Test fun `the confirm is measured at its own call site, and cannot swallow the verdict`() {
    // `confirmLiteralPatchRender` is invoked from inside `pushTo`, so measuring only around `pushes`
    // would attribute the device's recompose to "the socket": the exact misattribution that makes a
    // timing line worse than none.
    val body = literalPatchBody()
    assertTrue(
      "the confirm's own call site is where its cost has to be taken",
      body.contains("confirmLiteralPatchRender(targetPort, generation) .also { confirmNanos +="),
    )
    // `.also`, not a wrapper function: a verdict like this is easily computed and then dropped
    // (`LiteralLegPush` exists for that reason), and no unit test can drive the live socket that would
    // notice. `.also` returns its receiver by construction, so instrumentation that substitutes a value
    // for the confirm's own is not expressible here: a structural guarantee in place of a test that
    // cannot exist.
    assertFalse(
      "a wrapper around the confirm could return something other than the confirm's answer",
      body.contains("fun timedConfirm("),
    )
    assertTrue(
      "…and it must be subtracted back out of push, or the two segments double-count",
      body.contains("pushMs = (tEnd - tIos - confirmNanos)"),
    )
  }

  // ══ 3. the booted-simulator gate ══════════════════════════════════════════════════════════════

  /** Two simulators, both `Shutdown` for the whole session. */
  private val simA = "0F0F0F0F-0000-4000-8000-000000000001"
  private val simB = "A1B2C3D4-0000-4000-8000-000000000002"

  @Test fun `the gate decides with the SAME predicate as the tail, the pre-warm and the reload leg`() {
    // Two code paths disagreeing about one device's state is the defect family to avoid.
    // `iosSimulatorIsLive` calls `firstBootedIosUdid`, so it cannot drift from the three consumers that
    // already do; pinned over every world rather than by reading the source.
    for (booted in listOf(emptyList(), listOf(simA), listOf(simB), listOf(simA, simB), listOf("OTHER"))) {
      for (udid in listOf(simA, simB)) {
        val plan = planReloadTargets(listOf("$IOS_SERIAL_PREFIX$udid"))
        assertEquals(
          "the literal gate and the tail/pre-warm gate must agree about $udid for booted=$booted",
          liveIosSimulatorTarget(plan, booted) != null,
          iosSimulatorIsLive(udid, booted),
        )
        assertEquals(
          "…and so must the full-reload preflight",
          decideIosLeg(plan, iosTaskCount = 1, bootedUdids = booted).emitTasks,
          iosSimulatorIsLive(udid, booted),
        )
      }
    }
  }

  @Test fun `a BOOTED simulator must still take the full push path`() {
    // The regression to fear in this direction is a gate that never pushes: every iOS literal save would
    // silently become a full Gradle reload, and the fast path would be dead for simulator users.
    assertTrue(iosSimulatorIsLive(simA, listOf(simA)))
    assertTrue(iosSimulatorIsLive(simB, listOf(simA, simB)))
    val body = literalPatchBody()
    val gateAt = body.indexOf("if (iosSimulatorIsLive(udid, bootedUdids)) {")
    val pushAt = body.indexOf("pushIosLiteralPatch(udid, configuredBundleId, iosFrame, log)")
    val skipAt = body.indexOf("notBootedIosLiteralOutcome(udid, heldBackStates.getValue(udid))")
    assertTrue("the gate must exist", gateAt > 0)
    assertTrue("the PUSH must be the true branch — an inverted gate pushes to exactly the wrong simulators",
      gateAt < pushAt && pushAt < skipAt)
  }

  @Test fun `a simulator the enumeration does not list is not pushed to`() {
    // …and the other direction: `false` is what stops the two `xcrun` spawns per save.
    assertFalse(iosSimulatorIsLive(simA, emptyList()))
    assertFalse(iosSimulatorIsLive(simA, listOf(simB)))
    assertFalse("a booted OTHER simulator is not this one", iosSimulatorIsLive(simA, listOf("OTHER")))
  }

  @Test fun `a gated simulator's contribution is EXACTLY the push path's — note for note`() {
    // The constraint on this gate: skipping the push may not change one word of what the user reads.
    // The push path produces its outcome from a failed socket + `simulatorStatus`; the gate produces it
    // from `simulatorStatus` alone. Both are fed to the same pure planner, and the planner's whole output
    // (legs and notes) must be identical, for one simulator and for a whole selection of them.
    val why = iosSimulatorUnreachable(simA, IosSimStatus.Known("Shutdown"))!!
    val whyB = iosSimulatorUnreachable(simB, IosSimStatus.Known("Shutdown"))!!
    val pushPath = listOf(
      IosLiteralSimOutcome(simA, HotReloadService.Result(false, 0, "iOS: no reload-server port"), why),
      IosLiteralSimOutcome(simB, HotReloadService.Result(false, 0, "iOS: no reload-server port"), whyB),
    )
    val gated = listOf(
      IosLiteralSimOutcome(simA, HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(simA, IosSimStatus.Known("Shutdown"))), why),
      IosLiteralSimOutcome(simB, HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(simB, IosSimStatus.Known("Shutdown"))), whyB),
    )
    val before = planIosLiteralLegs(pushPath, "com.x.app", notApplicableKeyCount = 0)
    val after = planIosLiteralLegs(gated, "com.x.app", notApplicableKeyCount = 0)
    assertEquals("a skipped simulator contributes no leg, either way", before.legs.size, after.legs.size)
    assertTrue("…and that is ZERO legs, which is what keeps the Android leg's patch standing", after.legs.isEmpty())
    assertEquals("the user must read the SAME note, word for word", before.notes, after.notes)
    assertTrue("…which is still the all-skipped shape", after.notes.single().contains("iOS leg SKIPPED — "))
    assertTrue(after.notes.single().contains("so nothing there can be stale"))
  }

  @Test fun `an unanswerable simctl stays a hard red — the gate may not turn it into a skip`() {
    // The way to get this wrong: read "not in the booted list" as "not booted". A `simctl` that could not
    // be asked (no Xcode, a timeout, a non-zero exit) enumerates as an empty list too, and turning that
    // into "it cannot be stale" would hand a user a green over a simulator nobody ever looked at. The
    // gate cannot make that mistake, because it does not author the verdict: `Undetermined` still means
    // `unreachable == null`, i.e. the hard error.
    assertFalse("the gate holds this simulator back", iosSimulatorIsLive(simA, emptyList()))
    val outcome = IosLiteralSimOutcome(
      simA,
      HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(simA, IosSimStatus.Undetermined)),
      iosSimulatorUnreachable(simA, IosSimStatus.Undetermined),
    )
    val plan = planIosLiteralLegs(listOf(outcome), "com.x.app", 0)
    assertEquals("an unanswerable state must still contribute a leg", 1, plan.legs.size)
    assertFalse("…and that leg must be RED, so the save falls back", plan.legs.single().second.result.ok)
    assertTrue("no skip note may be left for it", plan.notes.isEmpty())
  }

  @Test fun `a simulator booted inside the memo's TTL falls back — one save's fast path, never a missed patch`() {
    // The memo behind the gate is [BOOTED_IOS_MEMO_TTL_MS] old at worst, so a simulator booted seconds
    // ago can read as not-live. That is safe by construction rather than by luck: the diagnosis says
    // `Booted`, `iosSimulatorUnreachable` returns null, the leg is red and the save takes the full
    // reload, which delivers to that simulator. The alternative (skipping it) would leave a live
    // simulator silently stale for as long as the user kept typing.
    assertEquals(3_000L, BOOTED_IOS_MEMO_TTL_MS)
    val outcome = IosLiteralSimOutcome(
      simA,
      HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(simA, IosSimStatus.Known("Booted"))),
      iosSimulatorUnreachable(simA, IosSimStatus.Known("Booted")),
    )
    val plan = planIosLiteralLegs(listOf(outcome), "com.x.app", 0)
    assertEquals(1, plan.legs.size)
    assertFalse("a live simulator that was not pushed to must never read as green", plan.legs.single().second.result.ok)
    assertTrue("…and it must say a full reload is what covers it", plan.legs.single().second.result.message.contains("full reload"))
    assertTrue(plan.notes.isEmpty())
  }

  @Test fun `the not-pushed message never claims a connection that was never opened`() {
    for (status in listOf(IosSimStatus.Known("Booted"), IosSimStatus.Known("Shutdown"),
      IosSimStatus.Absent, IosSimStatus.Undetermined)) {
      val m = iosLiteralNotPushedMessage(simA, status)
      assertTrue("it must name the simulator: $m", m.contains(simA))
      assertTrue("…and say no push happened: $m", m.contains("no literal patch was pushed"))
      assertFalse("reporting a socket nobody opened is the fast path lying about its own work: $m",
        m.contains("couldn't connect") || m.contains("rejected"))
    }
    assertTrue(iosLiteralNotPushedMessage(simA, IosSimStatus.Known("Booted")).contains("is Booted now"))
    assertTrue(iosLiteralNotPushedMessage(simA, IosSimStatus.Undetermined).contains("could not be confirmed"))
  }

  @Test fun `WIRING — the loop asks the SHARED memo and keeps the diagnosis`() {
    val body = literalPatchBody()
    assertTrue(
      "the gate must read the memo the full-reload preflight already pays for, not a second enumeration",
      body.contains("val bootedUdids = bootedIosUdidsCached()"),
    )
    // The diagnosis is what makes the skip exact: `Shutdown`, `Booting` and a deleted UDID are three
    // different sentences with three different remedies, and synthesising one from a booted-list miss
    // would tell a user to `xcrun simctl boot` a simulator that no longer exists. The probe itself lives
    // in the caller (whether it is spent is a decision about the whole selection, not about one
    // simulator), so what is pinned here is that the outcome is authored from `simctl`'s own answer and
    // never from the booted-list miss that held the simulator back.
    val skip = memberBody("private fun notBootedIosLiteralOutcome(")
    assertTrue("the skipped simulator's real state must still be read: $skip",
      skip.contains("private fun notBootedIosLiteralOutcome(udid: String, status: IosSimStatus)"))
    assertTrue("…and turned into the SAME reason/remedy the push path used: $skip",
      skip.contains("iosSimulatorUnreachable(udid, status)"))
    assertTrue(
      "the state must come from `simctl` itself — the caller's probe is the ONLY source of a fresh one",
      body.contains("probe = ::simulatorStatus"),
    )
    // One enumeration in this whole service, or the gate and the preflight can disagree about a boot.
    val src = pluginSource("HotReloadService.kt")
    assertEquals(
      "a second `simctl list devices booted` here is exactly the drift this gate exists to avoid",
      1,
      Regex("listBootedSimulators").findAll(src).count(),
    )
  }

  @Test fun `WIRING — the gate is scoped to the iOS leg and cannot reach Android or Desktop`() {
    // A gate that leaked out of the iOS block would silently disable the Android literal push for anyone
    // with no simulator booted, i.e. almost everyone.
    val body = literalPatchBody()
    val iosBlockAt = body.indexOf("val iosResults: List<Pair<String, LiteralLegPush>> = if (plan.includeIos")
    val gateAt = body.indexOf("iosSimulatorIsLive(udid, bootedUdids)")
    val androidPushAt = body.indexOf("val pushes = targets.map")
    assertTrue("the iOS block must still exist", iosBlockAt > 0)
    assertTrue("the gate must live inside the iOS leg", gateAt > iosBlockAt && gateAt < androidPushAt)
    assertTrue(
      "…and the enumeration must be paid for only when a simulator is actually selected",
      body.indexOf("val bootedUdids = bootedIosUdidsCached()") > iosBlockAt,
    )
  }

  // ── plumbing ─────────────────────────────────────────────────────────────────────────────────

  private fun literalPatchBody(): String = memberBody("fun runLiteralPatch(")

  /**
   * The source of one member of `HotReloadService`, comments stripped line-wise and whitespace
   * collapsed: the same idiom (and the same reason) as `PerSavePrepMemoTest`. A KDoc quoting a defect
   * must neither satisfy nor trip a scan, and a multi-line expression must be matchable as one string.
   */
  private fun memberBody(signature: String): String {
    val src = pluginSource("HotReloadService.kt")
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(src, from + signature.length)?.range?.first ?: src.length
    return src.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        "src/main/kotlin/com/skydoves/compose/hotswan/$relative",
        "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative",
      )) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
