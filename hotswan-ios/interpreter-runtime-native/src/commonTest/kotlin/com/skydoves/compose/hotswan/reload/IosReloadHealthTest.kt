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
@file:OptIn(ObsoleteWorkersApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `0x1D`/`0x1E` iOS reload-health channel, unit-tested without a socket (the socket dispatch is pinned
 * separately over a real loopback connection in `:interpreter-testbed`'s `HotSwanIosSocketServerTest`): the
 * [IosReloadHealthRecorder] ledger (including its thread-safety basics, since the crash backstop's hook can
 * fire on any thread while the accept worker reads) and the [IosReloadHealthHandler] frame/JSON encoding
 * the host's bridge parses.
 */
class IosReloadHealthTest {

  // The identity is a process singleton and the `0x1E` payload names it when one is installed, so the
  // byte-identity pin below ([cleanSnapshotOmitsTheOptionalFields]) would depend on which other test ran
  // first. Reset both halves here rather than trusting a sibling suite's teardown.
  @BeforeTest
  fun setUp() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  // ── the recorder ledger ───────────────────────────────────────────────────────────────────────

  @Test
  fun emptyRecorderSnapshotsToZeros() {
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(0L, snapshot.containedCount)
    assertNull(snapshot.lastContainedAtUnixMs)
    assertNull(snapshot.lastContainedKey)
    assertEquals(0L, snapshot.reloadGeneration)
  }

  @Test
  fun containmentsAndReloadsAccumulate() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 1_000L)
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment(key = "ClassCastException", atUnixMs = 2_000L)
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(2L, snapshot.containedCount)
    assertEquals("ClassCastException", snapshot.lastContainedKey, "last containment wins")
    assertEquals(2_000L, snapshot.lastContainedAtUnixMs)
    assertEquals(2L, snapshot.reloadGeneration)
  }

  @Test
  fun resetClearsEverything() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment("Boom", 7L)
    IosReloadHealthRecorder.resetForTest()
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(0L, snapshot.containedCount)
    assertNull(snapshot.lastContainedKey)
    assertEquals(0L, snapshot.reloadGeneration)
  }

  /**
   * Thread-safety basics: hammer the recorder from several workers (the backstop's KN hook fires on whatever
   * thread the crashing coroutine ran on) while the "accept worker" (this thread) keeps snapshotting. The
   * final count/generation must be exact, and every mid-hammer snapshot coherent: a non-atomic `count++` or
   * a torn (key, at) pair would fail this often.
   */
  @Test
  fun recorderSurvivesConcurrentWriters() {
    val workers = 4
    val perWorker = 2_000
    val pool = (0 until workers).map { Worker.start(name = "health-hammer-$it") }
    val futures = pool.mapIndexed { index, worker ->
      worker.execute(TransferMode.SAFE, { index to perWorker }) { (id, n) ->
        repeat(n) { i ->
          IosReloadHealthRecorder.recordContainment(key = "W$id", atUnixMs = i.toLong())
          if (i % 100 == 0) IosReloadHealthRecorder.recordReloadApplied()
        }
      }
    }
    // Concurrent reader: every snapshot observed mid-hammer must be internally coherent.
    var reads = 0
    while (futures.any { it.state != kotlin.native.concurrent.FutureState.COMPUTED } && reads < 1_000_000) {
      val s = IosReloadHealthRecorder.snapshot()
      assertTrue(s.containedCount >= 0L)
      if (s.containedCount > 0L) {
        val key = s.lastContainedKey
        assertTrue(key != null && key.startsWith("W"), "snapshot key coherent, got $key")
        assertTrue(s.lastContainedAtUnixMs != null, "a recorded containment always carries its timestamp")
      }
      reads++
    }
    futures.forEach { it.result } // rethrows a worker-side assertion failure, if any
    pool.forEach { it.requestTermination(processScheduledJobs = false) }
    val end = IosReloadHealthRecorder.snapshot()
    assertEquals((workers * perWorker).toLong(), end.containedCount, "no lost containment increments")
    assertEquals((workers * (perWorker / 100)).toLong(), end.reloadGeneration, "no lost generation bumps")
  }

  // ── the revert channel: accepted-then-thrown-away reloads ────────────────────────────────────

  /**
   * A revert is not a containment and must never be counted as one. A containment says "the interpreted body
   * threw and the app survived"; a revert says "the reload was discarded and the screen is silently showing
   * the old code", which no other channel reports.
   */
  @Test
  fun revertsAccumulateOnTheirOwnCounterNotTheContainmentOne() {
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 1_000L)
    IosReloadHealthRecorder.recordRevert(key = "funKey=99 gate-slot-shape-mismatch", atUnixMs = 2_000L)
    IosReloadHealthRecorder.recordRevert(key = "funKey=7 runtime-crash-containment", atUnixMs = 3_000L)

    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(1L, snapshot.containedCount, "a revert must not inflate the containment count")
    assertEquals(2L, snapshot.revertedCount)
    assertEquals("funKey=7 runtime-crash-containment", snapshot.lastRevertedKey, "last revert wins")
    assertEquals(3_000L, snapshot.lastRevertedAtUnixMs)
    assertEquals("IllegalStateException", snapshot.lastContainedKey, "the containment stamp is untouched")
  }

  @Test
  fun resetClearsTheRevertLedgerAndTheLatchToo() {
    IosReloadHealthRecorder.recordRevert("funKey=1 gate-slot-shape-mismatch", 5L, latchReason = "boom")
    IosReloadHealthRecorder.resetForTest()
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(0L, snapshot.revertedCount)
    assertNull(snapshot.lastRevertedKey)
    assertNull(snapshot.lastRevertedAtUnixMs)
    assertNull(IosReloadHealthRecorder.consumeLatchedRevertReason(), "a reset must not leave a latch armed")
  }

  /**
   * Exactly once. The latch is what makes the next reload reply carry a verdict the reverted push had no
   * reply left to carry. Consuming it twice would bounce a second, innocent push to a full reload; consuming
   * it zero times would leave the revert unreported.
   */
  @Test
  fun theRevertLatchIsConsumedExactlyOnce() {
    assertNull(IosReloadHealthRecorder.consumeLatchedRevertReason(), "nothing latched on a clean recorder")

    IosReloadHealthRecorder.recordRevert("funKey=42 gate-slot-shape-mismatch", 1L, latchReason = "first")
    IosReloadHealthRecorder.recordRevert("funKey=43 gate-slot-shape-mismatch", 2L, latchReason = "second")

    assertEquals("first", IosReloadHealthRecorder.consumeLatchedRevertReason(), "first latch wins while pending")
    assertNull(IosReloadHealthRecorder.consumeLatchedRevertReason(), "…and it is gone after ONE read")
    assertEquals(2L, IosReloadHealthRecorder.snapshot().revertedCount, "both reverts still counted")

    // A later revert re-arms it (the latch is per pending window, not once per process).
    IosReloadHealthRecorder.recordRevert("funKey=44 gate-slot-shape-mismatch", 3L, latchReason = "third")
    assertEquals("third", IosReloadHealthRecorder.consumeLatchedRevertReason())
  }

  /** A revert recorded without a latch reason (the crash-containment path) ledgers but never bounces a push. */
  @Test
  fun aRevertWithoutALatchReasonLedgersButDoesNotArmTheLatch() {
    IosReloadHealthRecorder.recordRevert("funKey=5 runtime-crash-containment", 9L)
    assertEquals(1L, IosReloadHealthRecorder.snapshot().revertedCount)
    assertNull(IosReloadHealthRecorder.consumeLatchedRevertReason())
  }

  /**
   * The end-to-end reason the latch exists: the reply to the next push carries the verdict of the last one.
   * `RestartRequired` is what the host maps to the full reload (`HotReloadIosTask`'s `sendOpStreamReload`),
   * the one remedy that applies an edit the interpreter could not reproduce.
   */
  @Test
  fun aLatchedRevertBouncesExactlyTheNextPushToRestartRequired() {
    val request = OpStreamReloadRequest(
      buildId = "b",
      pluginVersion = "p",
      streams = mapOf(1 to OpStream(intArrayOf(), arrayOf())),
      valueParamCounts = mapOf(1 to 1),
    )
    var installs = 0
    val install: OpStreamInstaller = { _, _, _ -> installs++; true }

    IosReloadHealthRecorder.recordRevert("funKey=1 gate-slot-shape-mismatch", 1L, latchReason = "it was reverted")

    val bounced = assertIs<OpStreamReloadResponse.RestartRequired>(OpStreamReloadHandler.handle(request, install))
    assertEquals("it was reverted", bounced.reason)
    assertEquals(0, installs, "the bounced push must NOT be installed — the runtime just proved it cannot " +
      "reproduce a body faithfully, so stacking another interpreted install on top is the same gamble")

    // The latch is consumed once: the push after it is an ordinary install.
    val next = assertIs<OpStreamReloadResponse.Ok>(OpStreamReloadHandler.handle(request, install))
    assertEquals(1, next.installedCount)
    assertEquals(1, installs)
  }

  // ── the 0x1D → 0x1E frame + JSON payload ─────────────────────────────────────────────────────

  @Test
  fun handleFrameRoundTripsARecordedContainment() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 123_456L)
    val request = byteArrayOf(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0)
    val response = IosReloadHealthHandler.handleFrame(request)
    assertEquals(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE, response[0])
    val payload = framePayload(response)
    assertTrue("\"containedCount\":1" in payload, "payload: $payload")
    assertTrue("\"lastContainedAt\":123456" in payload, "payload: $payload")
    assertTrue("\"lastContainedKey\":\"IllegalStateException\"" in payload, "payload: $payload")
    assertTrue("\"reloadGeneration\":1" in payload, "payload: $payload")
  }

  @Test
  fun handleFrameToleratesAStrayRequestPayload() {
    // The request is a no-payload control frame, but junk bytes after the header must not matter.
    val request = byteArrayOf(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 3, 1, 2, 3)
    val response = IosReloadHealthHandler.handleFrame(request)
    assertEquals(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE, response[0])
    assertTrue("\"containedCount\":0" in framePayload(response))
  }

  @Test
  fun cleanSnapshotOmitsTheOptionalFields() {
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertEquals("{\"containedCount\":0,\"reloadGeneration\":0}", json)
    assertFalse("lastContainedAt" in json)
    assertFalse("lastContainedKey" in json)
  }

  /**
   * The count of running recomposers reaches the host only when it is zero, the composition having stopped; a
   * running app's payload stays byte-identical, and a reader that throws is no reading at all.
   */
  @Test
  fun theHealthJsonSaysSoOnlyWhenNoRecomposerIsRunning() {
    IosReloadHealthRecorder.installRunningRecomposersReader { 1 }
    assertEquals(1, IosReloadHealthRecorder.snapshot().runningRecomposers)
    assertEquals(
      "{\"containedCount\":0,\"reloadGeneration\":0}",
      IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
    )
    IosReloadHealthRecorder.installRunningRecomposersReader { 0 }
    assertEquals(
      "{\"containedCount\":0,\"reloadGeneration\":0,\"runningRecomposers\":0}",
      IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
    )
    IosReloadHealthRecorder.installRunningRecomposersReader { error("no Compose") }
    assertNull(IosReloadHealthRecorder.snapshot().runningRecomposers)
    IosReloadHealthRecorder.installRunningRecomposersReader { 0 }
    IosReloadHealthRecorder.resetForTest()
    assertNull(IosReloadHealthRecorder.snapshot().runningRecomposers, "reset forgets the reader")
  }

  /**
   * The revert trio reaches the host, and a device that has never reverted emits byte-identical bytes to the
   * payload without it (pinned by [cleanSnapshotOmitsTheOptionalFields]), including the count, which is why
   * `revertedCount` is omit-until-non-zero unlike `containedCount`.
   */
  @Test
  fun theHealthJsonCarriesTheRevertTrioOnlyOnceOneHappened() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordRevert(key = "funKey=27181 gate-slot-shape-mismatch", atUnixMs = 987_654L)
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertTrue("\"revertedCount\":1" in json, "payload: $json")
    assertTrue("\"lastRevertedAt\":987654" in json, "payload: $json")
    assertTrue("\"lastRevertedKey\":\"funKey=27181 gate-slot-shape-mismatch\"" in json, "payload: $json")
    // The existing fields keep their exact spelling and order: an additive change, not a reshape.
    assertTrue(json.startsWith("{\"containedCount\":0,\"reloadGeneration\":1,"), "payload: $json")
  }

  /**
   * The loop-guard pressure reaches the host, and a device that has contained nothing this epoch emits
   * byte-identical bytes to the payload without the field (pinned by [cleanSnapshotOmitsTheOptionalFields]).
   *
   * `containedCount` is cumulative for the life of the process, so it cannot say how close the backstop is to
   * letting the next throw kill the app; this field can.
   */
  @Test
  fun theHealthJsonCarriesTheLoopGuardPressureOnlyOnceSomethingWasContained() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment(
      key = "IllegalStateException",
      atUnixMs = 111L,
      epochContains = 7L,
      epochBudget = 32L,
    )
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertTrue("\"containsThisEpoch\":7" in json, "payload: $json")
    assertTrue("\"containBudget\":32" in json, "payload: $json")

    // A new epoch zeroes it in lockstep with the backstop's own reset; otherwise the host would read last
    // epoch's pressure as this one's, which is worse than not sending it at all.
    IosReloadHealthRecorder.recordReloadApplied()
    val next = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertFalse("containsThisEpoch" in next, "a fresh epoch must carry no pressure: $next")
    assertFalse("containBudget" in next, "a fresh epoch must carry no budget: $next")
  }

  @Test
  fun containmentKeyIsJsonEscaped() {
    val json = IosReloadHealthHandler.buildHealthJson(
      IosReloadHealthSnapshot(
        containedCount = 1L,
        lastContainedAtUnixMs = 5L,
        lastContainedKey = "we\"ird\\key\nname",
        reloadGeneration = 1L,
      ),
    )
    assertTrue("\"lastContainedKey\":\"we\\\"ird\\\\key\\nname\"" in json, "escaped payload: $json")
  }

  @Test
  fun responseFrameDeclaresItsPayloadSizeBigEndian() {
    val response = IosReloadHealthHandler.encodeResponse(IosReloadHealthRecorder.snapshot())
    val declared = ((response[1].toInt() and 0xFF) shl 24) or
      ((response[2].toInt() and 0xFF) shl 16) or
      ((response[3].toInt() and 0xFF) shl 8) or
      (response[4].toInt() and 0xFF)
    assertEquals(response.size - 5, declared, "header size must match the actual payload")
  }

  private fun framePayload(frame: ByteArray): String = frame.decodeToString(5, frame.size)
}
