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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Compact binary codec for the op-stream reload transport (frames `0x1B`/`0x1C`).
 *
 * This is the JVM half (host, Gradle, IDE) of one spec that the hand-written Kotlin/Native decoder
 * (`OpStreamReloadCodec` in `hotswan-ios`) mirrors byte for byte. The device runtime has no
 * kotlinx-serialization, so this family is not JSON: both ends speak the fixed binary grammar below,
 * pinned by a shared golden-byte vector in the codec tests on each side.
 *
 * ## Wire grammar (all multi-byte integers big-endian)
 * ```
 * string      = [len:4][utf8 bytes]
 * intArray    = [count:4][int32 * count]
 * const       = [tag:1][payload]
 *                 0x01 INT         [value:4]
 *                 0x02 BOOL        [value:1]      (0 = false, 1 = true)
 *                 0x03 STRING      [string]
 *                 0x04 NESTED      [opstream]     (recursive)
 *                 0x05 VALUE_CLASS [kind:1][bits:8]   (kind: 1=Color/2=Dp/3=Sp; bits: value-class literal, BE)
 *                 0x06 FLOAT       [rawBits:4]    (Float.toRawBits() as int32 BE, bit-exact)
 *                 0x07 LONG        [value:8]      (int64 BE)
 *                 0x08 DOUBLE      [rawBits:8]    (Double.toRawBits() as int64 BE, bit-exact)
 * constList   = [count:4][const * count]
 * opstream    = [intArray ops][constList consts][valueParamCount:1]
 * request     = [string buildId][string pluginVersion][mapSize:4]{ [funKey:4][opstream] }*
 *                 ( [string expectedImageId]                ← optional
 *                   [reqExtTag:1=0x01][wireProtocolVersion:4] )?   ← only after an expectation
 * response    = [tag:1]
 *                 0x01 Ok               [installedCount:4] ( [rejectedCount:4][funKey:4 * n] )?
 *                                       ( [extTag:1=0x01][string imageId]
 *                                         [reasonCount:4]{ [funKey:4][string reason] }*
 *                                         [wireProtocolVersion:4] )?   ← last in the extension
 *                 0x02 RestartRequired  [string reason]
 *                 0x03 Failed           [string message]
 * ```
 *
 * ## Optional trailers
 * Every `(...)?` group above is an optional trailer. An older reader stops after the fields it knows and
 * never re-reads trailing bytes as a length, so a richer frame still decodes. A missing trailer decodes as
 * "not reported" (for example `rejectedFunKeys = null`, never an empty list). A request without
 * `expectedImageId` and a clean `Ok` stay byte-identical to the golden vectors. Two ordering rules keep
 * this true:
 *  - The wire-protocol announcement ([Protocol.WIRE_PROTOCOL_VERSION]) is only written inside a trailer the
 *    frame already carries: after a written `expectedImageId`, or last in the `Ok` extension.
 *  - Whenever the `Ok` extension is written, the rejected-key trailer precedes it, even if empty. An older
 *    reader takes the rejected-key branch on any remaining bytes; without the empty list it would read
 *    `[extTag][string…]` as a rejected count. An extended reply therefore always decodes `rejectedFunKeys`
 *    as a list, never `null`.
 *
 * These methods handle only the frame payload; [Protocol.encodeOpStreamReloadRequest] /
 * [Protocol.decodeOpStreamReloadRequest] wrap it in the `[type:1][size:4BE][payload]` frame.
 * `DataInputStream`/`DataOutputStream` are big-endian, matching the spec.
 */
public object OpStreamCodec {

  private const val TAG_INT: Int = 0x01
  private const val TAG_BOOL: Int = 0x02
  private const val TAG_STRING: Int = 0x03
  private const val TAG_NESTED: Int = 0x04
  private const val TAG_VALUE_CLASS: Int = 0x05
  private const val TAG_FLOAT: Int = 0x06
  private const val TAG_LONG: Int = 0x07
  private const val TAG_DOUBLE: Int = 0x08

  private const val RESP_OK: Int = 0x01
  private const val RESP_RESTART_REQUIRED: Int = 0x02
  private const val RESP_FAILED: Int = 0x03

  /**
   * Version tag opening the `Ok` extended trailer (image identity and rejection reasons). Must equal
   * `OpStreamReloadCodec.OK_EXT_TAG_V1` in `hotswan-ios`, a separate Gradle build, so the value is
   * duplicated and pinned by a test. A tag rather than a bare append so a later addition can be
   * recognized, and so a reader meeting an unknown tag stops instead of mis-parsing a newer layout.
   */
  public const val OK_EXT_TAG_V1: Int = 0x01

