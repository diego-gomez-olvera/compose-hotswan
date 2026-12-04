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

/**
 * Point-in-time snapshot of the device's dispatch counters, decoded from a `STATS_RESPONSE` (`0x14`)
 * frame. See `Messages.StatsResponse` / `DispatchStats.snapshot` in `:interpreter-runtime` for the wire
 * format.
 *
 * `topN` mirrors the device's hottest-classes histogram (sorted by count, descending, capped at 10). Class
 * names are JVM-internal (`com/example/HomeContent`); the renderer converts them for display.
 */
data class StatsSnapshot(
  val total: Long,
  val tracked: Int,
  val topN: List<ClassEntry>,
  /** Wall-clock millis at receive time, for client-side rate-of-change computation. */
  val receivedAtMs: Long,
) {
  data class ClassEntry(val className: String, val count: Long)
}

/**
 * Opens a fresh TCP connection to the device's `HotSwanV2Server` on `127.0.0.1:<port>`, sends a
 * `STATS_REQUEST` (`0x13`) frame and parses the `STATS_RESPONSE` (`0x14`) reply. Returns `null` if the
 * connection failed, the app is not running, or the frame was malformed. Synchronous; the [StatsPoller]
 * coroutine confines it to an IO dispatcher.
 *
 * A fresh socket per poll costs well under a millisecond on `127.0.0.1` and self-heals when `adb forward`
 * is re-created after a replug or app restart, where a kept-open socket could wedge.
 *
 * Protocol constants are mirrored locally to avoid a `:protocol` dependency in `:plugin`.
 */
object StatsClient {

  /** Mirrors [Protocol.FRAME_TYPE_STATS_REQUEST]. */
  private const val FRAME_TYPE_STATS_REQUEST: Byte = 0x13

  /** Mirrors [Protocol.FRAME_TYPE_STATS_RESPONSE]. */
  private const val FRAME_TYPE_STATS_RESPONSE: Byte = 0x14

  /** Per-poll connect+read timeout. Polls run about every 2 s; 1.5 s keeps them from piling up on a slow
   *  device while letting a healthy app respond. */
  private const val SOCKET_TIMEOUT_MS: Int = 1_500

  /** Hard cap on the response payload, far above any plausible top-N JSON (about 1.2 KB). Guards against a
   *  malformed `int` size field. */
  private const val MAX_RESPONSE_BYTES: Int = 64 * 1024

  /**
   * Sends a `STATS_REQUEST` and decodes the reply.
   *
   * @return the snapshot, or `null` on any failure (connect refused, timeout, unexpected frame type,
   *   malformed JSON). Treat `null` as "app not running yet" and back off without logging.
   */
  fun pollStats(port: Int = 8601): StatsSnapshot? {
    val request = buildFrame(FRAME_TYPE_STATS_REQUEST, ByteArray(0))
    return try {
      Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
        socket.soTimeout = SOCKET_TIMEOUT_MS
        socket.tcpNoDelay = true
        socket.getOutputStream().apply { write(request); flush() }
        val input = DataInputStream(socket.getInputStream())
        val type = input.readByte()
        if (type != FRAME_TYPE_STATS_RESPONSE) return null
        val size = input.readInt()
        if (size !in 0..MAX_RESPONSE_BYTES) return null
        val payload = ByteArray(size).also { input.readFully(it) }
        parseSnapshot(String(payload, Charsets.UTF_8))
      }
    } catch (_: ConnectException) {
      null
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Parses the hand-rolled JSON produced by `DispatchStats.snapshot()`. The shape is fixed and small, and
   * kotlinx-serialization is not on the plugin classpath, so a regex extractor is used. Returns `null` if
   * `"total"` is missing or unparseable.
   *
   * Expected shape:
   * ```
   * {"total":1234567,"tracked":87,"topN":[{"class":"com/foo/Bar","count":12345},…]}
   * ```
   */
  internal fun parseSnapshot(json: String): StatsSnapshot? {
    val total = Regex(""""total"\s*:\s*(\d+)""").find(json)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    val tracked = Regex(""""tracked"\s*:\s*(\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val topN = Regex(""""class"\s*:\s*"([^"]+)"\s*,\s*"count"\s*:\s*(\d+)""")
      .findAll(json)
      .mapNotNull { m ->
        val name = m.groupValues[1]
        val count = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
        StatsSnapshot.ClassEntry(name, count)
      }
      .toList()
    return StatsSnapshot(total = total, tracked = tracked, topN = topN, receivedAtMs = System.currentTimeMillis())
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
