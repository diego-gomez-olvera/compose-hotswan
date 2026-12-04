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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A reload push must never be able to end the app it is reloading.
 *
 * The first push on a large app is the whole module (thousands of classes, tens of MB of JSON). A
 * frame path that materialises it several times over hits `OutOfMemoryError` on the connection
 * thread, and a `catch (Exception)` lets it escape and kill the user's app. This file covers the
 * app side of the wire (`:protocol`'s `LargeReloadPushStreamingTest` covers the copies):
 *
 *  1. a frame is checked for fit before it is read ⇒ [frameAdmissionRefusal];
 *  2. a frame that cannot fit produces a refusal message rather than a dead process ⇒ the socket
 *     tests, which also pin that the server is still serving afterwards.
 */
class OversizedPushAdmissionTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private companion object {
    const val MB = 1024L * 1024L
    const val RELOAD = Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST
  }

  // ── the admission decision ──────────────────────────────────────────────────────────────────

  @Test
  fun `an ordinary push is admitted without the heap being consulted at all`() {
    // Every incremental reload is kilobytes, and the headroom reading is pessimistic (uncollected
    // garbage counts as used). Refusing one of those would be worse than the crash this guards
    // against, so under the floor the answer is unconditional: here, on a heap with zero room left.
    assertNull(HotSwanV2Server.frameAdmissionRefusal(RELOAD, payloadSize = 40 * 1024, headroom = { 0L }))
    assertNull(
      HotSwanV2Server.frameAdmissionRefusal(
        RELOAD,
        payloadSize = HotSwanV2Server.FRAME_ADMISSION_FLOOR_BYTES,
        headroom = { 0L },
      ),
    )
  }

  @Test
  fun `a push that fits once streamed is admitted on the heap the app actually has`() {
    // A 49.5 MB frame arriving at an app holding ~130 MB of its 192 MiB ceiling. Once the frame is
    // streamed, what has to fit is the class bytes (~37 MB), and they do, so this push must go
    // through rather than trade a crash for a refusal.
    val refusal = HotSwanV2Server.frameAdmissionRefusal(
      RELOAD,
      payloadSize = 49_481_936,
      headroom = { 62 * MB },
    )
    assertNull("this push fits once it is streamed; refusing it would be a regression", refusal)
  }

  @Test
  fun `a push that cannot fit is refused with a message naming both numbers and a remedy`() {
    val refusal = HotSwanV2Server.frameAdmissionRefusal(
      RELOAD,
      payloadSize = 49_481_936,
      headroom = { 12 * MB },
    )
    requireNotNull(refusal) { "a 47 MB push into 12 MB of headroom must be refused" }
    assertTrue("names the push size: $refusal", refusal.contains("47.2 MB"))
    assertTrue("names the heap cost: $refusal", refusal.contains("35.4 MB"))
    assertTrue("names the headroom: $refusal", refusal.contains("12.0 MB"))
    assertTrue("says nothing changed: $refusal", refusal.contains("NOTHING was changed"))
    assertTrue("offers the heap remedy: $refusal", refusal.contains("largeHeap"))
    // The remedy must name only what the user can actually reach. Re-running the same edit does not
    // shrink the push: thinning is gated on a delivery record only a successful push writes, so an
    // app that cannot take a first push never earns a thinner second one.
    assertTrue("offers the reinstall remedy: $refusal", refusal.contains("rebuild and reinstall"))
    assertTrue(
      "states the bound that makes reinstalling the answer: $refusal",
      refusal.contains("only leave out what this app already holds"),
    )
    assertFalse(
      "must not re-promise the unreachable smaller second push: $refusal",
      refusal.contains("FIRST reload") || refusal.contains("re-running the same edit"),
    )
  }

  @Test
  fun `a non-reload frame is costed at its full size, because its branch holds the bytes`() {
    // A 0x11 body is Base64: 4 bytes of text per 3 bytes of class, and only the class bytes survive
    // the streamed decode. Every other frame is held as its literal payload, so the same size costs
    // more: 40 MB of headroom takes the reload and refuses the other.
    assertNull(HotSwanV2Server.frameAdmissionRefusal(RELOAD, payloadSize = 40_000_000, headroom = { 40 * MB }))
    val refusal = HotSwanV2Server.frameAdmissionRefusal(
      Protocol.FRAME_TYPE_LITERAL_PATCH,
      payloadSize = 40_000_000,
      headroom = { 40 * MB },
    )
    requireNotNull(refusal) { "a 38 MB literal-patch body needs 38 MB plus margin" }
    assertTrue("names the frame type: $refusal", refusal.contains("0xf"))
  }

  // ── over the wire ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `a reload the app cannot hold is answered, and the app is still serving afterwards`() = withServer(headroom = { 12 * MB }) { port ->
    // A frame header that declares 200 MB. The body is never sent, which is the point: reading
    // 200 MB into a ByteArray the app cannot hold must not even start, so the refusal has to land
    // from the header alone.
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
      socket.soTimeout = 10_000
      socket.getOutputStream().apply {
        write(header(RELOAD, 200 * 1024 * 1024))
        flush()
      }
      val (type, body) = readReply(DataInputStream(socket.getInputStream()))
      assertEquals(Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, type)
      val response = Protocol.decodeInterpreterReloadResponseFromPayload(body.toByteArray(Charsets.UTF_8))
      val failed = response as? Messages.InterpreterReloadResponse.Failed
        ?: throw AssertionError("expected a Failed reply, got $response")
      assertTrue("the refusal must be the actionable one: ${failed.message}", failed.message.contains("NOTHING was changed"))
    }

    // The server survived the refusal: a fresh connection is still answered. Had the error escaped,
    // the process would be gone and this could never pass.
    val (type, _) = roundTrip(port, Protocol.FRAME_TYPE_HEARTBEAT, ByteArray(0))
    assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, type)
  }

  @Test
  fun `a streamed reload leaves the connection aligned for the next frame`() = withServer { port ->
    // The streaming decoder reads the JSON directly off the socket, so "did it stop exactly at the
    // length prefix?" is a property of the server, not just of the codec. Two frames down one
    // connection is the only way to see it: if the decode over-read by even one byte, the heartbeat
    // behind it parses as garbage.
    val push = Protocol.encodeInterpreterReloadRequest(
      Messages.InterpreterReloadRequest(
        buildId = "b-1",
        compilerPluginVersion = Version.LIBRARY_VERSION,
        interpClasses = emptyMap(),
      ),
    )
    Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
      socket.soTimeout = 10_000
      val out = socket.getOutputStream()
      val input = DataInputStream(socket.getInputStream())

      out.write(push)
      out.flush()
      assertEquals(Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, readReply(input).first)

      out.write(header(Protocol.FRAME_TYPE_HEARTBEAT, 0))
      out.flush()
      assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, readReply(input).first)
    }
  }

  @Test
  fun `a malformed reload body is answered with Failed rather than a closed socket`() = withServer { port ->
    val junk = "{this is not the request you are looking for".toByteArray(Charsets.UTF_8)
    val (type, body) = roundTrip(port, RELOAD, junk)
    assertEquals(Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, type)
    val response = Protocol.decodeInterpreterReloadResponseFromPayload(body.toByteArray(Charsets.UTF_8))
    val failed = response as? Messages.InterpreterReloadResponse.Failed
      ?: throw AssertionError("expected a Failed reply, got $response")
    assertTrue("names the decode: ${failed.message}", failed.message.contains("decode failed"))
    assertTrue("says nothing changed: ${failed.message}", failed.message.contains("nothing was changed"))
  }

  @Test
  fun `an Error raised on a connection thread is contained, not handed to the app's death handler`() {
    // `OutOfMemoryError` is an `Error`, so a connection thread that only catches `Exception` lets it
    // escape into the default uncaught handler, which on Android ends the process. HotSwan runs this
    // thread inside the user's app; nothing it throws may be the reason that app dies.
    //
    // A JVM test cannot observe process death, so it observes the step before it: whether the
    // throwable reaches `Thread.getDefaultUncaughtExceptionHandler`. On Android, reaching it is the
    // process-ending `FATAL EXCEPTION`.
    val escaped = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped.set(t) }
    try {
      val thrownOnce = java.util.concurrent.atomic.AtomicBoolean(false)
      withServer(headroom = {
        if (thrownOnce.compareAndSet(false, true)) throw OutOfMemoryError("simulated heap exhaustion")
        Long.MAX_VALUE
      }) { port ->
        // Over the admission floor, so the probe runs, and throws.
        Socket().use { socket ->
          socket.tcpNoDelay = true
          socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
          socket.soTimeout = 5_000
          socket.getOutputStream().apply {
            write(header(RELOAD, HotSwanV2Server.FRAME_ADMISSION_FLOOR_BYTES + 1))
            flush()
          }
          // The connection is abandoned (EOF, not a reply). That is the correct outcome for a
          // throwable with no defined answer; what matters is what did not happen.
          runCatching { DataInputStream(socket.getInputStream()).readByte() }
        }
        // Nothing reached the handler, and the server is still serving.
        assertNull("an Error escaped HotSwan's thread: ${escaped.get()}", escaped.get())
        assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, roundTrip(port, Protocol.FRAME_TYPE_HEARTBEAT, ByteArray(0)).first)
      }
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  // ── harness (same shape as AgentDrivingFrameArmTest's) ──────────────────────────────────────

  private fun withServer(headroom: () -> Long = { Long.MAX_VALUE }, block: (port: Int) -> Unit) {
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
        heapHeadroomBytes = headroom,
      )
      server.start()
      try {
        if (!server.isBound) {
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
        write(header(type, payload.size))
        write(payload)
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

  private fun header(type: Byte, payloadSize: Int): ByteArray = byteArrayOf(
    type,
    (payloadSize ushr 24).toByte(),
    (payloadSize ushr 16).toByte(),
    (payloadSize ushr 8).toByte(),
    payloadSize.toByte(),
  )
}
