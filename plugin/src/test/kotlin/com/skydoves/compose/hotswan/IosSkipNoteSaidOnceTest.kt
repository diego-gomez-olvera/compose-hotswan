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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **A permanent condition is said once, at the right severity, for free.**
 *
 * With one Android device connected and two selected simulators both `Shutdown`, the iOS skip note
 * (`hotswan-ios: note`, "iOS leg SKIPPED, … nothing there can be stale") must not be printed on every
 * save. Three faults share one root, a leg re-deriving a permanent situation on every save:
 *  1. **repetition.** Nothing changed, and nothing in it changes by being read again;
 *  2. **severity.** [classifyLogColor]'s keyword pass matches the word `skipped`, in a line whose own
 *     text says *nothing there can be stale*, while the pre-warm saying the same thing about the same
 *     state renders neutral only because its wording misses every keyword;
 *  3. **cost.** An `xcrun simctl list devices <udid>` per shut-down simulator on every literal save,
 *     spawned only to re-derive the reason string of a note nobody needs to read again.
 *
 * ### The single idea
 * The note is said when the situation changes, and the probe is spent only on the saves that are going
 * to say something. The situation ([iosLiteralSkipSituation]) is derived from evidence that is already
 * free: which selected simulators the shared booted enumeration lists as live. So a boot, a shutdown or
 * a selection change is reported by the very next save, an unchanged one is silent, and the
 * steady-state save spawns nothing at all.
 *
 * ### What is pinned here
 *  1. **the key**: it changes for every change a user can make, and for nothing else;
 *  2. **the cadence**: [planIosLiteralLegs] silences the notes and never the legs, so "how often it is
 *     said" cannot leak into "what it means" (the verdict itself is pinned by
 *     `IosLiteralShutdownSimulatorSkipTest`, which this test deliberately does not restate);
 *  3. **the price**: [iosHeldBackSimulatorStates] counts the process spawns a save pays, and
 *     [reusableIosSkipStates] pins that the two answers which must stay loud (`Booted`, `Undetermined`)
 *     are never inherited from an earlier save;
 *  4. **the severity**: the note is neutral by its head's contract, not by its wording, and a real iOS
 *     failure is untouched;
 *  5. **the wiring**, structurally against both services: a pure function pinned while its caller
 *     ignores it is a green gate over a dead leg.
 */
class IosSkipNoteSaidOnceTest {

  private companion object {
    const val SIM_A: String = "0F0F0F0F-0000-4000-8000-000000000001"
    const val SIM_B: String = "A1B2C3D4-0000-4000-8000-000000000002"

    fun shutdown(udid: String): IosSimUnreachable =
      iosSimulatorUnreachable(udid, IosSimStatus.Known("Shutdown"))!!

    fun skipped(udid: String): IosLiteralSimOutcome = IosLiteralSimOutcome(
      udid,
      HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(udid, IosSimStatus.Known("Shutdown"))),
      shutdown(udid),
    )

    fun pushed(udid: String): IosLiteralSimOutcome =
      IosLiteralSimOutcome(udid, HotReloadService.Result(true, 1, "ok"), null)

