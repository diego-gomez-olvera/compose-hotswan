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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The server's bind window and its bound state.
 *
 * [HotSwanV2Server] port-scans `[basePort, basePort + portScanRange)`. That is right for Android
 * (several HotSwan hosts may share a device, and the IDE discovers the negotiated port through the
 * port file) and wrong for desktop, which publishes no port file and receives pushes on a fixed
 * `Protocol.DEFAULT_DESKTOP_PORT`: a stale second desktop JVM on that port would keep absorbing and
 * acknowledging every reload while this process listened one port higher, so the IDE would report
 * success over a window that never changes. Hence the injectable window, with the scan kept as the
 * default.
 *
 * The other half is [HotSwanV2Server.isBound]: `start()` swallows the `BindException` and returns
 * normally after scheduling a background retry, so "start() returned" does not mean "listening".
 * Callers such as the desktop bootstrap must latch on `isBound` instead.
 */
class HotSwanV2ServerBindTest {

  private companion object {
    /** How many scans the fd-leak test performs; large enough that one leak per pass is unmistakable. */
    const val FD_LEAK_PASSES = 24
  }

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  /** Exact-bind server: the desktop shape (`portScanRange = 1`). */
  private fun exactBindServer(basePort: Int) = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = basePort,
    portScanRange = 1,
    mainThread = ImmediateMainThread,
  )

  /** Built without `portScanRange`: pins that the default is still Android's multi-app scan. */
  private fun defaultServer(basePort: Int) = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = basePort,
    mainThread = ImmediateMainThread,
  )

  /**
   * A listening socket on an OS-chosen loopback port, i.e. a *known-occupied* port standing in for
   * a second HotSwan process. Bound exactly like the server binds (`SO_REUSEADDR` on a 127.0.0.1
   * address), so a second bind of the same port fails with `BindException` on every OS
   * (SO_REUSEADDR never permits stealing a listening socket; that would need SO_REUSEPORT).
   */
  private fun occupyPort(): ServerSocket = ServerSocket().apply {
    reuseAddress = true
    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
  }

  /**
   * Same, but guaranteeing the whole default scan window `[port, port + PORT_SCAN_RANGE)` stays inside
   * the legal port range.
   *
   * An OS-chosen ephemeral port sits high (commonly 49152..65535), so it can land within
   * [HotSwanV2Server.PORT_SCAN_RANGE] of 65535, and then `tryBind`'s `InetSocketAddress` throws
   * `IllegalArgumentException: port out of range` instead of the `BindException` the scan catches,
   * failing the test for a reason that has nothing to do with what it asserts.
   */
  private fun occupyPortWithScanHeadroom(): ServerSocket {
    val rejected = mutableListOf<ServerSocket>()
    try {
      repeat(64) {
        val candidate = occupyPort()
        if (candidate.localPort + HotSwanV2Server.PORT_SCAN_RANGE - 1 <= 65535) return candidate
        rejected += candidate // hold it so the next attempt cannot be handed the same port back
      }
    } finally {
      rejected.forEach { runCatching { it.close() } }
    }
    throw AssertionError("could not reserve a loopback port with room for the whole scan window")
  }

  /**
   * Starts an exact-bind server on a port that is free at bind time, retrying on a lost race.
   *
   * "Reserve an ephemeral port, close it, bind it" is a TOCTOU: between the close and the server's
   * bind, anything on the machine may take that port, and the test then fails claiming a free port
   * cannot be bound. Retrying with a fresh candidate keeps the assertion intact and removes the flake.
   */
  private fun startExactBindOnFreePort(): Pair<HotSwanV2Server, Int> {
    repeat(32) {
      val probe = occupyPort()
      val port = probe.localPort
      probe.close()
      val server = exactBindServer(port)
      server.start()
      if (server.isBound) return server to port
      server.stop() // lost the race (or the daemon is retrying): drop it and take a new candidate.
    }
    throw AssertionError("could not bind any just-released loopback port after 32 attempts")
  }

  @Test fun `exact-bind refuses a taken port instead of silently landing on the next one`() {
    val blocker = occupyPort()
    val taken = blocker.localPort
    val server = exactBindServer(taken)
    try {
      server.start() // must not throw: the caller degrades, it does not crash the app.

      assertFalse(
        "a one-port window must NOT wander onto ${taken + 1} (bound ${server.boundPort})",
        server.isBound,
      )
      assertEquals("nothing bound ⇒ boundPort stays the requested port", taken, server.boundPort)
    } finally {
      server.stop() // also cancels the background bind-retry daemon.
      blocker.close()
    }
  }

  @Test fun `exact-bind takes precisely the requested port when it is free`() {
    val (server, free) = startExactBindOnFreePort()
    try {
      assertTrue("a free port must bind", server.isBound)
      assertEquals("the desktop server must land on its OWN port, never a neighbour", free, server.boundPort)
    } finally {
      server.stop()
    }
  }

  @Test fun `the default window still scans past a taken port (Android multi-app path unchanged)`() {
    val blocker = occupyPortWithScanHeadroom()
    val taken = blocker.localPort
    val server = defaultServer(taken)
    try {
      server.start()

      assertTrue("a scanning server must still find a free port in its window", server.isBound)
      assertTrue(
        "…and it must be a LATER port in [${taken + 1}, ${taken + HotSwanV2Server.PORT_SCAN_RANGE}) (bound ${server.boundPort})",
        server.boundPort in (taken + 1) until (taken + HotSwanV2Server.PORT_SCAN_RANGE),
      )
    } finally {
      server.stop()
      blocker.close()
    }
  }

  @Test fun `isBound reports the truth before start and after a failed bind`() {
    val blocker = occupyPort()
    val server = exactBindServer(blocker.localPort)
    try {
      assertFalse("nothing is listening before start()", server.isBound)

      server.start()

      // `start()` returning normally is not the signal; `isBound` is the property the desktop
      // bootstrap must latch on ("start() did not throw" is always true here).
      assertFalse("start() returned normally, yet nothing bound", server.isBound)
    } finally {
      server.stop()
      blocker.close()
    }
  }

  // ---- !isBound is not yet a verdict ----

  @Test fun `a failed bind leaves the retry pending, and stop cancels it without a verdict`() {
    // `isBound == false` on return means "not yet": the 1s/2s/4s/8s/16s daemon is already running, so a
    // caller that reported a final outcome here (such as "hot reload disabled") would be guessing.
    // [bindRetryPending] is that missing bit; the real verdict arrives via bindRetryListener.
    val blocker = occupyPort()
    val server = exactBindServer(blocker.localPort)
    val verdicts = AtomicInteger()
    server.bindRetryListener = { verdicts.incrementAndGet() }
    try {
      server.start()

      assertFalse("the port is taken, so nothing bound", server.isBound)
      assertTrue("…but the outcome is still open — a retry is scheduled", server.bindRetryPending)
    } finally {
      server.stop()
      blocker.close()
    }
    assertFalse("stop() must cancel the retry", server.bindRetryPending)
    Thread.sleep(100) // give an interrupted daemon time to (not) report.
    assertEquals("a deliberate stop is not an outcome to report", 0, verdicts.get())
  }

  @Test fun `a background retry that binds reports the port it took`() {
    // The self-healing case the desktop bootstrap needs: the port was held by a still-closing previous
    // run, the retry gets it a second later, and the caller must be told, or its "started" latch stays
    // false forever while reloads actually work.
    val blocker = occupyPort()
    val port = blocker.localPort
    val server = exactBindServer(port)
    val settled = ArrayBlockingQueue<Int>(1)
    server.bindRetryListener = { boundPort -> if (boundPort != null) settled.offer(boundPort) }
    try {
      server.start()
      assertTrue("precondition: the retry daemon is in flight", server.bindRetryPending)

      blocker.close() // the "previous run" releases the port.

      assertEquals("the retry must bind the freed port and report it", port, settled.poll(20, TimeUnit.SECONDS))
      assertTrue("…and the server is genuinely listening now", server.isBound)
      assertFalse("…with the retry no longer pending", server.bindRetryPending)
    } finally {
      server.stop()
      blocker.close() // idempotent.
    }
  }

  // ─── a skipped port must not leak its file descriptor ────────────────────────────────────

  /**
   * The platform premise the scan has to clean up after.
   *
   * `ServerSocket.bind` does not fail cheaply: it goes through `getImpl()`, which runs
   * `SocketImpl.create()` and allocates the underlying file descriptor (on Android that also arms
   * `CloseGuard.open("close")`), and only then attempts the bind that raises `BindException`. So a
   * `ServerSocket` whose bind failed is not an inert object: it owns a live fd until someone
   * closes it. This test pins that platform behaviour, because [HotSwanV2Server.tryBind] discarding
   * the object on EADDRINUSE would only be a bug if this assertion holds.
   */
  @Test fun `the premise - a socket whose bind failed still holds an open file descriptor`() {
    val blocker = occupyPort()
    val victim = ServerSocket()
    try {
      try {
        victim.reuseAddress = true
        victim.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), blocker.localPort))
        throw AssertionError("precondition: binding an already-listening port must fail")
      } catch (_: java.net.BindException) {
        // expected
      }

      assertFalse(
        "a failed bind leaves the socket OPEN — dropping it here is what leaks the fd",
        victim.isClosed,
      )
    } finally {
      victim.close()
      blocker.close()
    }
  }

  /**
   * With several HotSwan hosts on a device, the scan walks past every busy port before it lands, and
   * each skipped candidate must be closed. A created-but-never-closed `ServerSocket` leaks one fd per
   * busy port per app start; on Android its finalizer runs `AbstractPlainSocketImpl.finalize` ->
   * `CloseGuard.warnIfOpen()` -> `StrictMode.LeakedClosableViolation`, which an app that rethrows VM
   * violations turns into a crash shortly after launch.
   *
   * Measured as an fd delta over repeated scans, warmed up first so one-time class/jar loading is
   * not counted. A leak shows up as one fd per pass.
   */
  @Test fun `a busy port skipped by the scan must not leak a file descriptor`() {
    val blocker = occupyPortWithScanHeadroom()
    try {
      scanPastBlockedPort(blocker.localPort) // warm-up: class loading, thread pools, jar handles.
      val before = openFdCount()
      org.junit.Assume.assumeTrue("no /proc/self/fd or /dev/fd on this platform", before != null)

      repeat(FD_LEAK_PASSES) { scanPastBlockedPort(blocker.localPort) }

      val leaked = openFdCount()!! - before!!
      assertTrue(
        "each of the $FD_LEAK_PASSES scans skipped one busy port; a skipped candidate must be " +
          "CLOSED, not dropped (leaked $leaked fds; a dropped candidate leaks one per pass)",
        leaked < FD_LEAK_PASSES / 2,
      )
    } finally {
      blocker.close()
    }
  }

  /** One full start/stop of a scanning server whose first candidate [blocked] is occupied. */
  private fun scanPastBlockedPort(blocked: Int) {
    val server = defaultServer(blocked)
    try {
      server.start()
      assertTrue("precondition: the scan must land on a later port", server.isBound)
      assertNotEquals("precondition: the blocked port must be skipped", blocked, server.boundPort)
    } finally {
      server.stop()
    }
  }

  /**
   * This process's open file-descriptor count, or null where the OS exposes no fd directory.
   * `/proc/self/fd` (Linux/CI) and `/dev/fd` (macOS) both list exactly the live descriptors; the
   * listing itself opens one transiently, which cancels out between two identical measurements.
   */
  private fun openFdCount(): Int? =
    sequenceOf("/proc/self/fd", "/dev/fd")
      .map { java.io.File(it) }
      .firstOrNull { it.isDirectory }
      ?.list()
      ?.size

  // ─── the process identity the pusher filters against ──────────────────────────────────────

  /**
   * The device half of the delivered-class filter, over a real socket.
   *
   * The Gradle pusher drops "already delivered" classes from every push, and its record of what was
   * delivered lives in `build/`, where no reinstall, force-stop or crash can touch it. It therefore
   * outlives the process it describes, and the drop becomes a silent stale: an edit that never
   * leaves the machine, invisible to every device-side signal because those only describe what the
   * app received. A per-process id lets the pusher check before it drops anything, and the heartbeat
   * (the one frame every shipped runtime already answers) carries it.
   *
   * Both properties are needed: the same id for the life of a process (or the pusher can never thin
   * at all) and a different id in the next one (or the record stays believed after the very restart
   * that invalidated it).
   */
  @Test fun `the heartbeat reports a stable per-process session id`() {
    val (server, port) = startExactBindOnFreePort()
    try {
      val first = heartbeatSessionId(port)
      assertTrue("a session id must actually be reported", !first.isNullOrBlank())
      assertEquals("it is the server's own id", server.sessionId, first)
      assertEquals("and it is CONSTANT across heartbeats — otherwise no push could ever be thinned", first, heartbeatSessionId(port))
    } finally {
      server.stop()
    }
  }

  @Test fun `a second server instance - the next app process - reports a different id`() {
    val (a, portA) = startExactBindOnFreePort()
    val (b, portB) = startExactBindOnFreePort()
    try {
      val idA = heartbeatSessionId(portA)
      val idB = heartbeatSessionId(portB)
      assertTrue(!idA.isNullOrBlank() && !idB.isNullOrBlank())
      assertNotEquals("a fresh process must NOT inherit the previous one's identity", idA, idB)
    } finally {
      a.stop()
      b.stop()
    }
  }

  /** One HEARTBEAT (`0x03`) frame with an empty body; returns `Messages.Heartbeat.sessionId`. */
  private fun heartbeatSessionId(port: Int): String? =
    java.net.Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
      socket.soTimeout = 10_000
      socket.getOutputStream().apply {
        write(byteArrayOf(Protocol.FRAME_TYPE_HEARTBEAT, 0, 0, 0, 0))
        flush()
      }
      val input = java.io.DataInputStream(socket.getInputStream())
      assertEquals("the reply must stay a HEARTBEAT frame", Protocol.FRAME_TYPE_HEARTBEAT, input.readByte())
      val size = input.readInt()
      val payload = ByteArray(size).also { input.readFully(it) }
      Protocol.decodeHeartbeat(
        byteArrayOf(Protocol.FRAME_TYPE_HEARTBEAT) +
          byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
          payload,
      ).sessionId.ifBlank { null }
    }

  // ─── Compose's hot-reload mode is armed by the bind, not by the intention ─────────────────────

  /**
   * Compose's hot-reload mode must be armed only once the server holds a socket. `stop()` clears it
   * only below `serverSocket ?: return` (the branch a never-bound server always takes), and
   * production never calls `stop()`, so arming before the bind would leave a process whose server
   * failed to bind in hot-reload mode for its whole life: every composition error in the app's own
   * code would be latched into `Recomposer.errorState` instead of thrown. `HotReloadModeArmingTest`
   * (the `composeTest` source set) reads that bit off the real `Recomposer`.
   *
   * This source set deliberately has no `androidx.compose.runtime` on the classpath (see
   * `build.gradle.kts`), so the flag itself is unobservable and
   * `RecomposerInvalidator.setHotReloadEnabled` throws on every call. That throw is caught and
   * logged, which makes the log line a faithful record of whether the call was attempted at all:
   * the ordering property under test.
   *
   * The positive control runs first and is asserted as a precondition, so this can never pass
   * vacuously: if the resolver stopped throwing here, both halves would fall silent and a bare
   * "no warning after a failed bind" assertion would pass for the wrong reason.
   */
  @Test fun `the arm is attempted only when the bind succeeded`() {
    val original = HotLog.sink
    try {
      // Positive control: a server that does bind must still arm (the re-affirm on the reload path
      // is not a substitute; it only runs once a reload has already arrived over the socket).
      val testThread = Thread.currentThread().name
      val armedOnBind = Recorder().also { HotLog.sink = it }
      val (bound, _) = startExactBindOnFreePort()
      bound.stop()
      assertTrue(
        "precondition: a bound server must attempt setHotReloadEnabled — if this line is gone, " +
          "the Compose-free classpath is no longer signalling and the assertion below is vacuous",
        armedOnBind.sawArmAttempt(testThread),
      )

      // The same call must not be attempted when there is no socket to serve.
      val blocker = occupyPort()
      val neverBound = exactBindServer(blocker.localPort)
      val armedWithoutBind = Recorder().also { HotLog.sink = it }
      try {
        neverBound.start()
        assertFalse("precondition: the port is held, so nothing bound", neverBound.isBound)
        assertFalse(
          "hot-reload mode must not be armed by a server that never got a socket: it is a " +
            "PROCESS-GLOBAL Recomposer static, production never calls stop(), and stop()'s early " +
            "return would skip the clear anyway — so arming it early is a one-way door",
          armedWithoutBind.sawArmAttempt(testThread),
        )
      } finally {
        neverBound.stop()
        blocker.close()
      }
    } finally {
      HotLog.sink = original
    }
  }

  /**
   * The retry daemon's rebind must arm too: the self-healing path is a real bind and owes the same
   * guarantee, or arming only on `start()`'s success path would trade one silent wrong state for
   * another.
   */
  @Test fun `a background retry that binds attempts the arm as well`() {
    val original = HotLog.sink
    val blocker = occupyPort()
    val port = blocker.localPort
    val server = exactBindServer(port)
    val settled = ArrayBlockingQueue<Int>(1)
    server.bindRetryListener = { boundPort -> if (boundPort != null) settled.offer(boundPort) }
    val recorder = Recorder()
    try {
      HotLog.sink = recorder
      server.start()
      assertTrue("precondition: the retry daemon is in flight", server.bindRetryPending)
      assertFalse(
        "nothing bound yet ⇒ start() must not have armed anything inline",
        recorder.sawArmAttempt(Thread.currentThread().name),
      )

      blocker.close() // the "previous run" releases the port.

      assertEquals("precondition: the retry must bind the freed port", port, settled.poll(20, TimeUnit.SECONDS))
      assertTrue("a self-healed bind is still a bind — it must arm", recorder.sawArmAttempt())
    } finally {
      HotLog.sink = original
      server.stop()
      blocker.close() // idempotent.
    }
  }

  /**
   * Captures [HotLog] output so a test can ask whether a given call site ran. Synchronised: the
   * bind-retry daemon logs from its own thread.
   */
  private class Recorder : HotLog.Sink {
    private val lines = mutableListOf<Pair<String, String>>()
    override fun log(level: Char, tag: String, msg: String, t: Throwable?) {
      synchronized(lines) { lines += Thread.currentThread().name to msg }
    }

    /**
     * Did `setHotReloadEnabled` get called on [thread]? On this Compose-free classpath the resolver
     * always throws, and the only handler for that throw logs this text.
     *
     * [HotLog.sink] is process-global, so the thread filter matters: a bind-retry daemon left over
     * from another test could otherwise drop a line into this recorder and turn a negative
     * assertion red for a reason that has nothing to do with the code under test. Every assertion
     * about `start()` names the test thread; only the daemon-rebind assertion names the daemon,
     * where contamination could at worst make a `true` expectation pass early.
     */
    fun sawArmAttempt(thread: String? = null): Boolean = synchronized(lines) {
      lines.any { (on, msg) ->
        msg.startsWith("setHotReloadEnabled failed") && (thread == null || on == thread)
      }
    }
  }
}
