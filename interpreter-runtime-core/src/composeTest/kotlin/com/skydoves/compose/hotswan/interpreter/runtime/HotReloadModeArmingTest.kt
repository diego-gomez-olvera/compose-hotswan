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

import androidx.compose.runtime.Recomposer
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * Compose's hot-reload mode is armed only while a reload server is listening, read off the real
 * `Recomposer` rather than a log line.
 *
 * [HotSwanV2Server.stop] clears the flag only below its `serverSocket ?: return`, the branch a
 * never-bound server always takes, and production never calls `stop()` at all (`HotSwanRoot`'s
 * server is a process singleton that relies on process death). Arming before the bind would
 * therefore leave an app whose reload server failed to bind in hot-reload mode for the whole life
 * of the process. The trigger is not exotic: a previous run still holding the port, or the `EPERM`
 * an Android process without `INTERNET` gets from `socket()`.
 *
 * ### Why an armed flag is not a harmless spare bit
 *
 * `setHotReloadEnabled` does not touch recomposition skipping. Its one effect is on
 * `Recomposer.processCompositionError`: when the flag is set and the throwable is not a
 * `ComposeRuntimeError`, the exception is logged, the pending invalidations and movable-content
 * maps are cleared, and the throwable is latched into `errorState` as a `RecomposerErrorState`
 * instead of propagating.
 *
 * That is right while a reload server is listening: the reload-health path reads it back and the
 * next push fixes the code. With no server nothing will ever read it, so a genuine crash in the
 * user's own `@Composable` would stop surfacing as a crash and leave the app quietly wedged.
 *
 * ### Why this file is in `composeTest`
 *
 * The default `test` classpath has no `androidx.compose.runtime` on purpose (see
 * `build.gradle.kts`), so `setHotReloadEnabled` throws there and the flag cannot be observed at all.
 * `HotSwanV2ServerBindTest` pins the same rule from the Compose-free side by watching whether the
 * call is even attempted; this file reads the actual bit the user's app runs on.
 */
class HotReloadModeArmingTest {

  /**
   * `Recomposer._hotReloadEnabled`: a `private static final AtomicReference<Boolean>` on the outer
   * `Recomposer` class (the companion only carries the `setHotReloadEnabled$runtime` setter). Being
   * a static, it is process-global: one bit shared by every composition and every
   * [HotSwanV2Server] instance in the JVM, which is why `stop()` must not clear it above its early
   * return (that would disarm somebody else's bound server).
   */
  private val flag: AtomicReference<Boolean> by lazy {
    @Suppress("UNCHECKED_CAST")
    Recomposer::class.java
      .getDeclaredField("_hotReloadEnabled")
      .apply { isAccessible = true }
      .get(null) as AtomicReference<Boolean>
  }

  private var original: Boolean = false

  @Before fun captureFlag() {
    original = flag.get()
  }

  /** Process-global state: hand it back exactly as found, or the next test in this JVM inherits it. */
  @After fun restoreFlag() {
    flag.set(original)
  }

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  /** Exact-bind server (`portScanRange = 1`): one port, so "taken" means "cannot bind at all". */
  private fun exactBindServer(basePort: Int) = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = basePort,
    portScanRange = 1,
    mainThread = ImmediateMainThread,
  )

  /** A listening loopback socket: a port no second bind can take (SO_REUSEADDR never steals one). */
  private fun occupyPort(): ServerSocket = ServerSocket().apply {
    reuseAddress = true
    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
  }

  /**
   * A started, genuinely bound exact-bind server. Retries because "reserve an ephemeral port, close
   * it, bind it" is a TOCTOU: anything on the machine may take the port in between.
   */
  private fun startBoundServer(): Pair<HotSwanV2Server, Int> {
    repeat(32) {
      val probe = occupyPort()
      val port = probe.localPort
      probe.close()
      val server = exactBindServer(port)
      server.start()
      if (server.isBound) return server to port
      server.stop()
    }
    throw AssertionError("could not bind any just-released loopback port after 32 attempts")
  }

  // ─── No listening socket, no hot-reload mode ──────────────────────────────────────────────────

  @Test fun `a server that never binds must not arm Compose hot-reload mode`() {
    flag.set(false)
    val blocker = occupyPort()
    val server = exactBindServer(blocker.localPort)
    try {
      server.start() // must not throw: the caller degrades, it does not crash the app.

      assertFalse("precondition: the port is held, so nothing bound", server.isBound)
      assertFalse(
        "a process with no reload server must NOT be left in Compose's hot-reload mode: every " +
          "composition error in the user's own code would then be latched into Recomposer." +
          "errorState instead of thrown, and nothing in this process will ever read it or push a " +
          "fix, and once armed it stays armed for the rest of the " +
          "process's life.",
        flag.get(),
      )
    } finally {
      server.stop()
      blocker.close()
    }
  }

  @Test fun `the pending retry window is also unarmed - the outcome is not yet known`() {
    // !isBound does not yet mean "never will be": the 1s/2s/4s/8s/16s daemon is running. The flag
    // must follow the socket, not the intention: it is armed if and when the retry actually binds.
    flag.set(false)
    val blocker = occupyPort()
    val server = exactBindServer(blocker.localPort)
    try {
      server.start()

      assertTrue("precondition: the outcome is still open", server.bindRetryPending)
      assertFalse("an unsettled bind must not arm anything either", flag.get())
    } finally {
      server.stop()
      blocker.close()
    }
  }

  // ─── The half that must not regress ───────────────────────────────────────────────────────────

  @Test fun `a server that does bind arms it`() {
    flag.set(false)
    val (server, _) = startBoundServer()
    try {
      assertTrue(
        "a listening reload server MUST arm hot-reload mode — this is the whole point of the " +
          "flag, and it is what makes a failed reload recoverable instead of fatal",
        flag.get(),
      )
    } finally {
      server.stop()
    }
  }

  @Test fun `stopping a bound server disarms it`() {
    flag.set(false)
    val (server, _) = startBoundServer()
    assertTrue("precondition: bound ⇒ armed", flag.get())

    server.stop()

    assertFalse("stop() still clears the flag for a server that actually had it", flag.get())
  }

  /**
   * The invariant, stated as a test: armed ⟺ this process owns a listening reload server. With the
   * arm on the bind's success path, `stop()`'s early return is correct by construction: a
   * never-bound server has nothing to give back.
   *
   * This also rules out clearing the flag above `stop()`'s early return. `_hotReloadEnabled` is
   * process-global, so that shape would let a never-bound instance disarm a different, genuinely
   * bound server in the same JVM, and it would not help production, which never calls `stop()`.
   */
  @Test fun `stopping a never-bound server must not disarm a DIFFERENT bound server`() {
    flag.set(false)
    val (bound, _) = startBoundServer()
    val blocker = occupyPort()
    val neverBound = exactBindServer(blocker.localPort)
    try {
      neverBound.start()
      assertFalse("precondition: the second server could not bind", neverBound.isBound)
      assertTrue("precondition: the first server armed the flag", flag.get())

      neverBound.stop()

      assertTrue(
        "the flag is a process-global static — an instance that never armed it must never clear " +
          "it, or a live reload server loses its error boundary to an unrelated shutdown",
        flag.get(),
      )
    } finally {
      neverBound.stop()
      bound.stop()
      blocker.close()
    }
  }
}
