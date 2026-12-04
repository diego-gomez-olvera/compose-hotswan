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
@file:OptIn(ExperimentalForeignApi::class, ObsoleteWorkersApi::class)

package com.skydoves.compose.hotswan.reload

import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.native.concurrent.ObsoleteWorkersApi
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
import kotlin.concurrent.Volatile
import kotlin.native.concurrent.Worker
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_SNDTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.listen
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.timeval
import platform.posix.usleep

/**
 * 127.0.0.1 as an `in_addr_t` in network byte order (Apple targets are little-endian, and cinterop does not
 * wrap `inet_addr`/`htonl`). Public so the loopback socket test uses the same encoding.
 */
const val HOTSWAN_LOOPBACK_ADDR: UInt = 0x0100007Fu

/** Host-to-network byte order for a port (`htons` is not wrapped by cinterop); little-endian hosts only. */
fun hotswanHostToNetworkShort(port: Int): UShort =
  (((port and 0xFF) shl 8) or ((port ushr 8) and 0xFF)).toUShort()

/**
 * Loopback socket server on the device for hot reload; the Kotlin/Native counterpart of the JVM
 * `HotSwanV2Server`. Binds the first free port in `[basePort, basePort+portScanRange)`, reads one frame per
 * connection, dispatches it to the matching handler and writes the reply. Uses raw `platform.posix` sockets
 * (ktor-network has no iOS Kotlin/Native artifacts).
 *
 * The seams are injected so this stays transport-only: [install] applies op-streams, [runOnComposeThread]
 * must run its block synchronously on the Compose main thread, and [onPortBound] publishes the port (a
 * `Documents/` port file in production). One background [Worker] owns the blocking accept loop.
 */
