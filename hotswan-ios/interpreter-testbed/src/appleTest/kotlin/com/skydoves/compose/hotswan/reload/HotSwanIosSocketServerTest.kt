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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_SNDTIMEO
import platform.posix.close
import platform.posix.connect
import platform.posix.socklen_tVar
import platform.posix.getsockopt
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.timeval

/**
 * The socket pipe over a real loopback TCP socket (natively on `macosArm64Test`, and on the booted
 * simulator for `iosSimulatorArm64Test`). A [HotSwanIosSocketServer] binds, a posix client pushes a real
 * reload-request frame (built by [OpStreamTestEncoder]), and the server decodes, installs and responds
 * over the wire. The install logic and its live-composition state preservation are covered
 * deterministically in `OpStreamReloadHandlerTest`; here the install executor runs inline on the accept
 * worker (no composition on the socket path), which isolates the socket plumbing: bind/port scan,
 * accept, framed recv, handler dispatch, framed send.
 */
class HotSwanIosSocketServerTest {

  @AfterTest
  fun tearDown() = HotSwanBlocks.clear()

  @Test
  fun loopbackPushInstallsThroughPipeAndRespondsOk() {
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      assertTrue(port in 8601 until 8621, "server bound a port in the scan range, got $port")
      assertEquals(port, server.boundPort)

      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "t3-socket",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val responseBytes = hotSwanLoopbackRequest(port, frame)
      val response = OpStreamTestEncoder.decodeResponse(responseBytes)
      assertTrue(response is OpStreamReloadResponse.Ok, "response is Ok, was $response")
      assertEquals(1, response.installedCount, "one stream installed over the wire")

      // The op-stream really landed in the registry at the right funKey (not just an Ok echo).
      val sentinel = Any()
      assertTrue(
        HotSwanBlocks.blockFor(GREETINGV4_KEY, sentinel) !== sentinel,
        "op-stream installed into HotSwanBlocks at GREETINGV4_KEY through the socket",
      )
    } finally {
      server.stop()
    }
  }

  @Test
  fun loopbackCorruptFrameGetsFailedResponseServerStaysUp() {
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      // A well-framed but garbage payload (declared size matches) must decode to null and yield Failed,
      // and the accept loop must survive to serve the next connection.
      val corrupt = byteArrayOf(0x1B, 0, 0, 0, 4, 9, 9, 9, 9)
      val response = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, corrupt))
      assertTrue(response is OpStreamReloadResponse.Failed, "corrupt frame → Failed, was $response")

      // The server still serves: a valid push right after succeeds on the same listening server.
      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "t3-socket",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val ok = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, frame))
      assertTrue(ok is OpStreamReloadResponse.Ok && ok.installedCount == 1, "recovers to Ok, was $ok")
    } finally {
      server.stop()
    }
  }

  /**
   * The `0x1D` reload-health arm over a real loopback socket: a containment recorded in the
   * [IosReloadHealthRecorder] ledger (as the crash backstop does on device) must come back in the
   * `0x1E` JSON reply, and the health read must not disturb the op-stream path on the same server.
   */
  @Test
  fun loopbackHealthRequestAnswersFromTheContainmentLedger() {
    IosReloadHealthRecorder.resetForTest()
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      IosReloadHealthRecorder.recordReloadApplied()
      IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 42_000L)

      val request = byteArrayOf(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0)
      val response = hotSwanLoopbackRequest(port, request)
      assertEquals(IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE, response[0])
      val payload = response.decodeToString(5, response.size)
      assertTrue("\"containedCount\":1" in payload, "payload: $payload")
      assertTrue("\"lastContainedKey\":\"IllegalStateException\"" in payload, "payload: $payload")
      assertTrue("\"lastContainedAt\":42000" in payload, "payload: $payload")
      assertTrue("\"reloadGeneration\":1" in payload, "payload: $payload")

      // The same listening server still serves an op-stream reload right after a health poll.
      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "health-then-reload",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val ok = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, frame))
      assertTrue(ok is OpStreamReloadResponse.Ok && ok.installedCount == 1, "op-stream path intact, was $ok")
    } finally {
      server.stop()
      IosReloadHealthRecorder.resetForTest()
    }
  }

  /**
   * Port release on a warm-restart swap. Every dlopen'd reload image starts its own server; if the old
   * image's listener stayed bound, servers would march 8601, 8602, ... until the 20-port scan range ran
   * out (and a port-scanning host could hit the stale listener). The old server is stopped from the old
   * root's `DisposableEffect.onDispose` (`HotSwanReloadServer.stop()` in `:hotswan-ios` iosMain); this
   * pins the transport half that relies on: (a) while a server is running, the next one drifts to the
   * next port, and (b) after `stop()` the same base port is immediately re-bindable and the rebound
   * server actually serves.
   */
  @Test
  fun stopReleasesThePortForTheNextImageToRebind() {
    val first = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val firstPort = first.start()
    assertTrue(firstPort in 8601 until 8621, "first server bound in range, got $firstPort")

    // (a) With the first listener still bound, a second server cannot take its port and drifts to a
    // higher one.
    val leaked = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val leakedPort = leaked.start()
    try {
      assertTrue(
        leakedPort > firstPort,
        "a concurrent server must drift past the still-bound $firstPort, got $leakedPort",
      )
    } finally {
      leaked.stop()
    }

    // (b) stop() closes the listen fd, so the next server re-binds the same port (no drift), and it
    // genuinely serves: a real frame round-trips with an Ok install.
    first.stop()
    val next = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    try {
      assertEquals(
        firstPort,
        next.start(),
        "the stopped listener's port must be immediately re-bindable (no port drift)",
      )
      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "port-rebind",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val response = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(next.boundPort, frame))
      assertTrue(
        response is OpStreamReloadResponse.Ok && response.installedCount == 1,
        "the rebound server must serve, was $response",
      )
    } finally {
      next.stop()
    }
  }


  /**
   * Both blocking directions on an accepted connection are bounded.
   *
   * A half-open, stalled or interrupted push must not wedge the single accept worker. A peer that
   * connects, sends a valid request and then never reads fills the send buffer, so `writeFully`'s `send`
   * needs a deadline (`SO_SNDTIMEO`) as well as `SO_RCVTIMEO`; with exactly one `Worker` behind
   * `accept`, an unbounded send would wedge the reload server for the life of the process.
   *
   * This pins that the bound exists, not that the worker survives a real wedge: reproducing one needs a
   * reply larger than the socket send buffer plus the peer's receive buffer, and no frame this server
   * serves produces one (the health reply is about 100 bytes and a semantics pull returns
   * `available:false`).
   */
  @Test
  fun bothBlockingDirectionsAreBoundedOnAnAcceptedConnection() = memScoped {
    val fd = socket(AF_INET, SOCK_STREAM, 0)
    assertTrue(fd >= 0, "could not open a socket to apply the bounds to")
    try {
      hotSwanApplyConnectionBounds(fd, timeoutSeconds = 10)
      for ((name, option) in listOf("SO_RCVTIMEO" to SO_RCVTIMEO, "SO_SNDTIMEO" to SO_SNDTIMEO)) {
        val read = alloc<timeval>()
        val len = alloc<socklen_tVar>().apply { value = sizeOf<timeval>().convert() }
        val rc = getsockopt(fd, SOL_SOCKET, option, read.ptr, len.ptr)
        assertEquals(0, rc, "getsockopt($name) failed")
        assertTrue(
          read.tv_sec.toLong() > 0L,
          "$name must be bounded — an unbounded one is how a single peer wedges the only accept worker",
        )
      }
    } finally {
      close(fd)
    }
  }
}