  /**
   * Version tag opening the request's extended trailer (the host's wire-protocol announcement). The
   * request-side twin of [OK_EXT_TAG_V1], pinned the same way: `OpStreamReloadCodec.REQ_EXT_TAG_V1` in
   * `hotswan-ios` must equal it, and a test on each side asserts the literal.
   */
  public const val REQ_EXT_TAG_V1: Int = 0x01

  // ─── Request ────────────────────────────────────────────────────────────────────────────────

  /** Encode an [Messages.OpStreamReloadRequest] to its frame payload (see the grammar above). */
  public fun encodeRequestPayload(request: Messages.OpStreamReloadRequest): ByteArray {
    val bos = ByteArrayOutputStream()
    DataOutputStream(bos).use { out ->
      writeString(out, request.buildId)
      writeString(out, request.pluginVersion)
      out.writeInt(request.streams.size)
      for ((funKey, stream) in request.streams) {
        out.writeInt(funKey)
        writeOpStream(out, stream)
      }
      // A blank expectation is not an expectation: the device reads the trailer by presence and refuses any
      // push whose expectation is not its own token, so a blank one would get every push refused.
      // The announcement follows only a written expectation (see the class KDoc); announcing without one
      // would need a blank image slot and change the golden bytes. Production always sends an expectation.
      val expectation = request.expectedImageId?.takeIf { it.isNotBlank() }
      if (expectation != null) {
        writeString(out, expectation)
        out.writeByte(REQ_EXT_TAG_V1)
        out.writeInt(request.wireProtocolVersion ?: Protocol.WIRE_PROTOCOL_VERSION)
      }
    }
    return bos.toByteArray()
  }

  /** Decode an [Messages.OpStreamReloadRequest] from a frame payload. */
  public fun decodeRequestPayload(payload: ByteArray): Messages.OpStreamReloadRequest {
    DataInputStream(ByteArrayInputStream(payload)).use { input ->
      val buildId = readString(input)
      val pluginVersion = readString(input)
      val mapSize = input.readInt()
      val streams = LinkedHashMap<Int, Messages.SerializedOpStream>(mapSize)
      repeat(mapSize) {
        val funKey = input.readInt()
        streams[funKey] = readOpStream(input)
      }
      // Present iff bytes remain after the stream map; blank means "no expectation", as in the encoder.
      val expectedImageId = readTrailerString(input)?.takeIf { it.isNotBlank() }
      // Only after a successfully read expectation: [readTrailerString] consumes its four length bytes
      // before rejecting an absurd length, so after a truncated trailer the cursor sits inside the image
      // string, and reading there would invent a `wireProtocolVersion` that could refuse a valid reload.
      val wireProtocolVersion = if (expectedImageId != null) readTrailerWireProtocolVersion(input) else null
      return Messages.OpStreamReloadRequest(
        buildId,
        pluginVersion,
        streams,
        expectedImageId,
        wireProtocolVersion,
      )
    }
  }

  /**
   * Reads the optional `[reqExtTag:1][wireProtocolVersion:4]` trailer, or returns `null` when it is absent,
   * truncated, or opened by an unknown tag. Never throws: the request that carries it is still installable,
   * and refusing a reload over an unreadable diagnostic would defeat its purpose.
   */
  private fun readTrailerWireProtocolVersion(input: DataInputStream): Int? {
    // `available()` is exact: the stream is a ByteArrayInputStream over the whole payload.
    if (input.available() < 1 + Int.SIZE_BYTES) return null
    return try {
      if (input.readUnsignedByte() != REQ_EXT_TAG_V1) return null
      input.readInt()
    } catch (_: java.io.IOException) {
      null
    }
  }

  // ─── Response ───────────────────────────────────────────────────────────────────────────────

  /** Encode an [Messages.OpStreamReloadResponse] to its frame payload. */
  public fun encodeResponsePayload(response: Messages.OpStreamReloadResponse): ByteArray {
    val bos = ByteArrayOutputStream()
    DataOutputStream(bos).use { out ->
      when (response) {
        is Messages.OpStreamReloadResponse.Ok -> {
          out.writeByte(RESP_OK)
          out.writeInt(response.installedCount)
          val extended = response.imageId != null || response.rejectionReasons.isNotEmpty()
          // `null` and an empty list both encode as "no trailer" so a clean `Ok` stays byte-identical, but
          // the trailer is always written (possibly empty) before the extension; see the class KDoc.
          val rejected = response.rejectedFunKeys
          if (!rejected.isNullOrEmpty() || extended) {
            out.writeInt(rejected?.size ?: 0)
            for (funKey in rejected.orEmpty()) out.writeInt(funKey)
          }
          if (extended) {
            out.writeByte(OK_EXT_TAG_V1)
            // As the Kotlin/Native producer does: an extension carried by reasons alone still fills the
            // string slot, and the decoder maps "" back to null.
            writeString(out, response.imageId ?: "")
            out.writeInt(response.rejectionReasons.size)
            for ((funKey, reason) in response.rejectionReasons) {
              out.writeInt(funKey)
              writeString(out, reason)
            }
            // Last inside the extension, so an older host that stops after the reasons never sees it and
            // a clean `Ok` keeps the golden layout.
            out.writeInt(response.wireProtocolVersion ?: Protocol.WIRE_PROTOCOL_VERSION)
          }
        }
        is Messages.OpStreamReloadResponse.RestartRequired -> {
          out.writeByte(RESP_RESTART_REQUIRED)
          writeString(out, response.reason)
        }
        is Messages.OpStreamReloadResponse.Failed -> {
          out.writeByte(RESP_FAILED)
          writeString(out, response.message)
        }
      }
    }
    return bos.toByteArray()
  }

