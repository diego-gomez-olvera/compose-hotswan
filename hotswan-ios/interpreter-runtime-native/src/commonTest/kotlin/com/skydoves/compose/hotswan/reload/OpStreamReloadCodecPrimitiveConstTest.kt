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
import kotlin.test.assertTrue

/**
 * FLOAT/LONG/DOUBLE (0x06/0x07/0x08) cross-codec pin, KN side. [GOLDEN_PRIMITIVE_REQUEST_FRAME] is
 * byte-identical to `OpStreamCodecTest.GOLDEN_PRIMITIVE_REQUEST_FRAME` in `:protocol` (where the JVM encoder is
 * shown to produce these exact bytes). Here the independent, hand-written KN decoder consumes the same bytes
 * into real Kotlin `Float`/`Long`/`Double` const-pool values (not a placeholder: unlike the value-class const,
 * these decode to ready values `OP_LOAD_CONST` pushes directly). Identical input and matching values on both
 * sides mean the two codecs implement one spec for the primitive consts (any drift in the tag or the
 * `toRawBits`↔`fromBits` endianness breaks one of the two suites). `1f` (`Modifier.weight`/`alpha`) rides FLOAT.
 */
class OpStreamReloadCodecPrimitiveConstTest {

  @Test
  fun decodePrimitiveRequest_fromGoldenBytes_yieldsRealKotlinValues() {
    val req = assertNotNull(
      OpStreamReloadCodec.decodeRequest(GOLDEN_PRIMITIVE_REQUEST_FRAME),
      "golden primitive-const frame must decode",
    )

    assertEquals("pc", req.buildId)
    assertEquals("2.0.0", req.pluginVersion)
    assertEquals(setOf(99), req.streams.keys.toSet(), "funKey map keys")

    val leaf = assertNotNull(req.streams[99], "leaf stream")
    assertEquals(listOf(7, 0, 7, 1, 7, 2, 9, 99, 3), leaf.ops.toList(), "leaf ops (three OP_LOAD_CONST + stack invoke)")
    assertEquals(3, leaf.consts.size, "leaf const count")

    // const[0] FLOAT → a real Kotlin Float (bit-exact 1.5f); [1] LONG → full-8-byte Long; [2] DOUBLE → 2.5.
    val f = assertNotNull(leaf.consts[0] as? Float, "const[0] must decode to a Float")
    assertEquals(1.5f.toRawBits(), f.toRawBits(), "Float bit-exact")
    assertEquals(0x0102030405060708L, leaf.consts[1], "const[1] Long (all 8 bytes)")
    val d = assertNotNull(leaf.consts[2] as? Double, "const[2] must decode to a Double")
    assertEquals(2.5.toRawBits(), d.toRawBits(), "Double bit-exact")
    assertEquals(0, req.valueParamCounts[99], "leaf valueParamCount")

    // These are the exact Kotlin types the interpreter's generated dispatch casts (`args[j] as Float/Long/Double`).
    assertTrue(leaf.consts[0] is Float && leaf.consts[1] is Long && leaf.consts[2] is Double)
  }

  companion object {
    /**
     * Byte-identical to `OpStreamCodecTest.GOLDEN_PRIMITIVE_REQUEST_FRAME` in `:protocol`; copy verbatim if
     * either changes. `[0x1B]` type; size 91; buildId `"pc"`; pluginVersion `"2.0.0"`; mapSize 1; (funKey 99;
     * ops `[7,0, 7,1, 7,2, 9,99, 3]`; consts FLOAT (0x06, 1.5f raw bits) + LONG (0x07, 0x0102030405060708) +
     * DOUBLE (0x08, 2.5 raw bits); valueParamCount 0).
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