/**
 * posix loopback client: connect 127.0.0.1:[port], send [frame], read one framed response back.
 * Top-level and `internal` so the sibling [HotSwanReloadPipelineTest] drives the same loopback socket
 * through the same posix client, pinned to the server's own [HOTSWAN_LOOPBACK_ADDR] /
 * [hotswanHostToNetworkShort] address encoding.
 */
internal fun hotSwanLoopbackRequest(port: Int, frame: ByteArray): ByteArray {
  val fd = socket(AF_INET, SOCK_STREAM, 0)
  check(fd >= 0) { "client socket() failed" }
  try {
    memScoped {
      val one = alloc<IntVar>().apply { value = 1 }
      setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
      // Safety net: if the server ever wedges, recv here times out (the test fails) instead of hanging
      // forever.
      val timeout = alloc<timeval>().apply {
        tv_sec = 10.convert()
        tv_usec = 0.convert()
      }
      setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, timeout.ptr, sizeOf<timeval>().convert())
      val addr = alloc<sockaddr_in>()
      memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
      addr.sin_len = sizeOf<sockaddr_in>().convert()
      addr.sin_family = AF_INET.convert()
      addr.sin_port = hotswanHostToNetworkShort(port)
      addr.sin_addr.s_addr = HOTSWAN_LOOPBACK_ADDR
      check(connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0) {
        "client connect() failed"
      }
    }
    frame.usePinned { pinned ->
      var sent = 0
      while (sent < frame.size) {
        val n = send(fd, pinned.addressOf(sent), (frame.size - sent).convert(), 0).toInt()
        check(n > 0) { "client send() failed" }
        sent += n
      }
    }
    val header = clientReadFully(fd, 5)
    val size = ((header[1].toInt() and 0xFF) shl 24) or
      ((header[2].toInt() and 0xFF) shl 16) or
      ((header[3].toInt() and 0xFF) shl 8) or
      (header[4].toInt() and 0xFF)
    val payload = if (size == 0) ByteArray(0) else clientReadFully(fd, size)
    return header + payload
  } finally {
    close(fd)
  }
}