    fun failedOnBooted(udid: String): IosLiteralSimOutcome = IosLiteralSimOutcome(
      udid,
      HotReloadService.Result(false, 0, "iOS: no reload-server port — is the app running?"),
      iosSimulatorUnreachable(udid, IosSimStatus.Known("Booted")),
    )
  }

  // ── 1. the key: it changes for every change a user can make, and for nothing else ────────────────

  @Test fun `the situation is stable while the user only keeps typing`() {
    val selected = listOf(SIM_A, SIM_B)
    val first = iosLiteralSkipSituation(selected, emptyList())
    repeat(7) { // seven saves in a row
      assertEquals("nothing observable changed, so nothing may be re-announced", first,
        iosLiteralSkipSituation(selected, emptyList()))
    }
  }

  @Test fun `booting a simulator changes the situation, so the very next save reports it`() {
    val selected = listOf(SIM_A, SIM_B)
    assertNotEquals(
      "a boot is exactly the change the note must not sit on",
      iosLiteralSkipSituation(selected, emptyList()),
      iosLiteralSkipSituation(selected, listOf(SIM_A)),
    )
  }

  @Test fun `shutting it down again changes the situation back, so the note is said again`() {
    val selected = listOf(SIM_A, SIM_B)
    val allHeld = iosLiteralSkipSituation(selected, emptyList())
    val oneLive = iosLiteralSkipSituation(selected, listOf(SIM_A))
    assertNotEquals(allHeld, oneLive)
    // …and the return trip is not "already said": the memo is keyed by the situation, not by a one-shot
    // flag, so shut it down and the all-skipped situation is current again and re-reported.
    assertEquals(allHeld, iosLiteralSkipSituation(selected, emptyList()))
  }

  @Test fun `changing the selection changes the situation, even when nothing booted`() {
    assertNotEquals(
      iosLiteralSkipSituation(listOf(SIM_A), emptyList()),
      iosLiteralSkipSituation(listOf(SIM_A, SIM_B), emptyList()),
    )
    assertNotEquals(
      "…and dropping one is a change too",
      iosLiteralSkipSituation(listOf(SIM_A, SIM_B), emptyList()),
      iosLiteralSkipSituation(listOf(SIM_B), emptyList()),
    )
    assertEquals("no simulator selected is its own (empty) situation", "",
      iosLiteralSkipSituation(emptyList(), emptyList()))
  }

  @Test fun `which simulator booted is part of the situation, not just how many`() {
    val selected = listOf(SIM_A, SIM_B)
    assertNotEquals(
      "A booting while B shuts down leaves the count identical and the note completely different",
      iosLiteralSkipSituation(selected, listOf(SIM_A)),
      iosLiteralSkipSituation(selected, listOf(SIM_B)),
    )
  }

  @Test fun `the key and the push gate can never disagree about a boot`() {
    // Two code paths disagreeing about one device's state is the defect family to avoid. The key is
    // built out of `iosSimulatorIsLive` itself rather than restating `udid in booted`, so a simulator the
    // gate pushes to is never one the key calls held back.
    for (booted in listOf(emptyList(), listOf(SIM_A), listOf(SIM_B), listOf(SIM_A, SIM_B), listOf("OTHER"))) {
      val key = iosLiteralSkipSituation(listOf(SIM_A, SIM_B), booted)
      for (udid in listOf(SIM_A, SIM_B)) {
        assertEquals(
          "the key must say `live` for exactly the simulators the gate pushes to: $key",
          iosSimulatorIsLive(udid, booted),
          key.contains("$udid=live"),
        )
      }
    }
  }

  // ── 2. the cadence: notes are silenced, verdicts never are ───────────────────────────────────────

  @Test fun `a situation nobody has reported yet is reported`() {
    val plan = planIosLiteralLegs(listOf(skipped(SIM_A), skipped(SIM_B)), "com.x.app", 0, alreadySaid = false)
    assertEquals("the all-skipped shape is ONE line", 1, plan.notes.size)
    assertTrue(plan.notes.single().startsWith(IOS_DIAGNOSTIC_NOTE_HEAD))
    assertTrue(plan.notes.single().contains("iOS leg SKIPPED — "))
  }

  @Test fun `the same situation, already reported, is said NOTHING more about`() {
    val plan = planIosLiteralLegs(listOf(skipped(SIM_A), skipped(SIM_B)), "com.x.app", 0, alreadySaid = true)
    assertTrue("repeating an already-reported note on every save is the defect: ${plan.notes}", plan.notes.isEmpty())
  }

  @Test fun `the default must be to SAY it, so a caller that forgets cannot go silent`() {
    // A silent default is the dangerous direction: the first save of a session would print nothing, and
    // the user would never learn their simulator is out of the reload. `alreadySaid` has to be claimed.
    val plan = planIosLiteralLegs(listOf(skipped(SIM_A)), "com.x.app", 0)
    assertEquals("the 3-arg call must still announce", 1, plan.notes.size)
  }

  @Test fun `silencing the note changes NOTHING about the legs, the counts or the verdict`() {
    // The constraint: this changes how often the note is said and at what severity, never what it
    // means. Every field of the plan except `notes` must be identical under both cadences.
    val outcomes = listOf(skipped(SIM_A), pushed(SIM_B))
    val said = planIosLiteralLegs(outcomes, "com.x.app", notApplicableKeyCount = 2, alreadySaid = false)
    val quiet = planIosLiteralLegs(outcomes, "com.x.app", notApplicableKeyCount = 2, alreadySaid = true)
    assertEquals(said.legs.map { it.first }, quiet.legs.map { it.first })
    assertEquals(said.legs.map { it.second.result.ok }, quiet.legs.map { it.second.result.ok })
    assertEquals(said.legs.map { it.second.result.reloadedCount }, quiet.legs.map { it.second.result.reloadedCount })
    assertEquals(said.legs.map { it.second.result.message }, quiet.legs.map { it.second.result.message })
    assertTrue("the skipped simulator still contributes no leg", said.legs.size == 1)
    assertEquals("…and the res:* keys are still counted as satisfied", 3, quiet.legs.single().second.result.reloadedCount)
  }

  @Test fun `a BOOTED simulator whose push fails stays loud on EVERY save`() {
    // The one thing de-duplication may never touch. A live simulator that refuses the patch is a real
    // failure: it contributes a red leg, that leg is what the aggregate reports, and `alreadySaid` cannot
    // reach it; there is no note to suppress, because a reachable simulator is never "skipped".
    for (alreadySaid in listOf(false, true)) {
      val plan = planIosLiteralLegs(listOf(failedOnBooted(SIM_A)), "com.x.app", 0, alreadySaid = alreadySaid)
      assertEquals("a booted failure must still contribute a leg", 1, plan.legs.size)
      assertFalse("…and that leg must be RED, every save", plan.legs.single().second.result.ok)
      assertTrue("nothing about it is a note that could be de-duplicated", plan.notes.isEmpty())
    }
  }

  @Test fun `an unanswerable simctl is not a skip, so silence can never be inherited for it`() {
    val undetermined = IosLiteralSimOutcome(
      SIM_A,
      HotReloadService.Result(false, 0, iosLiteralNotPushedMessage(SIM_A, IosSimStatus.Undetermined)),
      iosSimulatorUnreachable(SIM_A, IosSimStatus.Undetermined),
    )
    for (alreadySaid in listOf(false, true)) {
      val plan = planIosLiteralLegs(listOf(undetermined), "com.x.app", 0, alreadySaid = alreadySaid)
      assertEquals(1, plan.legs.size)
      assertFalse("today's hard error, unchanged by the cadence", plan.legs.single().second.result.ok)
    }
  }

  @Test fun `the per-simulator note follows the same cadence as the aggregate one`() {
    // One reached, one skipped ⇒ the per-simulator shape. It would repeat on every save too, for the
    // same reason; nothing about it is different in kind.
    val outcomes = listOf(pushed(SIM_A), skipped(SIM_B))
    assertEquals(1, planIosLiteralLegs(outcomes, "com.x.app", 0, alreadySaid = false).notes.size)
    assertTrue(planIosLiteralLegs(outcomes, "com.x.app", 0, alreadySaid = true).notes.isEmpty())
  }

  // ── 3. the price: what a steady-state save spends on `xcrun` ─────────────────────────────────────

  @Test fun `THE 205ms — a steady-state save spawns simctl ZERO times`() {
    val probed = ArrayList<String>()
    val remembered = mapOf(
      SIM_A to IosSimStatus.Known("Shutdown"),
      SIM_B to IosSimStatus.Known("Shutdown"),
    )
    val states = iosHeldBackSimulatorStates(listOf(SIM_A, SIM_B), remembered) { udid ->
      probed += udid
      IosSimStatus.Known("Shutdown")
    }
    assertTrue("this is the `ios=205ms` on every save, gone: $probed", probed.isEmpty())
    assertEquals("…and the outcome is byte-identical to what the probe would have produced", remembered, states)
  }

  @Test fun `with nothing remembered, every held-back simulator is probed`() {
    // The direction that must not regress into silence: a situation nobody has looked at yet is looked at
    // once, per simulator.
    val probed = ArrayList<String>()
    val states = iosHeldBackSimulatorStates(listOf(SIM_A, SIM_B), emptyMap()) { udid ->
      probed += udid
      IosSimStatus.Known("Shutdown")
    }
    assertEquals(listOf(SIM_A, SIM_B), probed)
    assertEquals(2, states.size)
  }

  @Test fun `a simulator with no remembered answer is probed even inside a known situation`() {
    // Partial knowledge is not knowledge: `Booted` and `Undetermined` are never memoised (see below), so
    // the simulator they belong to keeps being asked about, which is what preserves its hard red.
    val probed = ArrayList<String>()
    val states = iosHeldBackSimulatorStates(
      listOf(SIM_A, SIM_B),
      mapOf(SIM_A to IosSimStatus.Known("Shutdown")),
    ) { udid ->
      probed += udid
      IosSimStatus.Undetermined
    }
    assertEquals("only the unknown one costs a spawn", listOf(SIM_B), probed)
    assertEquals(IosSimStatus.Known("Shutdown"), states[SIM_A])
    assertEquals(IosSimStatus.Undetermined, states[SIM_B])
  }

  @Test fun `a live simulator is never in the held-back set, so it never costs a probe`() {
    val probed = ArrayList<String>()
    iosHeldBackSimulatorStates(emptyList(), emptyMap()) { udid -> probed += udid; IosSimStatus.Undetermined }
    assertTrue("a booted selection pays nothing here — the push path is its own diagnosis", probed.isEmpty())
  }

  @Test fun `ONLY a definitely-unreachable answer may be reused — Booted and Undetermined never are`() {
    val states = mapOf(
      SIM_A to IosSimStatus.Known("Shutdown"),
      SIM_B to IosSimStatus.Known("Booted"),
      "DEAD-BEEF" to IosSimStatus.Absent,
      "UNASKABLE" to IosSimStatus.Undetermined,
    )
    val reusable = reusableIosSkipStates(states)
    assertEquals("a shut-down and a deleted simulator cannot be stale, and that answer keeps",
      setOf(SIM_A, "DEAD-BEEF"), reusable.keys)
    assertFalse(
      "inheriting `Booted` would silently skip a live simulator the enumeration had not caught up with",
      reusable.containsKey(SIM_B),
    )
    assertFalse(
      "inheriting `Undetermined` would upgrade a `simctl` that could not be asked into a diagnosis",
      reusable.containsKey("UNASKABLE"),
    )
  }

  @Test fun `every reusable answer is one the skip predicate itself calls unreachable`() {
    // The rule is not restated by the filter: it is `iosSimulatorUnreachable`, so the two cannot drift.
    for (status in listOf(
      IosSimStatus.Known("Shutdown"), IosSimStatus.Known("Booting"), IosSimStatus.Known("Booted"),
      IosSimStatus.Absent, IosSimStatus.Undetermined,
    )) {
      assertEquals(
        "reusable ⇔ unreachable, for $status",
        iosSimulatorUnreachable(SIM_A, status) != null,
        reusableIosSkipStates(mapOf(SIM_A to status)).isNotEmpty(),
      )
    }
  }

  // ── 4. the severity: neutral by contract, not by wording ─────────────────────────────────────────

  @Test fun `THE WARN — the skip note renders NEUTRAL and exports as INFO`() {
    val note = IOS_DIAGNOSTIC_NOTE_HEAD + iosLiteralAllSimulatorsSkippedNote(
      linkedMapOf(SIM_A to shutdown(SIM_A), SIM_B to shutdown(SIM_B)),
      "com.x.app",
    )
    assertTrue("the line under test is the user's, word for word", note.contains("so nothing there can be stale"))
    assertEquals("nothing is wrong, so nothing may be amber", LogColor.NEUTRAL, classifyLogColor(note))
    assertEquals("INFO", logExportPrefix(LogEntry(message = note)))
  }

  @Test fun `the per-simulator skip note is NEUTRAL for the same reason`() {
    val note = IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(SIM_B, shutdown(SIM_B))
    assertEquals(LogColor.NEUTRAL, classifyLogColor(note))
  }

  @Test fun `it is the HEAD that decides, not a reworded sentence`() {
    // Strip the head and the same bytes go back to amber through the keyword pass (`skipped`). That is
    // the proof the colour is structural: a future edit to the note's prose cannot re-break it, and
    // nobody has to keep the word `skipped` out of a line that describes a skip.
    val body = iosLiteralAllSimulatorsSkippedNote(linkedMapOf(SIM_A to shutdown(SIM_A)), "com.x.app")
    assertEquals(LogColor.WARN, classifyLogColor(body))
    assertEquals(LogColor.NEUTRAL, classifyLogColor(IOS_DIAGNOSTIC_NOTE_HEAD + body))
  }

  @Test fun `it matches the pre-warm deferral, which says the same thing about the same state`() {
    val prewarm = "iOS compiler pre-warm deferred — no selected simulator is booted, so nothing there " +
      "could use the warm path and the compile would only take the Gradle daemon away from the leg you " +
      "are using. It starts by itself moments after you boot one."
    assertEquals(LogColor.NEUTRAL, classifyLogColor(prewarm))
    assertEquals(
      "the two lines report one device state and must not disagree about how alarming it is",
      classifyLogColor(prewarm),
      classifyLogColor(IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(SIM_A, shutdown(SIM_A))),
    )
  }

  @Test fun `a genuine iOS FAILURE is not a note and keeps its colour`() {
    // The head branch may only quieten the channel that is informational by contract: every head in
    // `NEVER_A_FAILURE_REASON`. A real failure carries no such head and is untouched.
    assertEquals(
      LogColor.ERROR,
      classifyLogColor("hotswan-ios: failed to copy the framework into the simulator container"),
    )
    assertEquals(LogColor.ERROR, classifyLogColor("hot reload failed: literal patch incomplete"))
    assertTrue(
      "the quietened head must be one the failure-reason parser already refuses to blame",
      IosOutcomeMarkers.NEVER_A_FAILURE_REASON.any { IOS_DIAGNOSTIC_NOTE_HEAD.startsWith(it) },
    )
  }

  // ── 5. the wiring: a pure rule its caller ignores is a false green ───────────────────────────────

  @Test fun `WIRING — the save reuses what it knows ONLY for the situation it knows it from`() {
    val code = reloadServiceSource()
    assertTrue(
      "the situation must be derived from the free enumeration the gate already read",
      code.contains("val situation = iosLiteralSkipSituation(plan.iosUdids, bootedUdids)"),
    )
    assertTrue(
      "…and the memo consulted ONLY when it describes THIS situation — a bare `iosLiteralSkipMemo` read " +
        "would inherit an answer from a device state that no longer exists",
      code.contains("val said = iosLiteralSkipMemo?.takeIf { it.situation == situation }"),
    )
    assertTrue("the cadence must actually reach the planner", code.contains("alreadySaid = said != null"))
    assertTrue(
      "the probe must be conditional on what is already known, never unconditional",
      code.contains("remembered = said?.states.orEmpty()") && code.contains("probe = ::simulatorStatus"),
    )
    assertTrue(
      "only a definitely-unreachable answer may be carried into the next save",
      code.contains("iosLiteralSkipMemo = IosLiteralSkipMemo(situation, reusableIosSkipStates(heldBackStates))"),
    )
    assertTrue(
      "de-selecting every simulator must forget the situation, or re-selecting one inherits its silence " +
        "— and this is the iOS-LESS branch of the save, not merely the session-boundary reset",
      code.replace(Regex("""\s+"""), " ").contains("iosLiteralSkipMemo = null emptyList()"),
    )
  }

  @Test fun `WIRING — the notes still reach the log, and the legs are still what is judged`() {
    // The suppression lives in the pure planner, so the streaming site is unchanged: if this ever became
    // a filter at the call site, a note the planner did produce could be dropped without a rule saying so.
    val code = reloadServiceSource()
    assertTrue(code.contains("legPlan.notes.forEach(log)"))
    assertTrue(code.contains("legPlan.legs"))
  }

  @Test fun `WIRING — a new session says it once again, like the pre-warm deferral it mirrors`() {
    val service = pluginSource("HotSwanService.kt")
    val startAt = service.indexOf("fun start() {")
    assertTrue("start() must still exist", startAt > 0)
    val forgetAt = service.indexOf("forgetIosLiteralSkipAnnouncement()", startAt)
    val pollAt = service.indexOf("startConnectionPolling", startAt)
    assertTrue("the session boundary must clear the memo", forgetAt > startAt)
    assertTrue("…before the session starts producing saves", pollAt < 0 || forgetAt < pollAt)
    assertTrue(
      "the pre-warm's own once-per-session notice is the shape being matched, and must still be armed here",
      service.indexOf("armIosPrewarm()", startAt) > startAt,
    )
  }

  /** `HotReloadService.kt`, comments stripped, so a KDoc quoting a rule can neither satisfy nor trip a
   *  scan. Hard-fails when not found: a pin that silently skips is a false green. */
  private fun reloadServiceSource(): String = pluginSource("HotReloadService.kt")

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
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
