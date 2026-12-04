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
package com.skydoves.compose.hotswan.stats

import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket

/** Parsed reply to a `RELOAD_HEALTH_REQUEST` (`0x15`): Compose's caught live-edit recompose errors. */
data class ReloadHealth(
  /** Number of live-edit recompose exceptions Compose caught silently for the last reload. */
  val caughtCount: Int,
  /** Class name of the first caught exception (e.g. `java.lang.ClassCastException`), or null. */
  val firstClass: String?,
  /** Whether Compose flagged the first error as recoverable. */
  val recoverable: Boolean,
  /**
   * Whether any caught error is reload-attributable: a `NoSuchMethodError` or similar from a stale
   * generated or native call site (a constructor/method signature change hot reload cannot apply). The
   * device runtime already latches `RestartRequired` for it; this lets the IDE and MCP annotate the
   * outcome as "signature changed, rebuild and reinstall".
   */
  val reloadAttributable: Boolean = false,
)

/**
 * Reload-health pull. Opens a fresh TCP connection to the device's `HotSwanV2Server` on
 * `127.0.0.1:<port>`, sends a `RELOAD_HEALTH_REQUEST` (`0x15`) and parses the `RELOAD_HEALTH_RESPONSE`
 * (`0x16`) reply, or returns `null` if the connection failed, the app is not running, or the frame was
 * malformed.
 *
 * A separate pull rather than part of the reload response: the live-edit exception is thrown during the
 * async recompose that runs after the synchronous reload `Ok` is on the wire (see
 * `HotSwanV2Server.handleReload`). Compose catches and latches it; this reads the latched state. Call it
 * 2 to 3 s after an applied reload, past the device's settle window.
 *
 * Works like [StatsClient] (fresh socket per poll, hand-rolled frame and regex parse, null on any
 * failure); protocol constants are mirrored locally to avoid a `:protocol` dependency.
 */
object ReloadHealthClient {

  /** Mirrors [com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_RELOAD_HEALTH_REQUEST]. */
  private const val FRAME_TYPE_RELOAD_HEALTH_REQUEST: Byte = 0x15

  /** Mirrors [com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_RELOAD_HEALTH_RESPONSE]. */
  private const val FRAME_TYPE_RELOAD_HEALTH_RESPONSE: Byte = 0x16

  private const val SOCKET_TIMEOUT_MS: Int = 1_500
  private const val MAX_RESPONSE_BYTES: Int = 16 * 1024

  /**
   * Sends a `RELOAD_HEALTH_REQUEST` and decodes the reply.
   *
   * @return the parsed health, or `null` on any failure (connect refused, timeout, unexpected frame type,
   *   malformed JSON). Treat `null` as "app not running yet" and back off without logging.
   */
  fun pollReloadHealth(port: Int = 8601): ReloadHealth? {
    val request = buildFrame(FRAME_TYPE_RELOAD_HEALTH_REQUEST, ByteArray(0))
    return try {
      Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
        socket.soTimeout = SOCKET_TIMEOUT_MS
        socket.tcpNoDelay = true
        socket.getOutputStream().apply { write(request); flush() }
        val input = DataInputStream(socket.getInputStream())
        val type = input.readByte()
        if (type != FRAME_TYPE_RELOAD_HEALTH_RESPONSE) return null
        val size = input.readInt()
        if (size !in 0..MAX_RESPONSE_BYTES) return null
        val payload = ByteArray(size).also { input.readFully(it) }
        parse(String(payload, Charsets.UTF_8))
      }
    } catch (_: ConnectException) {
      null
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Parses the hand-rolled JSON produced by `HotSwanV2Server`'s reload-health arm. Returns `null` if
   * `"caughtCount"` is missing or unparseable.
   *
   * Expected shape: `{"caughtCount":0,"firstClass":null,"recoverable":false,"reloadAttributable":false}`
   * or `{"caughtCount":2,"firstClass":"java.lang.NoSuchMethodError","recoverable":false,"reloadAttributable":true}`.
   * `reloadAttributable` defaults to `false` when absent (older device runtimes omit it).
   */
  internal fun parse(json: String): ReloadHealth? {
    val count = Regex(""""caughtCount"\s*:\s*(\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val firstClass = Regex(""""firstClass"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)
    val recoverable = Regex(""""recoverable"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1)?.toBoolean() ?: false
    val reloadAttributable =
      Regex(""""reloadAttributable"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1)?.toBoolean() ?: false
    return ReloadHealth(
      caughtCount = count,
      firstClass = firstClass,
      recoverable = recoverable,
      reloadAttributable = reloadAttributable,
    )
  }

  private fun buildFrame(type: Byte, payload: ByteArray): ByteArray {
    val frame = ByteArray(5 + payload.size)
    frame[0] = type
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    System.arraycopy(payload, 0, frame, 5, payload.size)
    return frame
  }
}
