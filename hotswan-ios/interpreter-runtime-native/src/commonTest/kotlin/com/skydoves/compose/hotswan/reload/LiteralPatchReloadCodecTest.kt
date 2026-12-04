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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the KN literal-patch codec (`0x0F` request decode / `0x10` response encode) to the wire grammar the IDE
 * encoder produces: a request built with the same big-endian bytes decodes back to the same
 * `{key, type, value}` entries, a malformed/short frame decodes to `null` (fail-safe), and a response frame
 * round-trips through a mirror decoder.
 */
class LiteralPatchReloadCodecTest {

  // A test-local encoder for the `0x0F` request (the IDE side): mirrors the exact wire bytes so the round trip
  // pins the shipping [LiteralPatchReloadCodec.decodeRequest] to the same grammar.
  private fun encodeRequest(
    buildId: String,
    pluginVersion: String,
    entries: List<Triple<String, String, String>>, // (key, type, value)
  ): ByteArray {
    val out = ArrayList<Byte>()
    fun int(v: Int) {
      out.add((v ushr 24).toByte()); out.add((v ushr 16).toByte()); out.add((v ushr 8).toByte()); out.add(v.toByte())
    }
    fun str(s: String) {
      val b = s.encodeToByteArray(); int(b.size); for (x in b) out.add(x)
    }
    str(buildId)
    str(pluginVersion)
    int(entries.size)
    for ((k, t, v) in entries) { str(k); str(t); str(v) }
    val payload = out.toByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  // Mirror decoder for the `0x10` response (the IDE side): asserts encodeResponse produces the wire shape.
  private fun decodeResponse(frame: ByteArray): Triple<Boolean, Int, String> {
    var pos = 0
    fun byte(): Int = frame[pos++].toInt() and 0xFF
    fun int(): Int {
      val v = (byte() shl 24) or (byte() shl 16) or (byte() shl 8) or byte(); return v
    }
    val type = frame[pos++]
    assertEquals(LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH_RESPONSE, type)
    int() // payload size
    val ok = byte() != 0
    val patched = int()
    val msgLen = int()
    val msg = frame.decodeToString(pos, pos + msgLen)
    return Triple(ok, patched, msg)
  }

  @Test
  fun request_roundTrips_allEntries() {
    val frame = encodeRequest(
      buildId = "build-7",
      pluginVersion = "2.0.0-SNAPSHOT",
      entries = listOf(
        Triple("ScheduleScreen.kt:8231", "long", "0xE58755B1"),
        Triple("ScheduleScreen.kt:4102", "int", "24"),
        Triple("Foo.kt:12", "string", "hello world"),
      ),
    )
    val req = LiteralPatchReloadCodec.decodeRequest(frame)
    assertTrue(req != null)
    assertEquals("build-7", req.buildId)
    assertEquals("2.0.0-SNAPSHOT", req.pluginVersion)
    assertEquals(3, req.patches.size)
    assertEquals("0xE58755B1", req.patches["ScheduleScreen.kt:8231"])
    assertEquals("long", req.types["ScheduleScreen.kt:8231"])
    assertEquals("24", req.patches["ScheduleScreen.kt:4102"])
    assertEquals("int", req.types["ScheduleScreen.kt:4102"])
    assertEquals("hello world", req.patches["Foo.kt:12"])
    assertEquals("string", req.types["Foo.kt:12"])
  }

  @Test
  fun request_emptyEntries_decodesToEmptyMaps() {
    val frame = encodeRequest("b", "v", emptyList())
    val req = LiteralPatchReloadCodec.decodeRequest(frame)
    assertTrue(req != null)
    assertEquals(0, req.patches.size)
  }

  @Test
  fun request_wrongType_isNull() {
    val frame = encodeRequest("b", "v", listOf(Triple("k", "int", "1")))
    frame[0] = 0x1B // op-stream request type, not 0x0F
    assertNull(LiteralPatchReloadCodec.decodeRequest(frame))
  }

  @Test
  fun request_truncated_isNull() {
    val frame = encodeRequest("b", "v", listOf(Triple("k", "int", "1")))
    assertNull(LiteralPatchReloadCodec.decodeRequest(frame.copyOfRange(0, 6)))
  }

  @Test
  fun request_tooShort_isNull() {
    assertNull(LiteralPatchReloadCodec.decodeRequest(ByteArray(3)))
  }

  @Test
  fun response_roundTrips() {
    val (ok, patched, msg) = decodeResponse(
      LiteralPatchReloadCodec.encodeResponse(LiteralPatchReloadResponse(ok = true, patched = 2, message = "ok-2")),
    )
    assertTrue(ok)
    assertEquals(2, patched)
    assertEquals("ok-2", msg)
  }

  @Test
  fun handler_appliesAndReplies() {
    var seen: LiteralPatchReloadRequest? = null
    val frame = encodeRequest("b", "v", listOf(Triple("k1", "long", "0x10"), Triple("k2", "int", "3")))
    val respBytes = LiteralPatchReloadHandler.handleFrame(
      frame = frame,
      apply = { req -> seen = req; req.patches.size },
    )
    val (ok, patched, _) = decodeResponse(respBytes)
    assertTrue(ok)
    assertEquals(2, patched)
    assertEquals("0x10", seen?.patches?.get("k1"))
  }

  @Test
  fun handler_decodeFailure_repliesNotOk() {
    val respBytes = LiteralPatchReloadHandler.handleFrame(frame = ByteArray(3), apply = { 99 })
    val (ok, patched, _) = decodeResponse(respBytes)
    assertTrue(!ok)
    assertEquals(0, patched)
  }
}
