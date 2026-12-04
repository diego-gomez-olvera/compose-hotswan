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
package com.skydoves.compose.hotswan.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire-protocol announcement, and proof that every diagnosis it enables can actually fire.
 *
 * A version check that has never been seen to refuse is not a check. So every branch of
 * [Protocol.wireProtocolDiagnosis] is exercised with a skew that a released pair could really produce,
 * and the announcement is round-tripped through the real codec rather than asserted on a hand-built
 * object.
 */
class WireProtocolVersionTest {

  // ─── The constant itself ──────────────────────────────────────────────────────────────────────

  @Test
  fun wireProtocolVersion_isPinnedForTheKotlinNativeMirror() {
    // `hotswan-ios` is a separate Gradle build this module cannot depend on, so the value is duplicated
    // by hand in `OpStreamReloadCodec.WIRE_PROTOCOL_VERSION`. Pinned on both sides so a bump on one is a
    // test failure rather than a silent skew that only shows up on a device.
    assertEquals(1, Protocol.WIRE_PROTOCOL_VERSION)
    assertEquals(0x01, OpStreamCodec.REQ_EXT_TAG_V1)
  }

  // ─── The diagnosis, in both directions ────────────────────────────────────────────────────────

  @Test
  fun matchingVersions_produceNoDiagnosisAtAll() {
    assertNull(Protocol.wireProtocolDiagnosis(Protocol.WIRE_PROTOCOL_VERSION, "the iOS runtime"))
  }

  @Test
  fun aNewerPeer_isNamedAsASkewNotAsADecodeError() {
    val diagnosis = Protocol.wireProtocolDiagnosis(
      peerVersion = Protocol.WIRE_PROTOCOL_VERSION + 1,
      peerLabel = "the iOS runtime",
    )
    assertNotNull(diagnosis)
    assertTrue(diagnosis!!, diagnosis.contains("wire protocol mismatch"))
    assertTrue(diagnosis, diagnosis.contains("v${Protocol.WIRE_PROTOCOL_VERSION + 1}"))
    assertTrue(diagnosis, diagnosis.contains("v${Protocol.WIRE_PROTOCOL_VERSION}"))
    assertTrue(diagnosis, diagnosis.contains("newer"))
    // The remedy has to be actionable without knowing an internal knob.
    assertTrue(diagnosis, diagnosis.contains("Update the HotSwan Gradle plugin and the iOS runtime"))
    // It must not read as codec corruption.
    assertTrue(diagnosis, !diagnosis.contains("decode failed"))
  }

  @Test
  fun anOlderPeer_isNamedAsASkewInTheOtherDirection() {
    val diagnosis = Protocol.wireProtocolDiagnosis(
      peerVersion = Protocol.WIRE_PROTOCOL_VERSION - 1,
      peerLabel = "the HotSwan Gradle plugin",
      peerBuildVersion = "2.0.0",
    )
    assertNotNull(diagnosis)
    assertTrue(diagnosis!!, diagnosis.contains("older"))
    // The build version tells the user which artifact to update.
    assertTrue(diagnosis, diagnosis.contains("the HotSwan Gradle plugin (2.0.0)"))
  }

  @Test
  fun aPeerThatAnnouncedNothing_isReportedAsCannotTell_notAsAVerdict() {
    // Silence has two causes, a build older than negotiation and a reply that carried no optional
    // trailer, and a current runtime can produce the second. So the message must name both and must not
    // tell the user to update anything as though it knew. A confident wrong diagnosis is worse than a
    // plain `decode failed`.
    val diagnosis = Protocol.wireProtocolDiagnosis(null, "the iOS runtime")
    assertNotNull(diagnosis)
    assertTrue(diagnosis!!, diagnosis.contains("announced no wire-protocol version"))
    assertTrue(diagnosis, diagnosis.contains("cannot tell"))
    assertTrue(diagnosis, diagnosis.contains("no optional trailer"))
    // It is not asserted as a mismatch, and it does not order a one-sided update.
    assertTrue(diagnosis, !diagnosis.contains("wire protocol mismatch"))
    assertTrue(diagnosis, !diagnosis.contains("Update it"))
  }

