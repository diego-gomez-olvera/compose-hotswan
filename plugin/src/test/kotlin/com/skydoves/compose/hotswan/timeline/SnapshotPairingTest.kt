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
package com.skydoves.compose.hotswan.timeline

import com.skydoves.compose.hotswan.literalSettleNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The two clocks a before/after pixel delta depends on, and what happens when either cannot be read.**
 *
 * `hotswan_screen_delta` needs a "before" capture, which runs off the reload's critical path: that buys
 * back about a second per save and introduces a race in exchange. This file pins the decisions that keep
 * that trade honest:
 *
 *  - a "before" is only a before if it can be proven to predate the change ([beforeShotDisposition]);
 *  - a `visiblyChanged:false` is only evidence if the composition had settled when the shot was taken
 *    ([classifyAfterAnchor], [afterAnchorCaveat]).
 *
 * These pin the decisions; `ScreencapReadBoundTest` pins the capture's own behaviour with a real child
 * process.
 */
class SnapshotPairingTest {

  // ── the "before" must be provably before ──────────────────────────────────────────────────────

  @Test fun `a shot that finished sampling before the push is a before`() {
    assertEquals(
      BeforeShotReason.NONE,
      beforeShotDisposition(captured = true, sampledByMs = 1_000L, pixelChangeFloorMs = 1_400L),
    )
  }

  @Test fun `THE RACE — a shot still sampling when the reload reached the device is NOT a before`() {
    // The whole reason the capture may run off the critical path. An image taken mid-change diffs as
    // "nothing moved", which is the one wrong answer that talks an agent into reverting a good edit.
    val reason = beforeShotDisposition(
      captured = true,
      sampledByMs = 1_500L,
      pixelChangeFloorMs = 1_400L,
    )
    assertEquals(BeforeShotReason.RACE_LOST, reason)
    assertNotEquals("", reason)
  }

  @Test fun `equal instants resolve in favour of pairing — the floor is itself conservative`() {
    // `pixelChangeFloorMs` is stamped before the push call, so real pixel change is strictly later
    // than it; a tie therefore still orders the sample first.
    assertEquals(
      BeforeShotReason.NONE,
      beforeShotDisposition(captured = true, sampledByMs = 1_400L, pixelChangeFloorMs = 1_400L),
    )
  }

  @Test fun `an UNMEASURED sample instant is refused, not assumed`() {
    // -1 is the capture's "no image signature was seen", i.e. not measured. Treating it as early
    // would be exactly the false green this pairing exists to prevent.
    assertEquals(
      BeforeShotReason.SAMPLE_INSTANT_UNKNOWN,
      beforeShotDisposition(captured = true, sampledByMs = -1L, pixelChangeFloorMs = 9_000L),
    )
  }

  @Test fun `no capture at all is its own named reason, distinct from losing the race`() {
    assertEquals(
      BeforeShotReason.CAPTURE_FAILED,
      beforeShotDisposition(captured = false, sampledByMs = -1L, pixelChangeFloorMs = 9_000L),
    )
    assertNotEquals(BeforeShotReason.CAPTURE_FAILED, BeforeShotReason.RACE_LOST)
  }

  @Test fun `a reload that recorded no push instant cannot order anything`() {
    assertEquals(
      BeforeShotReason.NO_PUSH_INSTANT,
      beforeShotDisposition(captured = true, sampledByMs = 10L, pixelChangeFloorMs = 0L),
    )
  }

  @Test fun `every refusal names a distinct cause and none of them is empty`() {
    val reasons = listOf(
      BeforeShotReason.NO_ADB_DEVICE,
      BeforeShotReason.CAPTURE_FAILED,
      BeforeShotReason.SAMPLE_INSTANT_UNKNOWN,
      BeforeShotReason.RACE_LOST,
      BeforeShotReason.NO_PUSH_INSTANT,
    )
    assertEquals(reasons.size, reasons.toSet().size)
    assertTrue(reasons.none { it.isBlank() })
    // `""` is reserved for "the pair is complete"; a refusal that collapsed to it would silently read
    // as success at every consumer.
    assertTrue(reasons.none { it == BeforeShotReason.NONE })
  }

