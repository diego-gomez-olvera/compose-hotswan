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
 * Kotlin/Native half of the op-stream reload wire protocol. A hand-written copy of the JVM `:protocol`
 * `OpStreamCodec`/`Protocol` spec: same frames (`0x1B` request, `0x1C` response) and the same compact
 * binary grammar, byte for byte. This module cannot depend on `:protocol` (a JVM module with
 * kotlinx-serialization), so the spec is re-implemented here and pinned to the JVM encoder by a shared
 * golden-byte vector (see the codec tests on both sides). Kotlin/Native has no `DataInputStream`, so the
 * reader and writer do manual big-endian byte arithmetic.
 *
 * ## Wire grammar (all multi-byte integers big-endian, identical to the JVM `OpStreamCodec`)
 * ```
 * frame       = [type:1][size:4][payload]         (0x1B request, 0x1C response)
 * string      = [len:4][utf8 bytes]
 * intArray    = [count:4][int32 * count]
 * const       = [tag:1][payload]
 *                 0x01 INT         [value:4]
 *                 0x02 BOOL        [value:1]       (0 = false, 1 = true)
 *                 0x03 STRING      [string]
 *                 0x04 NESTED      [opstream]      (recursive → a nested runtime [OpStream])
 *                 0x05 VALUE_CLASS [kind:1][bits:8]   (→ a [RawValueClassConst] placeholder; kind 1=Color/2=Dp/3=Sp)
 *                 0x06 FLOAT       [rawBits:4]     (Float.toRawBits() int32 BE → a real Kotlin Float)
 *                 0x07 LONG        [value:8]       (int64 BE → a real Kotlin Long)
 *                 0x08 DOUBLE      [rawBits:8]     (Double.toRawBits() int64 BE → a real Kotlin Double)
 * constList   = [count:4][const * count]
 * opstream    = [intArray ops][constList consts][valueParamCount:1]
 * request     = [string buildId][string pluginVersion][mapSize:4]{ [funKey:4][opstream] }*
 *                 ( [string expectedImageId]               ← optional, see "expectedImageId" below
 *                   [reqExtTag:1=0x01][wireProtocolVersion:4] )?  ← only behind an expectation
 * response    = [tag:1]
 *                 0x01 Ok               [installedCount:4] ( [rejectedCount:4][funKey:4 * n] )?
 *                                       ( [extTag:1=0x01][string imageId]
 *                                         [reasonCount:4]{ [funKey:4][string reason] }*
 *                                         [wireProtocolVersion:4] )?  ← last in the extension
 *                 0x02 RestartRequired  [string reason]
 *                 0x03 Failed           [string message]
 * ```
 *
 * Trailers (everything after the stream map or after `installedCount`) are optional and appended, never
 * inserted, so older peers stop reading where they always did:
 *  - The rejected-key trailer names the funKeys the device refused; it is omitted for a clean reload.
 *  - The extended trailer carries the answering image ([HotSwanImageIdentity]), per-key rejection reasons
 *    ([IosReloadRejectionRecorder]) and the runtime's [WIRE_PROTOCOL_VERSION].
 *  - The request may carry `expectedImageId` (a blank token decodes to null, as on the JVM side) and,
 *    behind it, the host's wire protocol version.
 *
 * Wire-compatibility rule: whenever the extended trailer is written, the rejected-key trailer is written
 * first, even if empty. An old host reads `[rejectedCount]` plus that many keys whenever bytes remain and then
 * stops; without the empty list it would read `[extTag][string…]` as a count.
 *
 * Decoding builds runtime [OpStream]s directly. Per-funKey `valueParamCount`s travel in
 * [OpStreamReloadRequest.valueParamCounts]; nested content-lambda counts are dropped (always
 * `(Composer, Int) -> Unit`).
 */
object OpStreamReloadCodec {

  /** The op-stream request's frame id; public so the socket server can dispatch on it. */
  const val FRAME_TYPE_OPSTREAM_RELOAD_REQUEST: Byte = 0x1B
  const val FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE: Byte = 0x1C

  /**
   * The generation of this wire grammar (must match `Protocol.WIRE_PROTOCOL_VERSION` in `:protocol`). Bump it
   * only when the frame table changes in a way an older peer cannot survive; additive optional trailers do
   * not need it. A non-additive payload change needs a new frame type, because the version sits at the end
   * of the payload and would never be reached.
   */
  const val WIRE_PROTOCOL_VERSION: Int = 1

