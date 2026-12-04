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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Golden-byte pin for the op-stream reload codec on the Kotlin/Native side.
 *
 * [GOLDEN_REQUEST_FRAME] / [GOLDEN_RESPONSE_FRAME] are byte-identical to the arrays in the JVM suite
 * (`OpStreamCodecTest` in `:protocol`); copy them verbatim if either changes. The JVM suite checks
 * that its encoder produces these bytes; here the independent Kotlin/Native decoder must consume the
 * same bytes into the expected runtime [OpStream]s (nested, typed, and the funKey map) and reproduce
 * the response bytes. Any drift in endianness, UTF-8 or nesting breaks one of the two suites.
 *
 * The `CONTAINER_ID` / `LABEL_ID` / `BADGE_ID` referenced here are the runtime ids (from
 * `ComposableExit.kt`, derived via `hotswanFunKey`), so this also checks that the golden's hard-coded
 * funKey bytes agree with the live runtime keys.
 */
class OpStreamReloadCodecTest {

  @Test
  fun decodeRequest_fromGoldenBytes_yieldsExpectedOpStreams() {
    val req = assertNotNull(OpStreamReloadCodec.decodeRequest(GOLDEN_REQUEST_FRAME), "golden frame must decode")

    assertEquals("golden-build", req.buildId)
    assertEquals("2.0.0", req.pluginVersion)
    assertEquals(setOf(CONTAINER_ID, BADGE_ID), req.streams.keys.toSet(), "funKey map keys")

    // Container-with-nested-Label: ops [OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0], const[0] = nested OpStream.
    val container = assertNotNull(req.streams[CONTAINER_ID])
    assertEquals(listOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0), container.ops.toList(), "container ops")
    assertEquals(1, container.consts.size, "container const count")
    val nested = assertNotNull(container.consts[0] as? OpStream, "nested const must decode to a nested OpStream")
    assertEquals(listOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), nested.ops.toList(), "nested Label ops")
    assertEquals(listOf<Any?>("Nested"), nested.consts.toList(), "nested String const")
    assertEquals(0, req.valueParamCounts[CONTAINER_ID], "container valueParamCount")

    // Badge typed stream: ops [OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1], consts [Int 5, Bool true].
    val badge = assertNotNull(req.streams[BADGE_ID])
    assertEquals(listOf(OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1), badge.ops.toList(), "badge ops")
    assertEquals(listOf<Any?>(5, true), badge.consts.toList(), "badge typed consts (Int, Bool)")
    assertEquals(2, req.valueParamCounts[BADGE_ID], "badge valueParamCount")
  }

  @Test
  fun encodeResponse_ok_matchesGoldenBytes() {
    assertEquals(
      GOLDEN_RESPONSE_FRAME.toList(),
      OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Ok(2)).toList(),
    )
  }

  @Test
  fun encodeResponse_okWithNoRejections_stillMatchesTheGoldenBytes() {
    // The rejected-key trailer is written only when non-empty, so the common clean reply keeps the
    // wire bytes an older host expects.
    assertEquals(
      GOLDEN_RESPONSE_FRAME.toList(),
      OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Ok(2, emptyList())).toList(),
    )
  }

  @Test
  fun encodeResponse_okWithRejectedKeys_appendsTheTrailerAfterAnUnchangedPrefix() {
    val frame = OpStreamReloadCodec.encodeResponse(
      // Real funKeys of two composables a device rejected while the host reported a clean success.
      OpStreamReloadResponse.Ok(2, listOf(1213325929, -1357822601)),
    )
    // The bytes an older host reads (`[tag][installedCount]`) are identical to the golden's payload, so
    // it decodes `Ok(2)` and ignores the rest instead of failing on an unknown shape.
    assertEquals(
      GOLDEN_RESPONSE_FRAME.copyOfRange(5, GOLDEN_RESPONSE_FRAME.size).toList(),
      frame.copyOfRange(5, 10).toList(),
      "the pre-trailer prefix must not move",
    )
    // ...and a host that knows the trailer reads the funKeys back.
    assertEquals(
      OpStreamReloadResponse.Ok(2, listOf(1213325929, -1357822601)),
      OpStreamTestEncoder.decodeResponse(frame),
    )
  }

  @Test
  fun encodeResponse_restartRequiredAndFailed_haveExpectedTags() {
    // Ok is pinned by the golden; spot-check the other two variants' frame type + tag byte
    // (byte[0] = 0x1C frame type; byte[5] = response tag, right after [type:1][size:4]).
    val restart = OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.RestartRequired("x"))
    assertEquals(0x1C.toByte(), restart[0], "response frame type")
    assertEquals(0x02.toByte(), restart[5], "RestartRequired tag")

    val failed = OpStreamReloadCodec.encodeResponse(OpStreamReloadResponse.Failed("y"))
    assertEquals(0x03.toByte(), failed[5], "Failed tag")
  }

  @Test
  fun decodeRequest_wrongFrameType_returnsNull() {
    val notARequest = GOLDEN_REQUEST_FRAME.copyOf()
    notARequest[0] = 0x11 // an interpreter-reload frame, not an op-stream reload (0x1B)
    assertNull(OpStreamReloadCodec.decodeRequest(notARequest), "wrong frame type must fail-safe to null")
  }

  @Test
  fun decodeRequest_truncated_returnsNull() {
    assertNull(OpStreamReloadCodec.decodeRequest(GOLDEN_REQUEST_FRAME.copyOfRange(0, 40)), "truncated must be null")
    assertNull(OpStreamReloadCodec.decodeRequest(byteArrayOf(0x1B)), "too short must be null")
  }

  /**
   * Float/Long/Double const cross-suite pin (tags 0x06/0x07/0x08). [GOLDEN_PRIMITIVE_REQUEST_FRAME] is
   * byte-identical to `OpStreamCodecTest.GOLDEN_PRIMITIVE_REQUEST_FRAME` in `:protocol`. Unlike
   * VALUE_CLASS, these decode to real Kotlin values (the exact types the interpreter's dispatch casts),
   * which is what carries `weight(1f)` / `alpha = 0.3f`. Also pinned in
   * `:interpreter-runtime-native`'s primitive-const suite.
   */
  @Test
  fun decodeRequest_primitiveConsts_yieldRealKotlinValues() {
    val req = assertNotNull(
      OpStreamReloadCodec.decodeRequest(GOLDEN_PRIMITIVE_REQUEST_FRAME),
      "golden primitive-const frame must decode",
    )
    val leaf = assertNotNull(req.streams[99], "leaf stream")
    assertEquals(1.5f, leaf.consts[0], "const[0] Float 1.5f (real Kotlin Float)")
    assertEquals(0x0102030405060708L, leaf.consts[1], "const[1] Long (full 8 bytes)")
    assertEquals(2.5, leaf.consts[2], "const[2] Double 2.5 (real Kotlin Double)")
  }

  companion object {
    /** Byte-identical to `OpStreamCodecTest.GOLDEN_REQUEST_FRAME` in `:protocol` (the cross-suite pin). */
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

    /** Byte-identical to `OpStreamCodecTest.GOLDEN_RESPONSE_FRAME` in `:protocol`. */
    val GOLDEN_RESPONSE_FRAME: ByteArray = byteArrayOf(
      28, 0, 0, 0, 5, 1, 0, 0, 0, 2,
    )

    /**
     * Byte-identical to `OpStreamCodecTest.GOLDEN_PRIMITIVE_REQUEST_FRAME` in `:protocol`: the
     * Float/Long/Double cross-suite pin (funKey 99; ops `[7,0,7,1,7,2,9,99,3]`; consts 1.5f /
     * 0x0102030405060708 / 2.5).
     */
    val GOLDEN_PRIMITIVE_REQUEST_FRAME: ByteArray = byteArrayOf(
      27, 0, 0, 0, 91,
      0, 0, 0, 2, 112, 99,
      0, 0, 0, 5, 50, 46, 48, 46, 48,
      0, 0, 0, 1,
      0, 0, 0, 99,
      0, 0, 0, 9,
      0, 0, 0, 7, 0, 0, 0, 0,
      0, 0, 0, 7, 0, 0, 0, 1,
      0, 0, 0, 7, 0, 0, 0, 2,
      0, 0, 0, 9, 0, 0, 0, 99,
      0, 0, 0, 3,
      0, 0, 0, 3,
      6, 63, -64, 0, 0,
      7, 1, 2, 3, 4, 5, 6, 7, 8,
      8, 64, 4, 0, 0, 0, 0, 0, 0,
      0,
    )
  }
}
