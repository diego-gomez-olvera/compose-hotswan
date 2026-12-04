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

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The op-stream render confirm, at the ledger and at the wire.
 *
 * An iOS socket green must be able to mean rendered, not just installed. `OpStreamReloadHandler` replies
 * `Ok(installedCount)` before the composition's verdict exists, so without this confirm the verdict would
 * only be reportable through the revert latch, on the next reload.
 *
 * Covered here:
 *  - the per-push bookkeeping ([OpStreamRenderRecorder]): nothing consumed, all consumed, partial, a key
 *    that armed no gate, a revert, a second push replacing the first, and a settle for a key the newest
 *    push never armed;
 *  - the confirm ([OpStreamRenderConfirmHandler]): an unknown/older generation answered verbatim rather
 *    than waited on, an immediate answer when there is nothing a wait could change, and a real timeout;
 *  - the wire-compat rule for the `0x1F` request's channel: a request with no `channel` field keeps the
 *    literal behaviour byte-for-byte, an `opstream` one is answered from this ledger, and an unknown
 *    channel is answered "no record" rather than out of the wrong ledger.
 *
 * The composition half (that a consumed gate really means the composable re-ran) is covered by
 * `interpreter-testbed`'s `OpStreamRenderLedgerTest` against a real Compose composition, because only
 * that module has one.
 */
class OpStreamRenderConfirmTest {

  @BeforeTest
  fun setUp() = OpStreamRenderRecorder.resetForTest()

  @AfterTest
  fun tearDown() = OpStreamRenderRecorder.resetForTest()

  /** Never sleeps in a unit test; counts how often the poll loop asked to. */
  private class FakeClock {
    var sleeps = 0
      private set

    val sleepMs: (Long) -> Unit = { sleeps++ }
  }

  /**
   * One push, as the handler brackets it. [armed] keys arm a gate; [unarmed] keys never composed;
   * [ungated] keys have composed and armed no gate anyway (the third state).
   */
  private fun push(
    armed: List<Int>,
    unarmed: List<Int> = emptyList(),
    ungated: List<Int> = emptyList(),
  ): Long {
    OpStreamRenderRecorder.beginWindow()
    for (key in armed) OpStreamRenderRecorder.recordInstall(key, gateArmed = true, composed = true)
    for (key in unarmed) OpStreamRenderRecorder.recordInstall(key, gateArmed = false, composed = false)
    for (key in ungated) OpStreamRenderRecorder.recordInstall(key, gateArmed = false, composed = true)
    return OpStreamRenderRecorder.endWindow()
  }

  // ── The ledger ─────────────────────────────────────────────────────────────────────────────────────

  @Test fun `no record at all is not a zero record`() {
    assertNull(OpStreamRenderRecorder.newest(), "nothing has been pushed, so there is nothing to say")
    assertEquals(
      "{\"generation\":-1,\"settled\":false}",
      OpStreamRenderConfirmHandler.buildConfirmJson(null),
      "a runtime with no record must answer the host's own no-record sentinel",
    )
  }

  @Test fun `an unbracketed install is recorded nowhere`() {
    // The reload-delta tier installs through the same `commitBlock` tail without a window. It has its own
    // device-side ack and must not be able to appear as an op-stream push's evidence.
    OpStreamRenderRecorder.recordInstall(1, gateArmed = true)
    assertNull(OpStreamRenderRecorder.newest(), "an install outside a window may not publish a record")
    assertEquals(
      OpStreamRenderRecorder.NO_RECORD_GENERATION,
      OpStreamRenderRecorder.endWindow(),
      "closing a window that was never opened publishes nothing",
    )
  }

