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
 * What an uninstall did: the keys whose block was dropped, the subset whose composed state went with it, and
 * every key still running an installed block afterwards (the complete registry, not the stats frame's
 * truncated install history).
 */
class IosUninstallResult(
  val uninstalled: List<Int>,
  val discarded: List<Int>,
  val live: List<Int>,
)

/** Drops the named keys' blocks. Runs on the compose thread; the shell backs it with `HotSwanBlocks`. */
typealias IosUninstaller = (keys: IntArray) -> IosUninstallResult

/**
 * Frames 0x23 / 0x24: put named composables back on their compiled bodies.
 *
 * A save that returns the source to the build the app was installed with leaves nothing to push, while the
 * app still runs the blocks earlier reloads installed. Without this the host's only remedy is a full
 * reload, whose warm restart also turns the delta tier off for the rest of the process.
 *
 * Request payload: `[imageLen:2 BE][expected image token, UTF-8][count:4 BE][funKey:4 BE]*`, optionally
 * followed by a literal-key trailer (see [decode]). An empty token means no expectation; an empty key list
 * asks only for the registry (`live`).
 *
 * Reply payload, JSON: `{"ok":true,"imageId":…,"uninstalled":[…],"discarded":[…],"live":[…]}`, or
 * `{"ok":false,"reason":…}` when nothing was touched. The host may skip its full reload only on a positive
 * reply; every other answer, including an older runtime's refusal of the unknown type, leaves it in place.
 */
object IosUninstallHandler {

  // Must match the JVM `:protocol` `Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST/_RESPONSE` (0x23/0x24); this
  // module cannot depend on `:protocol`. A test on each side pins the literals.
  const val FRAME_TYPE_IOS_UNINSTALL_REQUEST: Byte = 0x23
  const val FRAME_TYPE_IOS_UNINSTALL_RESPONSE: Byte = 0x24

  /** More keys than any module declares; a larger count is a corrupt frame, not a request. */
  const val MAX_KEYS: Int = 65_536

  /**
   * A decoded request, or null when the payload is malformed. Pure, so a test can pin the grammar.
   * [literalKeys] is the optional trailer: literal-overlay keys the host asks to drop together with these
   * blocks.
   */
  class Request(val expectedImageId: String?, val keys: IntArray, val literalKeys: List<String> = emptyList())

  fun decode(frame: ByteArray): Request? {
    if (frame.size < 5 || frame[0] != FRAME_TYPE_IOS_UNINSTALL_REQUEST) return null
    val size = readInt(frame, 1)
    if (size < 0 || frame.size != 5 + size || size < 6) return null
    var at = 5
    val imageLen = ((frame[at].toInt() and 0xFF) shl 8) or (frame[at + 1].toInt() and 0xFF)
    at += 2
    if (at + imageLen + 4 > frame.size) return null
    val image = frame.decodeToString(at, at + imageLen)
    at += imageLen
    val count = readInt(frame, at)
    at += 4
    if (count < 0 || count > MAX_KEYS || at + 4 * count > frame.size) return null
    val keys = IntArray(count) { readInt(frame, at + 4 * it) }
    at += 4 * count
    // The optional trailer `[count:4]{[len:4][utf8]}`. A runtime that predates the trailer refuses a frame
    // carrying one as malformed and touches nothing.
    val literalKeys = if (at == frame.size) emptyList() else readStrings(frame, at) ?: return null
    return Request(image.takeIf { it.isNotBlank() }, keys, literalKeys)
  }

  /** The trailer's strings, or null unless they parse exactly to the end of [frame]. */
  private fun readStrings(frame: ByteArray, from: Int): List<String>? {
    if (from + 4 > frame.size) return null
    val count = readInt(frame, from)
    // An empty trailer is not one: the host sends it only with keys, and four stray zero bytes stay malformed.
    if (count <= 0 || count > MAX_KEYS) return null
    var at = from + 4
    val out = ArrayList<String>(count)
    repeat(count) {
      if (at + 4 > frame.size) return null
      val len = readInt(frame, at)
      at += 4
      if (len < 0 || len > frame.size - at) return null
      out += frame.decodeToString(at, at + len)
      at += len
    }
    return if (at == frame.size) out else null
  }

