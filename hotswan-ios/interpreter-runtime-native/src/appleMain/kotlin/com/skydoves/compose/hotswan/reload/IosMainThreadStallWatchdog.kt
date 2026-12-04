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
@file:OptIn(ExperimentalForeignApi::class, ObsoleteWorkersApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.Volatile
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.time.TimeSource
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSLog
import platform.Foundation.timeIntervalSince1970
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.usleep

/**
 * Apple glue of the main-thread hang watchdog: a background [Worker] that posts probes to the main dispatch
 * queue and asks [MainThreadStallDetector] what their latency means. Report only: a spinning Kotlin/Native
 * main thread cannot be interrupted, so nothing is killed or signalled.
 *
 * It installs no POSIX signal handler and no `NSSetUncaughtExceptionHandler`: both are process-global slots
 * that crash reporters already use, a signal handler cannot safely call back into Kotlin, and neither would
 * catch an infinite loop anyway.
 *
 * Started and stopped by `HotSwanReloadServer` (not by [HotSwanIosSocketServer], which tests construct without
 * a main run loop). A stopped watchdog cannot be restarted; the server creates a new one.
 */
class IosMainThreadStallWatchdog(
  pollMs: Long = DEFAULT_POLL_MS,
  deadlineMs: Long = MainThreadStallDetector.DEFAULT_STALL_DEADLINE_MS,
) {

  /** At least 1 ms, so the loop never busy-spins. */
  private val pollMs: Long = pollMs.coerceAtLeast(MIN_POLL_MS)

  /** The monotonic origin, held per instance because both the worker and the main thread read it. */
  private val started = TimeSource.Monotonic.markNow()

  private val detector = MainThreadStallDetector(
    nowMs = { started.elapsedNow().inWholeMilliseconds },
    deadlineMs = deadlineMs,
    pollIntervalMs = this.pollMs,
  )

  @Volatile
  private var running: Boolean = false

  @Volatile
  private var stopped: Boolean = false

  private var worker: Worker? = null

  /** Arms the watchdog on its own background worker. Idempotent; a no-op once [stop] has been called. */
  fun start() {
    if (running || stopped) return
    running = true
    val w = Worker.start(name = "HotSwanMainThreadStallWatchdog")
    worker = w
    w.executeAfter(0L) { loop() }
    NSLog("$TAG IosMainThreadStallWatchdog armed (report-only main-queue stall detection)")
  }

  /** Stops probing for good. Idempotent; the loop exits within one park chunk. */
  fun stop() {
    if (!running && worker == null) return
    running = false
    stopped = true
    worker?.requestTermination(processScheduledJobs = false)
    worker = null
  }

  /**
   * Posts a probe (only when none is outstanding), sleeps, and polls the detector. The probe uses
   * `dispatch_async`, since a synchronous hop onto a wedged queue would block this worker too. Each iteration
   * is wrapped so a watchdog failure is never reported to the crash backstop as a contained crash.
   */
  private fun loop() {
    while (running) {
      try {
        iterate()
      } catch (_: Throwable) {
        // Must not reach the unhandled-exception hook (see the KDoc).
      }
    }
  }

  private fun iterate() {
    if (detector.armProbe()) {
      dispatch_async(dispatch_get_main_queue()) {
        // Runs on the main thread when the queue drains; only a reported episode logs. Wrapped, because a
        // throw here would be fatal to the app.
        try {
          detector.onProbeRan()?.let { NSLog("$TAG ${it.note}") }
        } catch (_: Throwable) {
          // A diagnostic must never take down the app.
        }
      }
    }
    park(pollMs)
    // A `stop()` during the park must not write one more episode into the shared ledger.
    if (!running) return
    val report = detector.poll() ?: return
    NSLog("$TAG ${report.note}")
    // Recorded in the `0x1D` health ledger under its own counter (a stall is not a containment); no host
    // renders it yet, so the NSLog line is what the user sees.
    IosReloadHealthRecorder.recordMainThreadStall(
      stalledForMs = report.stalledForMs,
      atUnixMs = (NSDate().timeIntervalSince1970 * 1000.0).toLong(),
      reloadGeneration = report.reloadGeneration,
      deadlineMs = report.deadlineMs,
    )
  }

  /** Parks for [ms] in chunks (POSIX `usleep` is undefined at 1 s and above), checking [running] between them. */
  private fun park(ms: Long) {
    var remaining = ms
    while (remaining > 0L && running) {
      val chunk = if (remaining > MAX_PARK_CHUNK_MS) MAX_PARK_CHUNK_MS else remaining
      usleep((chunk * 1_000L).toUInt())
      remaining -= chunk
    }
  }

  private companion object {
    const val TAG: String = "HOTSWAN"

    /** How often the queue is probed; also bounds how late a report can be. */
    const val DEFAULT_POLL_MS: Long = MainThreadStallDetector.DEFAULT_POLL_INTERVAL_MS

    /** Floor for the poll interval. */
    const val MIN_POLL_MS: Long = 1L

    /** Longest single `usleep`; see [park]. */
    const val MAX_PARK_CHUNK_MS: Long = 200L
  }
}
