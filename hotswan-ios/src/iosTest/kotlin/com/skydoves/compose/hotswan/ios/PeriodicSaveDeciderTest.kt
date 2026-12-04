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
package com.skydoves.compose.hotswan.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The periodic save's five latches.
 *
 * `HotSwanReloadableRoot`'s loop is the sole writer of `hotswan_state.bin` (the "one writer rule"), and
 * [PeriodicSaveDecider] holds its five decisions so they can be tested without a device.
 *
 * Four of the five fail toward log spam. One, the write dedup, can silently stop saving the user's state,
 * and that asymmetry is what the split between `onTick` and `commitWrite` encodes.
 */
class PeriodicSaveDeciderTest {

  private fun drift(scope: String, orphan: String, replacement: String) =
    HotSwanStateDiagnostics.DriftPair(
      scope = scope,
      orphanKey = orphan,
      replacementKey = replacement,
      // Irrelevant to the latches under test: the decider keys identity on scope|orphan|replacement only.
      // Pinned true so a future field added to DriftPair cannot silently change what these tests assert.
      valueUnchanged = true,
    )

  private fun tick(
    d: PeriodicSaveDecider,
    keyCount: Int = 1,
    encoded: ByteArray? = byteArrayOf(1),
    oversizedNote: String? = null,
    drift: List<HotSwanStateDiagnostics.DriftPair> = emptyList(),
    dropKindCount: Int = 0,
  ) = d.onTick(keyCount, encoded, oversizedNote, drift, dropKindCount)

  // ── the write dedup: the one latch whose failure loses data ──────────────────────────────────────────

  @Test
  fun theFirstTickWithStateWrites() {
    val d = PeriodicSaveDecider()
    assertNotNull(tick(d).bytesToWrite, "the first encoding must always be written")
  }

  @Test
  fun anUnchangedEncodingIsNotRewritten() {
    // The loop encodes every tick (that is how it detects change), so without this a normal session does
    // ~3 disk writes per second forever.
    val d = PeriodicSaveDecider()
    val bytes = byteArrayOf(1, 2, 3)
    d.commitWrite(tick(d, encoded = bytes).bytesToWrite!!)
    assertNull(tick(d, encoded = byteArrayOf(1, 2, 3)).bytesToWrite, "identical bytes must not be rewritten")
  }

  @Test
  fun aChangedEncodingIsWritten() {
    val d = PeriodicSaveDecider()
    d.commitWrite(tick(d, encoded = byteArrayOf(1)).bytesToWrite!!)
    assertNotNull(tick(d, encoded = byteArrayOf(2)).bytesToWrite, "changed state must reach disk")
  }

  /**
   * The data-loss case, and the reason `commitWrite` is separate from `onTick`. If the dedup latched on
   * attempt, one failed write would make every later tick see "unchanged" and the user's state would silently
   * stop being saved for the rest of the session, with the loop still logging happily.
   */
  @Test
  fun aFAILEDWriteDoesNotAdvanceTheLatch() {
    val d = PeriodicSaveDecider()
    val bytes = byteArrayOf(9, 9)
    assertNotNull(tick(d, encoded = bytes).bytesToWrite)
    // Caller does not call commitWrite: writeBytesToFile returned false.
    assertNotNull(
      tick(d, encoded = byteArrayOf(9, 9)).bytesToWrite,
      "after a failed write the SAME bytes must be retried, not treated as already on disk",
    )
  }

  @Test
  fun nothingSavedMeansNoWrite() {
    val d = PeriodicSaveDecider()
    assertNull(tick(d, keyCount = 0, encoded = null).bytesToWrite)
  }

  @Test
  fun anEmptyTickDoesNotDisturbTheDedupLatch() {
    // A tick with nothing saved must not be mistaken for "the file now matches nothing", or the next real
    // encoding could be judged unchanged.
    val d = PeriodicSaveDecider()
    d.commitWrite(tick(d, encoded = byteArrayOf(5)).bytesToWrite!!)
    tick(d, keyCount = 0, encoded = null)
    assertNull(
      tick(d, encoded = byteArrayOf(5)).bytesToWrite,
      "the committed bytes are still the committed bytes after an empty tick",
    )
  }

  // ── the key-count log ────────────────────────────────────────────────────────────────────────────────

  @Test
  fun theKeyCountLineIsEmittedOnChangeOnly() {
    val d = PeriodicSaveDecider()
    assertTrue(tick(d, keyCount = 2).logKeyCountLine, "the first tick establishes the count, so it logs")
    assertFalse(tick(d, keyCount = 2).logKeyCountLine, "an unchanged count must not re-log")
    assertTrue(tick(d, keyCount = 3).logKeyCountLine)
    assertFalse(tick(d, keyCount = 3).logKeyCountLine)
  }

  @Test
  fun aZeroKeyFirstTickStillLogs() {
    // The latch starts at -1 precisely so "0 keys" is reportable. Starting at 0 would hide the common
    // "nothing is being saved at all" case, which is exactly what a user debugging lost state needs to see.
    assertTrue(tick(PeriodicSaveDecider(), keyCount = 0, encoded = null).logKeyCountLine)
  }