  /**
   * Tag opening the request's extended trailer; must equal the JVM `OpStreamCodec.REQ_EXT_TAG_V1`. A reader
   * that meets an unknown tag stops instead of mis-parsing a newer layout.
   */
  const val REQ_EXT_TAG_V1: Int = 0x01

  private const val TAG_INT: Int = 0x01
  private const val TAG_BOOL: Int = 0x02
  private const val TAG_STRING: Int = 0x03
  private const val TAG_NESTED: Int = 0x04
  private const val TAG_VALUE_CLASS: Int = 0x05
  private const val TAG_FLOAT: Int = 0x06
  private const val TAG_LONG: Int = 0x07
  private const val TAG_DOUBLE: Int = 0x08

  /**
   * Maximum `TAG_NESTED` depth. A Kotlin/Native stack overflow is a SIGSEGV, not a catchable `Throwable`, and
   * the 4 MB payload cap would allow hundreds of thousands of levels, so deeper frames are refused by name.
   * Real bodies nest one level per content lambda (single digits).
   */
  private const val MAX_NESTED_CONST_DEPTH: Int = 64

  private const val RESP_OK: Int = 0x01
  private const val RESP_RESTART_REQUIRED: Int = 0x02
  private const val RESP_FAILED: Int = 0x03

  /** Tag opening the `Ok` extended trailer; a reader that meets an unknown tag stops instead of mis-parsing. */
  const val OK_EXT_TAG_V1: Int = 0x01

  /**
   * Decodes a full OPSTREAM_RELOAD_REQUEST frame, or returns `null` (keep the baseline) if it is short,
   * mis-headed or malformed.
   */
  fun decodeRequest(frame: ByteArray): OpStreamReloadRequest? =
    try {
      lastDecodeFailureReason = null
      if (frame.size < 5) {
        lastDecodeFailureReason = "the frame is ${frame.size} byte(s) long; a header alone needs 5"
        null
      } else {
        val r = Reader(frame)
        val type = r.readByte()
        val size = r.readInt()
        // Written so a hostile size near Int.MAX_VALUE cannot overflow the bound.
        if (type != FRAME_TYPE_OPSTREAM_RELOAD_REQUEST || size < 0 || size > frame.size - 5) {
          lastDecodeFailureReason =
            "the frame header is not a well-formed OPSTREAM_RELOAD_REQUEST (type 0x${type.toInt().and(0xFF).toString(16)}, " +
              "declared payload $size, ${frame.size - 5} byte(s) present)"
          null
        } else {
          // Bound every read by the declared payload size; bytes past the frame are not part of it.
          r.limitTo(5 + size)
          readRequestPayload(r)
        }
      }
    } catch (e: Exception) {
      lastDecodeFailureReason = e.message
      null
    }

  /** Why the last [decodeRequest] returned `null` (consumed once), or `null`. */
  internal fun consumeDecodeFailureReason(): String? {
    val reason = lastDecodeFailureReason
    lastDecodeFailureReason = null
    return reason
  }

  @kotlin.concurrent.Volatile
  private var lastDecodeFailureReason: String? = null

  /** Encode an [OpStreamReloadResponse] into a full OPSTREAM_RELOAD_RESPONSE frame (type `0x1C`). */
  fun encodeResponse(response: OpStreamReloadResponse): ByteArray {
    val payload = Writer()
    when (response) {
      is OpStreamReloadResponse.Ok -> {
        payload.writeByte(RESP_OK)
        payload.writeInt(response.installedCount)
        val extended = response.imageId != null || response.rejectionReasons.isNotEmpty()
        // Written when something was refused, and (possibly empty) whenever the extended trailer follows;
        // see the class KDoc's wire-compatibility rule.
        if (response.rejectedFunKeys.isNotEmpty() || extended) {
          payload.writeInt(response.rejectedFunKeys.size)
          for (funKey in response.rejectedFunKeys) payload.writeInt(funKey)
        }
        if (extended) {
          payload.writeByte(OK_EXT_TAG_V1)
          payload.writeString(response.imageId ?: "")
          payload.writeInt(response.rejectionReasons.size)
          for ((funKey, reason) in response.rejectionReasons) {
            payload.writeInt(funKey)
            payload.writeString(reason)
          }
          // Last inside the extension, so older hosts never see it and a clean `Ok` keeps the golden bytes.
          payload.writeInt(response.wireProtocolVersion ?: WIRE_PROTOCOL_VERSION)
        }
      }
      is OpStreamReloadResponse.RestartRequired -> {
        payload.writeByte(RESP_RESTART_REQUIRED)
        payload.writeString(response.reason)
      }
      is OpStreamReloadResponse.Failed -> {
        payload.writeByte(RESP_FAILED)
        payload.writeString(response.message)
      }
    }
    return frameOf(FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE, payload.toByteArray())
  }

