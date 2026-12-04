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
 * Kotlin/Native half of the LITERAL_PATCH wire protocol (`0x0F` request, `0x10` response), matching the IDE
 * encoder byte for byte. It carries an inline literal edit as raw `{key, type, value}` strings; the runtime
 * parses and applies them on the Compose main thread.
 *
 * ```
 * frame       = [type:1][size:4][payload]        (0x0F request, 0x10 response)
 * string      = [len:4][utf8 bytes]
 * request     = [string buildId][string pluginVersion][count:4]{ [string key][string type][string value] }*
 * response    = [ok:1][patched:4][string message][generation:8]   (ok: 0 = false, 1 = true)
 * ```
 * `type` is a source-form tag (`"int"`, `"long"`, `"float"`, `"double"`, `"string"`, `"boolean"`, `"char"`)
 * and `value` the literal's source text. `generation` (the window to confirm against, [NO_GENERATION] when
 * none) is appended after `message`, because older IDE parsers stop reading there.
 */
object LiteralPatchReloadCodec {

  const val FRAME_TYPE_LITERAL_PATCH: Byte = 0x0F
  const val FRAME_TYPE_LITERAL_PATCH_RESPONSE: Byte = 0x10

  /** The `generation` of a reply whose patch armed no liveness window; the host then does not confirm. */
  const val NO_GENERATION: Long = -1L

  /** Decodes a LITERAL_PATCH request frame, or returns `null` (nothing patched) if it is malformed. */
  fun decodeRequest(frame: ByteArray): LiteralPatchReloadRequest? =
    try {
      if (frame.size < 5) {
        null
      } else {
        val r = Reader(frame)
        val type = r.readByte()
        val size = r.readInt()
        // Written so a hostile size near Int.MAX_VALUE cannot overflow the bound.
        if (type != FRAME_TYPE_LITERAL_PATCH || size < 0 || size > frame.size - 5) {
          null
        } else {
          readRequestPayload(r)
        }
      }
    } catch (_: Exception) {
      null
    }

  /** Encodes a LITERAL_PATCH_RESPONSE frame (`generation` last; see the class KDoc). */
  fun encodeResponse(response: LiteralPatchReloadResponse): ByteArray {
    val payload = Writer()
    payload.writeByte(if (response.ok) 1 else 0)
    payload.writeInt(response.patched)
    payload.writeString(response.message)
    payload.writeLong(response.generation)
    return frameOf(FRAME_TYPE_LITERAL_PATCH_RESPONSE, payload.toByteArray())
  }

  private fun readRequestPayload(r: Reader): LiteralPatchReloadRequest {
    val buildId = r.readString()
    val pluginVersion = r.readString()
    val count = r.readInt()
    // Bound the count before allocating; each entry is at least three strings (12 bytes).
    require(count in 0..(r.remaining() / 12)) { "literal patch count $count out of range" }
    val patches = LinkedHashMap<String, String>(count)
    val types = LinkedHashMap<String, String>(count)
    repeat(count) {
      val key = r.readString()
      val type = r.readString()
      val value = r.readString()
      patches[key] = value
      types[key] = type
    }
    return LiteralPatchReloadRequest(buildId, pluginVersion, patches, types)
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

  /** Manual big-endian reader over a [ByteArray]; the Kotlin/Native stand-in for `DataInputStream`. */
  private class Reader(private val buf: ByteArray) {
    private var pos = 0

    fun readByte(): Byte = buf[pos++]

    fun remaining(): Int = buf.size - pos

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
      require(len in 0..remaining()) { "string len $len out of range" }
      val s = buf.decodeToString(pos, pos + len)
      pos += len
      return s
    }
  }

  /** Manual big-endian writer into a growable byte list; the Kotlin/Native stand-in for `DataOutputStream`. */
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

    fun writeLong(value: Long) {
      writeInt((value ushr 32).toInt())
      writeInt(value.toInt())
    }

    fun writeString(value: String) {
      val bytes = value.encodeToByteArray()
      writeInt(bytes.size)
      for (b in bytes) out.add(b)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
  }
}

/** The literal-patch payload: `{key → source value}` and `{key → type tag}`, as in `Messages.LiteralPatchData`. */
class LiteralPatchReloadRequest(
  val buildId: String,
  val pluginVersion: String,
  val patches: Map<String, String>,
  val types: Map<String, String>,
)

/**
 * The `0x10` reply (`Messages.LiteralPatchResponse`).
 *
 * @property generation the liveness window this patch armed, or [LiteralPatchReloadCodec.NO_GENERATION].
 */
class LiteralPatchReloadResponse(
  val ok: Boolean,
  val patched: Int,
  val message: String,
  val generation: Long = LiteralPatchReloadCodec.NO_GENERATION,
)
