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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The device half of wire-protocol negotiation: its two refusals, each shown able to fire.
 *
 * A version check nobody has seen refuse is not a check, so both refusals are driven through real frame
 * bytes and their messages are asserted to be diagnoses. The fail-open cases are asserted not to refuse,
 * because a runtime that rejects every host it cannot interrogate would be a worse bug than a skew.
 */
class WireProtocolVersionTest {

  @BeforeTest
  fun reset() {
    HotSwanImageIdentity.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosReloadStatsRecorder.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    HotSwanImageIdentity.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosReloadStatsRecorder.resetForTest()
  }

  // ─── The mirrored constants ───────────────────────────────────────────────────────────────────

  @Test
  fun theWireConstantsMirrorTheJvmSpec() {
    // `:protocol` is a JVM module this one cannot depend on, so `Protocol.WIRE_PROTOCOL_VERSION` and
    // `OpStreamCodec.REQ_EXT_TAG_V1` are hand-duplicated here. Pinned on both sides so a bump on one is a test
    // failure rather than a skew that only shows up on a device.
    assertEquals(1, OpStreamReloadCodec.WIRE_PROTOCOL_VERSION)
    assertEquals(0x01, OpStreamReloadCodec.REQ_EXT_TAG_V1)
    assertEquals(0x1B.toByte(), OpStreamReloadCodec.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST)
  }

  // ─── Refusal 1: an unknown frame type ─────────────────────────────────────────────────────────

  @Test
  fun anUnknownFrameType_isRefusedByName_notAsADecodeFailure() {
    // 0x7E is a type from a generation this runtime predates. It must be refused as unknown, not handed to
    // the op-stream handler and reported as a malformed frame.
    val refusal = decodeFailure(OpStreamReloadHandler.refuseUnknownFrameType(0x7E))
    assertTrue(refusal.contains("unsupported frame type 0x7e"), refusal)
    assertTrue(refusal.contains("wire protocol v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION}"), refusal)
    assertTrue(refusal.contains("Nothing was installed"), refusal)
    assertTrue(refusal.contains("update both halves to the same"), refusal)
    // The point: it must not be phrased as codec corruption.
    assertFalse(refusal.contains("decode failed"), refusal)
  }

  @Test
  fun theUnknownTypeRefusal_namesEveryTypeThisRuntimeDoesServe() {
    // So a host reading the sentence can tell "you asked for something that does not exist here" from
    // "you asked for something that does, and it went wrong".
    val refusal = decodeFailure(OpStreamReloadHandler.refuseUnknownFrameType(0x7E))
    for (type in OpStreamReloadHandler.servedFrameTypes) {
      assertTrue(refusal.contains("0x${type.toInt().and(0xFF).toString(16)}"), "$type missing from: $refusal")
    }
    // …and the op-stream request id is among them, dispatched on its own id rather than as a fallback.
    assertTrue(OpStreamReloadCodec.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST in OpStreamReloadHandler.servedFrameTypes)
  }

  @Test
  fun aRealOpStreamFrame_isStillServed_andItsOwnDecodeFailuresStillReadAsDecodeFailures() {
    // The op-stream arm dispatches on its own id; the codec's genuine corruption reason must survive
    // unchanged, or the unknown-type refusal would swallow a real diagnosis.
    var installed = 0
    val ok = OpStreamReloadHandler.handleFrame(requestFrame(), { _, _, _ -> installed++; true })
    assertEquals(0x1C.toByte(), ok[0])
    assertEquals(0x01.toByte(), ok[5], "expected the Ok tag")
    assertEquals(1, installed)

    val truncated = requestFrame().copyOfRange(0, 12)
    val reason = decodeFailure(OpStreamReloadHandler.handleFrame(truncated, { _, _, _ -> true }))
    assertTrue(reason.contains("decode failed"), reason)
  }

  // ─── Refusal 2: a mismatched wire-protocol version ────────────────────────────────────────────

  @Test
  fun aHostAnnouncingADifferentWireVersion_isRefusedByName_andNothingIsInstalled() {
    var installed = 0
    val response = OpStreamReloadHandler.handle(
      request(wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1, pluginVersion = "2.4.0"),
      { _, _, _ -> installed++; true },
    )
    val failed = response as? OpStreamReloadResponse.Failed
      ?: error("a wire skew must be Failed (so the host falls back to the full reload), got $response")
    assertTrue(failed.message.contains("wire protocol mismatch"), failed.message)
    assertTrue(failed.message.contains("v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1}"), failed.message)
    assertTrue(failed.message.contains("v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION}"), failed.message)
    assertTrue(failed.message.contains("newer"), failed.message)
    // The runtime reads `pluginVersion` and names it, so the user knows which of the two artifacts to move.
    assertTrue(failed.message.contains("(2.4.0)"), failed.message)
    assertEquals(0, installed, "a refused push must install nothing")
  }

  @Test
  fun theSkewIsNamedInBothDirections() {
    val older = OpStreamReloadHandler.handle(
      request(wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION - 1),
      { _, _, _ -> true },
    ) as OpStreamReloadResponse.Failed
    assertTrue(older.message.contains("older"), older.message)
  }

