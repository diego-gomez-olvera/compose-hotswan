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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The JVM side of the golden-byte pin for the op-stream reload codec.
 *
 * [GOLDEN_REQUEST_FRAME] / [GOLDEN_RESPONSE_FRAME] are hard-coded, hand-verified byte vectors. This
 * suite asserts the JVM encoder produces exactly those bytes and round-trips them. The Kotlin/Native suite
 * (`OpStreamReloadCodecTest` in `:hotswan-ios:interpreter-testbed`) hard-codes the identical arrays and
 * asserts its independent hand-written decoder consumes them to the expected `OpStream`, so the two
 * codecs are pinned byte for byte to one spec (a drift in endianness, UTF-8 or nesting fails one side).
 */
class OpStreamCodecTest {

  // ── funKeys: byte-identical to the runtime `hotswanFunKey` / the producer's `calleeKey`
  //    (`"<fqName>(<paramTypeFqns>)".hashCode()`); re-derived here so the golden documents its own ids.
  private fun funKey(fqName: String, vararg paramTypeFqNames: String): Int =
    "$fqName(${paramTypeFqNames.joinToString(",")})".hashCode()

  private val labelId = funKey("com.skydoves.compose.hotswan.reload.Label", "kotlin.String")
  private val badgeId = funKey("com.skydoves.compose.hotswan.reload.Badge", "kotlin.Int", "kotlin.Boolean")
  private val containerId = funKey("com.skydoves.compose.hotswan.reload.Container", "kotlin.Function2")

  // A fixed placeholder dispatch id for the value-class golden (the value-class const byte layout is what is
  // pinned, not the funKey derivation); keeps the hand-verified [GOLDEN_VALUE_CLASS_REQUEST_FRAME] tractable.
  private val leafId = 99

  // ── op-codes mirror `Interpreter.kt` (Kotlin/Native runtime).
  private val opInvokeComposable = 4
  private val opInvokeComposableContent = 6

  /**
   * The representative golden request: a Container-with-nested-Label stream (nested op-stream + a
   * String const) keyed by [containerId], plus a Badge typed stream (Int + Bool consts) keyed by
   * [badgeId]. Insertion order (Container, Badge) is the wire order: the encoder walks the map.
   */
  private fun goldenRequest(): Messages.OpStreamReloadRequest {
    val nested = Messages.SerializedOpStream(
      ops = intArrayOf(opInvokeComposable, labelId, 1, 0),
      consts = listOf(Messages.SerializedConst.StringConst("Nested")),
      valueParamCount = 1,
    )
    val container = Messages.SerializedOpStream(
      ops = intArrayOf(opInvokeComposableContent, containerId, 0),
      consts = listOf(Messages.SerializedConst.NestedConst(nested)),
      valueParamCount = 0,
    )
    val badge = Messages.SerializedOpStream(
      ops = intArrayOf(opInvokeComposable, badgeId, 2, 0, 1),
      consts = listOf(
        Messages.SerializedConst.IntConst(5),
        Messages.SerializedConst.BoolConst(true),
      ),
      valueParamCount = 2,
    )
    return Messages.OpStreamReloadRequest(
      buildId = "golden-build",
      pluginVersion = "2.0.0",
      streams = linkedMapOf(containerId to container, badgeId to badge),
    )
  }

  @Test
  fun encodeRequest_matchesGoldenBytes() {
    assertArrayEquals(GOLDEN_REQUEST_FRAME, Protocol.encodeOpStreamReloadRequest(goldenRequest()))
  }

  @Test
  fun decodeRequest_fromGoldenBytes_equalsGolden() {
    assertEquals(goldenRequest(), Protocol.decodeOpStreamReloadRequest(GOLDEN_REQUEST_FRAME))
  }

  @Test
  fun request_roundTrips() {
    val golden = goldenRequest()
    assertEquals(golden, Protocol.decodeOpStreamReloadRequest(Protocol.encodeOpStreamReloadRequest(golden)))
  }

  @Test
  fun decodeRequest_fromPayload_equalsGolden() {
    val payload = GOLDEN_REQUEST_FRAME.copyOfRange(5, GOLDEN_REQUEST_FRAME.size)
    assertEquals(goldenRequest(), Protocol.decodeOpStreamReloadRequestFromPayload(payload))
  }

