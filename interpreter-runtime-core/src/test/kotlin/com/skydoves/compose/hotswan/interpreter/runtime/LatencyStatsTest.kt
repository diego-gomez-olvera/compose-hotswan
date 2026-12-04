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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Contract tests for [LatencyStats] + its inner [LatencyStats.Histogram].
 *
 * Covers:
 *   1. Empty histogram snapshot is the EMPTY sentinel (countWindow=0, no NaN/AIOOBE).
 *   2. Single-sample histogram reports the same value for min/max/p50/p95.
 *   3. Percentile extraction matches expected positions on a known distribution.
 *   4. Ring rollover: capacity+10 records give countLifetime=capacity+10, countWindow=capacity.
 *   5. Lifetime min/max persist across rollover; window min/max drift.
 *   6. [LatencyStats.measure] records elapsed time regardless of throw.
 *   7. [snapshotJson] shape matches the documented JSON contract.
 *   8. [reset] zeroes counts but leaves the slot array intact (no crash on next record).
 */
class LatencyStatsTest {

  @Before fun setUp() { LatencyStats.reset() }

  @After fun tearDown() { LatencyStats.reset() }

  // ─── Empty histogram ───────────────────────────────────────────────────────

  @Test fun `empty histogram snapshot is the EMPTY sentinel`() {
    val snap = LatencyStats.snapshot(LatencyStats.Stage.DETECT)
    assertEquals(0L, snap.countLifetime)
    assertEquals(0, snap.countWindow)
    assertEquals(0L, snap.p50Ns)
    assertEquals(0L, snap.p95Ns)
  }

  // ─── Single sample ────────────────────────────────────────────────────────

  @Test fun `single sample reports same value for all percentiles`() {
    LatencyStats.record(LatencyStats.Stage.COMPILE, 1_000_000L)
    val snap = LatencyStats.snapshot(LatencyStats.Stage.COMPILE)
    assertEquals(1L, snap.countLifetime)
    assertEquals(1, snap.countWindow)
    assertEquals(1_000_000L, snap.minNs)
    assertEquals(1_000_000L, snap.maxNs)
    assertEquals(1_000_000L, snap.p50Ns)
    assertEquals(1_000_000L, snap.p95Ns)
    assertEquals(1_000_000L, snap.p99Ns)
    assertEquals(1_000_000L, snap.sumNs)
  }

  // ─── Distribution: 100 samples 0..99 ─────────────────────────────────────

  @Test fun `percentiles on linear 0_to_99 distribution`() {
    for (i in 0 until 100) LatencyStats.record(LatencyStats.Stage.INTERPRET, i.toLong())
    val snap = LatencyStats.snapshot(LatencyStats.Stage.INTERPRET)
    assertEquals(100L, snap.countLifetime)
    assertEquals(100, snap.countWindow)
    assertEquals(0L, snap.minNs)
    assertEquals(99L, snap.maxNs)
    // After sort: samples[0..99] = 0..99. p50 = samples[50] = 50.
    assertEquals(50L, snap.p50Ns)
    // p95: index = (100 * 95) / 100 = 95 → samples[95] = 95.
    assertEquals(95L, snap.p95Ns)
    // p99: index = 99 → samples[99] = 99.
    assertEquals(99L, snap.p99Ns)
    assertEquals((0..99L).sum(), snap.sumNs)
  }

  // ─── Ring buffer rollover ────────────────────────────────────────────────

  @Test fun `ring buffer rolls over after capacity samples`() {
    val histogram = LatencyStats.Histogram(capacity = 8)
    // Record 8 + 4 = 12 samples; ring should retain only the last 8.
    for (i in 0 until 12) histogram.record(i.toLong() * 10L)
    val snap = histogram.snapshot()
    assertEquals(12L, snap.countLifetime)
    assertEquals(8, snap.countWindow)
    // Last 8 samples were values 40..110 (i=4..11 → 40, 50, …, 110).
    assertEquals(40L, snap.minNs)
    assertEquals(110L, snap.maxNs)
    // Lifetime min/max persist:
    assertEquals(0L, snap.minLifetimeNs)
    assertEquals(110L, snap.maxLifetimeNs)
  }

  // ─── measure() captures elapsed time ─────────────────────────────────────

  @Test fun `measure records elapsed time on normal return`() {
    val pre = LatencyStats.snapshot(LatencyStats.Stage.PUSH).countLifetime
    LatencyStats.measure(LatencyStats.Stage.PUSH) { Thread.sleep(5) }
    val post = LatencyStats.snapshot(LatencyStats.Stage.PUSH)
    assertEquals(pre + 1, post.countLifetime)
    // 5ms sleep; allow generous noise and just confirm > 1ms.
    assertTrue("measured duration should be > 1ms, got ${post.maxNs} ns", post.maxNs > 1_000_000L)
  }

  @Test fun `measure records elapsed time even when block throws`() {
    val pre = LatencyStats.snapshot(LatencyStats.Stage.RECOMPOSE).countLifetime
    val ex = runCatching {
      LatencyStats.measure(LatencyStats.Stage.RECOMPOSE) {
        Thread.sleep(2)
        @Suppress("UNREACHABLE_CODE")
        throw RuntimeException("test")
      }
    }.exceptionOrNull()
    assertTrue("expected propagation, got $ex", ex is RuntimeException && ex.message == "test")
    val post = LatencyStats.snapshot(LatencyStats.Stage.RECOMPOSE)
    assertEquals(pre + 1, post.countLifetime)
  }

  // ─── JSON shape ───────────────────────────────────────────────────────────

  @Test fun `snapshotJson includes every stage`() {
    LatencyStats.record(LatencyStats.Stage.DETECT, 100L)
    LatencyStats.record(LatencyStats.Stage.COMPILE, 200L)
    val json = LatencyStats.snapshotJson()
    assertTrue("should include stages key, got: $json", json.contains("\"stages\""))
    for (stage in LatencyStats.Stage.entries) {
      val key = "\"${stage.name.lowercase()}\""
      assertTrue("missing stage $key in: $json", json.contains(key))
    }
    // Format spot-check: detect should report countLifetime=1 with p50=100.
    assertTrue("detect should show countLifetime:1, got: $json", json.contains("\"detect\":{\"countLifetime\":1"))
    assertTrue("detect p50 should be 100, got: $json", json.contains("\"p50Ns\":100"))
  }

  @Test fun `empty snapshotJson has zero counts everywhere`() {
    val json = LatencyStats.snapshotJson()
    assertTrue("should have countLifetime:0 for empty, got: $json", json.contains("\"countLifetime\":0"))
    // No NaN, no negative: sanity on zero-state.
    assertTrue(!json.contains("NaN"))
    assertTrue(!json.contains("-1"))
  }

  // ─── Reset ────────────────────────────────────────────────────────────────

  @Test fun `reset zeroes counts and allows fresh recording`() {
    LatencyStats.record(LatencyStats.Stage.DETECT, 100L)
    LatencyStats.record(LatencyStats.Stage.DETECT, 200L)
    LatencyStats.reset()
    val afterReset = LatencyStats.snapshot(LatencyStats.Stage.DETECT)
    assertEquals(0L, afterReset.countLifetime)
    assertEquals(0, afterReset.countWindow)

    LatencyStats.record(LatencyStats.Stage.DETECT, 300L)
    val afterRecord = LatencyStats.snapshot(LatencyStats.Stage.DETECT)
    assertEquals(1L, afterRecord.countLifetime)
    assertEquals(300L, afterRecord.p50Ns)
  }
}
