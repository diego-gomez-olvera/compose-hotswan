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
package com.skydoves.compose.hotswan.cli

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket

/** One framed reply, or why there was none. Never an exception. */
internal sealed interface FrameReply {
  class Data(val payload: ByteArray) : FrameReply {
    val text: String get() = payload.toString(Charsets.UTF_8)
  }

  /** The app answered with another frame type: its runtime predates this request. */
  class Unsupported(val gotType: Int) : FrameReply

  /** Nothing usable answered: refused, timed out, closed early, or an oversized reply. */
  class Unavailable(val reason: String) : FrameReply
}

/**
 * The CLI's client for a HotSwan app server (`HotSwanV2Server` on Android and desktop, the Kotlin/Native
 * server on iOS). A fresh loopback socket per request, `[type:1][size:4 BE][payload]` both ways.
 */
internal class AppSocket(private val port: Int, private val host: String = "127.0.0.1") {

  /**
   * The app's identity, or `null`. A background app can be frozen by Android's cached-app freezer: its
   * socket still accepts, but nothing answers, so callers probing several candidates pass a short timeout.
   */
  fun heartbeat(timeoutMs: Int = 2_000): Messages.Heartbeat? {
    val reply = roundTrip(
      Protocol.encodeHeartbeat(),
      Protocol.FRAME_TYPE_HEARTBEAT,
      readTimeoutMs = timeoutMs,
      maxBytes = 64 * 1024,
    )
    return (reply as? FrameReply.Data)?.let {
      runCatching { Protocol.decodeHeartbeat(frame(Protocol.FRAME_TYPE_HEARTBEAT, it.payload)) }.getOrNull()
    }
  }

  /** The `0x18` semantics JSON (the runtime's hand-built shape with `available` / `reason`). */
  fun semantics(): FrameReply = roundTrip(
    Protocol.encodeSemanticsRequest(),
    Protocol.FRAME_TYPE_SEMANTICS_DATA,
    readTimeoutMs = 8_000,
    maxBytes = 8 * 1024 * 1024,
  )

  fun action(nodeId: Int, action: String, args: Map<String, String> = emptyMap()): FrameReply = roundTrip(
    Protocol.encodeInputAction(Messages.InputActionRequest(nodeId, action, args)),
    Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE,
    readTimeoutMs = 8_000,
    maxBytes = 64 * 1024,
  )

  fun stats(): FrameReply = roundTrip(
    frame(Protocol.FRAME_TYPE_STATS_REQUEST, ByteArray(0)),
    Protocol.FRAME_TYPE_STATS_RESPONSE,
    readTimeoutMs = 3_000,
    maxBytes = 256 * 1024,
  )

  /** Asks what the newest settle found; with [waitMs] > 0 the device may block until one completes. */
  fun reloadConfirm(generation: Long = -1, waitMs: Long = 0): Messages.ReloadConfirm? {
    val reply = roundTrip(
      Protocol.encodeReloadConfirmRequest(Messages.ReloadConfirmRequest(generation, waitMs)),
      Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE,
      readTimeoutMs = (waitMs + 3_000).toInt(),
      maxBytes = 64 * 1024,
    )
    return (reply as? FrameReply.Data)?.let { runCatching { Protocol.decodeReloadConfirmFromPayload(it.payload) }.getOrNull() }
  }

  /** True when something accepts a connection on the port, without sending a frame. */
  fun listening(timeoutMs: Int = 500): Boolean = try {
    Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
    true
  } catch (_: Exception) {
    false
  }

  private fun roundTrip(request: ByteArray, expectedType: Byte, readTimeoutMs: Int, maxBytes: Int): FrameReply = try {
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress(host, port), 2_000)
      socket.soTimeout = readTimeoutMs
      socket.getOutputStream().apply {
        write(request)
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      val type = input.readByte()
      if (type != expectedType) {
        FrameReply.Unsupported(type.toInt() and 0xFF)
      } else {
        val size = input.readInt()
        if (size !in 0..maxBytes) {
          FrameReply.Unavailable("reply of $size bytes is outside 0..$maxBytes")
        } else {
          FrameReply.Data(ByteArray(size).also { input.readFully(it) })
        }
      }
    }
  } catch (e: java.net.ConnectException) {
    FrameReply.Unavailable("nothing is listening on $host:$port")
  } catch (e: java.net.SocketTimeoutException) {
    FrameReply.Unavailable("the app did not answer within ${readTimeoutMs}ms")
  } catch (e: java.io.EOFException) {
    FrameReply.Unavailable("the connection closed before a reply (the app may be restarting or the forward is stale)")
  } catch (e: Exception) {
    FrameReply.Unavailable("${e.javaClass.simpleName}: ${e.message}")
  }

  companion object {
    fun frame(type: Byte, payload: ByteArray): ByteArray {
      val out = ByteArray(5 + payload.size)
      out[0] = type
      out[1] = (payload.size ushr 24).toByte()
      out[2] = (payload.size ushr 16).toByte()
      out[3] = (payload.size ushr 8).toByte()
      out[4] = payload.size.toByte()
      payload.copyInto(out, 5)
      return out
    }
  }
}