  /** Decode an [Messages.OpStreamReloadResponse] from a frame payload. */
  public fun decodeResponsePayload(payload: ByteArray): Messages.OpStreamReloadResponse {
    DataInputStream(ByteArrayInputStream(payload)).use { input ->
      return when (val tag = input.readUnsignedByte()) {
        RESP_OK -> readOk(input)
        RESP_RESTART_REQUIRED -> Messages.OpStreamReloadResponse.RestartRequired(readString(input))
        RESP_FAILED -> Messages.OpStreamReloadResponse.Failed(readString(input))
        else -> throw IllegalArgumentException("Unknown OpStreamReloadResponse tag: 0x${tag.toString(16)}")
      }
    }
  }

  /**
   * Reads the optional rejected-key trailer, or returns `null` ("not reported") when it is absent,
   * truncated or absurd. Never throws: a malformed reply must not fail the reload task.
   */
  private fun readRejectedFunKeys(input: DataInputStream): List<Int>? {
    // `available()` is exact here: the stream is a ByteArrayInputStream over the whole payload.
    if (input.available() < Int.SIZE_BYTES) return null
    return try {
      val count = input.readInt()
      if (count < 0 || count > input.available() / Int.SIZE_BYTES) return null
      List(count) { input.readInt() }
    } catch (_: java.io.IOException) {
      null
    }
  }

  /** Reads an `Ok` payload. The three reads are order-dependent, so they are statements, not arguments. */
  private fun readOk(input: DataInputStream): Messages.OpStreamReloadResponse.Ok {
    val installedCount = input.readInt()
    val rejected = readRejectedFunKeys(input)
    val extension = readOkExtension(input)
    return Messages.OpStreamReloadResponse.Ok(
      installedCount = installedCount,
      rejectedFunKeys = rejected,
      imageId = extension?.imageId,
      rejectionReasons = extension?.reasons.orEmpty(),
      wireProtocolVersion = extension?.wireProtocolVersion,
    )
  }

  /** The decoded `Ok` extension; see [readOkExtension]. */
  private class OkExtension(
    val imageId: String?,
    val reasons: Map<Int, String>,
    val wireProtocolVersion: Int?,
  )

  /**
   * Reads the optional `Ok` extension, or returns `null` when it is absent. Must be called after
   * [readRejectedFunKeys]. An unknown tag (a newer layout) stops rather than mis-parsing, and a truncated
   * trailer keeps what was validly read; it never throws and never fabricates a reason for a funKey.
   */
  private fun readOkExtension(input: DataInputStream): OkExtension? {
    if (input.available() < 1) return null
    return try {
      if (input.readUnsignedByte() != OK_EXT_TAG_V1) return null
      // The producer always writes this slot, so one that does not read means a corrupt trailer. Stop:
      // reading the reasons from a misaligned offset could fabricate a reason for a funKey.
      val imageId = readTrailerString(input) ?: return null
      val reasons = readRejectionReasons(input)
      val wireProtocolVersion = if (input.available() >= Int.SIZE_BYTES) input.readInt() else null
      OkExtension(
        // "" means "reasons but no identity": map it to null, never to a blank token a comparison could match.
        imageId = imageId.takeIf { it.isNotBlank() },
        reasons = reasons,
        wireProtocolVersion = wireProtocolVersion,
      )
    } catch (_: java.io.IOException) {
      null
    }
  }

  /** `[reasonCount:4]{ [funKey:4][string reason] }*`; anything unreadable degrades to what was read. */
  private fun readRejectionReasons(input: DataInputStream): Map<Int, String> {
    if (input.available() < Int.SIZE_BYTES) return emptyMap()
    val count = input.readInt()
    // Each entry is at least 8 bytes; bound the count before allocating so a corrupt value cannot drive a
    // multi-GB reservation.
    if (count < 0 || count > input.available() / (Int.SIZE_BYTES * 2)) return emptyMap()
    val reasons = LinkedHashMap<Int, String>(count)
    repeat(count) {
      if (input.available() < Int.SIZE_BYTES) return reasons
      val funKey = input.readInt()
      val reason = readTrailerString(input) ?: return reasons
      reasons[funKey] = reason
    }
    return reasons
  }