  @Test fun `nothing consumed - the push installed and the composition has not run it`() {
    push(armed = listOf(11, 22))
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.installedKeys)
    assertEquals(2, record.gateArmedKeys)
    assertEquals(0, record.gateConsumedKeys, "no gate has been consumed, so nothing re-ran")
    assertEquals(0, record.gateRevertedKeys)
    assertFalse(record.allGatesSettled, "gates are still owing — a wait could still change this")
  }

  @Test fun `all consumed - every armed gate produced its verdict`() {
    push(armed = listOf(11, 22))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    OpStreamRenderRecorder.recordGateSettled(22, kept = true)
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.gateConsumedKeys)
    assertEquals(0, record.gateRevertedKeys)
    assertTrue(record.allGatesSettled)
  }

  @Test fun `partial - one of two gates consumed`() {
    push(armed = listOf(11, 22))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.gateArmedKeys)
    assertEquals(1, record.gateConsumedKeys)
    assertFalse(record.allGatesSettled, "one gate still owing is not settled")
  }

  @Test fun `a key that armed no gate is its own state — not a success and not a failure`() {
    // An install that landed on a key with no compiled baseline (the composable was not on screen) can
    // never be observed, and folding it into either the observed or the failed half would be a lie. It
    // is counted in `installedKeys` and not in `gateArmedKeys`.
    push(armed = listOf(11), unarmed = listOf(22))
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.installedKeys, "both keys were installed")
    assertEquals(1, record.gateArmedKeys, "only one of them could be observed at all")
    OpStreamRenderRecorder.recordGateSettled(22, kept = true)
    assertEquals(
      0,
      OpStreamRenderRecorder.newest()!!.gateConsumedKeys,
      "a settle for a key that armed NO gate must count for nothing",
    )
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val settled = OpStreamRenderRecorder.newest()!!
    assertEquals(1, settled.gateConsumedKeys)
    assertTrue(settled.allGatesSettled, "every gate this push ARMED is settled — the unarmed key is not one")
  }

  @Test fun `a push that armed NOTHING is not settled — no verdict is not a verdict of yes`() {
    // `allGatesSettled` is what a host reads as "the render was observed". A push with no armed gate
    // has no verdict and never will, but folding that into "settled" would make an unobserved install
    // indistinguishable from an observed one at the only place the difference is decidable.
    //
    // It is not the poll's stop condition: that is `nothingFurtherToAwait`, and the tests below pin
    // why the two are separate.
    push(armed = emptyList(), unarmed = listOf(11, 22))
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.installedKeys)
    assertEquals(0, record.gateArmedKeys)
    assertFalse(record.allGatesSettled, "0 of 0 gates is not 'every gate produced its verdict'")
  }

  // ── The poll's stop condition, which is deliberately not the render claim ────────────────────────
  //
  // These pin the one place the two predicates disagree. Each fails if `nothingFurtherToAwait` is
  // collapsed back into `allGatesSettled`, which would make every unarmed push wait out the full
  // confirm budget.

  @Test fun `armed and unsettled - a wait CAN still observe something so the poll must not stop`() {
    push(armed = listOf(11, 22))
    val record = OpStreamRenderRecorder.newest()!!
    assertFalse(record.allGatesSettled)
    assertFalse(record.nothingFurtherToAwait, "two gates are owing — waiting is exactly what to do")
  }

  @Test fun `armed and settled - both predicates agree and the poll stops`() {
    push(armed = listOf(11, 22))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    OpStreamRenderRecorder.recordGateSettled(22, kept = true)
    val record = OpStreamRenderRecorder.newest()!!
    assertTrue(record.allGatesSettled)
    assertTrue(record.nothingFurtherToAwait)
  }

  @Test fun `armed NOTHING - the two predicates DISAGREE and that disagreement is the fix`() {
    // An install whose composables were never on screen. There is no verdict (`allGatesSettled` stays
    // false, so the host still prints "this reload confirms nothing either way") and there never will
    // be (`nothingFurtherToAwait` is true, so the poll returns at once instead of re-reading a frozen
    // record for the full IOS_RENDER_CONFIRM_WAIT_MS).
    push(armed = emptyList(), unarmed = listOf(11, 22))
    val record = OpStreamRenderRecorder.newest()!!
    assertFalse(record.allGatesSettled, "nothing was observed — the render claim must stay false")
    assertTrue(record.nothingFurtherToAwait, "and nothing can ever be observed — so do not wait for it")
  }

  @Test fun `armed NOTHING - the record is frozen so the early stop loses no information`() {
    // The early return is only sound because the record cannot change afterwards. `recordGateSettled`
    // for a key that armed no gate must be a no-op on every field the verdict reads; if it were not,
    // stopping early would discard a verdict that was still coming.
    push(armed = emptyList(), unarmed = listOf(11, 22))
    val before = OpStreamRenderRecorder.newest()!!
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    OpStreamRenderRecorder.recordGateSettled(22, kept = false)
    val after = OpStreamRenderRecorder.newest()!!
    assertEquals(before.gateArmedKeys, after.gateArmedKeys)
    assertEquals(before.gateConsumedKeys, after.gateConsumedKeys)
    assertEquals(before.gateRevertedKeys, after.gateRevertedKeys)
    assertEquals(before.ungatedComposedKeys, after.ungatedComposedKeys)
    assertFalse(after.allGatesSettled, "a settle for an unarmed key cannot manufacture a verdict")
    assertTrue(after.nothingFurtherToAwait)
  }

  @Test fun `composed-but-UNGATED is counted apart from never-composed`() {
    // The third gate state. A key whose first install landed off screen is ungated for the life of the
    // process: the composable now runs the installed body, and the device's gate accepts it having
    // compared nothing. Merging it with "never composed" would report a running-but-unverified body as
    // off screen; merging it with the consumed count would report an unchecked acceptance as proof.
    push(armed = listOf(11), unarmed = listOf(22), ungated = listOf(33, 44))
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(4, record.installedKeys)
    assertEquals(1, record.gateArmedKeys)
    assertEquals(2, record.ungatedComposedKeys, "two keys are composed AND ungated")
    assertEquals(0, record.gateConsumedKeys, "an ungated key can never consume a gate")
  }

  @Test fun `a revert is counted apart from a consumption`() {
    push(armed = listOf(11, 22))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    OpStreamRenderRecorder.recordGateSettled(22, kept = false)
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(2, record.gateConsumedKeys, "both bodies re-ran")
    assertEquals(1, record.gateRevertedKeys, "…and one of them was then thrown away")
  }

  @Test fun `a settle for a key the newest push never installed is ignored`() {
    push(armed = listOf(11))
    OpStreamRenderRecorder.recordGateSettled(99, kept = true)
    assertEquals(0, OpStreamRenderRecorder.newest()!!.gateConsumedKeys)
  }

  @Test fun `a second push replaces the first — and its generation advances`() {
    val first = push(armed = listOf(11))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val second = push(armed = listOf(22))
    assertEquals(first + 1, second, "generations are monotonic")
    val record = OpStreamRenderRecorder.newest()!!
    assertEquals(second, record.generation)
    assertEquals(1, record.installedKeys, "the newest record describes the SECOND push only")
    assertEquals(0, record.gateConsumedKeys, "the first push's consumption is not the second's")
  }

  @Test fun `op-stream generations are disjoint from literal ones`() {
    // A runtime that ignores `channel` answers every 0x1F out of its literal ledger, whose generations
    // are 1, 2, 3, … . Disjoint spaces are what let a host identify that answer as the wrong ledger's
    // instead of reading it as a match.
    val first = push(armed = listOf(11))
    assertEquals(OpStreamRenderRecorder.GENERATION_BASE, first, "the first op-stream push is the base")
    assertTrue(
      OpStreamRenderRecorder.GENERATION_BASE > 1_000_000L,
      "the base must be far above any literal generation a session can reach",
    )
  }

  // ── The confirm ────────────────────────────────────────────────────────────────────────────────────

  @Test fun `an already-settled push is answered without waiting once`() {
    val gen = push(armed = listOf(11))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val clock = FakeClock()
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(gen, waitMs = 5_000, sleepMs = clock.sleepMs)
    assertEquals(gen, answer!!.generation)
    assertEquals(0, clock.sleeps, "there is nothing a wait could change — it must not spend the budget")
  }

  @Test fun `an unknown or older generation is answered verbatim — never waited on`() {
    val gen = push(armed = listOf(11))
    val clock = FakeClock()
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(gen - 1, waitMs = 5_000, sleepMs = clock.sleepMs)
    assertEquals(gen, answer!!.generation, "the record is reported as ITS generation, not as the one asked for")
    assertEquals(0, clock.sleeps, "waiting on a window that no longer exists could only ever time out")
  }

  @Test fun `the newest sentinel matches whatever record exists`() {
    val gen = push(armed = listOf(11))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(
      OpStreamRenderConfirmHandler.NEWEST_GENERATION,
      waitMs = 0,
      sleepMs = {},
    )
    assertEquals(gen, answer!!.generation)
  }

  @Test fun `a timeout returns the unsettled record rather than nothing`() {
    val gen = push(armed = listOf(11))
    val clock = FakeClock()
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(gen, waitMs = 60, sleepMs = clock.sleepMs)
    assertEquals(gen, answer!!.generation)
    assertEquals(0, answer.gateConsumedKeys, "the budget expired with nothing consumed — and that is the finding")
    assertTrue(clock.sleeps > 0, "an unsettled push must actually spend its budget")
  }

  @Test fun `a push that armed NOTHING spends no budget — the record it would re-read is frozen`() {
    // No dead wait: a gate arms off a composition handle at install time only, and `recordGateSettled`
    // refuses to write for an unarmed key, so 0 armed is 0 armed forever. Waiting out the full
    // `IOS_RENDER_CONFIRM_WAIT_MS` would re-read a record that cannot change.
    //
    // The control is `a timeout returns the unsettled record rather than nothing` above: a push that
    // did arm a gate must still spend its budget, because that record can genuinely change.
    push(armed = emptyList(), unarmed = listOf(11, 22))
    val clock = FakeClock()
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(
      OpStreamRenderConfirmHandler.NEWEST_GENERATION,
      waitMs = 1_500,
      sleepMs = clock.sleepMs,
    )
    assertEquals(0, clock.sleeps, "waiting cannot change a frozen record, so not one poll may be spent")
    // …and the answer is identical to what the full wait would have returned, which makes this a speed
    // change and not a reporting change: `iosRenderVerdict` reads these fields and no clock.
    assertEquals(2, answer!!.installedKeys, "the host must still be told what was installed")
    assertEquals(0, answer.gateArmedKeys, "…and that none of it was observable — the finding is unchanged")
    assertFalse(answer.allGatesSettled, "the render CLAIM stays false; only the wait predicate changed")
  }

  @Test fun `a mid-wait consumption ends the wait`() {
    val gen = push(armed = listOf(11))
    var polls = 0
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(
      gen,
      waitMs = 5_000,
      sleepMs = {
        polls++
        if (polls == 2) OpStreamRenderRecorder.recordGateSettled(11, kept = true)
      },
    )
    assertTrue(answer!!.allGatesSettled, "the answer is the settled record")
    assertEquals(2, polls, "the loop stopped the moment the gate was consumed")
  }

  @Test fun `a throwing probe is no record — never a failed confirm`() {
    val answer = OpStreamRenderConfirmHandler.awaitConfirm(
      OpStreamRenderConfirmHandler.NEWEST_GENERATION,
      waitMs = 100,
      probe = { throw IllegalStateException("boom") },
      sleepMs = {},
    )
    assertNull(answer, "a diagnostic read may never turn an applied push into an error")
  }

  @Test fun `the response body carries every measured count and no invented field`() {
    push(armed = listOf(11, 22), unarmed = listOf(33), ungated = listOf(44))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    OpStreamRenderRecorder.recordGateSettled(22, kept = false)
    val json = OpStreamRenderConfirmHandler.buildConfirmJson(OpStreamRenderRecorder.newest())
    assertEquals(
      "{\"generation\":${OpStreamRenderRecorder.GENERATION_BASE},\"settled\":true," +
        "\"installedKeys\":4,\"gateArmedKeys\":2,\"gateConsumedKeys\":2,\"gateRevertedKeys\":1," +
        "\"ungatedComposedKeys\":1}",
      json,
    )
    for (invented in listOf("settleMs", "recomposerIdle", "caughtCount", "literalKeysPatched")) {
      assertFalse(json.contains(invented), "nothing unmeasured may be emitted, found `$invented` in $json")
    }
  }

  // ── The wire: one frame, two channels ──────────────────────────────────────────────────────────────

  private fun confirmFrame(body: String): ByteArray {
    val bytes = body.encodeToByteArray()
    val frame = ByteArray(5 + bytes.size)
    frame[0] = LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST
    frame[1] = (bytes.size ushr 24).toByte()
    frame[2] = (bytes.size ushr 16).toByte()
    frame[3] = (bytes.size ushr 8).toByte()
    frame[4] = bytes.size.toByte()
    bytes.copyInto(frame, 5)
    return frame
  }

  private fun bodyOf(frame: ByteArray): String = frame.decodeToString(5, frame.size)

  /** A literal record that would be a false match if the two generation spaces overlapped. */
  private val literalProbe: LiteralPatchConfirmProbe = { LiteralPatchConfirmRecord(7L, 3, 3) }

  @Test fun `an OLD host sends no channel and keeps the literal answer byte-for-byte`() {
    // Wire compatibility: hosts without channel support send exactly `{"generation":G,"waitMs":W}`.
    // The `channel` field is appended, and absence must mean literal (the same append-only discipline
    // `LiteralPatchReloadCodec` uses for the 0x10 grammar).
    push(armed = listOf(11)) // an op-stream record exists and must not be what an old host is handed
    val reply = LiteralPatchConfirmHandler.handleFrame(
      confirmFrame("{\"generation\":7,\"waitMs\":0}"),
      literalProbe,
      {},
    )
    assertEquals(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, reply[0])
    assertEquals(
      "{\"generation\":7,\"settled\":true,\"literalKeysPatched\":3,\"literalKeysObserved\":3}",
      bodyOf(reply),
      "an absent channel is the literal channel, and its body is unchanged",
    )
  }

  @Test fun `parseAsk defaults an absent channel to LITERAL and reads an explicit one`() {
    assertEquals(
      ReloadConfirmChannel.LITERAL,
      LiteralPatchConfirmHandler.parseAsk(confirmFrame("{\"generation\":7,\"waitMs\":0}")).channel,
    )
    assertEquals(
      ReloadConfirmChannel.OPSTREAM,
      LiteralPatchConfirmHandler.parseAsk(
        confirmFrame("{\"generation\":-1,\"waitMs\":0,\"channel\":\"opstream\"}"),
      ).channel,
    )
    assertNull(
      LiteralPatchConfirmHandler.parseAsk(
        confirmFrame("{\"generation\":-1,\"waitMs\":0,\"channel\":\"telepathy\"}"),
      ).channel,
      "a channel this runtime has never heard of is UNKNOWN, never silently the literal one",
    )
    assertEquals(
      ReloadConfirmChannel.LITERAL,
      LiteralPatchConfirmHandler.parseAsk(byteArrayOf(0x1F, 0, 0, 0, 0)).channel,
      "an unparseable ask still degrades to the literal channel",
    )
  }

  @Test fun `the opstream channel is answered from the op-stream ledger`() {
    push(armed = listOf(11))
    OpStreamRenderRecorder.recordGateSettled(11, kept = true)
    val reply = LiteralPatchConfirmHandler.handleFrame(
      confirmFrame("{\"generation\":-1,\"waitMs\":0,\"channel\":\"opstream\"}"),
      literalProbe,
      {},
    )
    assertEquals(
      "{\"generation\":${OpStreamRenderRecorder.GENERATION_BASE},\"settled\":true," +
        "\"installedKeys\":1,\"gateArmedKeys\":1,\"gateConsumedKeys\":1,\"gateRevertedKeys\":0," +
        "\"ungatedComposedKeys\":0}",
      bodyOf(reply),
      "the literal probe is live and must not be what this channel answers from",
    )
  }

  @Test fun `an unknown channel is answered no-record — never out of the wrong ledger`() {
    push(armed = listOf(11))
    val reply = LiteralPatchConfirmHandler.handleFrame(
      confirmFrame("{\"generation\":-1,\"waitMs\":0,\"channel\":\"telepathy\"}"),
      literalProbe,
      {},
    )
    assertEquals(
      "{\"generation\":-1,\"settled\":false}",
      bodyOf(reply),
      "a newer host's unknown channel must be told nothing, not told the literal ledger's numbers",
    )
  }

  @Test fun `the opstream channel answers no-record when nothing has been pushed`() {
    val reply = LiteralPatchConfirmHandler.handleFrame(
      confirmFrame("{\"generation\":-1,\"waitMs\":0,\"channel\":\"opstream\"}"),
      literalProbe,
      {},
    )
    assertEquals("{\"generation\":-1,\"settled\":false}", bodyOf(reply))
  }

  // ── A gate that ran but could not adjudicate is not a verified keep ──────────────────────────────
  //
  // `finishReloadGate` has an `inconclusive-root-count` exit (the number of live instances moved between
  // the two captures, which one `LazyColumn` row of scroll can cause) that accepts without saying
  // anything about slot fidelity. Recorded as a plain `kept = true` it would be indistinguishable from a
  // gate that compared the shapes and found them faithful. The body re-ran either way, so this does not
  // weaken the re-ran claim; it separates verified from merely re-ran.

  @Test
  fun aGateThatRanButCouldNotAdjudicateIsCountedApartFromAVerifiedKeep() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 2, gateArmed = true, composed = true)
    OpStreamRenderRecorder.endWindow()
    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = true) // compared, faithful
    OpStreamRenderRecorder.recordGateSettled(key = 2, kept = true, adjudicated = false) // inconclusive

    val record = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(2, record.gateConsumedKeys, "both bodies re-ran — that is what consumed means")
    assertEquals(
      1,
      record.gateUnadjudicatedKeys,
      "exactly one of them was kept WITHOUT the slot comparison, and the host must be able to see it",
    )
    assertEquals(0, record.gateRevertedKeys, "an inconclusive keep is not a revert — nothing was discarded")
  }

  @Test
  fun aRecordWithNothingUnadjudicatedOmitsTheFieldEntirely() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.endWindow()
    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = true)
    val json = OpStreamRenderConfirmHandler.buildConfirmJson(OpStreamRenderRecorder.newest())
    assertTrue("gateUnadjudicatedKeys" !in json, "omit-when-zero, like every other optional field: $json")
  }

  // ── All-or-nothing on the socket leg, and the ordering rule that makes it safe ────────────────────
  //
  // A socket push is one edit over several declarations, but its gates settle independently as each
  // composable recomposes, so the push needs an explicit moment at which it is judged. These pin that
  // moment, pin that it does not arrive early (a revert landing inside another key's install-to-settle
  // window is the hazard `commitBlock`'s note relies on avoiding), and pin that the reverted set matches
  // the delta leg's sibling revert, not a narrower one.

  @Test
  fun aPushIsNotSweptWhileAnyArmedGateIsStillPending() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 2, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 3, gateArmed = true, composed = true)
    OpStreamRenderRecorder.endWindow()

    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = false) // one has already failed
    OpStreamRenderRecorder.recordGateSettled(key = 3, kept = true)
    // key 2's gate has not run.
    assertNull(
      OpStreamRenderRecorder.siblingsToRevertOnCompletedPush(),
      "key 2 is still inside its install→settle window, and reverting key 3 now would put a compiled body " +
        "back over a run key 2's gate has not yet judged — the ordering hazard commitBlock's note names",
    )
  }

  @Test
  fun aCompletedPushWithOneRevertTakesBackTheKeptSiblings() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 2, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 3, gateArmed = true, composed = true)
    OpStreamRenderRecorder.endWindow()

    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = false)
    OpStreamRenderRecorder.recordGateSettled(key = 2, kept = true)
    OpStreamRenderRecorder.recordGateSettled(key = 3, kept = true)

    assertEquals(
      setOf(2, 3),
      OpStreamRenderRecorder.siblingsToRevertOnCompletedPush(),
      "one declaration of the edit was thrown away, so the other two must not stay on screen around it — " +
        "that is the new half of a screen drawn around the old half",
    )
  }

  @Test
  fun anUngatedSiblingIsSweptToo() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 2, gateArmed = false, composed = false) // landed off screen
    OpStreamRenderRecorder.endWindow()
    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = false)

    assertEquals(
      setOf(2),
      OpStreamRenderRecorder.siblingsToRevertOnCompletedPush(),
      "the delta leg sweeps `settled.filter { it !in dropped }` — every key the push installed, gated or " +
        "not. An ungated sibling is the worse one to leave: nothing will ever judge it",
    )
  }

  @Test
  fun aCleanPushIsNeverSwept() {
    OpStreamRenderRecorder.resetForTest()
    OpStreamRenderRecorder.beginWindow()
    OpStreamRenderRecorder.recordInstall(key = 1, gateArmed = true, composed = true)
    OpStreamRenderRecorder.recordInstall(key = 2, gateArmed = true, composed = true)
    OpStreamRenderRecorder.endWindow()
    OpStreamRenderRecorder.recordGateSettled(key = 1, kept = true)
    OpStreamRenderRecorder.recordGateSettled(key = 2, kept = true)

    // Null, not an empty set: the call site cannot tell "revert nothing" from "not decided yet".
    assertNull(
      OpStreamRenderRecorder.siblingsToRevertOnCompletedPush(),
      "every gate kept its block — sweeping here would discard a good reload's state for nothing",
    )
  }
}