  @Test
  fun aSkewedPushConsumesNothing_soTheRevertLatchSurvivesForTheNextRealPush() {
    // The latch is one-shot: if a version-skewed push ate it, the live host's next reload would lose the only
    // report the previous revert had to make. Same argument as the image guard's ordering.
    IosReloadHealthRecorder.recordRevert(
      key = "funKey=7 gate-slot-shape-mismatch",
      atUnixMs = 1L,
      latchReason = "REVERTED: a previous reload was thrown away post-settle",
    )
    OpStreamReloadHandler.handle(
      request(wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1),
      { _, _, _ -> true },
    )
    val next = OpStreamReloadHandler.handle(request(), { _, _, _ -> true })
    assertTrue(next is OpStreamReloadResponse.RestartRequired, "latch was consumed by the refused push: $next")
  }

  // ─── The fail-open half: silence must never become a refusal ─────────────────────────────────

  @Test
  fun aHostThatAnnouncesNothing_isServedExactlyAsBefore() {
    // An already-released plugin cannot announce retroactively. Refusing it would break every install in
    // the field to protect against a skew that has not been shown to exist.
    var installed = 0
    val response = OpStreamReloadHandler.handle(
      request(wireProtocolVersion = null),
      { _, _, _ -> installed++; true },
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "an unannounced host must not be refused: $response")
    assertEquals(1, installed)
  }

  @Test
  fun aMatchingHost_isServed() {
    val response = OpStreamReloadHandler.handle(
      request(wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION),
      { _, _, _ -> true },
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "$response")
  }

  // ─── The announcement on the wire ─────────────────────────────────────────────────────────────

  @Test
  fun anExtendedOkAnnouncesThisRuntimesWireVersion() {
    // The reciprocal channel: this is how a newer host learns an older runtime's generation without a new
    // round-trip, and the only reason it can name one instead of reporting a decode error.
    val payload = OpStreamReloadCodec.encodeResponse(
      OpStreamReloadResponse.Ok(installedCount = 1, imageId = "0xabc@img"),
    ).let { it.copyOfRange(5, it.size) }
    // [tag=0x01][installedCount:4][rejectedCount=0:4][extTag=0x01][string ""|imageId][reasonCount=0:4][ver:4]
    val version = readIntAt(payload, payload.size - 4)
    assertEquals(OpStreamReloadCodec.WIRE_PROTOCOL_VERSION, version)
  }

