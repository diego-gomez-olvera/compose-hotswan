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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The agent app-driving arms (`0x17` / `0x19`) checked end to end over a real socket against a real
 * [HotSwanV2Server].
 *
 * A frame missing from the frame table falls to the unknown-frame branch, which replies with an
 * `InterpreterReloadResponse.Failed` and drops the connection, so a caller could not tell it from a broken
 * app. These tests dial the server exactly as the IDE's `AgentFrameClient` does and assert the frame type that
 * comes back, so a regression that removes the arm fails here rather than on a device.
 *
 * The walk itself needs an Android view hierarchy this JVM does not have, so the payload asserted is the honest
 * refusal, which is the other half of the contract and must never regress into an unexplained empty tree.
 */
class AgentDrivingFrameArmTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  @Test fun `0x17 is answered with a 0x18 carrying a named refusal, not a dropped connection`() {
    withServer { port ->
      val (type, payload) = roundTrip(port, Protocol.FRAME_TYPE_SEMANTICS_REQUEST, ByteArray(0))
      assertEquals("the semantics arm must answer SEMANTICS_DATA", Protocol.FRAME_TYPE_SEMANTICS_DATA, type)
      assertNotEquals("must NOT fall through to the unknown-frame branch", Protocol.FRAME_TYPE_SEMANTICS_REQUEST, type)
      assertTrue(payload.contains("\"available\":false"))
      assertTrue("the refusal names why, got: $payload", payload.contains(ComposeSemanticsReader.NO_ANDROID_HOST_REASON))
    }
  }

  @Test fun `0x19 is answered with a 0x1A carrying a named failure`() {
    withServer { port ->
      val body = """{"nodeId":12,"action":"click","args":{}}""".toByteArray(Charsets.UTF_8)
      val (type, payload) = roundTrip(port, Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST, body)
      assertEquals(Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE, type)
      assertTrue(payload.contains("\"success\":false"))
      assertTrue("the failure names why, got: $payload", payload.contains("\"errorMessage\""))
    }
  }

  @Test fun `a malformed 0x19 body still gets a well-formed 0x1A instead of dropping the connection`() {
    withServer { port ->
      val (type, payload) = roundTrip(
        port,
        Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST,
        "}{ not json".toByteArray(Charsets.UTF_8),
      )
      assertEquals(Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE, type)
      assertTrue(payload.contains("\"success\":false"))
      assertTrue("must name the malformed payload, got: $payload", payload.contains("malformed"))
    }
  }

  @Test fun `both arms keep the connection alive for a following frame`() {
    // The unknown-frame branch returns (closing the socket). Serving a second frame on the same
    // connection is the observable difference between "handled" and "fell through".
    withServer { port ->
      Socket().use { socket ->
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
        socket.soTimeout = 10_000
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        out.write(frame(Protocol.FRAME_TYPE_SEMANTICS_REQUEST, ByteArray(0)))
        out.flush()
        assertEquals(Protocol.FRAME_TYPE_SEMANTICS_DATA, readReply(input).first)

        out.write(frame(Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST, """{"nodeId":1,"action":"click"}""".toByteArray()))
        out.flush()
        assertEquals(Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE, readReply(input).first)
      }
    }
  }

  // ── Harness ──────────────────────────────────────────────────────────────────────────────────

  /** Start a server on a free loopback port, run [block] against it, always stop it. */
  private fun withServer(block: (port: Int) -> Unit) {
    var lastFailure: Throwable? = null
    repeat(8) {
      val candidate = ServerSocket().use {
        it.reuseAddress = true
        it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        it.localPort
      }
      val server = HotSwanV2Server(
        InterpreterDispatcher(ClassTable(), StubArtBridge()),
        javaClass.classLoader!!,
        basePort = candidate,
        portScanRange = 1,
        mainThread = ImmediateMainThread,
      )
      server.start()
      try {
        if (!server.isBound) {
          // Lost the race for the just-released ephemeral port; retry with a fresh one.
          lastFailure = AssertionError("port $candidate was taken between reserve and bind")
          return@repeat
        }
        block(server.boundPort)
        return
      } finally {
        server.stop()
      }
    }
    throw AssertionError("could not start a server on a free loopback port", lastFailure)
  }

  private fun roundTrip(port: Int, type: Byte, payload: ByteArray): Pair<Byte, String> =
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
      socket.soTimeout = 10_000
      socket.getOutputStream().apply {
        write(frame(type, payload))
        flush()
      }
      readReply(DataInputStream(socket.getInputStream()))
    }

  private fun readReply(input: DataInputStream): Pair<Byte, String> {
    val type = input.readByte()
    val size = input.readInt()
    require(size in 0..(4 * 1024 * 1024)) { "reply size $size out of range" }
    return type to String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
  }

  private fun frame(type: Byte, payload: ByteArray): ByteArray = ByteArray(5 + payload.size).apply {
    this[0] = type
    this[1] = (payload.size ushr 24).toByte()
    this[2] = (payload.size ushr 16).toByte()
    this[3] = (payload.size ushr 8).toByte()
    this[4] = payload.size.toByte()
    payload.copyInto(this, 5)
  }
}
