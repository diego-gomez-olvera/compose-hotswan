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
package com.skydoves.compose.hotswan.stats

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Polls the device's dispatch counter via [StatsClient.pollStats] and fans out the resulting
 * [StatsSnapshot]s, plus a derived rate per second, to registered listeners.
 *
 * The first poll runs immediately on [start]; later polls are scheduled with [delay] every
 * [POLL_INTERVAL_MS], so [stop] cancels promptly without a separate flag.
 *
 * Created lazily by [com.skydoves.compose.hotswan.HotSwanService]; started while HotSwan is watching and the
 * app is running; stopped on disconnect or service disposal. [start] and [stop] are idempotent.
 *
 * The poll loop runs on [Dispatchers.IO] (the socket dial blocks); listeners are called on the same context
 * and must hop to the EDT for any UI mutation.
 */
class StatsPoller(
  private val portProvider: () -> Int,
) {

  /** Listener entry point. [rateHz] is the unsmoothed derivative of `total` between consecutive polls, in
   *  dispatches per second. */
  fun interface Listener {
    fun onStatsUpdate(snapshot: StatsSnapshot, rateHz: Double)
  }

  private val listeners = CopyOnWriteArrayList<Listener>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var pollJob: Job? = null

  /** Previous-sample state for the derivative. `null` means first sample: emit rate 0. */
  @Volatile private var prevTotal: Long? = null
  @Volatile private var prevAtMs: Long = 0L

  fun addListener(listener: Listener) { listeners += listener }
  fun removeListener(listener: Listener) { listeners -= listener }

  /**
   * Start polling. Idempotent: a second call while a poll job is active is a no-op. Polls every
   * [POLL_INTERVAL_MS] until [stop] is called or the scope is cancelled.
   */
  fun start() {
    if (pollJob?.isActive == true) return
    pollJob = scope.launch {
      while (isActive) {
        val snapshot = withContext(Dispatchers.IO) {
          runCatching { StatsClient.pollStats(portProvider()) }.getOrNull()
        }
        if (snapshot != null) {
          val rateHz = computeRate(snapshot)
          // CopyOnWriteArrayList iteration is safe under concurrent modification.
          for (l in listeners) {
            runCatching { l.onStatsUpdate(snapshot, rateHz) }
          }
        }
        delay(POLL_INTERVAL_MS)
      }
    }
  }

  /** Stop polling. Safe from any thread; idempotent. Resets the derivative state so a later [start] does
   *  not emit a huge rate against a stale `prevTotal`. */
  fun stop() {
    pollJob?.cancel()
    pollJob = null
    prevTotal = null
    prevAtMs = 0L
  }

  /** Cancel the polling scope entirely; call from `HotSwanService.dispose()`. */
  fun dispose() {
    stop()
    scope.cancel()
  }

  /**
   * Dispatches per second between consecutive samples. Returns 0.0 on the first sample, when dt ≤ 0
   * (clock skew, same-millisecond polls), or when the delta is negative (the counters were reset). No
   * smoothing: the 2 s poll interval already smooths short bursts.
   */
  private fun computeRate(snapshot: StatsSnapshot): Double {
    val prev = prevTotal
    val now = snapshot.receivedAtMs
    val rate = if (prev == null) {
      0.0
    } else {
      val delta = snapshot.total - prev
      val dt = now - prevAtMs
      if (dt <= 0 || delta < 0) 0.0 else delta * 1000.0 / dt
    }
    prevTotal = snapshot.total
    prevAtMs = now
    return rate
  }

  companion object {
    private const val POLL_INTERVAL_MS: Long = 2_000L
  }
}