  @Test fun `the reasons are ASCII — they cross on-disk metadata and an HTTP body`() {
    // Same rule as `HotReloadOutcomeMarkers`' ASCII match anchors: a machine-read string's non-ASCII
    // separator may not survive a charset hop.
    val reasons = listOf(
      BeforeShotReason.NO_ADB_DEVICE,
      BeforeShotReason.CAPTURE_FAILED,
      BeforeShotReason.SAMPLE_INSTANT_UNKNOWN,
      BeforeShotReason.RACE_LOST,
      BeforeShotReason.NO_PUSH_INSTANT,
      AfterAnchor.SETTLED,
      AfterAnchor.NOT_QUIESCENT,
      AfterAnchor.RELOAD_RETURNED,
      afterAnchorCaveat(AfterAnchor.NOT_QUIESCENT),
      afterAnchorCaveat(AfterAnchor.RELOAD_RETURNED),
    )
    for (r in reasons) {
      assertTrue("non-ASCII in: $r", r.all { it.code in 0x20..0x7E })
    }
  }

  // ── the "after" must be anchored to the device's own settle ───────────────────────────────────

  @Test fun `PARITY — a real settle note from the reload path classifies as SETTLED`() {
    // The load-bearing test in this file. The settle signal is produced by `literalSettleNote` and
    // consumed here by matching its prose, because the structured `settled`/`settleMs` fields never
    // leave `HotReloadService`. Feeding the real producer's output through the consumer is what turns
    // a future reword from a silent mis-anchor into a red test.
    assertEquals(
      AfterAnchor.SETTLED,
      classifyAfterAnchor("android: patched 3" + literalSettleNote(settleMs = 119L, recomposerIdle = true)),
    )
  }

  @Test fun `PARITY — a poll-cap note classifies as NOT_QUIESCENT, the weaker claim`() {
    assertEquals(
      AfterAnchor.NOT_QUIESCENT,
      classifyAfterAnchor("android: patched 3" + literalSettleNote(settleMs = 1551L, recomposerIdle = false)),
    )
  }

  @Test fun `PARITY — an unknown settleMs writes no note, so the anchor degrades to RELOAD_RETURNED`() {
    // `-1` is the protocol's "not measured". `literalSettleNote` renders "" for it, and the anchor
    // must follow: claiming a settle nobody reported is the defect, not the absence of one.
    assertEquals("", literalSettleNote(settleMs = -1L, recomposerIdle = true))
    assertEquals(
      AfterAnchor.RELOAD_RETURNED,
      classifyAfterAnchor("android: patched 3" + literalSettleNote(settleMs = -1L, recomposerIdle = true)),
    )
  }

  @Test fun `the full-Gradle path's message carries no settle note, and is not claimed to`() {
    // Its render confirmation happens Gradle-side and reaches the IDE as streamed log text, never as a
    // field on `Result`, so this leg is honestly unanchored rather than optimistically SETTLED.
    assertEquals(
      AfterAnchor.RELOAD_RETURNED,
      classifyAfterAnchor("hotReload: applied — reloadedCount=148"),
    )
  }

  @Test fun `a message carrying BOTH tokens reads as the weaker one`() {
    val both = "leg-a" + literalSettleNote(200L, true) + "; leg-b" + literalSettleNote(1551L, false)
    assertEquals(AfterAnchor.NOT_QUIESCENT, classifyAfterAnchor(both))
  }

  @Test fun `only the two weak anchors get a caveat, and it never claims the edit is dead`() {
    val weak = afterAnchorCaveat(AfterAnchor.NOT_QUIESCENT)
    val unanchored = afterAnchorCaveat(AfterAnchor.RELOAD_RETURNED)
    assertNotEquals(weak, unanchored)
    for (caveat in listOf(weak, unanchored)) {
      assertTrue("a caveat must name the field it qualifies", caveat.contains("visiblyChanged"))
      assertFalse("a caveat must never assert the edit failed", caveat.contains("did not apply"))
    }
  }

  // ── the red flag's threshold ──────────────────────────────────────────────────────────────────

  @Test fun `visiblyChanged's threshold is a named constant with the shipped value`() {
    // The one field the agent-facing tool description sells as its red flag, and therefore the one
    // number that must not drift silently.
    assertEquals(0.1, VISIBLY_CHANGED_PERCENT, 0.0)
  }

  @Test fun `the threshold is a PERCENT, not a fraction — one pixel in a thousand`() {
    // A reading of 0.1 as a fraction would make it 10% of the screen and quietly turn the red flag
    // off for every small edit. 1000 changed pixels in 1_000_000 is 0.1%.
    val changedPercent = 1_000.0 / 1_000_000.0 * 100.0
    assertTrue(changedPercent >= VISIBLY_CHANGED_PERCENT)
    assertTrue((999.0 / 1_000_000.0 * 100.0) < VISIBLY_CHANGED_PERCENT)
  }
}
