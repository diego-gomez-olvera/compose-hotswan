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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * **[probeAppSessionId] over a real socket.**
 *
 * The probe is the only thing standing between the already-delivered filters and a record that describes
 * a dead process, so its failure modes matter as much as its success: every one of them must return
 * `null` ("unprovable", so drop nothing) rather than throw, because a probe that fails the build would
 * turn a backgrounded app into a red save, and a probe that answers wrongly would re-open the silent
 * stale it exists to close.
 *
 * Each case stands up a throw-away server on an ephemeral port and speaks the real wire format:
 * `[type:1][size:4 BE][payload]`, request type `0x03` (HEARTBEAT) with an empty body.
 */
class AppSessionProbeTest {

  /** Runs [respond] for one accepted connection; hands back what the probe actually sent. */
  private fun withServer(respond: (java.net.Socket) -> Unit, body: (Int) -> Unit): ByteArray? {
    val received = ArrayBlockingQueue<ByteArray>(1)
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      server.soTimeout = 10_000
      val t = Thread {
        runCatching {
          server.accept().use { client ->
            val input = DataInputStream(client.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            val payload = ByteArray(size).also { if (size > 0) input.readFully(it) }
            received.offer(byteArrayOf(type) + payload)
            respond(client)
          }
        }
      }
      t.isDaemon = true
      t.start()
      body(server.localPort)
      t.join(10_000)
    }
    return received.poll(1, TimeUnit.SECONDS)
  }

  private fun heartbeatFrame(json: String): ByteArray {
    val payload = json.toByteArray(Charsets.UTF_8)
    return byteArrayOf(
      FRAME_TYPE_HEARTBEAT,
      (payload.size ushr 24).toByte(),
      (payload.size ushr 16).toByte(),
      (payload.size ushr 8).toByte(),
      payload.size.toByte(),
    ) + payload
  }

  @Test fun `a heartbeat reply carrying a session id is read back verbatim`() {
    var probed: String? = "unset"
    val request = withServer(
      respond = { client ->
        client.getOutputStream().apply {
          write(heartbeatFrame("""{"timestamp":1770000000000,"sessionId":"abc-123-def"}"""))
          flush()
        }
      },
      body = { port -> probed = probeAppSessionId("127.0.0.1", port, 5_000) },
    )
    assertEquals("abc-123-def", probed)
    // The request is exactly one empty-bodied HEARTBEAT frame, the shape every shipped runtime already
    // answers. (A new frame type would make an old server close the connection instead of replying; see
    // probeAppSessionId's KDoc.)
    assertArrayEquals(byteArrayOf(FRAME_TYPE_HEARTBEAT), request)
  }

  @Test fun `field order does not matter and a plain old heartbeat means unprovable`() {
    var first: String? = "unset"
    withServer(
      respond = {
        it.getOutputStream().apply {
          write(heartbeatFrame("""{"sessionId":"s1","timestamp":1}"""))
          flush()
        }
      },
      body = { port -> first = probeAppSessionId("127.0.0.1", port, 5_000) },
    )
    assertEquals("s1", first)

    // A runtime older than this plugin answers the heartbeat without the field.
    var legacy: String? = "unset"
    withServer(
      respond = {
        it.getOutputStream().apply {
          write(heartbeatFrame("""{"timestamp":1770000000000}"""))
          flush()
        }
      },
      body = { port -> legacy = probeAppSessionId("127.0.0.1", port, 5_000) },
    )
    assertNull("no field ⇒ unprovable ⇒ the filters must drop nothing", legacy)

    // …and an explicitly blank id is a non-answer too, never a wildcard.
    var blank: String? = "unset"
    withServer(
      respond = {
        it.getOutputStream().apply {
          write(heartbeatFrame("""{"timestamp":1,"sessionId":""}"""))
          flush()
        }
      },
      body = { port -> blank = probeAppSessionId("127.0.0.1", port, 5_000) },
    )
    assertNull(blank)
  }