  // ── the drop-kind report ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun theDropSummaryIsReportedOnlyWhenTheKindCountGROWS() {
    // Deliberately a count, not the rendered summary string: that string embeds a per-encode tally which
    // grows every tick, so comparing strings would re-log ~3x/s forever.
    val d = PeriodicSaveDecider()
    assertFalse(tick(d, dropKindCount = 0).dropSummaryLine, "no drops, no line")
    assertTrue(tick(d, dropKindCount = 1).dropSummaryLine)
    assertFalse(tick(d, dropKindCount = 1).dropSummaryLine, "the same count must not re-log")
    assertTrue(tick(d, dropKindCount = 2).dropSummaryLine)
  }

  // ── the oversize tripwire ────────────────────────────────────────────────────────────────────────────

  @Test
  fun theOversizeTripwireIsOneShotPerWorld() {
    // The save loop runs ~3x/s, which is why every periodic diagnostic latches.
    val d = PeriodicSaveDecider()
    assertEquals("too big", tick(d, encoded = byteArrayOf(1), oversizedNote = "too big").oversizedNote)
    assertNull(
      tick(d, encoded = byteArrayOf(2), oversizedNote = "too big").oversizedNote,
      "the tripwire must fire once, not once per tick",
    )
  }

  @Test
  fun theTripwireIsNotConsumedByATickWithNothingSaved() {
    // With nothing saved there is no file size to be alarmed about, and such a tick must not burn the
    // one-shot, or a genuinely oversized file later would never be reported.
    val d = PeriodicSaveDecider()
    assertNull(tick(d, keyCount = 0, encoded = null, oversizedNote = "too big").oversizedNote)
    assertEquals(
      "too big",
      tick(d, encoded = byteArrayOf(1), oversizedNote = "too big").oversizedNote,
      "the one-shot must still be available for the first REAL encoding",
    )
  }

  // ── the drift report ─────────────────────────────────────────────────────────────────────────────────

  @Test
  fun driftIsReportedIncrementallyNotOnceOverall() {
    // A screen the user has not visited cannot have drifted keys yet, so its orphan only becomes observable
    // when that destination is first composed. A one-shot latch would hide every later screen's drift.
    val d = PeriodicSaveDecider()
    val a = drift("Home", "o1", "r1")
    val b = drift("Detail", "o2", "r2")

    assertEquals(listOf(a), tick(d, drift = listOf(a)).freshDrift)
    assertEquals(emptyList(), tick(d, drift = listOf(a)).freshDrift, "an already-reported pair must not repeat")
    assertEquals(
      listOf(b),
      tick(d, drift = listOf(a, b)).freshDrift,
      "a NEW pair must be reported even though an old one is present in the same tick",
    )
  }

  @Test
  fun driftPairsAreDistinguishedByAllThREEParts() {
    // The identity is "scope|orphan|replacement". Keying on the orphan alone would swallow a genuinely
    // different drift that happens to share it.
    val d = PeriodicSaveDecider()
    assertEquals(1, tick(d, drift = listOf(drift("S", "o", "r1"))).freshDrift.size)
    assertEquals(
      1,
      tick(d, drift = listOf(drift("S", "o", "r2"))).freshDrift.size,
      "same scope and orphan but a different replacement is a different drift",
    )
    assertEquals(
      1,
      tick(d, drift = listOf(drift("OTHER", "o", "r1"))).freshDrift.size,
      "same orphan and replacement in a different scope is a different drift",
    )
  }

  // ── the latches are independent ──────────────────────────────────────────────────────────────────────

  @Test
  fun oneLatchFiringDoesNotSuppressAnother() {
    // Five sibling decisions in one loop; an extraction that accidentally coupled them would be an easy and
    // invisible mistake.
    val d = PeriodicSaveDecider()
    val plan = tick(
      d,
      keyCount = 4,
      encoded = byteArrayOf(7),
      oversizedNote = "big",
      drift = listOf(drift("S", "o", "r")),
      dropKindCount = 1,
    )
    assertNotNull(plan.bytesToWrite)
    assertTrue(plan.logKeyCountLine)
    assertEquals("big", plan.oversizedNote)
    assertEquals(1, plan.freshDrift.size)
    assertTrue(plan.dropSummaryLine)
  }

  @Test
  fun aQuietSteadyStateProducesAnEntirelyEmptyPlan() {
    // The end state of a normal session: nothing to write, nothing to log. Any latch that leaks here is a
    // per-tick log line ~3x/s for as long as the app runs.
    val d = PeriodicSaveDecider()
    d.commitWrite(tick(d, keyCount = 1, encoded = byteArrayOf(1)).bytesToWrite!!)
    assertEquals(
      PeriodicSaveDecider.Plan(),
      tick(d, keyCount = 1, encoded = byteArrayOf(1)),
      "a steady-state tick must decide to do nothing at all",
    )
  }
}
