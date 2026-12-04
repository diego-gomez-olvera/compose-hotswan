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
@file:OptIn(ExperimentalAtomicApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * One reported main-thread stall: what [MainThreadStallDetector] measured, never a cause (nothing here can
 * see what runs on the stalled thread).
 *
 * @property stalledForMs how long the probe had waited when the deadline was crossed (a lower bound).
 * @property deadlineMs the deadline it crossed.
 * @property pollIntervalMs how often the watchdog polls: the resolution of [msSinceReloadObserved].
 * @property reloadGeneration the reload generation observed changing before the stall, or null if none.
 * @property msSinceReloadObserved how long before the probe this watchdog first saw [reloadGeneration];
 *   null exactly when [reloadGeneration] is.
 */
class MainThreadStallReport(
  val stalledForMs: Long,
  val deadlineMs: Long,
  val pollIntervalMs: Long,
  val reloadGeneration: Long?,
  val msSinceReloadObserved: Long?,
) {
  /** The line to log; see [MainThreadStallDetector.stallNote]. */
  val note: String
    get() = MainThreadStallDetector.stallNote(
      stalledForMs = stalledForMs,
      deadlineMs = deadlineMs,
      pollIntervalMs = pollIntervalMs,
      reloadGeneration = reloadGeneration,
      msSinceReloadObserved = msSinceReloadObserved,
    )
}

/** A reported stall ended: the main queue drained again after [stalledForMs]. Only for reported episodes. */
class MainThreadStallRecovery(val stalledForMs: Long) {
  /** The line to log; see [MainThreadStallDetector.recoveryNote]. */
  val note: String get() = MainThreadStallDetector.recoveryNote(stalledForMs)
}

/**
 * Decision half of the iOS main-thread hang watchdog: pure, clock-injected and report-only.
 *
 * A runaway loop in a reloaded body never throws, so exception handling never sees it. This turns the
 * freeze into a timed, logged observation; it cannot stop the loop (a Kotlin/Native thread cannot be
 * interrupted) and never touches the process. [IosMainThreadStallWatchdog] posts probes to the main queue
 * and asks this class what their latency means.
 *
 * Each probe carries an episode id, and reporting and recovery compare ids rather than a clearable flag,
 * so one freeze yields exactly one report, a later freeze is still reported, and a recovery always belongs
 * to the reported probe.
 *
 * [armProbe] and [poll] run on the watchdog worker, [onProbeRan] on the main queue; the shared probe is a
 * single [AtomicReference].
 *
 * @param nowMs a monotonic millisecond clock (tests step it by hand).
 * @param deadlineMs how long the main queue may go undrained before an episode is reported.
 * @param pollIntervalMs how often [poll] is called; also used to detect a whole-process freeze.
 * @param reloadGeneration reads the applied-reload counter.
 */
class MainThreadStallDetector(
  private val nowMs: () -> Long,
  private val deadlineMs: Long = DEFAULT_STALL_DEADLINE_MS,
  private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
  private val reloadGeneration: () -> Long = { IosReloadHealthRecorder.currentReloadGeneration() },
) {

  /** One posted probe: its episode id and post time. */
  private class Probe(val episodeId: Long, val postedAtMs: Long)

  /** The probe currently posted to the main queue, or null while none is outstanding. */
  private val outstanding = AtomicReference<Probe?>(null)

  /** Episode id source; every armed probe gets its own. */
  private val episodeIds = AtomicLong(0L)

  /** The episode already reported ([NO_EPISODE] = none); written only by [poll]. */
  private val reportedEpisode = AtomicLong(NO_EPISODE)

  /** [nowMs] at the previous [poll], or [NO_TIME] before the first one. */
  private val lastPollAtMs = AtomicLong(NO_TIME)

  /** The newest reload generation this watchdog has seen, or [UNOBSERVED] before its first poll. */
  private val seenGeneration = AtomicLong(UNOBSERVED)

  /** [nowMs] when [seenGeneration] last changed, or [NO_TIME] while no change has been observed. */
  private val generationSeenAtMs = AtomicLong(NO_TIME)

  /**
   * Whether to post a probe now: only when none is outstanding, so a wedged queue does not accumulate probes.
   * Opens a new episode.
   */
  fun armProbe(): Boolean {
    if (outstanding.load() != null) return false
    return outstanding.compareAndSet(null, Probe(episodeIds.incrementAndFetch(), nowMs()))
  }

  /**
   * The probe ran, so the queue is draining again (called on the main thread). Returns a recovery only for
   * the reported episode; ordinary probes return null.
   */
  fun onProbeRan(): MainThreadStallRecovery? {
    val probe = outstanding.exchange(null) ?: return null // a stray or duplicated drain
    if (reportedEpisode.load() != probe.episodeId) return null
    return MainThreadStallRecovery(stalledForMs = nowMs() - probe.postedAtMs)
  }

  /**
   * Returns the episode's report the first time an outstanding probe has waited at least [deadlineMs], else
   * null. If this worker itself lost the time (a debugger pause or app suspension freezes the whole
   * process), the episode is re-based and nothing is reported; a real main-thread wedge does not affect the
   * worker's own cadence.
   */
  fun poll(): MainThreadStallReport? {
    val now = nowMs()
    val previousPoll = lastPollAtMs.exchange(now)
    observeReloadGeneration(now)
    val probe = outstanding.load() ?: return null // the queue drained the probe: nothing is stalled
    if (previousPoll != NO_TIME && now - previousPoll > maxPollGapMs()) {
      // The worker lost that time too: a whole-process freeze. Re-base the episode and stay quiet.
      outstanding.compareAndSet(probe, Probe(probe.episodeId, now))
      return null
    }
    val stalledFor = now - probe.postedAtMs
    if (stalledFor < deadlineMs) return null // inside the deadline: ordinary scheduling latency
    if (reportedEpisode.load() == probe.episodeId) return null // one line per episode, never a flood
    reportedEpisode.store(probe.episodeId)
    val genAt = generationSeenAtMs.load()
    val observedReload = genAt != NO_TIME
    return MainThreadStallReport(
      stalledForMs = stalledFor,
      deadlineMs = deadlineMs,
      pollIntervalMs = pollIntervalMs,
      reloadGeneration = if (observedReload) seenGeneration.load() else null,
      msSinceReloadObserved = if (observedReload) (probe.postedAtMs - genAt).coerceAtLeast(0L) else null,
    )
  }

  /** A gap between polls above four intervals means the worker lost time, not the main queue. */
  private fun maxPollGapMs(): Long = pollIntervalMs * PROCESS_FREEZE_POLL_GAP_FACTOR

  /**
   * Tracks when the reload generation changes. The first observation records no time, since when that
   * generation was reached is unknown; a throwing read is ignored.
   */
  private fun observeReloadGeneration(now: Long) {
    val generation = try {
      reloadGeneration()
    } catch (_: Throwable) {
      return
    }
    val previous = seenGeneration.exchange(generation)
    if (previous == generation || previous == UNOBSERVED) return
    generationSeenAtMs.store(now)
  }

  companion object {

    /** How long the main queue may go undrained before an episode is reported; far beyond ordinary jank. */
    const val DEFAULT_STALL_DEADLINE_MS: Long = 5_000L

    /** The default the Apple glue uses; see [MainThreadStallReport.pollIntervalMs]. */
    const val DEFAULT_POLL_INTERVAL_MS: Long = 500L

    /** Multiple of the poll interval above which a gap means the whole process was frozen. See [poll]. */
    const val PROCESS_FREEZE_POLL_GAP_FACTOR: Long = 4L

    /** "No episode has been reported"; episode ids start at 1. */
    private const val NO_EPISODE: Long = 0L

    /** "Never happened" for a monotonic reading (real readings are >= 0). */
    private const val NO_TIME: Long = Long.MIN_VALUE

    /** "This watchdog has not polled the generation yet"; distinct from generation 0. */
    private const val UNOBSERVED: Long = -1L

    /**
     * The log line for a stall. It reports the measurement and never blames the reload: a runaway body, a
     * blocking call and a deadlock look the same from here. Advice to revert an edit appears only when a
     * reload was observed, and the line states that nothing was contained or killed. Unit-tested.
     */
    fun stallNote(
      stalledForMs: Long,
      deadlineMs: Long,
      pollIntervalMs: Long,
      reloadGeneration: Long?,
      msSinceReloadObserved: Long?,
    ): String = "IosMainThreadStallWatchdog OBSERVED the main dispatch queue not draining for at least " +
      "${stalledForMs}ms (deadline ${deadlineMs}ms): a probe posted to the main queue has still not run, " +
      "so the screen cannot repaint and a reload push cannot be applied (its install hops onto that same " +
      "queue) until it does. NOTHING WAS CONTAINED and nothing was killed — a Kotlin/Native main thread " +
      "cannot be interrupted (no thread-interrupt API, and a tight loop may never reach a GC safepoint), " +
      "so this watchdog only REPORTS and the app is left exactly as it is. ATTRIBUTION IS NOT " +
      "ESTABLISHED: it measures the QUEUE and never inspects what is running on it, so your own long " +
      "computation, a blocking call or a deadlock wedges it exactly as a runaway interpreted body would. " +
      "What this line does RULE OUT is a whole-process pause — a debugger stopped at a breakpoint, or iOS " +
      "suspending a backgrounded app, freezes this watchdog too, and that case is detected and stays " +
      "silent — so the main thread was wedged while the rest of the process kept running. " +
      reloadCorrelate(reloadGeneration, msSinceReloadObserved, pollIntervalMs)

    /** The evidence clause of [stallNote]; the only place the "revert your edit" advice may appear. */
    private fun reloadCorrelate(
      reloadGeneration: Long?,
      msSinceReloadObserved: Long?,
      pollIntervalMs: Long,
    ): String =
      if (reloadGeneration == null || msSinceReloadObserved == null) {
        "This watchdog has observed no reload generation change since it started, so it has nothing to " +
          "relate the stall to — on this evidence a reload is no likelier a cause than your app's own code."
      } else {
        "Observed alongside it: reload generation=$reloadGeneration was first seen by this watchdog about " +
          "${msSinceReloadObserved}ms before the probe was posted (polled every ${pollIntervalMs}ms, so " +
          "that figure is that coarse) — the sooner, the likelier a reload is involved. If the app does " +
          "not recover, the composable you edited last is the first thing to revert."
      }

    /** The recovery line; like [stallNote], it claims no credit for the recovery. */
    fun recoveryNote(stalledForMs: Long): String =
      "IosMainThreadStallWatchdog OBSERVED the main dispatch queue draining again after ${stalledForMs}ms " +
        "— the stall reported above has ended. Nothing was done to end it; this watchdog only reports."
  }
}
