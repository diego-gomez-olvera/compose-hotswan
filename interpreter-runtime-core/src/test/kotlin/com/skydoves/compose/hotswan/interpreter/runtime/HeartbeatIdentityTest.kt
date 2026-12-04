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
import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import com.skydoves.compose.hotswan.protocol.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The app has to say which app it is, on the channel the pusher already reads.
 *
 * The pusher addresses an app by a TCP port, and a port is not an identity: a library-module `hotReload` task
 * has no `applicationId` and targets the 8601 default, and `<filesDir>/hotswan_v2_port` outlives the process
 * that wrote it (only a clean [HotSwanV2Server.stop] deletes it), so even a correct `run-as` read can name a
 * port a different app has since taken. Either way one app's classes can be delivered into another, which
 * accepts them, registers them and reports success.
 *
 * Nothing on the host can close that gap, because the only thing that knows which app is running is the app.
 * So the heartbeat (already sent once per push for the session probe) carries the installed `applicationId`
 * alongside the session id, and the pusher refuses on a proven mismatch.
 *
 * This test pins the runtime end of that contract over a real socket: the value is reported, it is reported on
 * the same reply as [Messages.Heartbeat.sessionId] (so the pusher still pays exactly one round-trip), and the
 * default is silent so every non-Android host stays wire-identical.
 */
class HeartbeatIdentityTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  /** A port the OS just handed out and we immediately released: free with overwhelming likelihood. */
  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  private fun server(appIdentity: String? = null) = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = freePort(),
    mainThread = ImmediateMainThread,
    appIdentity = appIdentity ?: "",
  )

  /**
   * One HEARTBEAT (`0x03`) round-trip against a really-listening server; returns the raw reply frame (so a test
   * can assert on the bytes). [decode] turns it into a [Messages.Heartbeat].
   */
  private fun heartbeat(server: HotSwanV2Server): ByteArray {
    server.start()
    assertTrue("server must actually be listening", server.isBound)
    return Socket(InetAddress.getByName("127.0.0.1"), server.boundPort).use { socket ->
      socket.soTimeout = 5_000
      socket.getOutputStream().apply {
        write(byteArrayOf(Protocol.FRAME_TYPE_HEARTBEAT, 0, 0, 0, 0))
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      val type = input.readByte()
      assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, type)
      val size = input.readInt()
      val payload = ByteArray(size).also { input.readFully(it) }
      byteArrayOf(type, (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) + payload
    }
  }

  private fun decode(frame: ByteArray): Messages.Heartbeat = Protocol.decodeHeartbeat(frame)

  private fun bodyOf(frame: ByteArray): String = String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)

  @Test
  fun `the heartbeat states which app this is`() {
    val s = server("com.example.app")
    try {
      val frame = heartbeat(s)
      val body = bodyOf(frame)
      assertTrue("the identity must be on the wire: $body", body.contains("\"packageName\":\"com.example.app\""))
      // Same reply as the session id: the pusher must never need a second round-trip, and the two answers must
      // describe the same process.
      assertTrue("sessionId must ride the same reply: $body", Regex("\"sessionId\"\\s*:\\s*\"[^\"]+\"").containsMatchIn(body))
      assertEquals(
        "the id is reported verbatim, never normalised",
        "com.example.app",
        decode(frame).packageName,
      )
    } finally {
      s.stop()
    }
  }

  @Test
  fun `the heartbeat states which HotSwan built this app, on every host`() {
    // The pusher refuses an app another HotSwan built, and reads an answered heartbeat without this field as an
    // older runtime. So every host must report it, the desktop shell (no package identity) included.
    for (identity in listOf("com.example.app", null)) {
      val s = server(identity)
      try {
        val hb = decode(heartbeat(s))
        assertTrue("a version must be reported (identity=$identity)", hb.hotswanVersion.isNotBlank())
        assertEquals(Version.LIBRARY_VERSION, hb.hotswanVersion)
      } finally {
        s.stop()
      }
    }
  }

  @Test
  fun `a host with no package identity reports none, and the session id is unaffected`() {
    // The desktop shell and every test host construct the server without an identity. Reporting an empty value
    // makes the pusher treat it as unprovable and deliver (the fail-safe direction). A default that invented
    // something would refuse real pushes.
    val s = server()
    try {
      val hb = decode(heartbeat(s))
      assertEquals("", hb.packageName)
      assertFalse("the session id is still reported", hb.sessionId.isEmpty())
      assertEquals("and it is this server's own", s.sessionId, hb.sessionId)
    } finally {
      s.stop()
    }
  }

  @Test
  fun `the identity is stable across heartbeats, like the session id`() {
    val s = server("com.example.app")
    try {
      val a = decode(heartbeat(s))
      val b = decode(heartbeat(s))
      assertEquals("com.example.app", a.packageName)
      assertEquals(a.packageName, b.packageName)
      assertEquals(a.sessionId, b.sessionId)
    } finally {
      s.stop()
    }
  }

  @Test
  fun `the field is wire-additive — an old pusher's payload still decodes`() {
    // `Protocol.json` uses ignoreUnknownKeys, and every new field carries a default. A reply written by a newer
    // runtime must decode against a reader that never heard of `packageName`, and a reply written by an older
    // runtime (neither field) must still decode here.
    val old = Protocol.decodeHeartbeat(frameOf("""{"timestamp":7}"""))
    assertEquals("", old.packageName)
    assertEquals("", old.sessionId)
    val unknown = Protocol.decodeHeartbeat(
      frameOf("""{"timestamp":7,"sessionId":"s","packageName":"p","somethingFromTheFuture":true}"""),
    )
    assertEquals("p", unknown.packageName)
  }

  /** Hand-frames a JSON body the way the wire carries it: `[type][size][payload]`. */
  private fun frameOf(json: String): ByteArray {
    val p = json.toByteArray(Charsets.UTF_8)
    return byteArrayOf(
      Protocol.FRAME_TYPE_HEARTBEAT,
      (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte(),
    ) + p
  }
}
