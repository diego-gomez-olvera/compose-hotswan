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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The `0x1F` render-confirm's decision table, driven without a device.
 *
 * The handler answers the one question the `0x10` literal reply cannot carry ("did a composition that is
 * live right now consume the patch?"), and every shape it can answer has a different remedy on the host:
 * confirmed, measured-and-nothing-read, another push's verdict, or no record at all. They are pinned apart
 * here because the prose that renders them collapses two of them into the same empty string if the wrong
 * one is produced.
 *
 * The probe is injected (see [LiteralPatchConfirmProbe]), so this needs no `Interpreter`, no Compose and no
 * socket, the same seam [LiteralPatchApplier] uses. The full chain (a real composition, a real `dispose()`,
 * the real bytes) is covered by `InterpreterLiteralPatchLivenessTest`.
 */
class LiteralPatchConfirmHandlerTest {

  private fun askFrame(generation: Long, waitMs: Long): ByteArray {
    val body = """{"generation":$generation,"waitMs":$waitMs}""".encodeToByteArray()
    val frame = ByteArray(5 + body.size)
    frame[0] = LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST
    frame[1] = (body.size ushr 24).toByte()
    frame[2] = (body.size ushr 16).toByte()
    frame[3] = (body.size ushr 8).toByte()
    frame[4] = body.size.toByte()
    body.copyInto(frame, 5)
    return frame
  }

  private fun payloadOf(response: ByteArray): String {
    assertEquals(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, response[0])
    val size = ((response[1].toInt() and 0xFF) shl 24) or ((response[2].toInt() and 0xFF) shl 16) or
      ((response[3].toInt() and 0xFF) shl 8) or (response[4].toInt() and 0xFF)
    assertEquals(response.size - 5, size, "the size header must cover the whole payload")
    return response.decodeToString(5, response.size)
  }

  // ── settled: a live composition consumed every patched key ──────────────────────────────────────

  @Test
  fun aFullyConsumedPatchIsReportedAsRead_andNeedsNoWait() {
    var slept = 0
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(
        askFrame(generation = 7, waitMs = 2_500),
        { LiteralPatchConfirmRecord(generation = 7, keysPatched = 2, keysObserved = 2) },
        { slept++ },
      ),
    )
    assertEquals(
      "{\"generation\":7,\"settled\":true,\"literalKeysPatched\":2,\"literalKeysObserved\":2}",
      json,
    )
    assertEquals(0, slept, "an already-consumed patch must not park the accept worker for 2.5s")
  }

  @Test
  fun aPatchConsumedWhileWeWaitIsReportedAsRead() {
    // The realistic shape: the confirm arrives before the recompose has run, and the poll sees it land.
    var polls = 0
    val record = LiteralPatchConfirmHandler.awaitConfirm(
      generation = 3,
      waitMs = 2_500,
      probe = {
        polls++
        LiteralPatchConfirmRecord(3, keysPatched = 1, keysObserved = if (polls >= 3) 1 else 0)
      },
      sleepMs = {},
    )
    assertEquals(1, record?.keysObserved)
    assertTrue(record!!.allKeysObserved)
    assertTrue(polls >= 3, "the wait must actually re-read the probe, not answer from the first read")
  }

  // ── not settled: the patch merged and nothing on screen read it ──────────────────────────────────

  @Test
  fun aPatchNoLiveReaderTouchedIsReportedAsMeasuredWithZeroObserved() {
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(
        askFrame(generation = 9, waitMs = 5),
        { LiteralPatchConfirmRecord(generation = 9, keysPatched = 1, keysObserved = 0) },
        {},
      ),
    )
    // `settled` is true here on purpose; do not "correct" it. It mirrors the Android field: "a settle record
    // for the generation you asked about exists and was read", i.e. it was measured, not "your edit is live".
    // The host reads `observed == 0 && patched > 0` as "none of the patched literal(s) was read while
    // re-composing"; reporting `settled = false` would land the same state in its NOT_MEASURED bucket, whose
    // rendered verdict is the empty string, leaving the false green in place.
    assertTrue("\"settled\":true" in json, json)
    assertTrue("\"literalKeysPatched\":1" in json, json)
    assertTrue("\"literalKeysObserved\":0" in json, json)
  }

  @Test
  fun theWaitEndsAtTheBudgetWhenNothingEverReadsTheKeys() {
    var polls = 0
    val record = LiteralPatchConfirmHandler.awaitConfirm(
      generation = 4,
      waitMs = 25,
      probe = { polls++; LiteralPatchConfirmRecord(4, keysPatched = 1, keysObserved = 0) },
      sleepMs = {},
    )
    assertEquals(0, record?.keysObserved, "a timeout still reports what it measured — zero reads")
    assertFalse(record!!.allKeysObserved)
    assertTrue(polls > 1, "the budget must be spent polling, not skipped")
  }

  @Test
  fun aZeroWaitAnswersImmediatelyFromWhatIsAlreadyKnown() {
    var slept = 0
    val record = LiteralPatchConfirmHandler.awaitConfirm(
      generation = 1,
      waitMs = 0,
      probe = { LiteralPatchConfirmRecord(1, keysPatched = 3, keysObserved = 1) },
      sleepMs = { slept++ },
    )
    assertEquals(1, record?.keysObserved)
    assertEquals(0, slept)
  }

  // ── attribution: another push's record, and no record at all ─────────────────────────────────────

  @Test
  fun aNewerGenerationIsAnsweredVerbatimSoTheHostCanSeeItIsNotItsOwn() {
    var slept = 0
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(
        askFrame(generation = 5, waitMs = 2_500),
        { LiteralPatchConfirmRecord(generation = 6, keysPatched = 1, keysObserved = 0) },
        { slept++ },
      ),
    )
    // Reported as generation 6, not as "no record": the host compares it against the 5 it asked about and
    // classifies the answer as another reload's verdict, which carries no facts. Answering with gen 6's
    // numbers under gen 5's name would attribute the result to a different push.
    assertTrue("\"generation\":6" in json, json)
    assertEquals(0, slept, "waiting on a window that has already been superseded could only time out")
  }

  @Test
  fun aSupersedingPatchArrivingMidWaitStopsTheWaitAndIsAnsweredVerbatim() {
    var polls = 0
    val record = LiteralPatchConfirmHandler.awaitConfirm(
      generation = 10,
      waitMs = 2_500,
      probe = {
        polls++
        if (polls < 3) {
          LiteralPatchConfirmRecord(10, keysPatched = 1, keysObserved = 0)
        } else {
          LiteralPatchConfirmRecord(11, keysPatched = 1, keysObserved = 0)
        }
      },
      sleepMs = {},
    )
    assertEquals(11L, record?.generation)
    assertEquals(3, polls, "the wait must stop the moment a newer window appears")
  }

  @Test
  fun anOlderGenerationIsAlsoAnsweredVerbatimRatherThanWaitedOn() {
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(
        askFrame(generation = 12, waitMs = 2_500),
        { LiteralPatchConfirmRecord(generation = 11, keysPatched = 1, keysObserved = 1) },
        {},
      ),
    )
    assertTrue("\"generation\":11" in json, json)
  }

  @Test
  fun noRecordAtAllReadsAsTheHostsNoSettleRecordSentinel() {
    // What a warm-restart image behind this port, or a runtime that armed nothing, looks like. The host maps
    // this exact pair to its "the app did not report this patch's settle" verdict, deliberately a different
    // answer from "measured, nothing read it".
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(askFrame(generation = 2, waitMs = 2_500), { null }, {}),
    )
    assertEquals(
      "{\"generation\":${LiteralPatchConfirmHandler.NO_SETTLE_RECORD_GENERATION},\"settled\":false}",
      json,
    )
  }

  @Test
  fun aProbeThatThrowsIsNoRecord_neverAFailedConfirm() {
    // The patch has already been applied and already reported by the time this runs, so a diagnostic read
    // that blows up must not be able to turn a successful save into an error.
    val json = payloadOf(
      LiteralPatchConfirmHandler.handleFrame(
        askFrame(generation = 2, waitMs = 2_500),
        { error("probe exploded") },
        {},
      ),
    )
    assertTrue("\"settled\":false" in json, json)
  }

  // ── the ask itself ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun theAskIsParsedFromTheDeclaredPayloadAndTheWaitIsClamped() {
    val ask = LiteralPatchConfirmHandler.parseAsk(askFrame(generation = 42, waitMs = 2_500))
    assertEquals(42L, ask.generation)
    assertEquals(2_500L, ask.waitMs)

    // A host asking for a minute may not pin an accept worker for one.
    assertEquals(
      LiteralPatchConfirmHandler.MAX_CONFIRM_WAIT_MS,
      LiteralPatchConfirmHandler.parseAsk(askFrame(generation = 1, waitMs = 60_000)).waitMs,
    )
    assertEquals(0L, LiteralPatchConfirmHandler.parseAsk(askFrame(generation = 1, waitMs = -5)).waitMs)
  }

  @Test
  fun anUnparseableAskDegradesToNoRecordRatherThanADecodeError() {
    // Fail-safe, like every other refusal on this channel: an empty / corrupt / truncated ask answers the
    // same "no settle record" the host already knows how to read, never a codec-corruption sentence about a
    // save whose patch actually succeeded.
    for (frame in listOf(
      ByteArray(0),
      byteArrayOf(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, 0, 0, 0, 0),
      byteArrayOf(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, 0, 0, 0, 99, 1, 2, 3),
    )) {
      val ask = LiteralPatchConfirmHandler.parseAsk(frame)
      assertEquals(LiteralPatchConfirmHandler.NO_SETTLE_RECORD_GENERATION, ask.generation)
      assertEquals(0L, ask.waitMs)
    }
  }

  @Test
  fun theConfirmRequestIsAFrameTypeThisRuntimeAdmitsToServing() {
    // `servedFrameTypes` is what the socket dispatch gates on and what the unknown-type refusal is worded
    // from. A confirm arm that is not listed there falls through to a loud refusal, and the iOS literal leg
    // would print a green over an unchanged screen.
    assertTrue(
      LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST in OpStreamReloadHandler.servedFrameTypes,
    )
  }
}
