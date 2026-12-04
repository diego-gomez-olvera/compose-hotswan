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
package com.skydoves.compose.hotswan.reload

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The decision half of the report-only main-thread hang watchdog, driven without a device.
 *
 * A runaway loop in a reloaded body never throws, so `runContained` never catches it and
 * `IosReloadCrashBackstop`'s loop guard (a counter of thrown exceptions) cannot fire. Containment is
 * impossible on Kotlin/Native (a spinning main thread cannot be preempted), so the deliverable is the
 * report, with three properties pinned here: it fires when the queue really has stopped draining, it fires
 * exactly once per episode, and it says only what was observed.
 *
 * The clock is injected ([MainThreadStallDetector]'s one required seam), so this needs no dispatch queue,
 * no worker and no sleeping: [Loop] steps time by hand and models the two states the Apple glue can be in
 * (the main queue draining the probe, or not draining it at all).
 */
@OptIn(ObsoleteWorkersApi::class)
class MainThreadStallDetectorTest {

  private companion object {
    const val DEADLINE_MS: Long = 5_000L

    /**
     * Deliberately not a divisor of [DEADLINE_MS]. With 500ms the first report would land at exactly
     * 5 000ms, making `stalledForMs` and `deadlineMs` indistinguishable in every assertion, so printing the
     * constant instead of the measurement would stay green. 700ms puts the first report at 5 600ms.
     */
    const val POLL_MS: Long = 700L

    /** Polls needed to cross [DEADLINE_MS]: 7 × 700 = 4 900 (inside), 8 × 700 = 5 600 (over). */
    const val POLLS_INSIDE_DEADLINE: Int = 7
    const val FIRST_REPORTED_STALL_MS: Long = 5_600L
  }

  /**
   * The production loop of `IosMainThreadStallWatchdog`, with real time replaced by a variable and the
   * main queue replaced by [draining]: arm a probe if none is outstanding, let the queue run it (or not),
   * advance one poll interval, ask the detector. Everything the glue adds beyond this is `NSLog`, a
   * `Worker` and a `usleep`.
   */
  private class Loop(
    deadlineMs: Long = DEADLINE_MS,
    private val pollMs: Long = POLL_MS,
    reloadGeneration: () -> Long = { 0L },
  ) {
    var now: Long = 0L
    var draining: Boolean = true
    val reports = mutableListOf<MainThreadStallReport>()
    val recoveries = mutableListOf<MainThreadStallRecovery>()
    private var probeQueued = false
    val detector = MainThreadStallDetector(
      nowMs = { now },
      deadlineMs = deadlineMs,
      pollIntervalMs = pollMs,
      reloadGeneration = reloadGeneration,
    )

    /** One watchdog iteration. Returns the report it produced, if any. */
    fun tick(): MainThreadStallReport? {
      if (detector.armProbe()) probeQueued = true
      if (draining) runQueuedProbe()
      now += pollMs
      return detector.poll()?.also(reports::add)
    }

    fun tick(times: Int) = repeat(times) { tick() }

    /** The main thread reaching the probe block, i.e. the queue draining again. */
    private fun runQueuedProbe() {
      if (!probeQueued) return
      probeQueued = false
      detector.onProbeRan()?.also(recoveries::add)
    }
  }

  // ── below the deadline: silence ─────────────────────────────────────────────────────────────────

  @Test
  fun aQueueThatKeepsDrainingIsNeverReported() {
    val loop = Loop()
    loop.tick(times = 200) // 100s of a perfectly healthy app
    assertTrue(loop.reports.isEmpty(), "a draining main queue is not a stall: ${loop.reports.size} reports")
    assertTrue(loop.recoveries.isEmpty(), "and an ordinary probe must produce no output at all")
  }

  @Test
  fun aStallShorterThanTheDeadlineIsNotReported() {
    val loop = Loop()
    loop.draining = false
    // 7 polls = 4 900 ms undrained, one interval short of the 5 000 ms deadline.
    loop.tick(times = POLLS_INSIDE_DEADLINE)
    assertTrue(loop.reports.isEmpty(), "4 900ms is inside the deadline; reporting it would be noise")
    loop.draining = true
    loop.tick()
    assertTrue(loop.recoveries.isEmpty(), "an episode that was never reported must produce no recovery line")
  }

  // ── past the deadline: exactly one report ───────────────────────────────────────────────────────

  @Test
  fun aQueueThatStopsDrainingIsReportedOnceTheDeadlinePasses() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = POLLS_INSIDE_DEADLINE)
    assertTrue(loop.reports.isEmpty(), "not yet")
    val report = assertNotNull(loop.tick(), "the 8th poll crosses 5 000ms undrained and must report")
    // The two numbers must differ (the reason for a non-divisor poll interval): an implementation that
    // printed the deadline constant instead of the measurement would pass any assertion where they coincide.
    assertEquals(FIRST_REPORTED_STALL_MS, report.stalledForMs, "the report carries the MEASURED latency")
    assertEquals(DEADLINE_MS, report.deadlineMs, "and the deadline it crossed, so neither can be misread")
    assertTrue(report.stalledForMs > report.deadlineMs, "measured, not the threshold echoed back")
    assertEquals(POLL_MS, report.pollIntervalMs, "and the resolution the figures were taken at")
  }

  @Test
  fun oneEpisodeIsReportedExactlyOnceHoweverLongItLasts() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 400) // 200s wedged: 390 polls past the deadline
    assertEquals(
      1,
      loop.reports.size,
      "a freeze must produce ONE line, not one per poll — a flood is what makes a log useless",
    )
  }

  @Test
  fun aSecondStallIsReportedAgainAfterTheQueueRecovers() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 12)
    assertEquals(1, loop.reports.size)
    val firstEpisode = loop.reports.single().stalledForMs

    loop.draining = true // the runaway body finally returned
    loop.tick()
    assertEquals(1, loop.recoveries.size, "the end of a REPORTED episode is worth one line")
    // The recovery must describe the episode that was reported, not whatever probe is in flight: the number
    // is keyed to the reported probe's id, so it can only ever be ≥ that report's.
    assertTrue(
      loop.recoveries[0].stalledForMs >= firstEpisode,
      "the recovery carries the reported episode's own duration, not a later probe's: " +
        "${loop.recoveries[0].stalledForMs} vs $firstEpisode",
    )

    loop.draining = false // …and the next save wedges it again
    loop.tick(times = 12)
    assertEquals(2, loop.reports.size, "a new episode must be reportable, or a second freeze is silent")
  }

  @Test
  fun probesAreNeverPiledOntoAWedgedQueue() {
    val loop = Loop()
    loop.draining = false
    loop.tick()
    assertFalse(
      loop.detector.armProbe(),
      "a second probe while one is outstanding would both mis-measure the episode and enqueue work " +
        "onto a queue that is already stuck",
    )
    loop.draining = true
    loop.tick()
    assertTrue(loop.detector.armProbe(), "and once it drains, the next probe arms normally")
  }

  @Test
  fun aDrainWithNoOutstandingProbeIsIgnored() {
    val loop = Loop()
    assertNull(loop.detector.onProbeRan(), "a stray/duplicated drain must not fabricate a recovery")
  }

  // ── the wording: what was observed, never what caused it ────────────────────────────────────────

  /**
   * The watchdog sees only a block that has not run, so it must not claim the reload caused the stall. A
   * line that says the reload did it sends a developer chasing a hot-reload bug that is really their own
   * blocking call, their own deadlock, or their debugger sitting on a breakpoint.
   */
  @Test
  fun theReportStatesTheObservationAndAssertsNoCause() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 12)
    val note = loop.reports.single().note

    assertTrue("OBSERVED" in note, note)
    assertTrue("ATTRIBUTION IS NOT ESTABLISHED" in note, note)
    assertTrue("5000ms" in note, "the measurement itself must be in the line: $note")
    assertTrue("deadline 5000ms" in note, "and the threshold it crossed: $note")
    // The alternatives that read identically from here; naming them stops the line reading as an accusation.
    assertTrue("blocking call" in note && "deadlock" in note, note)
    assertTrue("debugger" in note, "a paused debugger is the likeliest false positive in a debug build: $note")
    // It must also say what it did not do: a watchdog that stays silent about its own powers reads like one
    // that acted.
    assertTrue("NOTHING WAS CONTAINED" in note, note)
    assertTrue("only REPORTS" in note, note)

    val causal = listOf("caused by the reload", "the reload caused", "reload-attributed", "caused this")
    causal.forEach { assertFalse(it in note, "the watchdog cannot know this: '$it' in $note") }
  }

  @Test
  fun theReportCarriesHowLongAfterWhichReloadGenerationTheStallBegan() {
    var generation = 0L
    val loop = Loop(reloadGeneration = { generation })
    loop.tick(times = 4) // healthy; the watchdog learns the generation is 0
    generation = 3L // a reload lands, during the 5th interval…
    loop.tick(times = 2) // …and the poll at 3 500ms is where this watchdog first sees it
    loop.draining = false // the reloaded body wedges the main thread: probe posted at 4 200ms
    loop.tick(times = 12)

    val report = loop.reports.single()
    assertEquals(3L, report.reloadGeneration, "the report names the epoch it was observed against")
    assertEquals(
      700L,
      report.msSinceReloadObserved,
      "generation 3 was first SEEN at 3 500ms and the probe went out at 4 200ms",
    )
    assertTrue("generation=3" in report.note, report.note)
    assertTrue("700ms before the probe was posted" in report.note, report.note)
    assertTrue(
      "polled every 700ms, so that figure is that coarse" in report.note,
      "a millisecond figure that is only accurate to one poll must say so: ${report.note}",
    )
    assertTrue(
      "first seen by this watchdog" in report.note,
      "phrased as this watchdog's observation, not as when the reload actually landed: ${report.note}",
    )
    // The one piece of advice belongs here and only here (see the no-reload test for the other half).
    assertTrue("the composable you edited last is the first thing to revert" in report.note, report.note)
  }

  @Test
  fun aStallWithNoObservedReloadSaysSoInsteadOfInventingATime() {
    val loop = Loop() // generation stays 0 for the whole run
    loop.draining = false
    loop.tick(times = 12)

    val report = loop.reports.single()
    assertNull(report.msSinceReloadObserved)
    assertNull(report.reloadGeneration, "null, NOT 0 — 'no reload seen' and 'generation 0' are different")
    assertTrue("observed no reload generation change" in report.note, report.note)
    assertFalse("before the probe was posted" in report.note, "no such interval to print: ${report.note}")
    // Advice is attribution in the imperative: a watchdog that has just said it has nothing to relate the
    // stall to must not, one sentence later, send the developer to revert their edit.
    assertFalse(
      "revert" in report.note,
      "no reload was observed, so the line must not direct the user at their edit: ${report.note}",
    )
    assertTrue(
      "no likelier a cause than your app's own" in report.note,
      "and it should say so plainly: ${report.note}",
    )
  }

  /**
   * A reload that landed before this watchdog started must not be stamped as having landed at watchdog
   * start: the first poll learns the generation but not when it was reached. An invented interval is worse
   * than none, because the value of the number is telling a millisecond gap from a second-long one.
   */
  @Test
  fun aGenerationAlreadyInPlaceAtStartupIsNotStampedAsJustNow() {
    val loop = Loop(reloadGeneration = { 7L }) // 7 reloads happened before this watchdog existed
    loop.draining = false
    loop.tick(times = 12)

    val report = loop.reports.single()
    assertNull(
      report.msSinceReloadObserved,
      "the watchdog never saw generation 7 CHANGE, so it knows of no interval",
    )
    assertNull(
      report.reloadGeneration,
      "and it must not name generation 7 either — it cannot say that reload preceded anything",
    )
    assertTrue("observed no reload generation change" in report.note, report.note)
  }

  @Test
  fun aThrowingGenerationProbeCannotStopAStallBeingReported() {
    val loop = Loop(reloadGeneration = { error("the ledger blew up") })
    loop.draining = false
    loop.tick(times = 12)
    assertEquals(1, loop.reports.size, "a diagnostic read must never be able to break the watchdog")
    assertNull(loop.reports.single().msSinceReloadObserved)
  }

  @Test
  fun theRecoveryLineClaimsNoCreditForTheStallEnding() {
    val note = MainThreadStallDetector.recoveryNote(stalledForMs = 7_400L)
    assertTrue("OBSERVED" in note && "7400ms" in note, note)
    assertTrue("Nothing was done to end it" in note, note)
  }

  // ── a whole-process freeze is not a main-thread stall ───────────────────────────────────────────

  /**
   * The likeliest false positive, in the debug builds that are the only builds this runs in: an Xcode
   * debugger stopping the process, or iOS suspending a backgrounded app. Both stop the watchdog worker too
   * while the monotonic clock keeps running, so the outstanding probe looks ignored for the whole pause. The
   * discriminator is the watchdog's own cadence: a poll that arrives long after the previous one means this
   * worker lost the same time, so the episode is re-based and nothing is reported.
   */
  @Test
  fun aWholeProcessFreezeIsNotReportedAsAMainThreadStall() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 3) // a probe is outstanding, well inside the deadline
    loop.now += 60_000L // the debugger stops the process: worker and main thread lose 60s together

    assertNull(loop.tick(), "the watchdog lost the same 60s, so it observed nothing about the main thread")
    assertTrue(loop.reports.isEmpty(), "a phantom 60s freeze is exactly what must not be reported")
  }

  @Test
  fun aGenuineStallAfterAProcessFreezeIsStillReported_measuredFromTheResume() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 3)
    loop.now += 60_000L
    loop.tick() // the re-basing poll

    loop.tick(times = 12) // the main thread really is wedged, and now it is measured honestly
    val report = loop.reports.single()
    assertTrue(
      report.stalledForMs < 60_000L,
      "measured from the resume, never across the suspension: ${report.stalledForMs}ms",
    )
    assertTrue(report.stalledForMs >= DEADLINE_MS, "…but still a real, over-deadline stall")
  }

  /**
   * Keying on the probe's episode id instead of a clearable latch. The queue can drain between [poll]
   * measuring an over-deadline episode and recording that it was reported; a boolean latch would then stay
   * armed with no outstanding probe to clear it, leaving the watchdog deaf if the main thread re-wedges.
   * A new probe is a new episode and is always reportable.
   *
   * This hammers that window from two threads (the same pattern `IosReloadHealthTest` uses for the
   * recorder). It is a guard, not a reproduction: the interleaving is timing-dependent, so a green run does
   * not prove the window was hit; it would notice a return to a clearable latch.
   */
  @Test
  fun aDrainRacingAReportCanNeverLeaveTheWatchdogDeaf() {
    val start = TimeSource.Monotonic.markNow()
    val detector = MainThreadStallDetector(
      nowMs = { start.elapsedNow().inWholeMilliseconds },
      deadlineMs = 0L, // every armed probe is instantly over the deadline: maximum race pressure
      pollIntervalMs = 1L,
      reloadGeneration = { 0L },
    )
    val drainer = Worker.start(name = "stall-drain-hammer")
    val future = drainer.execute(TransferMode.SAFE, { detector }) { d -> repeat(100_000) { d.onProbeRan() } }
    repeat(100_000) {
      detector.armProbe()
      detector.poll()
    }
    future.result
    drainer.requestTermination(processScheduledJobs = false)

    // Whatever interleavings just happened, a fresh episode must still be reportable.
    detector.onProbeRan() // make sure nothing is outstanding
    assertTrue(detector.armProbe(), "a fresh probe must arm")
    assertNotNull(
      detector.poll(),
      "the watchdog must still be able to report a new freeze after any drain/report interleaving",
    )
  }

  // ── the health ledger: a stall is reportable, and is not a containment ───────────────────────────

  @BeforeTest
  fun setUp() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  @Test
  fun aRecordedStallIsCountedApartFromContainmentsAndReverts() {
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 1_000L)
    IosReloadHealthRecorder.recordMainThreadStall(
      stalledForMs = 5_400L,
      atUnixMs = 2_000L,
      reloadGeneration = 2L,
      deadlineMs = 5_000L,
    )

    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(1L, snapshot.mainThreadStallCount)
    assertEquals(5_400L, snapshot.lastMainThreadStalledForMs)
    assertEquals(2_000L, snapshot.lastMainThreadStallAtUnixMs)
    assertEquals(2L, snapshot.lastMainThreadStallGeneration)
    assertEquals(5_000L, snapshot.lastMainThreadStallDeadlineMs, "the threshold travels with the duration")
    assertEquals(
      1L,
      snapshot.containedCount,
      "a stall is NOT a caught crash — the bridge maps containedCount onto caughtCount, so inflating it " +
        "would report a degraded reload for something nothing was even caught in",
    )
    assertEquals(0L, snapshot.revertedCount, "and it is not a revert either")
  }

  @Test
  fun aReportedStallReachesTheHostPayloadAndACleanDeviceIsUnchanged() {
    assertEquals(
      "{\"containedCount\":0,\"reloadGeneration\":0}",
      IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
      "omit-when-zero: a device that has never stalled emits the payload it always did, byte for byte",
    )

    IosReloadHealthRecorder.recordMainThreadStall(
      stalledForMs = 6_000L,
      atUnixMs = 99L,
      reloadGeneration = 4L,
      deadlineMs = 5_000L,
    )
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertEquals(
      "{\"containedCount\":0,\"reloadGeneration\":0,\"mainThreadStallCount\":1," +
        "\"lastMainThreadStalledForMs\":6000,\"lastMainThreadStallDeadlineMs\":5000," +
        "\"lastMainThreadStallAt\":99,\"lastMainThreadStallGeneration\":4}",
      json,
      "the freeze must be READABLE by the host, on its own fields",
    )
  }

  /**
   * A stall the watchdog could not relate to any reload omits the generation rather than reporting `0`.
   * The two are different answers ("no reload was observed before this freeze" vs "the freeze followed the
   * zeroth reload"), and a fabricated `0` would be an attribution nobody made.
   */
  @Test
  fun aStallWithNoObservedReloadOmitsTheGenerationInsteadOfReportingZero() {
    IosReloadHealthRecorder.recordMainThreadStall(
      stalledForMs = 7_000L,
      atUnixMs = 5L,
      reloadGeneration = null,
      deadlineMs = 5_000L,
    )
    assertNull(IosReloadHealthRecorder.snapshot().lastMainThreadStallGeneration)
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertFalse("lastMainThreadStallGeneration" in json, "no generation was observed, so none is claimed: $json")
    assertTrue("\"mainThreadStallCount\":1" in json, json)
  }

  @Test
  fun resetClearsTheStallLedger() {
    IosReloadHealthRecorder.recordMainThreadStall(
      stalledForMs = 5_000L,
      atUnixMs = 1L,
      reloadGeneration = 1L,
      deadlineMs = 5_000L,
    )
    IosReloadHealthRecorder.resetForTest()
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(0L, snapshot.mainThreadStallCount)
    assertNull(snapshot.lastMainThreadStalledForMs)
    assertNull(snapshot.lastMainThreadStallAtUnixMs)
    assertNull(snapshot.lastMainThreadStallGeneration)
  }

  @Test
  fun theGenerationTheWatchdogReadsIsTheAppliedReloadCount() {
    assertEquals(0L, IosReloadHealthRecorder.currentReloadGeneration())
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordReloadApplied()
    assertEquals(
      2L,
      IosReloadHealthRecorder.currentReloadGeneration(),
      "the watchdog polls this every 500ms for the life of the app, so it must be the direct read and " +
        "must track the same counter the 0x1D payload reports",
    )
    assertEquals(IosReloadHealthRecorder.snapshot().reloadGeneration, IosReloadHealthRecorder.currentReloadGeneration())
  }

  /**
   * The line must not offer a cause `poll()` has already ruled out. The poll-gap guard detects a debugger
   * stopped at a breakpoint (Xcode stops every thread, so the watchdog loses the same wall time) and stays
   * silent, so naming the breakpoint as a candidate would make a developer discount a real stall.
   */
  @Test
  fun theLineDoesNotOfferAWholeProcessPauseAsACauseThePollGapAlreadyExcludes() {
    val loop = Loop()
    loop.draining = false
    loop.tick(times = 12)
    val note = loop.reports.single().note

    assertTrue(
      "freezes this watchdog too" in note && "detected and stays silent" in note,
      "the line must say the whole-process pause is EXCLUDED, not list it as a candidate: $note",
    )
    assertTrue(
      "wedged while the rest of the process kept running" in note,
      "and must state what actually survives that guard: $note",
    )
    // The causes it genuinely cannot separate stay named: narrowing the claim must not become hiding it.
    assertTrue(
      "a blocking call or a deadlock" in note && "ATTRIBUTION IS NOT ESTABLISHED" in note,
      "the residual ambiguity it DOES have must still be stated: $note",
    )
  }

  // ── the keep-with-bash channel ─────────────────────────────────────────────────────────────────────
  //
  // The shape gate can keep a reload and bash the group to land it, which resets that composable's own
  // `remember`s and every `remember` in what it composes. These pin the channel that reports it to the
  // host, and that a device which bashed nothing still emits the byte-identical payload existing host
  // parsers already read.

  @Test
  fun aCleanDevicePayloadIsUnchangedByTheStateResetChannel() {
    IosReloadHealthRecorder.resetForTest()
    assertEquals(
      """{"containedCount":0,"reloadGeneration":0}""",
      IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
      "a device that has bashed nothing must emit the base payload with no state-reset field",
    )
  }

  @Test
  fun aStateResettingKeepIsCountedApartFromContainmentsAndReverts() {
    IosReloadHealthRecorder.resetForTest()
    IosReloadHealthRecorder.recordStateReset(key = "funKey=4242", atUnixMs = 1_700_000_000_000L)
    val snap = IosReloadHealthRecorder.snapshot()

    assertEquals(1L, snap.stateResetCount)
    assertEquals("funKey=4242", snap.lastStateResetKey)
    assertEquals(1_700_000_000_000L, snap.lastStateResetAtUnixMs)
    // The reason it is its own counter: a revert means the screen shows old code and a containment means
    // the body threw. This means the new code is running and the state under it is gone.
    assertEquals(0L, snap.revertedCount, "a state-resetting keep is NOT a revert — the edit landed")
    assertEquals(0L, snap.containedCount, "nor a caught crash — nothing threw")

    val json = IosReloadHealthHandler.buildHealthJson(snap)
    assertTrue("\"stateResetCount\":1" in json, json)
    assertTrue("\"lastStateResetKey\":\"funKey=4242\"" in json, json)
    assertTrue("\"containedCount\":0" in json, "it must not inflate the caught-crash count: $json")
  }

  @Test
  fun resetClearsTheStateResetLedger() {
    IosReloadHealthRecorder.recordStateReset(key = "funKey=1", atUnixMs = 5L)
    IosReloadHealthRecorder.resetForTest()
    assertEquals(0L, IosReloadHealthRecorder.snapshot().stateResetCount)
    assertNull(IosReloadHealthRecorder.snapshot().lastStateResetKey)
  }
}