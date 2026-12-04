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

/**
 * VALUE_CLASS (0x05) cross-codec pin, KN side. [GOLDEN_VALUE_CLASS_REQUEST_FRAME] is byte-identical to
 * `OpStreamCodecTest.GOLDEN_VALUE_CLASS_REQUEST_FRAME` in `:protocol` (where the JVM encoder is shown to produce
 * these exact bytes). Here the independent, hand-written KN decoder consumes the same bytes into the expected
 * runtime [OpStream] whose const pool carries a [RawValueClassConst] placeholder. Identical input and matching
 * structures on both sides mean the two codecs implement one spec for the value-class const (any drift in the
 * tag, kind byte or 8-byte big-endian Long breaks one of the two suites).
 */
class OpStreamReloadCodecValueClassTest {

  @Test
  fun decodeValueClassRequest_fromGoldenBytes_yieldsRawValueClassConst() {
    val req = assertNotNull(
      OpStreamReloadCodec.decodeRequest(GOLDEN_VALUE_CLASS_REQUEST_FRAME),
      "golden value-class frame must decode",
    )

    assertEquals("vc", req.buildId)
    assertEquals("2.0.0", req.pluginVersion)
    assertEquals(setOf(99), req.streams.keys.toSet(), "funKey map keys")

    // Leaf("x", Color(0xFF1B1F3B)): ops [OP_INVOKE_COMPOSABLE=4, leafId=99, argCount=2, constIdx 0, constIdx 1].
    val leaf = assertNotNull(req.streams[99], "leaf stream")
    assertEquals(listOf(4, 99, 2, 0, 1), leaf.ops.toList(), "leaf ops")
    assertEquals(2, leaf.consts.size, "leaf const count")
    assertEquals("x", leaf.consts[0], "const[0] String")
    // const[1] decodes to the (kind, bits) placeholder: kind 1 (Color), bits 0xFF1B1F3B (a full 32-bit ARGB,
    // beyond Int range, carried losslessly through the 8-byte big-endian Long).
    assertEquals(RawValueClassConst(1, 0xFF1B1F3B), leaf.consts[1], "const[1] RawValueClassConst")
    assertEquals(2, req.valueParamCounts[99], "leaf valueParamCount")
  }

  companion object {
    /**
     * Byte-identical to `OpStreamCodecTest.GOLDEN_VALUE_CLASS_REQUEST_FRAME` in `:protocol`; copy verbatim if
     * either changes. `[0x1B]` type; size 68; buildId `"vc"`; pluginVersion `"2.0.0"`; mapSize 1; (funKey 99;
     * ops `[4, 99, 2, 0, 1]`; consts STRING `"x"` (0x03) + VALUE_CLASS (0x05, kind 1, bits 0xFF1B1F3B BE);
     * valueParamCount 2).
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
  }
}
