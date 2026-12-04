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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The image-identity half of the reload wire: [HotSwanImageIdentity], the `Ok` reply's identity and
 * rejection-reason trailer, and the two refusals ([OpStreamReloadHandler] / [LiteralPatchReloadHandler])
 * that keep a superseded image from reporting a green reload for a composition nobody is looking at.
 *
 * Without identity, a stale image would install the push and answer `Ok(1)`, indistinguishable on the wire
 * from the live image doing the same.
 */
class ImageIdentityWireTest {

  @BeforeTest
  fun setUp() {
    HotSwanImageIdentity.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosReloadRejectionRecorder.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    HotSwanImageIdentity.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosReloadRejectionRecorder.resetForTest()
  }

  // ── the identity itself ───────────────────────────────────────────────────────────────────────

  @Test
  fun anUninstalledIdentityStillDistinguishesThisImage() {
    // The fallback is derived from this image's own object, so it is never blank and never a constant a
    // second image could coincidentally publish: the property the whole scheme rests on.
    assertTrue(HotSwanImageIdentity.token.isNotBlank())
    assertTrue(HotSwanImageIdentity.token.startsWith("0x"), "token: ${HotSwanImageIdentity.token}")
    assertNull(HotSwanImageIdentity.installedToken, "nothing was installed")
  }

  @Test
  fun installedIdentityWinsAndABlankOneIsIgnored() {
    HotSwanImageIdentity.install("0xabc@Base.dylib")
    assertEquals("0xabc@Base.dylib", HotSwanImageIdentity.token)
    assertEquals("0xabc@Base.dylib", HotSwanImageIdentity.installedToken)
    HotSwanImageIdentity.install("   ")
    assertEquals("0xabc@Base.dylib", HotSwanImageIdentity.token, "a blank install must not erase an identity")
  }

  @Test
  fun ownershipIsUnknownWithoutAProbeAndWhenTheProbeFailsOrIsSilent() {
    assertIs<HotSwanImageOwnership.Unknown>(HotSwanImageIdentity.ownershipVerdict(), "no probe")
    HotSwanImageIdentity.installOwnerProbe { null }
    assertIs<HotSwanImageOwnership.Unknown>(HotSwanImageIdentity.ownershipVerdict(), "unreadable port file")
    HotSwanImageIdentity.installOwnerProbe { "" }
    assertIs<HotSwanImageOwnership.Unknown>(HotSwanImageIdentity.ownershipVerdict(), "blank image line")
    HotSwanImageIdentity.installOwnerProbe { error("boom") }
    assertIs<HotSwanImageOwnership.Unknown>(
      HotSwanImageIdentity.ownershipVerdict(),
      "a throwing diagnostic read must never become a refusal",
    )
  }

