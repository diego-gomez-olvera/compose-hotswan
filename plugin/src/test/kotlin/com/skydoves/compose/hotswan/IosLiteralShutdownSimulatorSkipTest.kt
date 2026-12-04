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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **On the IDE-side literal fast path, a simulator that is not Booted is skipped, not a failure.**
 *
 * With one simulator Booted and another Shutdown, both selected, the live simulator is patched in well
 * under a second; if the shut-down one failed the save, it would force a full rebuild and warm restart
 * for a change already on screen, while the reload leg reports the same simulator as skipped. The
 * persisted selection deliberately keeps entries the tool window does not list as booted
 * (`HotSwanToolWindow.reconcileDeviceSelection`); `HotSwanToolWindow.offlineSelectedTargets` gives each
 * such entry its own row, which is why the popup sentence pinned below offers un-ticking. Being able
 * to remove the selection is still not a reason to fail the save of someone who keeps it.
 *
 * Staleness is a per-simulator property and does not emerge from counting: if one shut-down simulator
 * cannot be stale, N of them cannot be stale either. So a selection in which every simulator is
 * skipped must not become one red leg that fails an Android patch which already landed.
 *
 * ### What is pinned here
 *  1. the state parse, against the same golden listings as the `:interpreter-compiler-gradle` twin
 *     (`IosShutdownSimulatorSkipTest`). The two copies exist because `:plugin` depends on neither that
 *     module nor `:protocol` (see the block comment above [parseSimulatorState]), so they are pinned the
 *     way `androidLocalForwardPort` is: identical goldens on both sides, plus the cross-module drift pin
 *     in section 5, which reads the other copy's source and asserts the two still say the same thing;
 *  2. the decision: not booted ⇒ skip, `Booted` ⇒ hard error, undetermined ⇒ hard error;
 *  3. the messages, including two wording traps: a note claiming the work ran elsewhere in the all-red
 *     case, and a remedy telling the user to boot a simulator that no longer exists, at the aggregate too;
 *  4. the aggregate decision ([planIosLiteralLegs]): a skipped simulator contributes no leg, so it can
 *     neither flip `allOk` nor drag the minimum patched count down, and that holds when it is the only
 *     selected simulator too, while a booted failure and an unanswerable state both stay red;
 *  5. the wiring, structurally against `HotReloadService.kt`: a pure function pinned while its caller
 *     ignores it is a green gate over a dead leg. This includes the anti-vacuity guard the vanishing
 *     leg leans on: zero legs is red at the caller, not green;
 *  6. the agreement between the two paths (section 7): the literal fast path and the full-reload
 *     preflight ([decideIosLeg]) reach the same verdict, in the same words, about the same device state.
 */
class IosLiteralShutdownSimulatorSkipTest {

  private companion object {
    /**
     * Verbatim `xcrun simctl list devices <udid>` output for a shut-down simulator. Golden: byte-identical
     * to `IosShutdownSimulatorSkipTest.SHUTDOWN_LISTING` in `:interpreter-compiler-gradle`, which pins the
     * other copy of [parseSimulatorState].
     */
    const val SHUTDOWN_LISTING: String = """== Devices ==
-- iOS 18.2 --
-- iOS 18.3 --
-- iOS 26.5 --
    iPhone16-iOS265 (A1B2C3D4-0000-4000-8000-000000000002) (Shutdown)
"""

    /** Verbatim listing for the booted one. Golden: see [SHUTDOWN_LISTING]. */
    const val BOOTED_LISTING: String = """== Devices ==
-- iOS 18.3 --
    iPhone 16 Pro (BBBBBBBB-0000-4000-8000-000000000002) (Booted)
"""

    const val SHUTDOWN_UDID: String = "A1B2C3D4-0000-4000-8000-000000000002"
    const val BOOTED_UDID: String = "BBBBBBBB-0000-4000-8000-000000000002"
  }

  // ── 1. the state parse ──────────────────────────────────────────────────────────────────────────

  @Test fun `the state of each simulator is read from simctl's own listing`() {
    assertEquals("Shutdown", parseSimulatorState(SHUTDOWN_LISTING, SHUTDOWN_UDID))
    assertEquals("Booted", parseSimulatorState(BOOTED_LISTING, BOOTED_UDID))
  }

  @Test fun `a UDID simctl does not list is absent, not a state`() {
    // `simctl list devices <unknown>` exits 0 and prints only the runtime headers: the empty result is a
    // fact ("no such simulator"), which is why the caller maps it to Absent rather than to Undetermined.
    assertNull(parseSimulatorState(SHUTDOWN_LISTING, "DEAD-BEEF-0000"))
    assertNull(parseSimulatorState("== Devices ==\n-- iOS 18.3 --\n", SHUTDOWN_UDID))
    assertNull(parseSimulatorState("", SHUTDOWN_UDID))
  }