  @Test
  fun encodeResponse_ok_matchesGoldenBytes() {
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME,
      Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Ok(2)),
    )
  }

  @Test
  fun decodeResponse_fromGoldenBytes_equalsOk() {
    assertEquals(
      Messages.OpStreamReloadResponse.Ok(2),
      Protocol.decodeOpStreamReloadResponse(GOLDEN_RESPONSE_FRAME),
    )
  }

  // ─── The `Ok` rejected-key trailer (wire-additive) ─────────────────────────────────────────────

  @Test
  fun encodeResponse_okWithNoRejections_isByteIdenticalToTheGolden() {
    // `null` (device did not report) and an empty list must both encode to the original frame, which
    // keeps an older device/host pairing byte-compatible in both directions.
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME,
      Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Ok(2, rejectedFunKeys = null)),
    )
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME,
      Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Ok(2, rejectedFunKeys = emptyList())),
    )
  }

  @Test
  fun encodeResponse_okWithRejections_appendsTheTrailerAfterAnUnchangedPrefix() {
    val frame = Protocol.encodeOpStreamReloadResponse(
      Messages.OpStreamReloadResponse.Ok(2, rejectedFunKeys = listOf(1213325929, -1357822601)),
    )
    // An older reader consumes `[type][size][tag][installedCount]` and stops; the bytes it looks at are
    // unchanged except for the frame `size` header, so it still decodes `Ok(2)` instead of throwing.
    // (Byte 1..4 = payload size, which legitimately grows; bytes 5..9 are the tag + count it reads.)
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME.copyOfRange(5, GOLDEN_RESPONSE_FRAME.size),
      frame.copyOfRange(5, 10),
    )
    assertEquals(
      Messages.OpStreamReloadResponse.Ok(2, listOf(1213325929, -1357822601)),
      Protocol.decodeOpStreamReloadResponse(frame),
    )
  }

  @Test
  fun decodeResponse_okWithoutTrailer_reportsNotReportedRatherThanEmpty() {
    // The version-skew signal: a device whose runtime predates the trailer sends none, and the host must
    // see `null` ("unknown"), never `emptyList()` ("nothing was rejected"), or a partial install would
    // read as a clean success.
    val decoded = Protocol.decodeOpStreamReloadResponse(GOLDEN_RESPONSE_FRAME)
    assertEquals(null, (decoded as Messages.OpStreamReloadResponse.Ok).rejectedFunKeys)
  }

  @Test
  fun decodeResponse_truncatedTrailer_degradesToNotReported() {
    // A malformed or truncated trailer must never throw out of the reload task; it degrades to "unknown",
    // which routes the host to its conservative branch.
    val good = Protocol.encodeOpStreamReloadResponse(
      Messages.OpStreamReloadResponse.Ok(2, rejectedFunKeys = listOf(7, 8, 9)),
    )
    val truncated = good.copyOfRange(0, good.size - 6) // chop into the middle of the funKey list
    val decoded = Protocol.decodeOpStreamReloadResponseFromPayload(truncated.copyOfRange(5, truncated.size))
    assertEquals(null, (decoded as Messages.OpStreamReloadResponse.Ok).rejectedFunKeys)
  }

  @Test
  fun response_roundTrips_allVariants() {
    for (resp in listOf(
      Messages.OpStreamReloadResponse.Ok(7),
      Messages.OpStreamReloadResponse.RestartRequired("buildId mismatch"),
      Messages.OpStreamReloadResponse.Failed("boom"),
    )) {
      assertEquals(resp, Protocol.decodeOpStreamReloadResponse(Protocol.encodeOpStreamReloadResponse(resp)))
    }
  }

  // ─── The `Ok` extension: image identity and rejection reasons ─────────────────────────────────
  //
  // The Kotlin/Native producer (`OpStreamReloadCodec.encodeResponse` in `hotswan-ios`) writes, after
  // `installedCount`:
  //   ( [rejectedCount:4][funKey:4 * n] )?      ← also written, empty, whenever the extension follows
  //   ( [extTag:1=0x01][string imageId][reasonCount:4]{ [funKey:4][string reason] }* )?
  // These pin this decoder against bytes laid out by that rule, not by our own encoder: a test that only
  // reads what it wrote cannot catch a layout disagreement.

  /** Big-endian `[len:4][utf8]`, exactly as both writers emit a string. */
  private fun wireString(value: String): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    return byteArrayOf(
      (bytes.size ushr 24).toByte(),
      (bytes.size ushr 16).toByte(),
      (bytes.size ushr 8).toByte(),
      bytes.size.toByte(),
    ) + bytes
  }

  private fun wireInt(value: Int): ByteArray = byteArrayOf(
    (value ushr 24).toByte(),
    (value ushr 16).toByte(),
    (value ushr 8).toByte(),
    value.toByte(),
  )

  /** `[type:1][size:4BE][payload]`: the `0x1C` response frame around a hand-built payload. */
  private fun responseFrame(payload: ByteArray): ByteArray =
    byteArrayOf(Protocol.FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE) + wireInt(payload.size) + payload

  @Test
  fun decodeResponse_extendedTrailerLaidOutByTheRuntimesRule_carriesImageIdAndReasons() {
    // Hand-built to the Kotlin/Native producer's layout: Ok(installedCount=1), one rejected key, then the extension.
    val payload = byteArrayOf(0x01) + wireInt(1) + // tag Ok, installedCount
      wireInt(1) + wireInt(101) + // rejectedCount=1, funKey 101
      byteArrayOf(0x01) + // extTag (OK_EXT_TAG_V1)
      wireString("0x7f8e04@ExampleApp.debug.dylib") +
      wireInt(1) + wireInt(101) + wireString("op #4: unregistered EXIT id 8812")
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload))
    assertEquals(
      Messages.OpStreamReloadResponse.Ok(
        installedCount = 1,
        rejectedFunKeys = listOf(101),
        imageId = "0x7f8e04@ExampleApp.debug.dylib",
        rejectionReasons = mapOf(101 to "op #4: unregistered EXIT id 8812"),
      ),
      decoded,
    )
  }

  @Test
  fun decodeResponse_extendedTrailerAfterAnEMPTYRejectedTrailer_isStillRead() {
    // The backward-compatibility rule: the extension is preceded by `[rejectedCount:0]` even with nothing
    // rejected, so an older reader consumes the zero-length list and stops instead of reading `[extTag]…`
    // as a rejected count. A device that stamps only its identity produces exactly these bytes.
    val payload = byteArrayOf(0x01) + wireInt(2) +
      wireInt(0) + // rejectedCount = 0, present only because the extension follows
      byteArrayOf(0x01) + wireString("0x91aa20@hotswanreload7") + wireInt(0)
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload)) as Messages.OpStreamReloadResponse.Ok
    assertEquals(2, decoded.installedCount)
    assertEquals(emptyList<Int>(), decoded.rejectedFunKeys)
    assertEquals("0x91aa20@hotswanreload7", decoded.imageId)
    assertEquals(emptyMap<Int, String>(), decoded.rejectionReasons)
  }

  @Test
  fun decodeResponse_extensionWithReasonsButNoImageId_readsTheBlankSlotAsUnknown() {
    // The producer writes `imageId ?: ""`: a blank slot means "no identity", never a token to compare.
    val payload = byteArrayOf(0x01) + wireInt(0) +
      wireInt(1) + wireInt(7) +
      byteArrayOf(0x01) + wireString("") +
      wireInt(1) + wireInt(7) + wireString("arity 3 has no interpreter")
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload)) as Messages.OpStreamReloadResponse.Ok
    assertEquals(null, decoded.imageId)
    assertEquals(mapOf(7 to "arity 3 has no interpreter"), decoded.rejectionReasons)
  }

  @Test
  fun decodeResponse_unknownExtensionTag_isIgnoredRatherThanMisParsed() {
    // A newer generation's layout is unreadable by construction; stopping keeps the head and rejected keys,
    // which are still valid, instead of inventing an imageId out of the next four bytes.
    val payload = byteArrayOf(0x01) + wireInt(1) +
      wireInt(1) + wireInt(55) +
      byteArrayOf(0x02) + wireString("whatever a v2 extension carries")
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload)) as Messages.OpStreamReloadResponse.Ok
    assertEquals(1, decoded.installedCount)
    assertEquals(listOf(55), decoded.rejectedFunKeys)
    assertEquals(null, decoded.imageId)
    assertEquals(emptyMap<Int, String>(), decoded.rejectionReasons)
  }

  @Test
  fun decodeResponse_truncatedExtension_degradesInsteadOfThrowing() {
    // Every truncation point must degrade, never throw: a malformed reply may not fail the reload task
    // with a stack trace. Chop the full frame at every offset past the head and decode each prefix.
    val full = Protocol.encodeOpStreamReloadResponse(
      Messages.OpStreamReloadResponse.Ok(
        installedCount = 1,
        rejectedFunKeys = listOf(3, 4),
        imageId = "0xabc@img",
        rejectionReasons = mapOf(3 to "bad op", 4 to "unknown id"),
      ),
    )
    // From the end of the mandatory head onwards. `[tag][installedCount]` is declared, not optional: a
    // payload shorter than 5 bytes is not an `Ok` at all, and reading it throws.
    for (cut in 10..full.size) {
      val payload = full.copyOfRange(5, cut)
      val decoded = Protocol.decodeOpStreamReloadResponseFromPayload(payload)
      assertEquals(
        "a prefix of length $cut must still decode as an Ok",
        1,
        (decoded as Messages.OpStreamReloadResponse.Ok).installedCount,
      )
    }
  }

  @Test
  fun decodeResponse_absurdReasonCount_isRefusedBeforeAllocating() {
    // A hostile or corrupt count must be bounded against the remaining bytes, not trusted.
    val payload = byteArrayOf(0x01) + wireInt(1) + wireInt(0) +
      byteArrayOf(0x01) + wireString("0xabc@img") + wireInt(Int.MAX_VALUE)
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload)) as Messages.OpStreamReloadResponse.Ok
    assertEquals("0xabc@img", decoded.imageId)
    assertEquals(emptyMap<Int, String>(), decoded.rejectionReasons)
  }

  @Test
  fun encodeResponse_extendedOk_writesTheEmptyRejectedTrailerFirst() {
    // The encoder must obey the same ordering rule as the Kotlin/Native producer, or an older host mis-parses.
    val frame = Protocol.encodeOpStreamReloadResponse(
      Messages.OpStreamReloadResponse.Ok(installedCount = 2, imageId = "0xabc@img"),
    )
    val payload = frame.copyOfRange(5, frame.size)
    assertArrayEquals(
      "payload must be [tag][installedCount][rejectedCount=0][extTag][string imageId][reasonCount=0]" +
        "[wireProtocolVersion]",
      byteArrayOf(0x01) + wireInt(2) + wireInt(0) +
        byteArrayOf(OpStreamCodec.OK_EXT_TAG_V1.toByte()) + wireString("0xabc@img") + wireInt(0) +
        wireInt(Protocol.WIRE_PROTOCOL_VERSION),
      payload,
    )
    // The bytes an older reader looks at (`[tag][installedCount]`) are untouched.
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME.copyOfRange(5, GOLDEN_RESPONSE_FRAME.size),
      frame.copyOfRange(5, 10),
    )
  }

  @Test
  fun encodeResponse_withoutExtension_isStillByteIdenticalToTheGolden() {
    // A clean reload (no rejections, no identity, no reasons) must not grow a single byte.
    assertArrayEquals(
      GOLDEN_RESPONSE_FRAME,
      Protocol.encodeOpStreamReloadResponse(
        Messages.OpStreamReloadResponse.Ok(2, rejectedFunKeys = null, imageId = null),
      ),
    )
  }

  @Test
  fun extendedOk_roundTrips() {
    val extended = Messages.OpStreamReloadResponse.Ok(
      installedCount = 3,
      rejectedFunKeys = listOf(11, -22),
      imageId = "0x7f8e04@ExampleApp.debug.dylib",
      rejectionReasons = mapOf(11 to "op #4 malformed", -22 to "no interpreter for arity 3"),
      // The encoder stamps the codec's own version when the caller leaves it null (see
      // `Messages.OpStreamReloadResponse.Ok.wireProtocolVersion`), so the round-trip only matches when
      // the expectation includes it: an extended reply always announces.
      wireProtocolVersion = Protocol.WIRE_PROTOCOL_VERSION,
    )
    assertEquals(extended, Protocol.decodeOpStreamReloadResponse(Protocol.encodeOpStreamReloadResponse(extended)))
  }

  @Test
  fun extendedOk_reportsItsRejectionsEvenWhenTheCallerSaidNull() {
    // Stated consequence of the ordering rule: an extension always carries the (possibly empty) rejected
    // trailer, so `null` ("did not report") is not representable alongside one. A runtime new enough to
    // stamp its identity is new enough to name its refusals, so the empty list is the truthful reading.
    val decoded = Protocol.decodeOpStreamReloadResponse(
      Protocol.encodeOpStreamReloadResponse(
        Messages.OpStreamReloadResponse.Ok(1, rejectedFunKeys = null, imageId = "0xabc@img"),
      ),
    ) as Messages.OpStreamReloadResponse.Ok
    assertEquals(emptyList<Int>(), decoded.rejectedFunKeys)
    assertEquals("0xabc@img", decoded.imageId)
  }

  // ─── The optional request `expectedImageId` trailer ────────────────────────────────────────────

  @Test
  fun encodeRequest_withoutExpectedImageId_isByteIdenticalToTheGolden() {
    assertArrayEquals(GOLDEN_REQUEST_FRAME, Protocol.encodeOpStreamReloadRequest(goldenRequest()))
  }

  @Test
  fun encodeRequest_withExpectedImageId_appendsItAfterAnUnchangedPrefix() {
    val expected = "0x7f8e04@ExampleApp.debug.dylib"
    val request = Messages.OpStreamReloadRequest(
      buildId = "golden-build",
      pluginVersion = "2.0.0",
      streams = goldenRequest().streams,
      expectedImageId = expected,
    )
    val frame = Protocol.encodeOpStreamReloadRequest(request)
    // The trailer region is `[string expectedImageId][reqExtTag][wireProtocolVersion:4]`: the
    // announcement rides behind the expectation, never in front of it, so a device that knows only the
    // expectation reads its string and stops (see `OpStreamCodec`'s ordering rules).
    val trailer = wireString(expected) + byteArrayOf(OpStreamCodec.REQ_EXT_TAG_V1.toByte()) +
      wireInt(Protocol.WIRE_PROTOCOL_VERSION)
    // Everything before the trailer is byte-for-byte the golden payload (only the size header grows), so
    // a device that predates the trailer decodes the stream map exactly as it always did.
    assertArrayEquals(
      GOLDEN_REQUEST_FRAME.copyOfRange(5, GOLDEN_REQUEST_FRAME.size),
      frame.copyOfRange(5, frame.size - trailer.size),
    )
    assertArrayEquals(trailer, frame.copyOfRange(frame.size - trailer.size, frame.size))
    // The encoder stamped the version the caller left null, so the decoded request equals the one that
    // went out on the wire, not the one built.
    assertEquals(
      Messages.OpStreamReloadRequest(
        buildId = "golden-build",
        pluginVersion = "2.0.0",
        streams = goldenRequest().streams,
        expectedImageId = expected,
        wireProtocolVersion = Protocol.WIRE_PROTOCOL_VERSION,
      ),
      Protocol.decodeOpStreamReloadRequest(frame),
    )
  }

  @Test
  fun decodeRequest_withoutTheTrailer_reportsNoExpectation() {
    assertEquals(null, Protocol.decodeOpStreamReloadRequest(GOLDEN_REQUEST_FRAME).expectedImageId)
  }

  @Test
  fun decodeRequest_truncatedExpectedImageId_degradesToNoExpectation() {
    val full = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest("b", "v", emptyMap(), expectedImageId = "0xabc@img"),
    )
    // Cut past the whole announcement (`[tag:1][version:4]`) and into the image string before it, since
    // the announcement sits at the end.
    val truncated = full.copyOfRange(5, full.size - (1 + Int.SIZE_BYTES + 3))
    assertEquals(null, Protocol.decodeOpStreamReloadRequestFromPayload(truncated).expectedImageId)
  }

  @Test
  fun decodeRequest_truncatedWireProtocolAnnouncement_degradesToNotAnnounced() {
    // A half-written announcement must never take the expectation down with it, and must never throw:
    // the request it rides on is still perfectly installable, and "I could not read your version" is
    // exactly the state `null` already means.
    val full = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest("b", "v", emptyMap(), expectedImageId = "0xabc@img"),
    )
    for (cut in 1..(1 + Int.SIZE_BYTES)) {
      val decoded = Protocol.decodeOpStreamReloadRequestFromPayload(full.copyOfRange(5, full.size - cut))
      assertEquals("cut $cut", "0xabc@img", decoded.expectedImageId)
      assertEquals("cut $cut", null, decoded.wireProtocolVersion)
    }
  }

  @Test
  fun decodeRequest_unknownRequestExtensionTag_stopsInsteadOfMisreading() {
    // A newer host's trailer layout, opened by a tag this build does not know. Reading on would decode
    // whatever follows as a version integer and could refuse a valid reload over a number the peer never
    // sent, so an unknown tag reports "not announced" and the push proceeds.
    val full = Protocol.encodeOpStreamReloadRequest(
      Messages.OpStreamReloadRequest("b", "v", emptyMap(), expectedImageId = "0xabc@img"),
    )
    val payload = full.copyOfRange(5, full.size)
    payload[payload.size - (1 + Int.SIZE_BYTES)] = 0x7F // a tag from a generation this build cannot read
    val decoded = Protocol.decodeOpStreamReloadRequestFromPayload(payload)
    assertEquals("0xabc@img", decoded.expectedImageId)
    assertEquals(null, decoded.wireProtocolVersion)
  }

  @Test
  fun decodeResponse_corruptImageIdSlot_abandonsTheWholeExtension() {
    // The producer always writes the image slot after the tag, so a slot that does not read means the
    // trailer is corrupt. Continuing would read the reason map from a misaligned offset and fabricate an
    // explanation for why an edit did not land, which is worse than no explanation.
    val payload = byteArrayOf(0x01) + wireInt(1) + wireInt(0) +
      byteArrayOf(0x01) + wireInt(9999) + // a length far past what remains
      wireInt(1) + wireInt(42) + wireString("this must NOT be read as a reason")
    val decoded = Protocol.decodeOpStreamReloadResponse(responseFrame(payload)) as Messages.OpStreamReloadResponse.Ok
    assertEquals(1, decoded.installedCount)
    assertEquals(null, decoded.imageId)
    assertEquals(emptyMap<Int, String>(), decoded.rejectionReasons)
  }

  @Test
  fun encodeRequest_blankExpectedImageId_publishesNoExpectationAtAll() {
    // The device reads this trailer by presence and then refuses any push whose expectation is not its
    // own token. A blank expectation would match no image and get every push refused, so it must be
    // indistinguishable from "no expectation", not written as an empty string.
    for (blank in listOf("", "   ")) {
      val frame = Protocol.encodeOpStreamReloadRequest(
        Messages.OpStreamReloadRequest("golden-build", "2.0.0", goldenRequest().streams, expectedImageId = blank),
      )
      assertArrayEquals("`$blank` must not reach the wire", GOLDEN_REQUEST_FRAME, frame)
      assertEquals(null, Protocol.decodeOpStreamReloadRequest(frame).expectedImageId)
    }
  }

  @Test
  fun okExtensionTag_matchesTheKotlinNativeProducer() {
    // `hotswan-ios` is a separate Gradle build this module cannot depend on, so the tag is duplicated.
    // Pinned here so a change on either side is a test failure rather than a silent mis-parse.
    assertEquals(0x01, OpStreamCodec.OK_EXT_TAG_V1)
  }

  @Test
  fun emptyStreams_roundTrips() {
    val empty = Messages.OpStreamReloadRequest("b", "v", emptyMap())
    assertEquals(empty, Protocol.decodeOpStreamReloadRequest(Protocol.encodeOpStreamReloadRequest(empty)))
  }

  // ── VALUE_CLASS const (0x05): transport for `Color(0xFF……)` op-streams ──────────────────────────────

  /**
   * The value-class golden: a single Leaf stream `Leaf("x", Color(0xFF1B1F3B))`, ops
   * `[OP_INVOKE_COMPOSABLE, leafId, 2, 0, 1]`, consts `[String "x", ValueClass(kind=1 Color, bits=0xFF1B1F3B)]`.
   * The `0xFF1B1F3B` (= 4279967547) is a full 32-bit ARGB, deliberately beyond Int range, so the 8-byte-`Long`
   * wire path is exercised. [GOLDEN_VALUE_CLASS_REQUEST_FRAME] is duplicated byte for byte in the Kotlin/Native
   * suite (`OpStreamReloadCodecValueClassTest` in `:interpreter-runtime-native`) as the cross-implementation pin.
   */
  private fun goldenValueClassRequest(): Messages.OpStreamReloadRequest {
    val leaf = Messages.SerializedOpStream(
      ops = intArrayOf(opInvokeComposable, leafId, 2, 0, 1),
      consts = listOf(
        Messages.SerializedConst.StringConst("x"),
        Messages.SerializedConst.ValueClassConst(kind = 1, bits = 0xFF1B1F3B),
      ),
      valueParamCount = 2,
    )
    return Messages.OpStreamReloadRequest(
      buildId = "vc",
      pluginVersion = "2.0.0",
      streams = linkedMapOf(leafId to leaf),
    )
  }

  @Test
  fun encodeValueClassRequest_matchesGoldenBytes() {
    assertArrayEquals(
      GOLDEN_VALUE_CLASS_REQUEST_FRAME,
      Protocol.encodeOpStreamReloadRequest(goldenValueClassRequest()),
    )
  }

  @Test
  fun decodeValueClassRequest_fromGoldenBytes_equalsGolden() {
    assertEquals(
      goldenValueClassRequest(),
      Protocol.decodeOpStreamReloadRequest(GOLDEN_VALUE_CLASS_REQUEST_FRAME),
    )
  }

  @Test
  fun valueClassRequest_roundTrips() {
    val golden = goldenValueClassRequest()
    assertEquals(golden, Protocol.decodeOpStreamReloadRequest(Protocol.encodeOpStreamReloadRequest(golden)))
    // Spot-check the decoded const is the full-range Long (not narrowed) at its pool slot.
    val vc = golden.streams.getValue(99).consts[1] as Messages.SerializedConst.ValueClassConst
    assertEquals(1, vc.kind)
    assertEquals(0xFF1B1F3BL, vc.bits)
  }

  // ── FLOAT/LONG/DOUBLE consts (0x06/0x07/0x08): transport for `weight(1f)` / `alpha=0.3f` ──────────────

  /**
   * The primitive-const golden: a single Leaf stream that value-stack-invokes with three raw-primitive consts:
   * ops `[OP_LOAD_CONST 0, OP_LOAD_CONST 1, OP_LOAD_CONST 2, OP_INVOKE_COMPOSABLE_STACK leafId, 3]`, consts
   * `[Float 1.5f, Long 0x0102030405060708, Double 2.5]`. The Long deliberately spans all 8 bytes and the
   * Float/Double carry exact IEEE-754 raw bits, exercising the `toRawBits`→BE wire path.
   * [GOLDEN_PRIMITIVE_REQUEST_FRAME] is duplicated byte for byte in the Kotlin/Native suite
   * (`OpStreamReloadCodecPrimitiveConstTest` in `:interpreter-runtime-native`) as the cross-implementation pin.
   */
  private fun goldenPrimitiveRequest(): Messages.OpStreamReloadRequest {
    val leaf = Messages.SerializedOpStream(
      ops = intArrayOf(7, 0, 7, 1, 7, 2, 9, leafId, 3),
      consts = listOf(
        Messages.SerializedConst.FloatConst(1.5f),
        Messages.SerializedConst.LongConst(0x0102030405060708L),
        Messages.SerializedConst.DoubleConst(2.5),
      ),
      valueParamCount = 0,
    )
    return Messages.OpStreamReloadRequest("pc", "2.0.0", linkedMapOf(leafId to leaf))
  }

  @Test
  fun encodePrimitiveRequest_matchesGoldenBytes() {
    assertArrayEquals(
      GOLDEN_PRIMITIVE_REQUEST_FRAME,
      Protocol.encodeOpStreamReloadRequest(goldenPrimitiveRequest()),
    )
  }

  @Test
  fun decodePrimitiveRequest_fromGoldenBytes_equalsGolden() {
    assertEquals(
      goldenPrimitiveRequest(),
      Protocol.decodeOpStreamReloadRequest(GOLDEN_PRIMITIVE_REQUEST_FRAME),
    )
  }

  @Test
  fun primitiveConsts_roundTrip_bitExact() {
    // NaN / -0.0 / subnormal / full-range Long: the raw-bits path must be bit-exact (not canonicalizing).
    for (v in listOf(0f, -0.0f, 1.5f, Float.NaN, Float.NEGATIVE_INFINITY, Float.MIN_VALUE)) {
      val decoded = roundTripConst(Messages.SerializedConst.FloatConst(v)) as Messages.SerializedConst.FloatConst
      assertEquals(v.toRawBits(), decoded.value.toRawBits())
    }
    for (v in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0102030405060708L)) {
      assertEquals(v, (roundTripConst(Messages.SerializedConst.LongConst(v)) as Messages.SerializedConst.LongConst).value)
    }
    for (v in listOf(0.0, -0.0, 2.5, Double.NaN, Double.POSITIVE_INFINITY, Double.MIN_VALUE)) {
      val decoded = roundTripConst(Messages.SerializedConst.DoubleConst(v)) as Messages.SerializedConst.DoubleConst
      assertEquals(v.toRawBits(), decoded.value.toRawBits())
    }
  }

  /** Round-trip a single const through a one-stream request and pull it back out of the pool. */
  private fun roundTripConst(const: Messages.SerializedConst): Messages.SerializedConst {
    val stream = Messages.SerializedOpStream(intArrayOf(7, 0), listOf(const), 0)
    val req = Messages.OpStreamReloadRequest("b", "v", linkedMapOf(1 to stream))
    return Protocol.decodeOpStreamReloadRequest(Protocol.encodeOpStreamReloadRequest(req))
      .streams.getValue(1).consts.single()
  }

  companion object {
    /**
     * The shared golden request frame `[0x1B][size:4BE][payload]`. This exact array is duplicated in the
     * Kotlin/Native suite (`OpStreamReloadCodecTest`) as the cross-implementation pin. Hand-verified byte layout:
     * `[0x1B]` type; `0x83`=131 payload size; `"golden-build"`; `"2.0.0"`; mapSize=2;
     * (Container funKey + `[OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0]` + NESTED(`[OP_INVOKE_COMPOSABLE,
     * LABEL_ID, 1, 0]` + String "Nested", vpc 1), vpc 0); (Badge funKey + `[OP_INVOKE_COMPOSABLE, BADGE_ID,
     * 2, 0, 1]` + Int 5 + Bool true, vpc 2).
     */
    val GOLDEN_REQUEST_FRAME: ByteArray = byteArrayOf(
      27, 0, 0, 0, -125, 0, 0, 0, 12, 103, 111, 108,
      100, 101, 110, 45, 98, 117, 105, 108, 100, 0, 0, 0,
      5, 50, 46, 48, 46, 48, 0, 0, 0, 2, 46, -67, 57, -43, 0, 0, 0, 3, 0, 0, 0, 6, 46, -67, 57, -43, 0, 0, 0, 0, 0, 0, 0, 1, 4, 0,
      0, 0, 4, 0, 0, 0, 4, 75, -41, 11, 95, 0,
      0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 3,
      0, 0, 0, 6, 78, 101, 115, 116, 101, 100, 1, 0,
      88, -31, 56, 73, 0, 0, 0, 5, 0, 0, 0, 4,
      88, -31, 56, 73, 0, 0, 0, 2, 0, 0, 0, 0,
      0, 0, 0, 1, 0, 0, 0, 2, 1, 0, 0, 0,
      5, 2, 1, 2,
    )

    /** The shared golden response frame `[0x1C][size:4BE][0x01 Ok][installedCount=2]`. Duplicated in the Kotlin/Native suite. */
    val GOLDEN_RESPONSE_FRAME: ByteArray = byteArrayOf(
      28, 0, 0, 0, 5, 1, 0, 0, 0, 2,
    )

    /**
     * The shared value-class golden request frame, duplicated byte for byte in the Kotlin/Native suite
     * (`OpStreamReloadCodecValueClassTest`). Hand-verified layout (73 bytes; payload 68 = 0x44):
     *  `[0x1B]` type; size 68; buildId `"vc"`; pluginVersion `"2.0.0"`; mapSize 1;
     *  (funKey 99; ops `[4, 99, 2, 0, 1]`; consts: STRING `"x"` (tag 0x03) + VALUE_CLASS (tag 0x05, kind 1,
     *  bits 0xFF1B1F3B = big-endian `00 00 00 00 FF 1B 1F 3B`); valueParamCount 2).
     */
    val GOLDEN_VALUE_CLASS_REQUEST_FRAME: ByteArray = byteArrayOf(
      27, 0, 0, 0, 68, // [type 0x1B][size 68 BE]
      0, 0, 0, 2, 118, 99, // buildId "vc"
      0, 0, 0, 5, 50, 46, 48, 46, 48, // pluginVersion "2.0.0"
      0, 0, 0, 1, // mapSize 1
      0, 0, 0, 99, // funKey 99
      0, 0, 0, 5, // ops count 5
      0, 0, 0, 4, // OP_INVOKE_COMPOSABLE
      0, 0, 0, 99, // leafId
      0, 0, 0, 2, // argCount 2
      0, 0, 0, 0, // const idx 0
      0, 0, 0, 1, // const idx 1
      0, 0, 0, 2, // const count 2
      3, 0, 0, 0, 1, 120, // const[0] STRING "x" (tag 0x03, len 1, 'x')
      5, 1, 0, 0, 0, 0, -1, 27, 31, 59, // const[1] VALUE_CLASS (tag 0x05, kind 1, bits 0xFF1B1F3B BE)
      2, // valueParamCount 2
    )

    /**
     * The shared primitive-const golden request frame (FLOAT/LONG/DOUBLE tags 0x06/0x07/0x08), duplicated
     * byte for byte in the Kotlin/Native suite (`OpStreamReloadCodecPrimitiveConstTest`). Hand-verified layout
     * (96 bytes; payload 91 = 0x5B): `[0x1B]` type; size 91; buildId `"pc"`; pluginVersion `"2.0.0"`;
     * mapSize 1; (funKey 99; ops count 9 `[7,0, 7,1, 7,2, 9,99, 3]`; const count 3:
     *  FLOAT (tag 0x06, `3F C0 00 00` = 1.5f raw bits BE) +
     *  LONG (tag 0x07, `01 02 03 04 05 06 07 08` int64 BE) +
     *  DOUBLE (tag 0x08, `40 04 00 00 00 00 00 00` = 2.5 raw bits BE); valueParamCount 0).
     */
    val GOLDEN_PRIMITIVE_REQUEST_FRAME: ByteArray = byteArrayOf(
      27, 0, 0, 0, 91, // [type 0x1B][size 91 BE]
      0, 0, 0, 2, 112, 99, // buildId "pc"
      0, 0, 0, 5, 50, 46, 48, 46, 48, // pluginVersion "2.0.0"
      0, 0, 0, 1, // mapSize 1
      0, 0, 0, 99, // funKey 99
      0, 0, 0, 9, // ops count 9
      0, 0, 0, 7, 0, 0, 0, 0, // OP_LOAD_CONST 0
      0, 0, 0, 7, 0, 0, 0, 1, // OP_LOAD_CONST 1
      0, 0, 0, 7, 0, 0, 0, 2, // OP_LOAD_CONST 2
      0, 0, 0, 9, 0, 0, 0, 99, // OP_INVOKE_COMPOSABLE_STACK leafId
      0, 0, 0, 3, // argCount 3
      0, 0, 0, 3, // const count 3
      6, 63, -64, 0, 0, // const[0] FLOAT (tag 0x06, bits 0x3FC00000 = 1.5f BE)
      7, 1, 2, 3, 4, 5, 6, 7, 8, // const[1] LONG (tag 0x07, 0x0102030405060708 BE)
      8, 64, 4, 0, 0, 0, 0, 0, 0, // const[2] DOUBLE (tag 0x08, bits 0x4004000000000000 = 2.5 BE)
      0, // valueParamCount 0
    )
  }
}