  /** The request frame the host sends. Mirrors [decode]; the JVM host has its own copy, pinned by bytes. */
  fun encodeRequest(expectedImageId: String?, keys: IntArray, literalKeys: List<String> = emptyList()): ByteArray {
    val image = expectedImageId.orEmpty().encodeToByteArray()
    require(image.size <= 0xFFFF) { "image token longer than 65535 bytes" }
    val strings = literalKeys.map { it.encodeToByteArray() }
    val trailer = if (strings.isEmpty()) 0 else 4 + strings.sumOf { 4 + it.size }
    val payloadSize = 2 + image.size + 4 + 4 * keys.size + trailer
    val frame = ByteArray(5 + payloadSize)
    frame[0] = FRAME_TYPE_IOS_UNINSTALL_REQUEST
    writeInt(frame, 1, payloadSize)
    frame[5] = (image.size ushr 8).toByte()
    frame[6] = image.size.toByte()
    image.copyInto(frame, 7)
    var at = 7 + image.size
    writeInt(frame, at, keys.size)
    at += 4
    for (key in keys) {
      writeInt(frame, at, key)
      at += 4
    }
    if (strings.isNotEmpty()) {
      writeInt(frame, at, strings.size)
      at += 4
      for (bytes in strings) {
        writeInt(frame, at, bytes.size)
        at += 4
        bytes.copyInto(frame, at)
        at += bytes.size
      }
    }
    return frame
  }

  /**
   * Answers one request [frame]. [uninstall] is null when the shell wired none, which answers a refusal
   * rather than an empty success: "nothing was uninstalled" would read as "nothing was installed".
   */
  fun handleFrame(
    frame: ByteArray,
    uninstall: IosUninstaller?,
    runOnComposeThread: (block: () -> Unit) -> Unit,
    /** Drops literal-overlay keys and returns how many went; null when this app wired no drop. */
    dropLiteralOverlay: ((List<String>) -> Int)? = null,
  ): ByteArray {
    val request = decode(frame) ?: return refusal("the uninstall request is malformed; nothing was touched")
    if (uninstall == null) {
      return refusal("this app's HotSwan runtime has no uninstall wired; nothing was touched")
    }
    val token = HotSwanImageIdentity.token
    val expected = request.expectedImageId
    if (expected != null && expected != token) {
      return refusal(
        "wrong image: this uninstall targets image $expected but reached image $token, which does not own " +
          "the composition on screen; nothing was touched",
      )
    }
    val ownership = HotSwanImageIdentity.ownershipVerdict()
    if (ownership is HotSwanImageOwnership.Superseded) {
      return refusal(
        "superseded image: this server is image $token, but the port file names image " +
          "${ownership.ownerToken}; its registry is not what the screen reads, so nothing was touched",
      )
    }
    var result: IosUninstallResult? = null
    var dropped: Int? = null
    var failure: Throwable? = null
    runOnComposeThread {
      try {
        result = uninstall(request.keys)
        // The restored bodies are compiled from the source the host found equal to the image, so a literal
        // patch they read is stale or redundant. Same hop, so no frame composes between the two. A reply
        // without the count tells the host nothing was dropped.
        if (request.literalKeys.isNotEmpty() && dropLiteralOverlay != null) {
          dropped = dropLiteralOverlay(request.literalKeys)
        }
      } catch (t: Throwable) {
        failure = t
      }
    }
    val done = result ?: return refusal(
      "the uninstall threw on the compose thread (${failure?.let { it::class.simpleName } ?: "no result"}); " +
        "the host must not assume anything was removed",
    )
    return encodeResponse(
      buildString {
        append("{\"ok\":true,\"imageId\":\"").append(escapeJson(token)).append('"')
        append(",\"uninstalled\":").append(done.uninstalled.joinToString(",", "[", "]"))
        append(",\"discarded\":").append(done.discarded.joinToString(",", "[", "]"))
        append(",\"live\":").append(done.live.joinToString(",", "[", "]"))
        dropped?.let { append(",\"literalsDropped\":").append(it) }
        append('}')
      },
    )
  }

  private fun refusal(reason: String): ByteArray =
    encodeResponse("{\"ok\":false,\"reason\":\"${escapeJson(reason)}\"}")

  private fun encodeResponse(json: String): ByteArray {
    val payload = json.encodeToByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = FRAME_TYPE_IOS_UNINSTALL_RESPONSE
    writeInt(frame, 1, payload.size)
    payload.copyInto(frame, 5)
    return frame
  }

  private fun readInt(bytes: ByteArray, at: Int): Int =
    ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
      ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

  private fun writeInt(bytes: ByteArray, at: Int, value: Int) {
    bytes[at] = (value ushr 24).toByte()
    bytes[at + 1] = (value ushr 16).toByte()
    bytes[at + 2] = (value ushr 8).toByte()
    bytes[at + 3] = value.toByte()
  }

  private fun escapeJson(s: String): String = buildString(s.length) {
    for (ch in s) {
      when {
        ch == '"' -> append("\\\"")
        ch == '\\' -> append("\\\\")
        ch.code < 0x20 -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
        else -> append(ch)
      }
    }
  }
}