  @Test
  fun aCleanOkIsNotMisreportedAsAnOldRuntime() {
    // A bare `Ok` carries no extension, so a current runtime announces nothing on it. Pin that the
    // message such a reply produces does not call the runtime old.
    val clean = Protocol.decodeOpStreamReloadResponse(
      Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Ok(1)),
    ) as Messages.OpStreamReloadResponse.Ok
    assertNull(clean.wireProtocolVersion)
    val diagnosis = Protocol.wireProtocolDiagnosis(clean.wireProtocolVersion, "the iOS runtime")!!
    assertTrue(diagnosis, diagnosis.contains("cannot tell"))
  }

  @Test
  fun aTruncatedExpectationCannotManufactureAVersion() {
    // `readTrailerString` consumes its four length bytes before rejecting an absurd length, so a
    // truncated trailer leaves the cursor inside the image string. Reading an announcement from there
    // would invent a version from the image token and could refuse a good reload over a number no host
    // sent. The read is gated on a successfully read expectation; this proves it.
    val full = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest("b", "v", emptyMap(), expectedImageId = "0xabc@img"),
    )
    val payload = full.copyOfRange(5, full.size)
    for (cut in 1 until payload.size) {
      // Some cuts land inside the stream map and throw; that is the existing contract and not what is
      // under test here. Only the cuts that still decode can fabricate anything.
      val decoded = runCatching {
        Protocol.decodeOpStreamReloadRequestFromPayload(payload.copyOfRange(0, payload.size - cut))
      }.getOrNull() ?: continue
      if (decoded.expectedImageId == null) {
        assertNull("cut $cut fabricated a version", decoded.wireProtocolVersion)
      }
    }
  }

  // ─── The announcement on the wire, end to end ─────────────────────────────────────────────────

  @Test
  fun aRequestThatPublishesAnExpectation_announcesThisCodecsVersion() {
    val frame = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest("b", "v", emptyMap(), expectedImageId = "0xabc@img"),
    )
    assertEquals(
      Protocol.WIRE_PROTOCOL_VERSION,
      Protocol.decodeOpStreamReloadRequest(frame).wireProtocolVersion,
    )
  }

  @Test
  fun aRequestWithoutAnExpectation_announcesNothing_andStaysOnThePreP41Layout() {
    // The gating is what keeps the cross-build golden vector valid; assert the consequence, not just the
    // field, so an encoder change that starts announcing unconditionally fails here.
    val plain = Messages.OpStreamReloadRequest("b", "v", emptyMap())
    val frame = Protocol.encodeOpStreamReloadRequest(plain)
    assertNull(Protocol.decodeOpStreamReloadRequest(frame).wireProtocolVersion)
    assertEquals(plain, Protocol.decodeOpStreamReloadRequest(frame))
  }

  @Test
  fun aHostCanAnnounceASkewedVersion_andItSurvivesTheRoundTrip() {
    // The seam the device-side refusal is tested through: an explicit override is how a test (or a
    // genuinely older or newer plugin) puts a different generation on the wire.
    val skewed = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest(
        "b",
        "v",
        emptyMap(),
        expectedImageId = "0xabc@img",
        wireProtocolVersion = 99,
      ),
    )
    val decoded = Protocol.decodeOpStreamReloadRequest(skewed)
    assertEquals(99, decoded.wireProtocolVersion)
    assertNotNull(Protocol.wireProtocolDiagnosis(decoded.wireProtocolVersion, "the HotSwan Gradle plugin"))
  }

  @Test
  fun anExtendedOkAnnouncesTheRuntimesVersion_andACleanOkStillAnnouncesNothing() {
    val extended = Protocol.decodeOpStreamReloadResponse(
      Protocol.encodeOpStreamReloadResponse(
        Messages.OpStreamReloadResponse.Ok(1, imageId = "0xabc@img"),
      ),
    ) as Messages.OpStreamReloadResponse.Ok
    assertEquals(Protocol.WIRE_PROTOCOL_VERSION, extended.wireProtocolVersion)

    // A clean Ok carries no extension at all (which keeps the golden response frame byte-identical across
    // the two builds), so it announces nothing and the host reports it as "announced no version".
    val clean = Protocol.decodeOpStreamReloadResponse(
      Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Ok(1)),
    ) as Messages.OpStreamReloadResponse.Ok
    assertNull(clean.wireProtocolVersion)
    assertTrue(
      Protocol.wireProtocolDiagnosis(clean.wireProtocolVersion, "the iOS runtime")!!
        .contains("announced no wire-protocol version"),
    )
  }

  @Test
  fun anOldHostReadingANewRuntimesExtendedOk_stillGetsItsImageAndReasons() {
    // The compatibility claim, asserted: the four announcement bytes sit after the reason map, so
    // everything an older reader looks for is byte for byte where it was.
    val payload = OpStreamCodec.encodeResponsePayload(
      Messages.OpStreamReloadResponse.Ok(
        installedCount = 2,
        rejectedFunKeys = listOf(7),
        imageId = "0xabc@img",
        rejectionReasons = mapOf(7 to "op #3 unregistered"),
      ),
    )
    // Drop the announcement: exactly what an older producer writes.
    val preP41 = payload.copyOfRange(0, payload.size - Int.SIZE_BYTES)
    val decoded = OpStreamCodec.decodeResponsePayload(preP41) as Messages.OpStreamReloadResponse.Ok
    assertEquals(2, decoded.installedCount)
    assertEquals(listOf(7), decoded.rejectedFunKeys)
    assertEquals("0xabc@img", decoded.imageId)
    assertEquals(mapOf(7 to "op #3 unregistered"), decoded.rejectionReasons)
    assertNull(decoded.wireProtocolVersion)
  }
}