class HotSwanIosSocketServer(
  private val install: OpStreamInstaller,
  private val runOnComposeThread: (block: () -> Unit) -> Unit,
  private val basePort: Int = 8601,
  private val portScanRange: Int = 20,
  private val onPortBound: (Int) -> Unit = {},
  /** Applies a decoded LITERAL_PATCH (`0x0F`) request; the default replies "patched 0". */
  private val applyLiteralPatch: LiteralPatchApplier = { 0 },
  /** The generation the last literal apply armed, for the `0x1F` render confirm; the default names none. */
  private val literalPatchGeneration: LiteralPatchGenerationProbe = { LiteralPatchReloadCodec.NO_GENERATION },
  /** Answers the `0x1F` literal render confirm; the default reports no record. */
  private val literalPatchConfirm: LiteralPatchConfirmProbe = { null },
  /** Drops blocks for a `0x23` uninstall; null answers with a refusal. */
  private val uninstall: IosUninstaller? = null,
  /** Drops literal-overlay keys with an uninstall; see [IosUninstallHandler.handleFrame]. */
  private val dropLiteralOverlay: ((List<String>) -> Int)? = null,
) {

  @Volatile
  private var listenFd: Int = -1

  @Volatile
  private var running: Boolean = false

  private var worker: Worker? = null

  private var _boundPort: Int = -1

  /** The port actually bound, or -1 until [start] succeeds. */
  val boundPort: Int get() = _boundPort

  /**
   * Binds and listens synchronously (so an immediate connect lands in the backlog), publishes the port and
   * starts the accept loop. Returns the bound port, or -1 on failure.
   */
  fun start(): Int {
    if (running) return _boundPort
    val fd = bindAndListen() ?: return -1
    listenFd = fd
    running = true
    onPortBound(_boundPort)
    val w = Worker.start(name = "HotSwanIosSocketServer")
    worker = w
    w.executeAfter(0L) { acceptLoop() }
    return _boundPort
  }

  /** Stops serving: closes the listen fd (unblocking `accept`) and terminates the worker. Idempotent. */
  fun stop() {
    if (!running && listenFd < 0) return
    running = false
    val fd = listenFd
    listenFd = -1
    // Darwin wakes a blocked accept() when its fd is closed; the worker then sees running=false and exits.
    if (fd >= 0) close(fd)
    worker?.requestTermination(processScheduledJobs = false)
    worker = null
    _boundPort = -1
  }

  private fun bindAndListen(): Int? {
    for (port in basePort until basePort + portScanRange) {
      val fd = socket(AF_INET, SOCK_STREAM, 0)
      if (fd < 0) continue
      val ok = memScoped {
        val one = alloc<IntVar>().apply { value = 1 }
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<IntVar>().convert())
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
        val addr = alloc<sockaddr_in>()
        memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
        addr.sin_len = sizeOf<sockaddr_in>().convert()
        addr.sin_family = AF_INET.convert()
        addr.sin_port = hotswanHostToNetworkShort(port)
        addr.sin_addr.s_addr = HOTSWAN_LOOPBACK_ADDR
        bind(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0 &&
          listen(fd, BACKLOG) == 0
      }
      if (ok) {
        _boundPort = port
        return fd
      }
      close(fd)
    }
    return null
  }

  private fun acceptLoop() {
    while (running) {
      val clientFd = accept(listenFd, null, null)
      if (clientFd < 0) {
        // Listen fd closed by stop() (or a transient error): exit if shutting down, else retry.
        if (!running) break else continue
      }
      try {
        serveConnection(clientFd)
      } catch (_: Throwable) {
        // One bad connection must never take down the accept loop.
      } finally {
        close(clientFd)
      }
    }
  }

  private fun serveConnection(clientFd: Int) {
    hotSwanApplyConnectionBounds(clientFd, READ_TIMEOUT_SECONDS)
    // Frame = [type:1][size:4 BE][payload]; the handler re-parses the reassembled frame.
    val header = readFully(clientFd, FRAME_HEADER_SIZE) ?: return
    val size = ((header[1].toInt() and 0xFF) shl 24) or
      ((header[2].toInt() and 0xFF) shl 16) or
      ((header[3].toInt() and 0xFF) shl 8) or
      (header[4].toInt() and 0xFF)
    if (size < 0 || size > MAX_PAYLOAD_BYTES) return
    val payload = if (size == 0) ByteArray(0) else (readFully(clientFd, size) ?: return)
    val frame = ByteArray(FRAME_HEADER_SIZE + size)
    header.copyInto(frame, 0)
    payload.copyInto(frame, FRAME_HEADER_SIZE)

    // Health, stats and the render confirm read atomics and are answered here on the accept worker; the
    // rest hop to the Compose main thread. Types missing from [OpStreamReloadHandler.servedFrameTypes] get a
    // named refusal (a newer host) instead of being decoded as a reload push.
    if (frame[0] !in OpStreamReloadHandler.servedFrameTypes) {
      writeFully(clientFd, OpStreamReloadHandler.refuseUnknownFrameType(frame[0]))
      return
    }
    val response = when (frame[0]) {
      LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH ->
        LiteralPatchReloadHandler.handleFrame(frame, applyLiteralPatch, runOnComposeThread, literalPatchGeneration)
      // Answered without a compose-thread hop: it waits for the main thread to recompose, so hopping onto it
      // would block what it observes. The wait is bounded and holds the serial accept loop meanwhile.
      LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST ->
        LiteralPatchConfirmHandler.handleFrame(frame, literalPatchConfirm, ::sleepMillis)
      IosReloadHealthHandler.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST ->
        IosReloadHealthHandler.handleFrame(frame)
      IosAgentDrivingHandler.FRAME_TYPE_STATS_REQUEST ->
        IosAgentDrivingHandler.handleStatsFrame(frame)
      IosAgentDrivingHandler.FRAME_TYPE_SEMANTICS_REQUEST ->
        IosAgentDrivingHandler.handleSemanticsFrame(frame, runOnComposeThread)
      IosAgentDrivingHandler.FRAME_TYPE_INPUT_ACTION_REQUEST ->
        IosAgentDrivingHandler.handleInputActionFrame(frame, runOnComposeThread)
      OpStreamReloadCodec.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST ->
        OpStreamReloadHandler.handleFrame(frame, install, runOnComposeThread)
      // Hops like a push: dropping a block bumps a snapshot generation.
      IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_REQUEST ->
        IosUninstallHandler.handleFrame(frame, uninstall, runOnComposeThread, dropLiteralOverlay)
      else -> OpStreamReloadHandler.refuseUnknownFrameType(frame[0])
    }
    writeFully(clientFd, response)
  }

  /** Posix sleep for [LiteralPatchConfirmHandler]'s poll loop (`commonMain` has no sleep). */
  private fun sleepMillis(ms: Long) {
    if (ms > 0) usleep((ms * 1_000L).toUInt())
  }

  /** Reads exactly [n] bytes; null on EOF or error. */
  private fun readFully(fd: Int, n: Int): ByteArray? {
    val buf = ByteArray(n)
    var read = 0
    buf.usePinned { pinned ->
      while (read < n) {
        val r = recv(fd, pinned.addressOf(read), (n - read).convert(), 0).toInt()
        if (r <= 0) return null
        read += r
      }
    }
    return buf
  }

  /** Writes all of [bytes], looping over short `send`s. */
  private fun writeFully(fd: Int, bytes: ByteArray) {
    if (bytes.isEmpty()) return
    bytes.usePinned { pinned ->
      var sent = 0
      while (sent < bytes.size) {
        val w = send(fd, pinned.addressOf(sent), (bytes.size - sent).convert(), 0).toInt()
        if (w <= 0) return
        sent += w
      }
    }
  }

  private companion object {
    const val BACKLOG: Int = 8
    const val FRAME_HEADER_SIZE: Int = 5

    /** Caps the up-front allocation for a corrupt or hostile declared `size`; op-streams are KBs. */
    const val MAX_PAYLOAD_BYTES: Int = 4 * 1024 * 1024

    /** Per-connection timeout in both directions, for peers that stall or stop reading. */
    const val READ_TIMEOUT_SECONDS: Int = 10
  }
}

/**
 * Sets send and receive timeouts on an accepted connection and suppresses SIGPIPE. Without a send timeout, a
 * peer that never reads would block `send` forever and wedge the single accept worker. Public as a test seam.
 */
fun hotSwanApplyConnectionBounds(fd: Int, timeoutSeconds: Int) {
  memScoped {
    // Suppress SIGPIPE on this end too (Darwin has no MSG_NOSIGNAL).
    val one = alloc<IntVar>().apply { value = 1 }
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
    val timeout = alloc<timeval>().apply {
      tv_sec = timeoutSeconds.convert()
      tv_usec = 0.convert()
    }
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, timeout.ptr, sizeOf<timeval>().convert())
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, timeout.ptr, sizeOf<timeval>().convert())
  }
}
