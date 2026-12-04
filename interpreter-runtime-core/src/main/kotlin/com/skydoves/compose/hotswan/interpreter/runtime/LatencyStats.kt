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
package com.skydoves.compose.hotswan.interpreter.runtime

import java.util.concurrent.atomic.AtomicLong

/**
 * Per-stage latency histograms for the hot-reload pipeline, the duration counterpart of
 * [DispatchStats]: percentile snapshots that show whether a stage got slower after a change.
 *
 * Stages of the hot-reload critical path:
 *
 *   DETECT       file-watcher edge to "compile requested"
 *   COMPILE      Gradle or literal-only compile
 *   PUSH         bytes confirmed on the wire (IDE to device socket)
 *   INTERPRET    first frame of [Interpreter.dispatch] to the entry point's first method exit
 *   RECOMPOSE    Compose recompose to first committed frame
 *
 * Wrap a stage with [measure], or call [record] with a pre-measured duration in nanoseconds.
 *
 * Each stage keeps a ring buffer of its last 512 samples, allocated once (about 20 KB in total).
 * Each [Histogram] has its own monitor, so recording is safe from any thread; [reset] is loosely
 * synchronized, which is acceptable for diagnostics.
 *
 * [HotSwanV2Server] appends [snapshotJson] as a `latency` block to its `STATS_REQUEST` (`0x13`)
 * reply.
 */
internal object LatencyStats {

  /** Pipeline stages tracked. Order matches the hot-reload critical path. */
  enum class Stage { DETECT, COMPILE, PUSH, INTERPRET, RECOMPOSE }

  /** Per-stage histograms, allocated once at clinit. */
  private val histograms: Map<Stage, Histogram> =
    Stage.entries.associateWith { Histogram() }

  /**
   * Records one duration sample for [stage], typically `System.nanoTime() - t0` around the block.
   */
  @JvmStatic
  fun record(stage: Stage, nanos: Long) {
    histograms.getValue(stage).record(nanos)
  }

  /**
   * Measures [block] under [stage] and returns its result. Records the elapsed time whether [block]
   * returns or throws.
   */
  inline fun <T> measure(stage: Stage, block: () -> T): T {
    val t0 = System.nanoTime()
    try {
      return block()
    } finally {
      record(stage, System.nanoTime() - t0)
    }
  }

  /** Snapshot of one stage (copies and sorts the current window). */
  @JvmStatic
  fun snapshot(stage: Stage): Histogram.Snapshot = histograms.getValue(stage).snapshot()

  /**
   * Hand-rolled JSON snapshot of every stage:
   *
   * ```json
   * {
   *   "stages": {
   *     "detect":    {"countLifetime": 42, "countWindow": 42, "p50Ns": 1234, "p95Ns": …, …},
   *     "compile":   {…},
   *     …
   *   }
   * }
   * ```
   *
   * Hand-rolled like [DispatchStats.snapshot] to avoid a serialization dependency. Every numeric field
   * is a non-negative `Long` in nanoseconds.
   */
  @JvmStatic
  fun snapshotJson(): String {
    val sb = StringBuilder(512)
    sb.append("{\"stages\":{")
    for ((i, stage) in Stage.entries.withIndex()) {
      if (i > 0) sb.append(',')
      sb.append('"').append(stage.name.lowercase()).append("\":")
      histograms.getValue(stage).snapshot().appendJson(sb)
    }
    sb.append("}}")
    return sb.toString()
  }

  /** Clears every stage's samples (the IDE's "Reset" action and tests). */
  @JvmStatic
  fun reset() {
    histograms.values.forEach { it.reset() }
  }

