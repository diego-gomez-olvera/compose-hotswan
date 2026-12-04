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

/**
 * Test-only reverse of the shipping [OpStreamReloadCodec]. In production the JVM host encodes a
 * request (`:protocol` `OpStreamCodec.encodeRequestPayload`) and the Kotlin/Native device decodes it
 * ([OpStreamReloadCodec.decodeRequest]); the response goes the other way. Driving the device receive
 * path from a pure Kotlin/Native test needs the two missing halves on the device: a request encoder
 * (to build the frame a test client sends) and a response decoder (to assert what the handler wrote
 * back). A real device never needs either, so they live here as mirrors of the same big-endian binary
 * grammar (see [OpStreamReloadCodec]).
 *
 * A `decodeRequest(encodeRequest(x))` round-trip test pins these to the shipping decoder, so any frame
 * a test sends is well-formed against the one spec.
 */
object OpStreamTestEncoder {

  private const val FRAME_TYPE_OPSTREAM_RELOAD_REQUEST: Byte = 0x1B
  private const val FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE: Byte = 0x1C

  private const val TAG_INT: Int = 0x01
  private const val TAG_BOOL: Int = 0x02
  private const val TAG_STRING: Int = 0x03
  private const val TAG_NESTED: Int = 0x04

  private const val RESP_OK: Int = 0x01
  private const val RESP_RESTART_REQUIRED: Int = 0x02
  private const val RESP_FAILED: Int = 0x03

  /**
   * Encode an [OpStreamReloadRequest] into a full `0x1B` frame following the same big-endian grammar as
   * the JVM `OpStreamCodec`. Pinned to the shipping decoder by `roundTripEncoderPinsShippingDecoder`
   * (`decode(encode(x)) == x`); the byte-for-byte host/device pin is the shared golden vector, not
   * this test helper.
   */
  /**
   * @param expectedImageId when non-null, the optional image expectation is written. It is also the
   *   only carrier of the wire-version announcement: the layout is
   *   `[string expectedImageId][reqExtTag:1][wireProtocolVersion:4]`, and the decoder reads the tag only
   *   `if (expectedImageId != null ...)`. A version cannot be announced without one.
   * @param wireProtocolVersion the wire-protocol version announcement, written only alongside
   *   [expectedImageId].
   */
  fun encodeRequest(
    request: OpStreamReloadRequest,
    expectedImageId: String? = null,
    wireProtocolVersion: Int? = null,
  ): ByteArray {
    val w = Writer()
    w.writeString(request.buildId)
    w.writeString(request.pluginVersion)
    w.writeInt(request.streams.size)
    for ((funKey, stream) in request.streams) {
      w.writeInt(funKey)
      writeOpStream(w, stream, request.valueParamCounts[funKey] ?: 1)
    }
    if (expectedImageId != null) {
      w.writeString(expectedImageId)
      if (wireProtocolVersion != null) {
        w.writeByte(OpStreamReloadCodec.REQ_EXT_TAG_V1)
        w.writeInt(wireProtocolVersion)
      }
    }
    return frameOf(FRAME_TYPE_OPSTREAM_RELOAD_REQUEST, w.toByteArray())
  }