  @Test
  fun ownershipSeparatesTheOwnerFromASupersededImage() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xaaa@Base.dylib" }
    assertIs<HotSwanImageOwnership.Owner>(HotSwanImageIdentity.ownershipVerdict())
    HotSwanImageIdentity.installOwnerProbe { "0xbbb@hotswanreload3" }
    val verdict = assertIs<HotSwanImageOwnership.Superseded>(HotSwanImageIdentity.ownershipVerdict())
    assertEquals("0xbbb@hotswanreload3", verdict.ownerToken)
  }

  // ── the op-stream refusal ─────────────────────────────────────────────────────────────────────

  @Test
  fun theOkReplyNamesTheImageThatAnsweredIt() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    val response = OpStreamReloadHandler.handle(oneStreamRequest(), acceptingInstaller())
    val ok = assertIs<OpStreamReloadResponse.Ok>(response)
    assertEquals(1, ok.installedCount)
    // `Ok` must carry the image, or a reply from a stale image and a reply from the live one would be
    // byte-identical.
    assertEquals("0xaaa@Base.dylib", ok.imageId)
  }

  @Test
  fun aSupersededImageRefusesThePushAndInstallsNothing() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xbbb@hotswanreload3" }
    var installs = 0
    val response = OpStreamReloadHandler.handle(
      oneStreamRequest(),
      install = { _, _, _ -> installs++; true },
    )
    // Otherwise this would be `Ok(installedCount=1)`: a green reload for a disposed composition.
    val failed = assertIs<OpStreamReloadResponse.Failed>(response)
    assertEquals(0, installs, "a superseded image must install NOTHING")
    assertContains(failed.message, "superseded image")
    assertContains(
      failed.message,
      "0xbbb@hotswanreload3",
      message = "the message names the image that owns the port file",
    )
  }

  @Test
  fun aSupersededImageDoesNotSwallowTheRevertLatch() {
    // The latch is one-shot: a stale image consuming it would destroy the only report the live image's next
    // push had to make. Hence the identity guard runs before the latch read.
    IosReloadHealthRecorder.recordRevert("funKey=7 gate-slot-shape-mismatch", 1L, latchReason = "REVERTED: …")
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xbbb@hotswanreload3" }
    assertIs<OpStreamReloadResponse.Failed>(OpStreamReloadHandler.handle(oneStreamRequest(), acceptingInstaller()))
    // …and the latch is still there for whoever legitimately owns the port next.
    HotSwanImageIdentity.installOwnerProbe { "0xaaa@Base.dylib" }
    val restart = assertIs<OpStreamReloadResponse.RestartRequired>(
      OpStreamReloadHandler.handle(oneStreamRequest(), acceptingInstaller()),
    )
    assertEquals("REVERTED: …", restart.reason)
  }

  @Test
  fun anExplicitExpectedImageIdRefusesAMismatchAndAcceptsAMatch() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    val mismatch = OpStreamReloadHandler.handle(
      oneStreamRequest(expectedImageId = "0xbbb@hotswanreload3"),
      acceptingInstaller(),
    )
    val failed = assertIs<OpStreamReloadResponse.Failed>(mismatch)
    assertContains(failed.message, "wrong image")
    assertIs<OpStreamReloadResponse.Ok>(
      OpStreamReloadHandler.handle(oneStreamRequest(expectedImageId = "0xaaa@Base.dylib"), acceptingInstaller()),
    )
    assertIs<OpStreamReloadResponse.Ok>(
      OpStreamReloadHandler.handle(oneStreamRequest(), acceptingInstaller()),
      "an absent expectation keeps the pre-trailer behaviour",
    )
  }

  // ── the literal fast path shares the refusal ──────────────────────────────────────────────────

  @Test
  fun aSupersededImageRefusesALiteralPatchToo() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xbbb@hotswanreload3" }
    var applied = 0
    val response = LiteralPatchReloadHandler.handle(
      LiteralPatchReloadRequest(
        buildId = "b",
        pluginVersion = "2.0.0",
        patches = mapOf("Home.kt:412" to "24"),
        types = mapOf("Home.kt:412" to "int"),
      ),
      apply = { applied++; 1 },
    )
    // Otherwise `ok=true, patched=1`: a stale image's `registeredSites` still contains the key (its
    // composition did read it before being disposed), so the IDE would read a false green.
    assertEquals(0, applied, "nothing may be merged into a superseded image's overlay")
    assertTrue(!response.ok)
    assertEquals(0, response.patched)
    assertContains(response.message, "superseded image")
  }

  // ── the wire bytes ────────────────────────────────────────────────────────────────────────────

  @Test
  fun aCleanOkWithoutIdentityKeepsTheLegacyBytesExactly() {
    // The wire-compat pin: nothing new is written unless there is something new to say.
    val legacy = OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Ok(2))
    assertEquals(listOf<Byte>(28, 0, 0, 0, 5, 1, 0, 0, 0, 2), legacy.toList())
  }

  @Test
  fun theExtendedTrailerIsAlwaysPrecededByARejectedTrailerEvenWhenEmpty() {
    // The load-bearing rule: an old host takes the rejected-key branch on any remaining bytes, so the
    // extension must never be the first thing it meets there. Payload after `[tag][installedCount]`:
    // [rejectedCount:0][extTag:1][string imageId][reasonCount:0][wireProtocolVersion:4].
    val frame = OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Ok(1, imageId = "ab"))
    val payload = frame.copyOfRange(5, frame.size).toList()
    assertEquals(
      listOf<Byte>(
        1, // RESP_OK
        0, 0, 0, 1, // installedCount
        0, 0, 0, 0, // rejectedCount = 0  ← what keeps an old host in lockstep
        1, // ext tag (OK_EXT_TAG_V1)
        0, 0, 0, 2, 97, 98, // "ab"
        0, 0, 0, 0, // reasonCount = 0
        // The wire-protocol announcement, last inside the extension: an older host consumes `reasonCount`
        // entries and stops, so these four bytes are invisible to it.
        0, 0, 0, OpStreamReloadCodec.WIRE_PROTOCOL_VERSION.toByte(),
      ),
      payload,
    )
    // …and an old host's reader (available>=4 ⇒ read count, then `count` keys, then stop) sees an empty
    // rejected list and ignores the rest, modelled here exactly as `OpStreamCodec.readRejectedFunKeys`.
    assertEquals(emptyList(), legacyReadRejectedFunKeys(frame))
  }

  @Test
  fun theRejectedKeysStillComeFirstWhenBothTrailersArePresent() {
    val frame = OpStreamReloadCodec.encodeResponse(
      OpStreamReloadResponse.Ok(0, rejectedFunKeys = listOf(7, 9), imageId = "ab"),
    )
    assertEquals(listOf(7, 9), legacyReadRejectedFunKeys(frame), "an old host still reads the refused keys")
  }

  @Test
  fun rejectionReasonsRideTheExtendedTrailer() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    IosReloadRejectionRecorder.record(42, "op #3 (opcode 12): unregistered getter")
    val response = OpStreamReloadHandler.handle(oneStreamRequest(funKey = 42), install = { _, _, _ -> false })
    val ok = assertIs<OpStreamReloadResponse.Ok>(response)
    assertEquals(listOf(42), ok.rejectedFunKeys)
    // The wire names the reason too, not only the funKey: "which composable" and "why".
    assertEquals("op #3 (opcode 12): unregistered getter", ok.rejectionReasons[42])
    val payload = OpStreamReloadCodec.encodeResponse(ok).decodeToString()
    assertTrue("unregistered getter" in payload, "the reason must actually reach the wire")
  }

  @Test
  fun aDrainedReasonCannotLeakIntoTheNextPush() {
    IosReloadRejectionRecorder.record(42, "first push's reason")
    OpStreamReloadHandler.handle(oneStreamRequest(funKey = 42), install = { _, _, _ -> false })
    val second = assertIs<OpStreamReloadResponse.Ok>(
      OpStreamReloadHandler.handle(oneStreamRequest(funKey = 42), install = { _, _, _ -> false }),
    )
    assertTrue(second.rejectionReasons.isEmpty(), "reasons: ${second.rejectionReasons}")
  }

  @Test
  fun aStrayRecordForAnUnmentionedKeyIsDiscardedWithThePush() {
    IosReloadRejectionRecorder.record(999, "a direct install's reason, nobody asked for")
    OpStreamReloadHandler.handle(oneStreamRequest(funKey = 1), acceptingInstaller())
    assertNull(IosReloadRejectionRecorder.consume(999), "the push must clear what it did not report")
  }

  @Test
  fun theRejectionRecorderIsBounded() {
    repeat(IosReloadRejectionRecorder.MAX_PENDING + 20) { IosReloadRejectionRecorder.record(it, "why $it") }
    assertNull(IosReloadRejectionRecorder.consume(IosReloadRejectionRecorder.MAX_PENDING + 5), "past the cap")
    assertEquals("why 0", IosReloadRejectionRecorder.consume(0), "the earliest entries are the kept ones")
  }

  // ── the optional request trailer, over real bytes ─────────────────────────────────────────────

  @Test
  fun aRequestWithoutTheTrailerDecodesToNoExpectation() {
    val decoded = OpStreamReloadCodec.decodeRequest(requestFrame(expectedImageId = null))
    assertEquals(null, decoded?.expectedImageId)
    assertEquals(setOf(5), decoded?.streams?.keys?.toSet())
  }

  @Test
  fun aRequestWithTheTrailerDecodesTheExpectedImage() {
    val decoded = OpStreamReloadCodec.decodeRequest(requestFrame(expectedImageId = "0xaaa@Base.dylib"))
    assertEquals("0xaaa@Base.dylib", decoded?.expectedImageId)
    assertEquals(setOf(5), decoded?.streams?.keys?.toSet(), "the streams still decode alongside it")
  }

  @Test
  fun bytesBeyondTheDeclaredFrameSizeAreNotReadAsATrailer() {
    // The frame's declared size bounds the optional-trailer probe: trailing junk in the caller's buffer is
    // not part of this request and must not be mistaken for an expectation.
    val frame = requestFrame(expectedImageId = null) + byteArrayOf(0, 0, 0, 2, 104, 105)
    assertEquals(null, OpStreamReloadCodec.decodeRequest(frame)?.expectedImageId)
  }

  @Test
  fun aBlankTrailerDecodesToNoExpectationJustLikeTheJvmHalf() {
    // The KN/JVM decoder asymmetry, as an invariant: `[len:4 = 0]` decodes to `""` here and to `null` in
    // `:protocol` (`readTrailerString(input)?.takeIf { it.isNotBlank() }`). `""` is non-null, so without the
    // blank check `refuseIfNotThisImage` would compare it against this image's token and refuse every push.
    //
    // Latent: the only encoder on this wire is the JVM host's `OpStreamCodec.encodeRequestPayload`, which
    // drops a blank expectation before writing, so the frame below is hand-built because nothing ships it.
    val decoded = OpStreamReloadCodec.decodeRequest(requestFrame(expectedImageId = ""))
    assertEquals(null, decoded?.expectedImageId, "blank is not an expectation — it must read as absent")
    assertEquals(setOf(5), decoded?.streams?.keys?.toSet(), "the streams still decode alongside it")
  }

  @Test
  fun aBlankExpectationCannotRefuseAPushThatReachedTheRightImage() {
    // The consequence half, pinned at the boundary so it cannot pass against a handler that simply stopped
    // refusing: an expectation naming no image must not refuse the push with "wrong image".
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    val request = OpStreamReloadCodec.decodeRequest(requestFrame(expectedImageId = ""))
    assertNotNull(request)
    val ok = assertIs<OpStreamReloadResponse.Ok>(
      OpStreamReloadHandler.handle(request, acceptingInstaller()),
      "a blank expectation must behave exactly like an absent one, never as a mismatch",
    )
    assertEquals(1, ok.installedCount, "…and the stream must actually install, not merely avoid a Failed")
    // The other side of the boundary: a real, non-blank, wrong token must still be refused. Without this the
    // test above would pass against a handler that stopped checking identity altogether.
    assertIs<OpStreamReloadResponse.Failed>(
      OpStreamReloadHandler.handle(oneStreamRequest(expectedImageId = "0xbbb@Other"), acceptingInstaller()),
    )
    // …and the guard holds for a request built directly, not just one that came through the codec, which is
    // why the blank check lives in the handler and not only in `readRequestPayload`.
    assertIs<OpStreamReloadResponse.Ok>(
      OpStreamReloadHandler.handle(oneStreamRequest(expectedImageId = "   "), acceptingInstaller()),
      "a whitespace-only expectation names no image either, on every construction path",
    )
  }

  @Test
  fun aTruncatedTrailerRejectsTheWholeFrame() {
    // A declared-but-cut-off string must degrade to "keep the baseline", never to a partial read.
    val good = requestFrame(expectedImageId = "0xaaa")
    val truncated = good.copyOfRange(0, good.size - 3)
    // Re-declare the (now wrong) size so the frame still claims to hold the trailer.
    val size = truncated.size - 5
    truncated[1] = (size ushr 24).toByte()
    truncated[2] = (size ushr 16).toByte()
    truncated[3] = (size ushr 8).toByte()
    truncated[4] = size.toByte()
    assertNull(OpStreamReloadCodec.decodeRequest(truncated))
  }

  // ── helpers ───────────────────────────────────────────────────────────────────────────────────

  private fun acceptingInstaller(): OpStreamInstaller = { _, _, _ -> true }

  private fun oneStreamRequest(funKey: Int = 1, expectedImageId: String? = null) = OpStreamReloadRequest(
    buildId = "b",
    pluginVersion = "2.0.0",
    streams = mapOf(funKey to OpStream(intArrayOf(0, 0), arrayOf<Any?>("x"))),
    valueParamCounts = mapOf(funKey to 1),
    expectedImageId = expectedImageId,
  )

  /**
   * A minimal `0x1B` frame (buildId `"b"`, pluginVersion `"v"`, one empty stream at funKey 5) with the
   * optional `expectedImageId` trailer appended when non-null. Hand-built because this module has no request
   * encoder (the host's JVM `:protocol` owns that half).
   */
  private fun requestFrame(expectedImageId: String?): ByteArray {
    val body = ArrayList<Byte>()
    fun int(v: Int) {
      body.add((v ushr 24).toByte()); body.add((v ushr 16).toByte())
      body.add((v ushr 8).toByte()); body.add(v.toByte())
    }
    fun str(s: String) {
      val bytes = s.encodeToByteArray()
      int(bytes.size)
      for (b in bytes) body.add(b)
    }
    str("b") // buildId
    str("v") // pluginVersion
    int(1) // mapSize
    int(5) // funKey
    int(0) // ops count
    int(0) // const count
    body.add(1) // valueParamCount
    expectedImageId?.let { str(it) }
    val payload = body.toByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = 0x1B
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  /**
   * The shipped host's `Ok` trailer reader, re-implemented from `:protocol`'s
   * `OpStreamCodec.readRejectedFunKeys`: "≥4 bytes left ⇒ read a count, then that many keys, then stop".
   * Pinning the encoder against this is the backward-compatibility argument: an old host must still parse a
   * reply that carries the new extension.
   */
  private fun legacyReadRejectedFunKeys(frame: ByteArray): List<Int>? {
    var pos = 5 + 1 + 4 // frame header + RESP_OK tag + installedCount
    fun available() = frame.size - pos
    fun readInt(): Int {
      val v = ((frame[pos].toInt() and 0xFF) shl 24) or ((frame[pos + 1].toInt() and 0xFF) shl 16) or
        ((frame[pos + 2].toInt() and 0xFF) shl 8) or (frame[pos + 3].toInt() and 0xFF)
      pos += 4
      return v
    }
    if (available() < 4) return null
    val count = readInt()
    if (count < 0 || count > available() / 4) return null
    return List(count) { readInt() }
  }
}
