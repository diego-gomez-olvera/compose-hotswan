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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The raw codecs the interpreter server uses to answer the agent app-driving frames `0x17` and `0x19`.
 *
 * Both replies carry fields the `@Serializable` shapes do not have (`available` / `reason`, or an omitted
 * `errorMessage`), and the Kotlin/Native iOS runtime, which has no kotlinx-serialization, hand-rolls the
 * same payload. These tests pin the framing (type byte and big-endian size) so both legs stay
 * byte-compatible on the wire, and pin the request decoder's totality.
 */
class AgentDrivingFrameCodecTest {

  @Test fun `a raw semantics reply frames as 0x18 with a big-endian size`() {
    val payload = """{"nodeCount":0,"nodes":[],"available":false,"reason":"backgrounded"}"""
    val frame = Protocol.encodeSemanticsDataRaw(payload.toByteArray(Charsets.UTF_8))
    assertEquals(Protocol.FRAME_TYPE_SEMANTICS_DATA, frame[0])
    assertEquals(payload.toByteArray(Charsets.UTF_8).size, sizeOf(frame))
    assertEquals(5 + payload.toByteArray(Charsets.UTF_8).size, frame.size)
    assertEquals(payload, String(frame, 5, frame.size - 5, Charsets.UTF_8))
  }

  @Test fun `a raw input-action reply frames as 0x1A`() {
    val payload = """{"success":false,"errorMessage":"node 3 is not on screen"}"""
    val frame = Protocol.encodeInputActionResponseRaw(payload.toByteArray(Charsets.UTF_8))
    assertEquals(Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE, frame[0])
    assertEquals(payload, String(frame, 5, frame.size - 5, Charsets.UTF_8))
  }

  @Test fun `a raw reply is byte-identical to the serializable encoder for a shared payload`() {
    // The raw sibling may differ only in what it lets the payload say, never in framing.
    val data = Messages.SemanticsTreeData(nodeCount = 0, nodes = emptyList(), timestamp = 7L)
    val viaSerializer = Protocol.encodeSemanticsData(data)
    val viaRaw = Protocol.encodeSemanticsDataRaw(
      String(viaSerializer, 5, viaSerializer.size - 5, Charsets.UTF_8).toByteArray(Charsets.UTF_8),
    )
    assertEquals(viaSerializer.toList(), viaRaw.toList())
  }

  @Test fun `an input-action payload decodes from a bare body, in any key order`() {
    val request = Protocol.decodeInputActionPayload(
      """{"args":{"text":"hi"},"action":"setText","nodeId":42}""".toByteArray(Charsets.UTF_8),
    )
    assertEquals(42, request?.nodeId)
    assertEquals("setText", request?.action)
    assertEquals(mapOf("text" to "hi"), request?.args)
  }

  @Test fun `args defaults to empty rather than failing the decode`() {
    val request = Protocol.decodeInputActionPayload(
      """{"nodeId":1,"action":"click"}""".toByteArray(Charsets.UTF_8),
    )
    assertEquals(emptyMap<String, String>(), request?.args)
  }

  @Test fun `a malformed payload decodes to null instead of throwing, so the arm can answer honestly`() {
    assertNull(Protocol.decodeInputActionPayload("not json at all".toByteArray(Charsets.UTF_8)))
    assertNull(Protocol.decodeInputActionPayload("""{"action":"click"}""".toByteArray(Charsets.UTF_8)))
    assertNull(Protocol.decodeInputActionPayload(ByteArray(0)))
  }

  private fun sizeOf(frame: ByteArray): Int =
    ((frame[1].toInt() and 0xFF) shl 24) or
      ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or
      (frame[4].toInt() and 0xFF)
}