  @Test fun `the state is the first group AFTER the udid, so a parenthesised NAME cannot be mistaken for it`() {
    val listing = "    iPhone 16 (work) ($BOOTED_UDID) (Booted) \n"
    assertEquals("Booted", parseSimulatorState(listing, BOOTED_UDID))
  }

  @Test fun `an unavailable runtime's trailing note is not read as the state`() {
    val listing = "    iPhone 8 ($SHUTDOWN_UDID) (Shutdown) (unavailable, runtime profile not found)\n"
    assertEquals("Shutdown", parseSimulatorState(listing, SHUTDOWN_UDID))
  }

  @Test fun `udid casing is not a contract between the IDE and simctl`() {
    assertEquals("Shutdown", parseSimulatorState(SHUTDOWN_LISTING, SHUTDOWN_UDID.lowercase()))
  }

  @Test fun `every non-Booted state is reported verbatim, so a transient one is not mislabelled`() {
    for (state in listOf("Shutdown", "Booting", "Shutting Down", "Creating")) {
      assertEquals(state, parseSimulatorState("  Sim ($BOOTED_UDID) ($state) \n", BOOTED_UDID))
    }
  }

  // ── 2. the decision ─────────────────────────────────────────────────────────────────────────────

  @Test fun `a booted simulator is reachable, so its push failure stays a genuine error`() {
    // Anti-vacuity: a change that skipped every failing simulator would pass every message test below
    // while silently swallowing "the app is not running", and the fast path would then do nothing on a
    // live simulator and call it a success.
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Known("Booted")))
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Known("booted")))
  }

  @Test fun `a simulator that is not booted is skippable and names the state it is in`() {
    assertEquals(
      "it is Shutdown, not Booted",
      iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutdown"))?.reason,
    )
    assertEquals(
      "it is Shutting Down, not Booted",
      iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutting Down"))?.reason,
    )
    assertTrue(
      "a simulator that exists CAN be booted — the aggregate's remedy depends on this bit",
      iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutdown"))!!.bootable,
    )
  }

  @Test fun `a deleted simulator is skippable and is NOT told to boot itself`() {
    // A UDID naming no simulator must not be told to `xcrun simctl boot` it: the remedy travels with the
    // reason precisely because the two do not always agree.
    val unreachable = requireNotNull(iosSimulatorUnreachable("DEAD-BEEF", IosSimStatus.Absent))
    assertEquals(
      "no simulator with this UDID exists any more (deleted, or a stale selection)",
      unreachable.reason,
    )
    assertFalse("booting a deleted simulator is not a remedy", unreachable.remedy.contains("simctl boot"))
    assertTrue(unreachable.remedy.contains("device popup"))
    assertFalse("and it must not be advertised as bootable to the aggregate either", unreachable.bootable)
  }

  @Test fun `an UNANSWERABLE state question keeps the original hard failure`() {
    // The safety direction. `simctl` itself failing (no Xcode, a timeout) must not be upgraded into "your
    // simulator is off": that would hide a real error behind a remedy for a problem the user does not have.
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Undetermined))
  }

  // ── 3. the messages ─────────────────────────────────────────────────────────────────────────────

  private fun shutdown(udid: String = SHUTDOWN_UDID): IosSimUnreachable =
    requireNotNull(iosSimulatorUnreachable(udid, IosSimStatus.Known("Shutdown")))

  private fun deleted(udid: String = "DEAD-BEEF"): IosSimUnreachable =
    requireNotNull(iosSimulatorUnreachable(udid, IosSimStatus.Absent))

  @Test fun `the skip note names the simulator, the state and the way to include it`() {
    val note = iosSimulatorSkipNote(SHUTDOWN_UDID, shutdown())
    assertTrue("the note must name the simulator", note.contains(SHUTDOWN_UDID))
    assertTrue("the note must name the state", note.contains("it is Shutdown, not Booted"))
    assertTrue("the note must name the remedy", note.contains("xcrun simctl boot $SHUTDOWN_UDID"))
    assertFalse("a note is a single line — the IDE's log surfaces are line-scoped", note.contains('\n'))
  }

  @Test fun `NO note shape ever claims the patch landed somewhere else`() {
    // Any claim about the other simulators is a lie in exactly the run where there were none. Asserted
    // over both shapes (the per-simulator note and the all-skipped aggregate note that replaces it),
    // because the second one is where it would be false.
    val everySkipped = planIosLiteralLegs(
      listOf(skippedOutcome(SHUTDOWN_UDID, shutdown()), skippedOutcome("DEAD-BEEF", deleted())),
      bundleId = "com.example.app",
      notApplicableKeyCount = 0,
    )
    val oneReached = planIosLiteralLegs(
      listOf(skippedOutcome(SHUTDOWN_UDID, shutdown()), okOutcome(BOOTED_UDID, 1)),
      bundleId = "com.example.app",
      notApplicableKeyCount = 0,
    )
    assertTrue("both note shapes must be exercised", everySkipped.notes.isNotEmpty() && oneReached.notes.isNotEmpty())
    for (note in everySkipped.notes + oneReached.notes) {
      assertFalse("it must not assert what happened elsewhere: $note", note.contains("The reload ran on"))
      assertFalse(note.contains("the patch ran on"))
      assertFalse(note.contains("booted simulator(s) you selected"))
      assertFalse("no note may announce a success: $note", note.contains("patched"))
    }
  }

  @Test fun `the skip note rides the diagnostic-note channel, which can never be a failure reason`() {
    val line = IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(SHUTDOWN_UDID, shutdown())
    assertTrue(line.startsWith("hotswan-ios: note "))
    assertTrue(
      "the head this file emits must be one `resolveIosGradleFailureReason` can never pick",
      IosOutcomeMarkers.NEVER_A_FAILURE_REASON.any { IOS_DIAGNOSTIC_NOTE_HEAD.startsWith(it) },
    )
    for (head in listOf(
      IosOutcomeMarkers.DELIVERED,
      IosOutcomeMarkers.RELOADED,
      IosOutcomeMarkers.UNCONSUMED,
      "hotswan-ios: instant reload unavailable",
    )) {
      assertFalse("the skip note must not carry the `$head` machine head", line.contains(head))
    }
  }

  @Test fun `all simulators skipped leaves ONE note that names each one and the state it is in`() {
    val message = iosLiteralAllSimulatorsSkippedNote(
      linkedMapOf(SHUTDOWN_UDID to shutdown(), "DEAD-BEEF" to deleted()),
      "com.example.app",
    )
    assertTrue("both simulators must be named", message.contains(SHUTDOWN_UDID) && message.contains("DEAD-BEEF"))
    assertTrue("each state must be named", message.contains("it is Shutdown, not Booted"))
    assertTrue(
      "each state must be named",
      message.contains("no simulator with this UDID exists any more (deleted, or a stale selection)"),
    )
    assertTrue("the count must be stated", message.contains("2 selected simulator(s)"))
    assertTrue("the bundle id points at WHICH app to launch", message.contains("com.example.app"))
    assertTrue("the bootable one must carry a runnable command", message.contains("xcrun simctl boot $SHUTDOWN_UDID"))
    assertFalse("must be a single line", message.contains('\n'))
  }

  @Test fun `the all-skipped note loses nothing the per-simulator notes said`() {
    // The aggregate replaces the per-simulator notes in that run, so it may only do so while being a
    // strict superset of them: every reason and every remedy still reaches the user, plus the two things
    // only the aggregate can say (which app to launch, and that booting is also how to deselect).
    val skipped = linkedMapOf(SHUTDOWN_UDID to shutdown(), "DEAD-BEEF" to deleted())
    val aggregate = iosLiteralAllSimulatorsSkippedNote(skipped, "com.example.app")
    for ((udid, why) in skipped) {
      assertTrue("the aggregate must still name $udid", aggregate.contains(udid))
      assertTrue("…and carry ITS reason", aggregate.contains(why.reason))
      assertTrue("…and ITS own remedy", aggregate.contains(why.remedy))
    }
    assertTrue(
      "the deselect sentence exists nowhere else — losing it strands the user with a row they never\n" +
        "learn about",
      aggregate.contains("un-tick it there to stop targeting iOS"),
    )
  }

  @Test fun `the all-skipped note is scoped to iOS and claims nothing about the other legs`() {
    // The same trap at the aggregate. This is a leg's text: the save it belongs to may have patched
    // Android and Desktop perfectly (the enclosing aggregate is what states that), so a leg claiming
    // "nothing was reloaded" full stop, or claiming the others succeeded, is false either way.
    val message = iosLiteralAllSimulatorsSkippedNote(linkedMapOf(SHUTDOWN_UDID to shutdown()), "com.x.app")
    assertTrue("it must scope itself to its own leg", message.startsWith("iOS leg SKIPPED — "))
    assertFalse(message.contains("Android"))
    assertFalse(message.contains("Desktop"))
    assertFalse("it must not announce a success anywhere", message.contains("patched"))
  }

  @Test fun `the all-skipped note never tells the user to boot a simulator that does not exist`() {
    // The boot-a-missing-simulator trap at the aggregate: "Boot the simulator running `<app>`" is advice
    // a selection of deleted UDIDs cannot act on. Here every remedy travels with its own simulator, and
    // the popup sentence offers un-ticking rather than booting, so it is true for a deleted UDID too,
    // which is why it is not gated on `bootable`.
    val onlyDeleted = iosLiteralAllSimulatorsSkippedNote(
      linkedMapOf("DEAD-BEEF" to deleted(), "DEAD-BEEF-2" to deleted("DEAD-BEEF-2")),
      "com.x.app",
    )
    assertFalse("nothing here can be booted: $onlyDeleted", onlyDeleted.contains("simctl boot"))
    // The popup sentence offers un-ticking, never booting, so a deleted-only selection receives it (its
    // row is real too); what it must never receive is boot advice, asserted above.
    assertTrue("it must still say what to do instead", onlyDeleted.contains("un-tick it"))
    assertTrue(
      "…and the deleted entry's own remedy points at the same exit",
      onlyDeleted.contains("un-tick it in HotSwan's device popup to stop targeting it"),
    )
    // …and the mixed case keeps it too.
    val mixed = iosLiteralAllSimulatorsSkippedNote(
      linkedMapOf(SHUTDOWN_UDID to shutdown(), "DEAD-BEEF" to deleted()),
      "",
    )
    assertTrue(mixed.contains("un-tick it there to stop targeting iOS"))
    assertTrue("the bootable one's own command, not a generic one", mixed.contains("xcrun simctl boot $SHUTDOWN_UDID"))
  }

  @Test fun `an unconfigured bundle id names no app rather than an empty one`() {
    // The id is auto-detected per simulator, so on an all-unreachable selection there is usually nothing to
    // name. The reload leg's twin interpolates it unconditionally and prints "the simulator running ``".
    val message = iosLiteralAllSimulatorsSkippedNote(linkedMapOf(SHUTDOWN_UDID to shutdown()), "")
    assertFalse("no empty backticks", message.contains("``"))
    assertFalse(message.contains("The app to launch"))
  }

  // ── 4. the aggregate decision ───────────────────────────────────────────────────────────────────

  private fun okOutcome(udid: String, patched: Int) = IosLiteralSimOutcome(
    udid,
    HotReloadService.Result(true, patched, "iOS: patched $patched"),
    unreachable = null,
  )

  private fun failedOutcome(udid: String, message: String) =
    IosLiteralSimOutcome(udid, HotReloadService.Result(false, 0, message), unreachable = null)

  private fun skippedOutcome(udid: String, why: IosSimUnreachable) =
    IosLiteralSimOutcome(udid, HotReloadService.Result(false, 0, "iOS: no bundle id configured…"), why)

  @Test fun `a shut-down simulator contributes no leg, so the booted one's patch stands`() {
    // One booted simulator patched 1, one Shutdown.
    val plan = planIosLiteralLegs(
      listOf(okOutcome(BOOTED_UDID, 1), skippedOutcome(SHUTDOWN_UDID, shutdown())),
      bundleId = "",
      notApplicableKeyCount = 0,
    )
    assertEquals(listOf("iOS(BBBBBBBB)"), plan.legs.map { it.first })
    assertEquals(1, plan.legs.single().second.result.reloadedCount)
    assertTrue(plan.legs.single().second.result.ok)
    assertEquals("the skipped simulator is mentioned exactly once", 1, plan.notes.size)
    assertTrue(plan.notes.single().startsWith(IOS_DIAGNOSTIC_NOTE_HEAD))
    assertTrue(plan.notes.single().contains(SHUTDOWN_UDID))

    // …and therefore the conservative aggregate the caller applies (ok = every leg ok, count = the minimum
    // per-leg patched) is untouched by it: `allOk` stays true and the min stays 1, so the save ends here
    // instead of paying a rebuild and warm restart. Driven through the pure twin of the caller's inline
    // rules; that the caller still applies exactly these two rules is pinned structurally in section 6.
    val aggregate = aggregateLiteralPatchResults(
      listOf("Android" to LiteralLegPush(HotReloadService.Result(true, 1, "patched 1 literal(s) via 0x0F"))) +
        plan.legs,
    )
    assertTrue("the run that forced the 37s fallback must now be green: ${aggregate.message}", aggregate.ok)
    assertEquals(1, aggregate.reloadedCount)
    assertFalse(aggregate.message.contains("literal patch incomplete"))
    assertFalse("and the dead simulator must not appear as a FAILED leg", aggregate.message.contains("FAILED"))
  }

  @Test fun `a BOOTED simulator that fails keeps today's hard error, byte-for-byte`() {
    // Anti-vacuity at the aggregate: "the app is not installed / not running" on a live simulator must stay
    // a real failure, or the fast path silently does nothing and reports success.
    val message = iosNoServerPortMessage(BOOTED_UDID, IosBundleIdResolution("", IosBundleIdSource.NONE))
    val plan = planIosLiteralLegs(
      listOf(failedOutcome(BOOTED_UDID, message)),
      bundleId = "",
      notApplicableKeyCount = 0,
    )
    assertEquals(listOf("iOS(BBBBBBBB)" to message), plan.legs.map { it.first to it.second.result.message })
    assertFalse(plan.legs.single().second.result.ok)
    assertTrue("a failure is not a note", plan.notes.isEmpty())
    val aggregate = aggregateLiteralPatchResults(plan.legs)
    assertFalse(aggregate.ok)
    assertTrue(aggregate.message.contains("literal patch incomplete"))
  }

  @Test fun `EVERY selected simulator skipped contributes NO leg, and no red`() {
    // Two selected simulators, both Shutdown, one Android device. One red iOS leg here would turn an
    // Android literal patch that had already landed into `literal patch incomplete` and force a full
    // `hotReloadDebug` on every save, while the full-reload path calls the identical state skipped
    // (section 7 pins that agreement).
    val plan = planIosLiteralLegs(
      listOf(
        skippedOutcome("0F0F0F0F-0000-4000-8000-000000000001", shutdown("0F0F0F0F-0000-4000-8000-000000000001")),
        skippedOutcome(SHUTDOWN_UDID, shutdown()),
      ),
      bundleId = "com.example.app",
      notApplicableKeyCount = 0,
    )
    assertTrue("N × `cannot be stale` is not a failure — it is N × nothing", plan.legs.isEmpty())

    // …so the caller's conservative aggregate over the other legs is untouched: the Android leg that
    // already patched stays green, and the save ends on the fast path.
    val aggregate = aggregateLiteralPatchResults(
      listOf("Android" to LiteralLegPush(HotReloadService.Result(true, 1, "patched 1 literal(s) via 0x0F"))) +
        plan.legs,
    )
    assertTrue("the Android patch that landed must keep the save green: ${aggregate.message}", aggregate.ok)
    assertEquals(1, aggregate.reloadedCount)
    assertFalse(aggregate.message.contains("literal patch incomplete"))
    assertFalse("no leg may appear as FAILED", aggregate.message.contains("FAILED"))

    // …and the user is still told, in one line that names both simulators.
    assertEquals("one aggregate note, not one per simulator", 1, plan.notes.size)
    val note = plan.notes.single()
    assertTrue(note.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD))
    assertTrue(note.contains("0F0F0F0F-0000-4000-8000-000000000001") && note.contains(SHUTDOWN_UDID))
    assertTrue(
      "including the sentence that names the exit — a row the user never learns about is the dead end " +
        "this note exists to close",
      note.contains("un-tick it there to stop targeting iOS"),
    )
  }

  @Test fun `a DELETED simulator is skipped for the same reason a shut-down one is, alone or not`() {
    // Deliberate, argued from "can it be stale?": a UDID that names no simulator has even less that could
    // be stale than a shut-down one, and a full reload can do nothing for it either (the reload leg skips
    // it by the same predicate). Treating it as red only when it happens to be the last one would be the
    // counting fallacy again.
    val alone = planIosLiteralLegs(listOf(skippedOutcome("DEAD-BEEF", deleted())), "com.x.app", 0)
    assertTrue("a deleted simulator cannot be stale either", alone.legs.isEmpty())
    assertEquals(1, alone.notes.size)
    assertTrue("and it is never told to boot itself", !alone.notes.single().contains("simctl boot"))
    assertTrue(alone.notes.single().contains("un-tick it in HotSwan's device popup"))
    val withCompany = planIosLiteralLegs(
      listOf(skippedOutcome("DEAD-BEEF", deleted()), okOutcome(BOOTED_UDID, 1)),
      "com.x.app",
      0,
    )
    assertEquals("the same verdict with company as alone", listOf("iOS(BBBBBBBB)"), withCompany.legs.map { it.first })
  }

  @Test fun `an UNANSWERABLE simulator state stays RED even when it is the only simulator`() {
    // The safety direction, end to end. `simctl` failing (no Xcode, a timeout, a non-zero exit) is not a
    // state, so [iosSimulatorUnreachable] returns null for it and the push failure travels as an ordinary
    // per-simulator red leg; it may never be laundered into "it cannot be stale". Built through the real
    // predicate rather than by hard-coding `unreachable = null`, so a change there is caught here.
    val undetermined = IosLiteralSimOutcome(
      BOOTED_UDID,
      HotReloadService.Result(false, 0, "iOS: no bundle id configured…"),
      unreachable = iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Undetermined),
    )
    assertNull("the predicate itself must keep saying `I do not know`", undetermined.unreachable)
    val plan = planIosLiteralLegs(listOf(undetermined), bundleId = "com.x.app", notApplicableKeyCount = 0)
    assertEquals(listOf("iOS(BBBBBBBB)"), plan.legs.map { it.first })
    assertFalse("an unanswerable state is not a skip", plan.legs.single().second.result.ok)
    assertTrue("and it leaves no skip note", plan.notes.isEmpty())
    val aggregate = aggregateLiteralPatchResults(plan.legs)
    assertFalse("…so the fast path still falls back rather than going silently stale", aggregate.ok)
  }

  @Test fun `a BOOTED failure survives a run in which every OTHER simulator was skipped`() {
    // Anti-vacuity next door to the change: the all-skipped rule may not swallow a live simulator's real
    // failure just because it is outnumbered by shut-down ones.
    val plan = planIosLiteralLegs(
      listOf(
        skippedOutcome(SHUTDOWN_UDID, shutdown()),
        failedOutcome(BOOTED_UDID, "iOS: the app is not running on this simulator"),
        skippedOutcome("DEAD-BEEF", deleted()),
      ),
      bundleId = "com.x.app",
      notApplicableKeyCount = 0,
    )
    assertEquals(listOf("iOS(BBBBBBBB)"), plan.legs.map { it.first })
    assertFalse(plan.legs.single().second.result.ok)
    assertEquals(
      "iOS: the app is not running on this simulator",
      plan.legs.single().second.result.message,
    )
    assertEquals("a reached simulator ⇒ the skipped ones are named individually", 2, plan.notes.size)
    assertTrue(plan.notes.all { it.contains(" was SKIPPED — ") })
  }

  @Test fun `the res-star keys stay counted as satisfied for a successful leg, and only for one`() {
    // `res:*` keys are stripped from the iOS frame (no KN resource consumers exist), so they are
    // trivially satisfied there; a leg that failed must not be credited with them.
    val ok = planIosLiteralLegs(listOf(okOutcome(BOOTED_UDID, 2)), "", notApplicableKeyCount = 3)
    assertEquals(5, ok.legs.single().second.result.reloadedCount)
    val failed = planIosLiteralLegs(listOf(failedOutcome(BOOTED_UDID, "boom")), "", notApplicableKeyCount = 3)
    assertEquals(0, failed.legs.single().second.result.reloadedCount)
  }

  @Test fun `no selected simulator at all yields no legs and no notes`() {
    val plan = planIosLiteralLegs(emptyList(), "com.x.app", 0)
    assertTrue(plan.legs.isEmpty())
    assertTrue(plan.notes.isEmpty())
  }

  @Test fun `every simulator is judged independently — one skip does not skip the rest`() {
    val plan = planIosLiteralLegs(
      listOf(
        skippedOutcome(SHUTDOWN_UDID, shutdown()),
        okOutcome(BOOTED_UDID, 4),
        failedOutcome("CCCCCCCC-1111", "iOS: rejected"),
      ),
      bundleId = "",
      notApplicableKeyCount = 0,
    )
    assertEquals(listOf("iOS(BBBBBBBB)", "iOS(CCCCCCCC)"), plan.legs.map { it.first })
    assertEquals(1, plan.notes.size)
  }

  // ── 5. the cross-module drift pin ───────────────────────────────────────────────────────────────

  @Test fun `the reason and remedy strings are byte-identical to the reload leg's`() {
    // `:plugin` cannot depend on `:interpreter-compiler-gradle` (a Gradle plugin, not on the IDE
    // classpath) and deliberately does not depend on `:protocol` (kotlinx-serialization clashes with the
    // platform's own), so these helpers are duplicated, and duplication is only safe when both copies are
    // pinned to the same goldens. This side reads the other copy's source and asserts the user-visible
    // strings agree; the same mechanism `IosGradleFailureReasonTest` uses for the `hotswan-ios:` heads.
    val twin = HotReloadIosTaskSourceForSkipPin.read()
    assertTrue(
      "the twin must still own a state parser — a rename there means this copy is pinning nothing",
      twin.contains("internal fun parseSimulatorState("),
    )
    for (golden in listOf(
      ", not Booted",
      "no simulator with this UDID exists any more (deleted, or a stale selection)",
      ") and launch the app on it to include it in the reload.",
      "Nothing can be delivered to it; un-tick it in HotSwan's device popup to stop targeting it.",
      " was SKIPPED — ",
      IOS_DIAGNOSTIC_NOTE_HEAD,
    )) {
      assertTrue("the reload leg no longer says `$golden` — the two copies have drifted", twin.contains(golden))
    }
    // And each golden really is what this copy emits (so the loop above cannot pass vacuously).
    val note = IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(SHUTDOWN_UDID, shutdown())
    assertTrue(note.contains(" was SKIPPED — ") && note.contains(", not Booted"))
    assertTrue(note.contains(") and launch the app on it to include it in the reload."))
    assertTrue(iosSimulatorSkipNote("DEAD-BEEF", deleted()).contains(deleted().remedy))
  }

  // ── 6. the wiring, pinned structurally against the service source ───────────────────────────────

  @Test fun `the literal fast path routes its iOS pushes through the skip-aware plan`() {
    val code = serviceSource()
    assertTrue(
      "the iOS leg must be built by the pure planner, not by mapping pushes straight into results",
      code.contains("planIosLiteralLegs("),
    )
    assertTrue("the skip notes must actually reach the user's log", code.contains("legPlan.notes.forEach(log)"))
    assertTrue("and the planner's legs must be what the aggregate judges", code.contains("legPlan.legs"))
    // The two rules the section 4 aggregate assertion mirrors, pinned here so that mirror cannot rot silently.
    assertTrue(code.contains("val allOk = results.all { it.second.ok }"))
    assertTrue(code.contains("val minPatched = results.minOfOrNull { it.second.reloadedCount ?: 0 } ?: 0"))
  }

  @Test fun `the simulator state is queried ONLY after a push has already failed`() {
    // Asking `simctl list` before every push would add a process spawn to every save on every booted
    // simulator, for a question that only matters once one has already failed: the fast path must not
    // pay for the shut-down one's diagnosis.
    val code = serviceSource()
    val pushAt = code.indexOf("private fun pushIosLiteralPatch(")
    assertTrue("pushIosLiteralPatch not found", pushAt > 0)
    val socketAt = code.indexOf("pushIosLiteralPatchTo(udid, resolution, frame, log, onConfirmNanos)", pushAt)
    val guardAt = code.indexOf("iosSimulatorUnreachable(udid, simulatorStatus(udid))", pushAt)
    assertTrue("the unreachable check must exist inside pushIosLiteralPatch", guardAt > pushAt)
    assertTrue("the state must be queried only AFTER the push failed", socketAt in (pushAt + 1) until guardAt)
    // Keyed on the app's own reply, not the leg: a leg failed for a stopped composition was taken by a running app,
    // so its simulator is not asked either.
    assertTrue(
      "…and only when the app did not take the push, never on the success path",
      code.contains("if (push.pushAccepted) null else iosSimulatorUnreachable(udid, simulatorStatus(udid))"),
    )
  }

  @Test fun `a skipped simulator does not evict the auto-detected bundle id`() {
    // A shut-down simulator cannot tell us the cached id went stale; evicting on it costs a `simctl
    // listapps` re-enumeration on every save for as long as it stays off. A failure on a reachable
    // simulator still evicts; that policy ([shouldInvalidateIosBundleIdCache]) is unchanged.
    assertTrue(
      serviceSource().contains(
        "if (unreachable == null && shouldInvalidateIosBundleIdCache(resolution.source, push.pushAccepted))",
      ),
    )
    assertTrue(shouldInvalidateIosBundleIdCache(IosBundleIdSource.DISCOVERED, pushOk = false))
    assertFalse(shouldInvalidateIosBundleIdCache(IosBundleIdSource.DISCOVERED, pushOk = true))
  }

  @Test fun `patching NOTHING ANYWHERE is still RED — the guard the vanishing iOS leg leans on`() {
    // The anti-vacuity guard for the whole fix. A leg that contributes nothing is only safe while zero
    // legs is itself red, and it is not red in the pure aggregator, where `all {}` over an empty list is `true`:
    assertTrue("an empty aggregate is a VACUOUS green", aggregateLiteralPatchResults(emptyList()).ok)
    // …which is exactly why the caller guards `results.isEmpty()` before aggregating. Pinned structurally,
    // because that guard carries the all-skipped case.
    val code = serviceSource()
    val guard =
      """if (results.isEmpty()) return Result(false, 0, "no reachable literal-patch target (Android/Desktop/iOS)")"""
    assertTrue("zero legs must never reach the aggregate", code.contains(guard))
    // Text is not enough: an `if (results.isEmpty()) return Result(true, 999, "VACUOUS GREEN")` inserted
    // on the line above would leave the pinned text untouched. The property is that nothing returns
    // between `results` being built and the guard, so a refactor that moves a return in front of it
    // fails here.
    val built = code.indexOf("val results = pushes.map")
    assertTrue("the results-building line must exist", built > 0)
    // Comments are stripped first: the prose between these two lines legitimately says the word "return"
    // while describing this very rule, and matching that would pin the documentation rather than the code.
    val between = code.substring(built, code.indexOf(guard))
      .lines()
      .filterNot { it.trimStart().startsWith("//") }
    assertFalse(
      "the guard must be the FIRST return after `results` is built, not merely present somewhere below it",
      between.any { it.contains("return") },
    )
    // …and the case it carries: an iOS-only session whose every simulator is skipped. `targets` is empty
    // there (selecting a simulator switches off the legacy Android default, pinned both ways), the iOS
    // plan contributes no leg, so `results` is empty and the save honestly full-reloads.
    assertTrue("the Android default must stay disabled for an iOS selection", code.contains("if (isEmpty() && !plan.includeIos)"))
    val iosOnly = planReloadTargets(listOf("$IOS_SERIAL_PREFIX$SHUTDOWN_UDID"))
    assertFalse("an iOS-only selection has no Android leg to be saved by", iosOnly.includeAndroid)
    assertFalse(iosOnly.includeDesktop)
    assertTrue(iosOnly.includeIos)
    val iosLegs = planIosLiteralLegs(listOf(skippedOutcome(SHUTDOWN_UDID, shutdown())), "com.x.app", 0)
    assertTrue("⇒ zero Android/Desktop legs + zero iOS legs = zero results", iosLegs.legs.isEmpty())
  }

  // ── 7. the two paths must agree about the same device state ─────────────────────────────────────

  @Test fun `the literal fast path and the full-reload preflight give the SAME verdict to the SAME state`() {
    // The root cause, stated as a property. Both paths are asked about one selection in which no
    // simulator is booted; both must answer "the iOS leg contributes nothing", and neither may answer
    // "failure". They cannot share the decision: the full path reads a pre-collected booted-UDID set,
    // while the fast path discovers reachability per simulator and only after a push already failed (so
    // it never spawns `simctl` on the fast path; section 6 pins that). So they are pinned against each
    // other here, the same discipline section 5 applies to the cross-classpath duplicates.
    val full = decideIosLeg(
      planReloadTargets(listOf("emulator-5554", "$IOS_SERIAL_PREFIX$SHUTDOWN_UDID")),
      iosTaskCount = 1,
      bootedUdids = emptyList(),
    )
    val literal = planIosLiteralLegs(listOf(skippedOutcome(SHUTDOWN_UDID, shutdown())), "com.x.app", 0)
    assertFalse("the full-reload path contributes no iOS task", full.emitTasks)
    assertFalse("…and does not call the simulator stale", full.targetStale)
    assertTrue("the literal path must reach the same verdict", literal.legs.isEmpty())
  }

  @Test fun `both paths say SKIPPED in the same words, so neither can drift into a red alone`() {
    // The two texts are the only place a reader can notice the two paths disagreeing: a WARN and an
    // ERROR three lines apart describing one device state.
    val full = decideIosLeg(
      planReloadTargets(listOf("$IOS_SERIAL_PREFIX$SHUTDOWN_UDID")),
      iosTaskCount = 1,
      bootedUdids = emptyList(),
    ).logLine
    val literal = iosLiteralAllSimulatorsSkippedNote(linkedMapOf(SHUTDOWN_UDID to shutdown()), "com.x.app")
    for (golden in listOf("iOS leg SKIPPED — ", "so nothing there can be stale")) {
      assertTrue("the full-reload path no longer says `$golden`", full.contains(golden))
      assertTrue("the literal fast path no longer says `$golden`", literal.contains(golden))
    }
    for (text in listOf(full, literal)) {
      assertFalse("neither may present a skip as a failure: $text", text.contains("FAILED"))
      assertFalse(text.contains("incomplete"))
    }
  }

  /** `HotReloadService.kt` itself, found by walking up from `user.dir`. Hard-fails when not found: a pin
   *  that silently skips is a false green. */
  private fun serviceSource(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      File(dir, "plugin/$rel").takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadService.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}

/**
 * Reads `HotReloadIosTask.kt` (the `:interpreter-compiler-gradle` copy of the simulator-state helpers)
 * off disk, so this `:plugin` test can pin the two duplicates against each other. Mirrors
 * `IosGradleFailureReasonTest`'s `HotReloadIosTaskSource` (same upward walk, same hard failure when the
 * file is gone: a pin that silently skips is a false green).
 */
private object HotReloadIosTaskSourceForSkipPin {

  private const val REL: String =
    "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
      "gradle/HotReloadIosTask.kt"

  fun read(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError(
      "HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")} — the cross-module " +
        "drift pin cannot run, and an unrunnable pin is a false green.",
    )
  }
}