  @Test
  fun aCleanOkStillAnnouncesNothing_soTheGoldenResponseBytesAreUntouched() {
    // The extension is written only when the reply already has something to say. That keeps the cross-build
    // golden vector (which pins this encoder to the JVM decoder) byte-identical.
    val payload = OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Ok(installedCount = 2))
      .let { it.copyOfRange(5, it.size) }
    assertEquals(1 + 4, payload.size, "a clean Ok must stay [tag][installedCount] and nothing else")
  }

  @Test
  fun anAnnouncementRidesBehindTheExpectation_soAnOlderReaderStillStopsAfterTheImage() {
    // Feed the KN decoder the exact bytes a current host writes and check both trailers land.
    val frame = requestFrame(expectedImageId = "0xabc@img", wireProtocolVersion = 7)
    val decoded = OpStreamReloadCodec.decodeRequest(frame) ?: error("must decode")
    assertEquals("0xabc@img", decoded.expectedImageId)
    assertEquals(7, decoded.wireProtocolVersion)

    // Drop the announcement: exactly the bytes a host without negotiation produces. The expectation must survive.
    val unannounced = dropTrailingBytes(frame, 1 + 4)
    val old = OpStreamReloadCodec.decodeRequest(unannounced) ?: error("an unannounced frame must still decode")
    assertEquals("0xabc@img", old.expectedImageId)
    assertNull(old.wireProtocolVersion)
  }

  @Test
  fun anUnknownRequestExtensionTag_reportsNotAnnounced_ratherThanADeducedVersion() {
    // A newer host's trailer layout. Reading on would turn whatever follows into a version integer and could
    // refuse a good reload over a number the host never sent.
    val frame = requestFrame(expectedImageId = "0xabc@img", wireProtocolVersion = 7)
    frame[frame.size - (1 + 4)] = 0x7F
    val decoded = OpStreamReloadCodec.decodeRequest(frame) ?: error("must still decode")
    assertEquals("0xabc@img", decoded.expectedImageId)
    assertNull(decoded.wireProtocolVersion)
  }

  // ─── The runtime reads pluginVersion and reports it ──────────────────────────────────────────

  @Test
  fun everyPushRecordsThePluginThatSentIt_evenOneItRefuses() {
    // `pluginVersion` is recorded on every decoded push, refused ones included: a push refused for a wire
    // skew is exactly the one whose provenance a developer needs.
    OpStreamReloadHandler.handle(
      request(wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1, pluginVersion = "2.4.0"),
      { _, _, _ -> true },
    )
    val snapshot = IosReloadStatsRecorder.snapshot()
    assertEquals("2.4.0", snapshot.lastPushPluginVersion)
    assertEquals(OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1, snapshot.lastPushWireProtocolVersion)

    // …and it reaches the `0x14` stats JSON the IDE forwards verbatim to `/api/stats`.
    val json = IosAgentDrivingHandler.buildStatsJson(IosReloadHealthRecorder.snapshot(), snapshot)
    assertTrue(json.contains("\"pushPluginVersion\":\"2.4.0\""), json)
    assertTrue(
      json.contains("\"pushWireProtocolVersion\":${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1}"),
      json,
    )
  }

  @Test
  fun aRuntimeThatHasServedNoPushEmitsTheStatsJsonItAlwaysDid() {
    // Absent, never null-valued or blank: a runtime with nothing to report stays byte-identical, so an
    // existing consumer of this payload cannot be surprised by a field appearing empty.
    IosReloadStatsRecorder.resetForTest()
    val json = IosAgentDrivingHandler.buildStatsJson(
      IosReloadHealthRecorder.snapshot(),
      IosReloadStatsRecorder.snapshot(),
    )
    assertFalse(json.contains("pushPluginVersion"), json)
    assertFalse(json.contains("pushWireProtocolVersion"), json)
  }

  @Test
  fun aBlankPluginVersionIsRecordedAsUnknown_notAsAnEmptyString() {
    OpStreamReloadHandler.handle(request(pluginVersion = "   "), { _, _, _ -> true })
    assertNull(IosReloadStatsRecorder.snapshot().lastPushPluginVersion)
  }

  // ─── Fixtures ─────────────────────────────────────────────────────────────────────────────────

  private fun request(
    wireProtocolVersion: Int? = null,
    pluginVersion: String = "2.0.0",
  ): OpStreamReloadRequest = OpStreamReloadRequest(
    buildId = "b",
    pluginVersion = pluginVersion,
    streams = mapOf(1 to OpStream(intArrayOf(0), arrayOfNulls(0))),
    valueParamCounts = mapOf(1 to 0),
    expectedImageId = null,
    wireProtocolVersion = wireProtocolVersion,
  )

  /** A real `0x1B` frame, hand-built to the spec: the same shape the JVM encoder emits. */
  private fun requestFrame(
    expectedImageId: String? = null,
    wireProtocolVersion: Int? = null,
  ): ByteArray {
    val payload = ArrayList<Byte>()
    fun int(v: Int) {
      payload.add((v shr 24).toByte()); payload.add((v shr 16).toByte())
      payload.add((v shr 8).toByte()); payload.add(v.toByte())
    }
    fun str(s: String) {
      val bytes = s.encodeToByteArray()
      int(bytes.size)
      bytes.forEach { payload.add(it) }
    }
    str("b") // buildId
    str("2.0.0") // pluginVersion
    int(1) // mapSize
    int(1) // funKey
    int(1); int(0) // ops = [0]
    int(0) // constCount
    payload.add(0) // valueParamCount
    if (expectedImageId != null) {
      str(expectedImageId)
      if (wireProtocolVersion != null) {
        payload.add(OpStreamReloadCodec.REQ_EXT_TAG_V1.toByte())
        int(wireProtocolVersion)
      }
    }
    val body = payload.toByteArray()
    val frame = ByteArray(5 + body.size)
    frame[0] = OpStreamReloadCodec.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST
    frame[1] = (body.size shr 24).toByte()
    frame[2] = (body.size shr 16).toByte()
    frame[3] = (body.size shr 8).toByte()
    frame[4] = body.size.toByte()
    body.copyInto(frame, 5)
    return frame
  }

  /** Re-frame [frame] with [n] payload bytes removed, fixing the declared size (a shorter, valid frame). */
  private fun dropTrailingBytes(frame: ByteArray, n: Int): ByteArray {
    val newSize = frame.size - 5 - n
    val out = frame.copyOfRange(0, frame.size - n)
    out[1] = (newSize shr 24).toByte()
    out[2] = (newSize shr 16).toByte()
    out[3] = (newSize shr 8).toByte()
    out[4] = newSize.toByte()
    return out
  }

  private fun readIntAt(bytes: ByteArray, at: Int): Int =
    ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
      ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

  /**
   * Pull the `Failed` message out of an encoded `0x1C` response frame. Hand-decoded rather than routed through
   * a codec helper: this module only encodes responses (the JVM half decodes them), and a test that
   * re-implements the four bytes it is asserting about would prove nothing about the wire.
   */
  private fun decodeFailure(frame: ByteArray): String {
    assertEquals(0x1C.toByte(), frame[0], "a refusal must still be an OPSTREAM_RELOAD_RESPONSE frame")
    val payload = frame.copyOfRange(5, frame.size)
    assertEquals(0x03.toByte(), payload[0], "expected the Failed tag, payload was ${payload.toList()}")
    val len = readIntAt(payload, 1)
    return payload.copyOfRange(5, 5 + len).decodeToString()
  }
}