  /** Decode a `0x1C` response frame (the reverse of the shipping [OpStreamReloadCodec.encodeResponse]). */
  fun decodeResponse(frame: ByteArray): OpStreamReloadResponse? =
    try {
      if (frame.size < 5) {
        null
      } else {
        val r = Reader(frame)
        val type = r.readByte()
        val size = r.readInt()
        if (type != FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE || size < 0 || 5 + size > frame.size) {
          null
        } else {
          when (val tag = r.readUByte()) {
            // The optional rejected-key trailer: present only when the device refused something, so a
            // clean `Ok` still ends right after `installedCount` (an older reader that stops there
            // keeps working). `5 + size` bounds it; never read past the declared payload.
            RESP_OK -> {
              val installedCount = r.readInt()
              val payloadEnd = 5 + size
              val rejected = if (r.position() + 4 <= payloadEnd) {
                val count = r.readInt()
                List(count) { r.readInt() }
              } else {
                emptyList()
              }
              // ...and the extended trailer, which carries the runtime's announced wire version.
              // Layout:
              //   [extTag:1=0x01][string imageId][reasonCount:4]{ [funKey:4][string reason] }*
              //   [wireProtocolVersion:4]
              var imageId: String? = null
              var reasons = emptyMap<Int, String>()
              var wireProtocolVersion: Int? = null
              if (r.position() < payloadEnd && r.peekUByteOrNull() == OpStreamReloadCodec.OK_EXT_TAG_V1) {
                r.readUByte()
                imageId = r.readString()
                val reasonCount = r.readInt()
                reasons = buildMap { repeat(reasonCount) { put(r.readInt(), r.readString()) } }
                if (r.position() + 4 <= payloadEnd) wireProtocolVersion = r.readInt()
              }
              OpStreamReloadResponse.Ok(
                installedCount = installedCount,
                rejectedFunKeys = rejected,
                imageId = imageId,
                rejectionReasons = reasons,
                wireProtocolVersion = wireProtocolVersion,
              )
            }
            RESP_RESTART_REQUIRED -> OpStreamReloadResponse.RestartRequired(r.readString())
            RESP_FAILED -> OpStreamReloadResponse.Failed(r.readString())
            else -> throw IllegalStateException("Unknown response tag: 0x${tag.toString(16)}")
          }
        }
      }
    } catch (_: Exception) {
      null
    }

  private fun writeOpStream(w: Writer, stream: OpStream, valueParamCount: Int) {
    w.writeInt(stream.ops.size)
    for (op in stream.ops) w.writeInt(op)
    w.writeInt(stream.consts.size)
    for (const in stream.consts) writeConst(w, const)
    w.writeByte(valueParamCount)
  }

  private fun writeConst(w: Writer, const: Any?) {
    when (const) {
      is Int -> {
        w.writeByte(TAG_INT)
        w.writeInt(const)
      }
      is Boolean -> {
        w.writeByte(TAG_BOOL)
        w.writeByte(if (const) 1 else 0)
      }
      is String -> {
        w.writeByte(TAG_STRING)
        w.writeString(const)
      }
      is OpStream -> {
        w.writeByte(TAG_NESTED)
        // Nested content-lambda streams carry a decorative valueParamCount that the decoder consumes
        // and drops (a content lambda is always the `(Composer, Int) -> Unit` shape). 0 matches a
        // `@Composable () -> Unit` block's zero value params, the count the real producer emits
        // (OpStreamProducer.sourceValueParamCount for a content lambda).
        writeOpStream(w, const, 0)
      }
      else -> throw IllegalArgumentException("Unsupported const type: ${const?.let { it::class.simpleName }}")
    }
  }

  private fun frameOf(type: Byte, payload: ByteArray): ByteArray {
    val frame = ByteArray(5 + payload.size)
    frame[0] = type
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  private class Reader(private val buf: ByteArray) {
    private var pos = 0

    fun readByte(): Byte = buf[pos++]

    fun readUByte(): Int = buf[pos++].toInt() and 0xFF

    /** The next byte without consuming it, or null at the end (the trailer probe). */
    fun peekUByteOrNull(): Int? = if (pos < buf.size) buf[pos].toInt() and 0xFF else null

    /** Bytes consumed so far; lets the response reader bound the optional `Ok` rejected-key trailer. */
    fun position(): Int = pos

    fun readInt(): Int {
      val b0 = buf[pos].toInt() and 0xFF
      val b1 = buf[pos + 1].toInt() and 0xFF
      val b2 = buf[pos + 2].toInt() and 0xFF
      val b3 = buf[pos + 3].toInt() and 0xFF
      pos += 4
      return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    fun readString(): String {
      val len = readInt()
      val s = buf.decodeToString(pos, pos + len)
      pos += len
      return s
    }
  }

  private class Writer {
    private val out = ArrayList<Byte>()

    fun writeByte(value: Int) {
      out.add(value.toByte())
    }

    fun writeInt(value: Int) {
      out.add((value ushr 24).toByte())
      out.add((value ushr 16).toByte())
      out.add((value ushr 8).toByte())
      out.add(value.toByte())
    }

    fun writeString(value: String) {
      val bytes = value.encodeToByteArray()
      writeInt(bytes.size)
      for (b in bytes) out.add(b)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
  }
}