  // ─── Payload readers ──────────────────────────────────────────────────────────────────────────

  private fun readRequestPayload(r: Reader): OpStreamReloadRequest {
    val buildId = r.readString()
    val pluginVersion = r.readString()
    val mapSize = r.readInt()
    val streams = LinkedHashMap<Int, OpStream>()
    val valueParamCounts = LinkedHashMap<Int, Int>()
    repeat(mapSize) {
      val funKey = r.readInt()
      val opsCount = r.readInt()
      // Bound counts by the bytes remaining before allocating: a hostile count would throw
      // OutOfMemoryError, which the `catch (Exception)` above does not catch.
      require(opsCount in 0..(r.remaining() / 4)) { "opsCount $opsCount out of range" }
      val ops = IntArray(opsCount) { r.readInt() }
      val constCount = r.readInt()
      require(constCount in 0..r.remaining()) { "constCount $constCount out of range" }
      val consts = Array<Any?>(constCount) { readConst(r, depth = 0) }
      val valueParamCount = r.readUByte()
      streams[funKey] = OpStream(ops, consts)
      valueParamCounts[funKey] = valueParamCount
    }
    // Optional `expectedImageId`, present iff bytes remain. Blank normalizes to null, as in the JVM decoder.
    val expectedImageId =
      if (r.remaining() >= 4) r.readString().takeIf { it.isNotBlank() } else null
    // Optional wire protocol announcement, only behind an expectation (as the JVM encoder writes it). An
    // unknown tag yields null rather than reading on.
    val wireProtocolVersion =
      if (expectedImageId != null && r.remaining() >= 1 + 4 && r.peekUByte() == REQ_EXT_TAG_V1) {
        r.readUByte()
        r.readInt()
      } else {
        null
      }
    return OpStreamReloadRequest(
      buildId,
      pluginVersion,
      streams,
      valueParamCounts,
      expectedImageId,
      wireProtocolVersion,
    )
  }

  /**
   * Reads one nested op-stream; its `valueParamCount` is dropped. [depth] counts the `TAG_NESTED` consts
   * entered so far (see [MAX_NESTED_CONST_DEPTH]).
   */
  private fun readNestedOpStream(r: Reader, depth: Int): OpStream {
    // Refuse by name before recursing; the message reaches the host via [consumeDecodeFailureReason].
    check(depth <= MAX_NESTED_CONST_DEPTH) {
      "the op-stream nests NESTED consts more than $MAX_NESTED_CONST_DEPTH deep (depth $depth) - refused " +
        "before it can exhaust the stack; rebuild the app against a matching plugin if this frame is genuine"
    }
    val opsCount = r.readInt()
    require(opsCount in 0..(r.remaining() / 4)) { "nested opsCount $opsCount out of range" }
    val ops = IntArray(opsCount) { r.readInt() }
    val constCount = r.readInt()
    require(constCount in 0..r.remaining()) { "nested constCount $constCount out of range" }
    val consts = Array<Any?>(constCount) { readConst(r, depth) }
    r.readUByte() // valueParamCount: consumed (kept on the wire for symmetry), not stored on nested streams
    return OpStream(ops, consts)
  }