  /**
   * Reads a `[len:4][utf8]` string whose presence is inferred from the remaining bytes, so unlike
   * [readString] its length is validated against what is left before a `ByteArray` is allocated. Returns
   * `null` when the string is absent or the length is not credible.
   */
  private fun readTrailerString(input: DataInputStream): String? {
    if (input.available() < Int.SIZE_BYTES) return null
    val len = input.readInt()
    if (len < 0 || len > input.available()) return null
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return String(bytes, Charsets.UTF_8)
  }

  // ─── Element writers/readers ──────────────────────────────────────────────────────────────────

  private fun writeString(out: DataOutputStream, value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    out.writeInt(bytes.size)
    out.write(bytes)
  }

  private fun readString(input: DataInputStream): String {
    val len = input.readInt()
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return String(bytes, Charsets.UTF_8)
  }

  private fun writeOpStream(out: DataOutputStream, stream: Messages.SerializedOpStream) {
    // intArray ops = [count:4][int32 * count]
    out.writeInt(stream.ops.size)
    for (op in stream.ops) out.writeInt(op)
    // constList = [count:4][const * count]
    out.writeInt(stream.consts.size)
    for (const in stream.consts) writeConst(out, const)
    // valueParamCount:1
    out.writeByte(stream.valueParamCount)
  }

  private fun readOpStream(input: DataInputStream): Messages.SerializedOpStream {
    val opsCount = input.readInt()
    val ops = IntArray(opsCount) { input.readInt() }
    val constCount = input.readInt()
    val consts = ArrayList<Messages.SerializedConst>(constCount)
    repeat(constCount) { consts += readConst(input) }
    val valueParamCount = input.readUnsignedByte()
    return Messages.SerializedOpStream(ops, consts, valueParamCount)
  }

  private fun writeConst(out: DataOutputStream, const: Messages.SerializedConst) {
    when (const) {
      is Messages.SerializedConst.IntConst -> {
        out.writeByte(TAG_INT)
        out.writeInt(const.value)
      }
      is Messages.SerializedConst.BoolConst -> {
        out.writeByte(TAG_BOOL)
        out.writeByte(if (const.value) 1 else 0)
      }
      is Messages.SerializedConst.StringConst -> {
        out.writeByte(TAG_STRING)
        writeString(out, const.value)
      }
      is Messages.SerializedConst.NestedConst -> {
        out.writeByte(TAG_NESTED)
        writeOpStream(out, const.stream)
      }
      is Messages.SerializedConst.ValueClassConst -> {
        out.writeByte(TAG_VALUE_CLASS)
        out.writeByte(const.kind)
        out.writeLong(const.bits) // 8-byte big-endian, matching the Kotlin/Native reader
      }
      is Messages.SerializedConst.FloatConst -> {
        out.writeByte(TAG_FLOAT)
        out.writeInt(const.value.toRawBits()) // Float raw bits → int32 BE (bit-exact, matching the Kotlin/Native reader)
      }
      is Messages.SerializedConst.LongConst -> {
        out.writeByte(TAG_LONG)
        out.writeLong(const.value) // int64 BE
      }
      is Messages.SerializedConst.DoubleConst -> {
        out.writeByte(TAG_DOUBLE)
        out.writeLong(const.value.toRawBits()) // Double raw bits → int64 BE (bit-exact)
      }
    }
  }

  private fun readConst(input: DataInputStream): Messages.SerializedConst =
    when (val tag = input.readUnsignedByte()) {
      TAG_INT -> Messages.SerializedConst.IntConst(input.readInt())
      TAG_BOOL -> Messages.SerializedConst.BoolConst(input.readUnsignedByte() != 0)
      TAG_STRING -> Messages.SerializedConst.StringConst(readString(input))
      TAG_NESTED -> Messages.SerializedConst.NestedConst(readOpStream(input))
      TAG_VALUE_CLASS -> Messages.SerializedConst.ValueClassConst(input.readUnsignedByte(), input.readLong())
      TAG_FLOAT -> Messages.SerializedConst.FloatConst(Float.fromBits(input.readInt()))
      TAG_LONG -> Messages.SerializedConst.LongConst(input.readLong())
      TAG_DOUBLE -> Messages.SerializedConst.DoubleConst(Double.fromBits(input.readLong()))
      else -> throw IllegalArgumentException("Unknown const tag: 0x${tag.toString(16)}")
    }
}