/**
 * Wire-version negotiation over a real loopback socket, in both directions. These push the bytes
 * through `HotSwanIosSocketServer`'s accept loop rather than calling `handleFrame` directly.
 *
 * The two directions are not symmetric:
 *  - host to device is enforced. The device refuses a stated skew with `Failed`, which the host maps
 *    to the full reload, the one remedy that still applies the edit while the halves disagree.
 *  - device to host is announced. The reply stamps the runtime's version, which the Gradle pusher
 *    reads (`iosWireSkewNote`).
 *
 * A request can announce a version only behind an `expectedImageId`
 * (`[string expectedImageId][reqExtTag][wireProtocolVersion:4]`, and the decoder reads the tag only
 * when the id was present), which is why a host that sends neither is silent rather than mismatched.
 */
class HotSwanIosWireNegotiationSocketTest {

  @AfterTest
  fun tearDown() {
    HotSwanBlocks.clear()
  }

  @Test
  fun loopbackSkewedPushIsRefusedByTheDeviceOverTheWire() {
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "socket-build",
          pluginVersion = "9.9.9-from-the-future",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
        expectedImageId = HotSwanImageIdentity.token,
        wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1,
      )
      val response = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, frame))
      assertTrue(response is OpStreamReloadResponse.Failed, "a stated skew must be refused, was $response")
      val why = response.message
      assertTrue(why.contains("wire protocol mismatch"), "names the class of problem: $why")
      assertTrue(
        why.contains("v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION + 1}") &&
          why.contains("v${OpStreamReloadCodec.WIRE_PROTOCOL_VERSION}"),
        "names BOTH versions, or the reader cannot tell which half to move: $why",
      )
      assertTrue(
        why.contains("9.9.9-from-the-future"),
        "…and the plugin version, which is the one string identifying the artifact to update: $why",
      )
      // Nothing was installed: a refusal that still applied the push would be the worst of both.
      val sentinel = Any()
      assertTrue(
        HotSwanBlocks.blockFor(GREETINGV4_KEY, sentinel) === sentinel,
        "a refused push must install nothing",
      )
    } finally {
      server.stop()
    }
  }

  @Test
  fun loopbackAgreeingPushCarriesTheRuntimesVersionBackToTheHost() {
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      val frame = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "socket-build",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
        expectedImageId = HotSwanImageIdentity.token,
        wireProtocolVersion = OpStreamReloadCodec.WIRE_PROTOCOL_VERSION,
      )
      val response = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, frame))
      assertTrue(response is OpStreamReloadResponse.Ok, "agreement installs, was $response")
      assertEquals(1, response.installedCount, "…and the push really landed")
      // The device-to-host half: the value the Gradle pusher reads into `iosWireSkewNote`.
      assertEquals(
        OpStreamReloadCodec.WIRE_PROTOCOL_VERSION,
        response.wireProtocolVersion,
        "the runtime must announce its own wire version on the reply",
      )
    } finally {
      server.stop()
    }
  }
}

private fun clientReadFully(fd: Int, n: Int): ByteArray {
  val buf = ByteArray(n)
  var read = 0
  buf.usePinned { pinned ->
    while (read < n) {
      val r = recv(fd, pinned.addressOf(read), (n - read).convert(), 0).toInt()
      check(r > 0) { "client short read: $read/$n" }
      read += r
    }
  }
  return buf

}