  private fun readConst(r: Reader, depth: Int): Any? =
    when (val tag = r.readUByte()) {
      TAG_INT -> r.readInt()
      TAG_BOOL -> r.readUByte() != 0
      TAG_STRING -> r.readString()
      TAG_NESTED -> readNestedOpStream(r, depth + 1)
      // No compose.ui here: decode to a (kind, bits) placeholder the runtime hydrates.
      TAG_VALUE_CLASS -> RawValueClassConst(r.readUByte(), r.readLong())
      // Primitive consts decode to real Kotlin values.
      TAG_FLOAT -> r.readFloat()
      TAG_LONG -> r.readLong()
      TAG_DOUBLE -> r.readDouble()
      else -> throw IllegalStateException("Unknown const tag: 0x${tag.toString(16)}")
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

    /** End of the readable region: the frame's declared payload end once [limitTo] is called. */
    private var limit = buf.size

    fun limitTo(end: Int) {
      if (end in 0..buf.size) limit = end
    }

    fun readByte(): Byte = buf[pos++]

    fun readUByte(): Int = buf[pos++].toInt() and 0xFF

    /** The next byte without consuming it, so an unknown tag leaves the cursor in place. */
    fun peekUByte(): Int = buf[pos].toInt() and 0xFF

    /** Bytes not yet consumed; lets the payload readers reject absurd element counts before allocating. */
    fun remaining(): Int = limit - pos

    fun readInt(): Int {
      val b0 = buf[pos].toInt() and 0xFF
      val b1 = buf[pos + 1].toInt() and 0xFF
      val b2 = buf[pos + 2].toInt() and 0xFF
      val b3 = buf[pos + 3].toInt() and 0xFF
      pos += 4
      return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    /** 8-byte big-endian read, bounded against [remaining]. */
    fun readLong(): Long {
      require(remaining() >= 8) { "readLong: need 8 bytes, have ${remaining()}" }
      var v = 0L
      for (i in 0 until 8) v = (v shl 8) or (buf[pos + i].toLong() and 0xFF)
      pos += 8
      return v
    }

    /** FLOAT const payload: raw bits to a Kotlin `Float` (bit-exact). */
    fun readFloat(): Float {
      require(remaining() >= 4) { "readFloat: need 4 bytes, have ${remaining()}" }
      return Float.fromBits(readInt())
    }

    /** DOUBLE const payload: raw bits to a Kotlin `Double`. */
    fun readDouble(): Double = Double.fromBits(readLong())

    fun readString(): String {
      val len = readInt()
      // Bounded, because the optional request trailer is a string whose presence is inferred.
      require(len in 0..remaining()) { "readString: length $len out of range (${remaining()} left)" }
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

    /** 8-byte big-endian write; counterpart of [Reader.readLong]. */
    @Suppress("unused")
    fun writeLong(value: Long) {
      for (shift in 56 downTo 0 step 8) out.add((value ushr shift).toByte())
    }

    fun writeString(value: String) {
      val bytes = value.encodeToByteArray()
      writeInt(bytes.size)
      for (b in bytes) out.add(b)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
  }
}

/**
 * Kotlin/Native copy of the JVM `Messages.OpStreamReloadRequest`. [valueParamCounts] carries each stream's
 * `interpretBlock` arity, which the runtime [OpStream] has no slot for.
 */
class OpStreamReloadRequest(
  val buildId: String,
  val pluginVersion: String,
  val streams: Map<Int, OpStream>,
  val valueParamCounts: Map<Int, Int>,
  /** The image the host means to reach, or null; a mismatch makes the handler refuse the push. */
  val expectedImageId: String? = null,
  /** The wire protocol version the host announced, or null for an older plugin (recorded, not refused). */
  val wireProtocolVersion: Int? = null,
)

/** Kotlin/Native copy of the JVM `Messages.OpStreamReloadResponse` (sealed Ok / RestartRequired / Failed). */
sealed interface OpStreamReloadResponse {
  /** [installedCount] streams applied; [rejectedFunKeys] are the funKeys the installer refused. */
  data class Ok(
    val installedCount: Int,
    val rejectedFunKeys: List<Int> = emptyList(),
    /** The answering image ([HotSwanImageIdentity.token]), or null to omit the extended trailer. */
    val imageId: String? = null,
    /** Why the device refused each of (a subset of) [rejectedFunKeys]. */
    val rejectionReasons: Map<Int, String> = emptyMap(),
    /** The wire protocol version to stamp; null stamps the codec's own (tests override it). */
    val wireProtocolVersion: Int? = null,
  ) : OpStreamReloadResponse

  data class RestartRequired(val reason: String) : OpStreamReloadResponse

  data class Failed(val message: String) : OpStreamReloadResponse
}