  /**
   * Bounded-window duration histogram: a ring buffer of [capacity] samples. The lifetime count keeps
   * the total ever recorded, so "no data" is distinguishable from "the ring rolled over".
   */
  internal class Histogram(private val capacity: Int = DEFAULT_CAPACITY) {
    private val samples = LongArray(capacity)
    private var nextIdx: Int = 0
    private val countLifetime: AtomicLong = AtomicLong(0L)
    private var minLifetime: Long = Long.MAX_VALUE
    private var maxLifetime: Long = Long.MIN_VALUE
    private val lock = Any()

    fun record(nanos: Long) {
      synchronized(lock) {
        samples[nextIdx] = nanos
        nextIdx = (nextIdx + 1) % capacity
        countLifetime.incrementAndGet()
        if (nanos < minLifetime) minLifetime = nanos
        if (nanos > maxLifetime) maxLifetime = nanos
      }
    }

    fun snapshot(): Snapshot {
      synchronized(lock) {
        val lifetime = countLifetime.get()
        val windowCount = minOf(lifetime, capacity.toLong()).toInt()
        if (windowCount == 0) return Snapshot.EMPTY
        // Copy the live part of the ring and sort it for percentiles.
        val sorted = LongArray(windowCount)
        // Chronological order does not matter for percentiles, only the distribution.
        System.arraycopy(samples, 0, sorted, 0, windowCount)
        sorted.sort()
        return Snapshot(
          countLifetime = lifetime,
          countWindow = windowCount,
          minNs = sorted[0],
          maxNs = sorted[windowCount - 1],
          p50Ns = sorted[windowCount / 2],
          p95Ns = sorted[((windowCount * 95L) / 100L).toInt().coerceAtMost(windowCount - 1)],
          p99Ns = sorted[((windowCount * 99L) / 100L).toInt().coerceAtMost(windowCount - 1)],
          sumNs = sorted.sum(),
          minLifetimeNs = minLifetime,
          maxLifetimeNs = maxLifetime,
        )
      }
    }

    fun reset() {
      synchronized(lock) {
        countLifetime.set(0L)
        nextIdx = 0
        minLifetime = Long.MAX_VALUE
        maxLifetime = Long.MIN_VALUE
        // `samples` is not zeroed: the window count is 0, so stale slots are never read.
      }
    }

    data class Snapshot(
      /** Total samples ever recorded (rolls past [countWindow]). */
      val countLifetime: Long,
      /** Sample count currently in the window (capped at capacity). */
      val countWindow: Int,
      val minNs: Long,
      val maxNs: Long,
      val p50Ns: Long,
      val p95Ns: Long,
      val p99Ns: Long,
      val sumNs: Long,
      /** Smallest value ever observed (lifetime, not window). */
      val minLifetimeNs: Long,
      /** Largest value ever observed (lifetime, not window). */
      val maxLifetimeNs: Long,
    ) {
      fun appendJson(sb: StringBuilder) {
        sb.append("{\"countLifetime\":").append(countLifetime)
          .append(",\"countWindow\":").append(countWindow)
          .append(",\"minNs\":").append(if (countWindow == 0) 0 else minNs)
          .append(",\"maxNs\":").append(if (countWindow == 0) 0 else maxNs)
          .append(",\"p50Ns\":").append(if (countWindow == 0) 0 else p50Ns)
          .append(",\"p95Ns\":").append(if (countWindow == 0) 0 else p95Ns)
          .append(",\"p99Ns\":").append(if (countWindow == 0) 0 else p99Ns)
          .append(",\"sumNs\":").append(if (countWindow == 0) 0 else sumNs)
          .append('}')
      }

      companion object {
        val EMPTY = Snapshot(
          countLifetime = 0L,
          countWindow = 0,
          minNs = 0L,
          maxNs = 0L,
          p50Ns = 0L,
          p95Ns = 0L,
          p99Ns = 0L,
          sumNs = 0L,
          minLifetimeNs = Long.MAX_VALUE,
          maxLifetimeNs = Long.MIN_VALUE,
        )
      }
    }

    internal companion object {
      const val DEFAULT_CAPACITY: Int = 512
    }
  }
}
