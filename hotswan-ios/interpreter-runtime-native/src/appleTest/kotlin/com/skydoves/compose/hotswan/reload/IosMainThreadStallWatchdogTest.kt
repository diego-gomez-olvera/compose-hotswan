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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSRunLoop
import platform.Foundation.dateByAddingTimeInterval
import platform.Foundation.runMode
import platform.posix.usleep

/**
 * The Apple glue of the hang watchdog, run for real: a background [kotlin.native.concurrent.Worker], a
 * probe posted with `dispatch_async` to the main dispatch queue, and the health-ledger write.
 *
 * The decision half is covered deterministically in `MainThreadStallDetectorTest` with an injected
 * clock. What that cannot show is that the glue is wired at all: that the worker starts, that the probe
 * is posted to the main queue, that a queue nobody drains looks stalled from the worker, and that a
 * crossed deadline reaches [IosReloadHealthRecorder], i.e. that the freeze becomes something a host can
 * read. No device harness is needed: a Kotlin/Native test binary runs its tests on the main thread
 * without pumping the run loop, so a main queue nobody services is the exact condition the watchdog
 * detects. `usleep` on this thread is a faithful stand-in for a runaway interpreted body; from the
 * queue's point of view they are indistinguishable.
 *
 * Timings are scaled down (20 ms poll / 100 ms deadline against the production 500/5 000) and every wait
 * is bounded by a generous outer budget, so a loaded machine makes this slower, never red.
 */
class IosMainThreadStallWatchdogTest {

  private companion object {
    /** Scaled down from the production 500ms so a test costs milliseconds, not seconds. */
    const val POLL_MS: Long = 20L

    /**
     * Deliberately not a multiple of [POLL_MS]. This worker's polls jitter, so a real measurement can land
     * on the deadline itself, which is legal under the detector's "at least the deadline" contract. That
     * the reported value is measured rather than the threshold echoed back is pinned where the clock is
     * injected: `MainThreadStallDetectorTest`.
     */
    const val DEADLINE_MS: Long = 110L
  }

  @BeforeTest
  fun setUp() {
    IosReloadHealthRecorder.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    IosReloadHealthRecorder.resetForTest()
  }

  /** Park this (main) thread without servicing the run loop; the main queue cannot drain while we do. */
  private fun blockMainThread(ms: Long) = usleep((ms * 1_000L).toUInt())

  /** Service the main run loop briefly, which is what drains blocks posted to the main dispatch queue. */
  private fun pumpMainQueue(seconds: Double) {
    NSRunLoop.mainRunLoop.runMode(NSDefaultRunLoopMode, beforeDate = NSDate().dateByAddingTimeInterval(seconds))
  }

  /**
   * Wait until [condition] holds, blocking the main thread the whole time (so nothing drains the queue),
   * or give up after [budget]. Returns whether it held.
   */
  private fun awaitBlocking(budget: kotlin.time.Duration, condition: () -> Boolean): Boolean {
    val deadline = TimeSource.Monotonic.markNow() + budget
    while (deadline.hasNotPassedNow()) {
      if (condition()) return true
      blockMainThread(10)
    }
    return condition()
  }

  @Test
  fun aMainQueueNobodyDrainsIsReportedIntoTheHealthLedgerExactlyOnce() {
    val watchdog = IosMainThreadStallWatchdog(pollMs = POLL_MS, deadlineMs = DEADLINE_MS)
    watchdog.start()
    try {
      assertTrue(
        awaitBlocking(4.seconds) { IosReloadHealthRecorder.snapshot().mainThreadStallCount > 0L },
        "the worker must post a probe to the main queue, see it not run, and record the episode — this " +
          "is the whole wiring the pure detector test cannot reach",
      )
      val first = IosReloadHealthRecorder.snapshot()
      assertTrue(
        first.lastMainThreadStalledForMs!! >= DEADLINE_MS,
        "at least the deadline, the detector's own contract; a jittered poll can land on it exactly (see " +
          "DEADLINE_MS). Got ${first.lastMainThreadStalledForMs}",
      )
      assertEquals(
        DEADLINE_MS,
        first.lastMainThreadStallDeadlineMs,
        "and the threshold travels with it, so the host never has to mirror the constant",
      )
      assertTrue(first.lastMainThreadStallAtUnixMs!! > 0L, "and it must carry a wall-clock stamp")

      // Keep the queue wedged for another ~15 poll intervals: a flood would show up here as a count that
      // keeps climbing, which is exactly what makes a log useless during a freeze.
      blockMainThread(300)
      assertEquals(
        1L,
        IosReloadHealthRecorder.snapshot().mainThreadStallCount,
        "one episode, one record — the report latch must hold across many polls",
      )
    } finally {
      watchdog.stop()
      pumpMainQueue(0.05) // let the outstanding probe block run so it cannot land in a later test
    }
  }

  /**
   * The recovery half: once the main queue is serviced again the episode ends, and a second freeze is
   * reported rather than swallowed by a latch that never re-armed. This decides whether the watchdog is
   * still useful on the second bad reload of a session.
   */
  @Test
  fun theQueueRecoveringRearmsTheWatchdogForTheNextFreeze() {
    val watchdog = IosMainThreadStallWatchdog(pollMs = POLL_MS, deadlineMs = DEADLINE_MS)
    watchdog.start()
    try {
      assertTrue(
        awaitBlocking(4.seconds) { IosReloadHealthRecorder.snapshot().mainThreadStallCount >= 1L },
        "first episode",
      )
      // The app un-freezes: service the run loop, which drains the probe, so the detector re-arms.
      pumpMainQueue(0.2)
      assertTrue(
        awaitBlocking(4.seconds) { IosReloadHealthRecorder.snapshot().mainThreadStallCount >= 2L },
        "a second freeze after a recovery must be reported again, or the watchdog is a one-shot",
      )
    } finally {
      watchdog.stop()
      pumpMainQueue(0.05)
    }
  }
}