  @Test fun `every failure mode degrades to null instead of throwing`() {
    // (a) nothing listening on the port at all.
    val deadPort = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertNull("connection refused ⇒ null", probeAppSessionId("127.0.0.1", deadPort, 1_000))

    // (b) the server accepts and closes without replying (EOF mid-frame).
    var eof: String? = "unset"
    withServer(respond = { /* close */ }, body = { port -> eof = probeAppSessionId("127.0.0.1", port, 2_000) })
    assertNull("EOF ⇒ null", eof)

    // (c) a server that answers the wrong frame type (an old one that treats 0x03 as unknown and
    //     replies with an InterpreterReloadResponse Failed on 0x12).
    var wrongType: String? = "unset"
    withServer(
      respond = { client ->
        val payload = """{"type":"failed","message":"unknown frame type 0x3"}""".toByteArray()
        client.getOutputStream().apply {
          write(byteArrayOf(0x12, 0, 0, 0, payload.size.toByte()) + payload)
          flush()
        }
      },
      body = { port -> wrongType = probeAppSessionId("127.0.0.1", port, 2_000) },
    )
    assertNull("a non-heartbeat reply ⇒ null", wrongType)

    // (d) a heartbeat frame whose declared size is absurd (framing skew).
    var badSize: String? = "unset"
    withServer(
      respond = { client ->
        client.getOutputStream().apply {
          write(byteArrayOf(FRAME_TYPE_HEARTBEAT, 0x7F, 0x7F, 0x7F, 0x7F))
          flush()
        }
      },
      body = { port -> badSize = probeAppSessionId("127.0.0.1", port, 2_000) },
    )
    assertNull("an out-of-range size ⇒ null, never a 2 GB allocation", badSize)

    // (e) garbage body that is not JSON.
    var garbage: String? = "unset"
    withServer(
      respond = {
        it.getOutputStream().apply {
          write(heartbeatFrame("not json at all"))
          flush()
        }
      },
      body = { port -> garbage = probeAppSessionId("127.0.0.1", port, 2_000) },
    )
    assertNull(garbage)
  }

  /** One probe against a server that replies [reply] (or nothing); the identity it established. */
  private fun probeAgainst(reply: ByteArray?): AppIdentity {
    var identity: AppIdentity? = null
    withServer(
      respond = { client ->
        reply?.let {
          client.getOutputStream().apply {
            write(it)
            flush()
          }
        }
      },
      body = { port -> identity = probeAppIdentity("127.0.0.1", port, 2_000) },
    )
    return identity!!
  }

  @Test fun `the version the device's own encoder reports is read back, and only an answer counts as one`() {
    // The device's real encoder, not a hand-written body: the pusher's regex must read what the runtime sends.
    val current = probeAgainst(
      Protocol.encodeHeartbeat(Messages.Heartbeat(sessionId = "s", packageName = "p", hotswanVersion = "2.2.0")),
    )
    assertTrue(current.answered)
    assertEquals("2.2.0", current.hotswanVersion)
    assertNull("a match delivers", mismatchedHotswanVersion("2.2.0", current))
    assertEquals("another HotSwan is refused, naming it", "2.2.0", mismatchedHotswanVersion("2.2.1", current))

    // A runtime from before the field answers without it: an older HotSwan, refused.
    val older = probeAgainst(heartbeatFrame("""{"timestamp":1770000000000,"sessionId":"s","packageName":"p"}"""))
    assertTrue(older.answered)
    assertNull(older.hotswanVersion)
    assertEquals("", mismatchedHotswanVersion("2.2.0", older))

    // Nothing that is not a heartbeat answer is ever read as an old runtime: those deliver.
    val wrongType = """{"type":"failed","message":"unknown frame type 0x3"}""".toByteArray()
    val notAnswers = listOf(
      "no reply (EOF)" to null,
      "a non-heartbeat frame" to byteArrayOf(0x12, 0, 0, 0, wrongType.size.toByte()) + wrongType,
      "a body that is not a heartbeat" to heartbeatFrame("not json at all"),
    )
    for ((shape, reply) in notAnswers) {
      val identity = probeAgainst(reply)
      assertFalse(shape, identity.answered)
      assertNull(shape, mismatchedHotswanVersion("2.2.0", identity))
    }
    val deadPort = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertNull("connection refused", mismatchedHotswanVersion("2.2.0", probeAppIdentity("127.0.0.1", deadPort, 1_000)))
  }

  @Test fun `the session-id parser only accepts the sessionId key`() {
    assertEquals("x", parseHeartbeatSessionId("""{"sessionId":"x"}"""))
    assertEquals("x", parseHeartbeatSessionId("""{ "sessionId" : "x" }"""))
    assertNull(parseHeartbeatSessionId("""{"processSessionId2":"x"}"""))
    assertNull(parseHeartbeatSessionId("""{"timestamp":1}"""))
    assertNull(parseHeartbeatSessionId(""))
  }
}
