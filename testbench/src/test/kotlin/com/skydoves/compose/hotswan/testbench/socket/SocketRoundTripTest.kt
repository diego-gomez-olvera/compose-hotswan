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
@file:OptIn(com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi::class)

package com.skydoves.compose.hotswan.testbench.socket

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import com.skydoves.compose.hotswan.interpreter.runtime.RecomposerInvalidator
import com.skydoves.compose.hotswan.testbench.UnitApplier
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The socket round trip.
 *
 * Every test here drives the shipped pusher (`HotReloadTask`'s own framing and socket code, through
 * [RealPusher]) against a real [com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2Server] on an
 * ephemeral loopback port. No `adb`, no device, no emulator, no simulator: the tests at the bottom show
 * why that is a property of the product rather than a compromise in the test.
 *
 * Covered: transport and framing, the accept half of the gate, the refuse half (a gate only ever seen
 * to accept is not a gate), and port negotiation.
 */
class SocketRoundTripTest {

  @get:Rule val tmp = TemporaryFolder()

  private val sessions = ArrayList<SocketReloadSession>()

  private val squatters = ArrayList<ServerSocket>()

  /** Keeps the `Counter` read below from being optimised into nothing. */
  private var sink: Int = 0

  /**
   * Sessions first, squatters second, and the order is load-bearing.
   *
   * `HotSwanV2Server.stop()` only `interrupt()`s its bind-retry daemon. If that thread is blocked on the
   * instance monitor rather than in `Thread.sleep`, it runs one more `tryBind()` after `stop()` returns,
   * and if the squatted port were already free it would publish a `serverSocket` and an accept thread on
   * an instance nobody stops again. Freeing the squatters last keeps that unreachable.
   */
  @After fun tearDown() {
    sessions.forEach { runCatching { it.close() } }
    squatters.forEach { runCatching { it.close() } }
  }

  /**
   * Compose's process-global hot-reload flag, read straight off `Recomposer`'s own static.
   *
   * `RecomposerInvalidator` can only set it, so the only way to assert it was put back is to read the
   * `AtomicReference` the setter writes. `access$get_hotReloadEnabled$cp` is a public static on
   * `Recomposer` (Kotlin's own companion-field accessor), so this needs no `setAccessible` on a field
   * and no assumption about the field's name surviving obfuscation.
   */
  @Suppress("UNCHECKED_CAST")
  private fun composeHotReloadEnabled(): Boolean =
    (
      Class.forName("androidx.compose.runtime.Recomposer")
        .getDeclaredMethod("access\$get_hotReloadEnabled\$cp")
        .also { it.isAccessible = true }
        .invoke(null) as java.util.concurrent.atomic.AtomicReference<Boolean>
      ).get()

  // ── The fixture: two top-level functions, so a swap has something to say ────────────────────────

  private fun fixture(greeting: String, badge: Int) = """
    package socketfixture

    fun greeting(): String = "$greeting"

    fun badge(): Int = $badge
  """.trimIndent()

  private val FACADE = "socketfixture/FixtureKt"

  /**
   * A started session.
   *
   * Retried when the port is not pinned: `freeLoopbackPort()` reserves an ephemeral port and releases
   * it, so something else (a parallel test module binding loopback sockets) can take it. `start()`
   * swallows the `BindException`, so the loss would surface as an unrelated failure later.
   *
   * When the caller pins `basePort` it is testing the bind itself, so there is nothing to retry.
   */
  private fun start(text: String, portScanRange: Int = 1, basePort: Int? = null): SocketReloadSession {
    repeat(8) {
      val dir = tmp.newFolder("fixtures-" + sessions.size)
      File(dir, "Fixture.kt").writeText(text)
      val s = SocketReloadSession(
        fixtureDir = dir,
        workRoot = tmp.newFolder("work-" + sessions.size),
        basePort = basePort ?: SocketReloadSession.freeLoopbackPort(),
        portScanRange = portScanRange,
      )
      sessions += s
      val boot = s.start()
      assertTrue("the base compile must succeed: ${boot.errors}", boot.ok)
      if (basePort != null || s.boundPort != null) return s
      s.close()
    }
    throw AssertionError("could not start a server on a free loopback port in 8 attempts")
  }

  /**
   * A base port whose next [headroom] candidates were also free at reservation time.
   *
   * The negotiation test asserts the scan lands on `base + 1` exactly, which only says something about
   * the scan if `base + 1` was free to begin with. Reserving the whole window at once and releasing all
   * but the squatted candidate guarantees that.
   */
  private fun freeWindow(headroom: Int): Int {
    repeat(8) {
      val held = ArrayList<ServerSocket>()
      val base = SocketReloadSession.freeLoopbackPort()
      try {
        for (i in 0..headroom) {
          val sock = ServerSocket()
          sock.reuseAddress = true
          sock.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), base + i))
          held += sock
        }
        return base
      } catch (_: java.net.BindException) {
        // a neighbour was taken, try another window
      } finally {
        held.forEach { runCatching { it.close() } }
      }
    }
    throw AssertionError("could not reserve $headroom contiguous free loopback ports in 8 attempts")
  }

  private fun SocketReloadSession.edit(text: String) {
    File(fixtureDir, "Fixture.kt").writeText(text)
  }

  private fun greeting(s: SocketReloadSession): String =
    s.dispatch(FACADE, "greeting()Ljava/lang/String;") as String

  /** Holds a port so the server has to negotiate around it. Closed in [tearDown]. */
  private fun squat(port: Int): ServerSocket = ServerSocket().apply {
    reuseAddress = true
    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
    squatters += this
  }

  // ── Accept ─────────────────────────────────────────────────────────────────────────────────────

  /**
   * An edit is compiled, Base64'd, framed by the shipped writer, delivered over a real TCP socket to a
   * real server on an ephemeral port, admitted by the gate and swapped into the ClassTable; the
   * interpreter then runs the body that arrived over the wire.
   */
  @Test fun `a real push over a real socket reaches the interpreter and the verdict comes back`() {
    val s = start(fixture("hello", 1))
    assertNotNull("the server must have bound and published its port", s.boundPort)
    assertEquals(
      "arrange: the baseline must hold the fixture's facade, or the swap below is about nothing",
      listOf(FACADE),
      s.baselineClasses,
    )
    assertEquals("arrange: the interpreter runs the BASELINE body", "hello", greeting(s))

    s.edit(fixture("reloaded", 1))
    val cycle = s.reload()

    assertEquals("the gate must have accepted: $cycle", Verdict.OK, cycle.verdict)
    assertEquals("…and applied every class the push carried: $cycle", 1, cycle.appliedCount)
    assertEquals("…refusing none of them: $cycle", emptyList<String>(), cycle.refusedClasses)
    assertEquals(
      "and the body that arrived OVER THE SOCKET is the one the interpreter now runs. An `Ok` alone " +
        "would not say this: the reply means the ClassTable took the bytes, not that anything runs them.",
      "reloaded",
      greeting(s),
    )
    assertEquals(
      "the server posted the reload's invalidation to the main-thread executor exactly once",
      1,
      s.mainThread.posts,
    )
    assertTrue("no posted block may throw: ${s.mainThread.failures}", s.mainThread.failures.isEmpty())
  }

  /**
   * The reply is a real `0x12` frame carrying the real `Ok`, read back with the pusher's own regex
   * parsers, which is how the shipped task reads it.
   */
  @Test fun `the reply carries the server's own Ok fields`() {
    val s = start(fixture("hello", 1))
    s.edit(fixture("hello", 2))
    val cycle = s.reload()

    assertEquals(Verdict.OK, cycle.verdict)
    assertEquals("reloadedCount and appliedCount agree on the socket leg too: $cycle", 1, cycle.reloadedCount)
    assertTrue("a clean reload carries no partial-refusal message: $cycle", cycle.message.isEmpty())
    assertTrue(
      "the reply must be the JSON the server encodes, not something this test invented: ${cycle.reply}",
      "\"type\":\"ok\"" in cycle.reply && "\"processSessionId\"" in cycle.reply,
    )
  }

  /**
   * The 4-byte length prefix is computed by a separate pass from the one that writes the body
   * (`reloadRequestPayloadSize` vs `forEachReloadRequestJsonPart`), and the server reads exactly that
   * many bytes. A disagreement desynchronises the stream silently rather than failing, so it is pinned
   * here on the same arguments a real push uses.
   */
  @Test fun `the length prefix the pusher declares is the byte length of the body it writes`() {
    // A non-ASCII buildId on purpose: the size pass and the write pass must both count UTF-8 bytes.
    // A `length`-based prefix would agree on every ASCII push and silently desynchronise the server's
    // frame loop on the first one that is not.
    val classes = mapOf("a/B" to "AAAA", "c/D" to "BBBB=")
    val frame = RealPusher.frameBytes("build-\u00e9\u00e9", "v", classes, listOf(7, 9))
    val declared = RealPusher.requestPayloadSize("build-\u00e9\u00e9", "v", classes, listOf(7, 9))

    assertEquals("the frame's type byte is the interpreter reload request", 0x11.toByte(), frame[0])
    val prefix = ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF)
    assertEquals("the 4-byte big-endian prefix is what the size pass computed", declared, prefix.toLong())
    assertEquals(
      "and it is the byte length of the body that follows it — the two passes must not drift",
      frame.size - 5,
      prefix,
    )

    val body = String(frame, 5, frame.size - 5, Charsets.UTF_8)
    assertTrue(
      "and the body must be the request grammar the server decodes: $body",
      body.startsWith("{\"buildId\":\"build-\u00e9\u00e9\"") &&
        "\"interpClasses\":{\"a/B\":\"AAAA\"" in body &&
        body.endsWith("\"removedClasses\":[],\"changedGroupKeys\":[7,9],\"routedToArt\":[]}"),
    )
  }

  /**
   * An Android/desktop push carries Compose-lowered classes, and the server's answer is not just
   * "applied": `ClassTable.swapAndCollectComposableKeyDelta` diffs each `@Composable` method's bytecode
   * against the baseline and reports the `@FunctionKeyMeta` group keys whose body changed, which is the
   * input the Android leg's invalidation is driven from.
   *
   * Nothing else in `:testbench` reaches that machinery (the parity leg uses the adapter/`HotSwanBlocks`
   * shape, without `@FunctionKeyMeta`), so this is the only place the key-delta half runs, over the wire.
   */
  @Test fun `a Compose-lowered class crosses the wire and the server names the keys whose body changed`() {
    val dir = tmp.newFolder("compose-fixtures")
    fun composeFixture(text: String) = """
      package composewire

      import androidx.compose.runtime.Composable
      import com.skydoves.compose.hotswan.testbench.Node

      @Composable
      fun Root() {
        Node("Root") { Header() }
      }

      @Composable
      fun Header() {
        Node("Header", mapOf("text" to "$text"))
      }
    """.trimIndent()
    File(dir, "Fixture.kt").writeText(composeFixture("hello"))
    val s = SocketReloadSession(dir, tmp.newFolder("compose-work"))
    sessions += s
    val boot = s.start()
    assertTrue("the base compile must succeed: ${boot.errors}", boot.ok)
    assertTrue(
      "arrange: a Compose compile emits the facade AND its hoisted-lambda holder: ${s.baselineClasses}",
      s.baselineClasses.contains("composewire/FixtureKt") && s.baselineClasses.size >= 2,
    )

    File(dir, "Fixture.kt").writeText(composeFixture("reloaded"))
    val cycle = s.reload()

    assertEquals("the gate must accept a Compose payload: $cycle", Verdict.OK, cycle.verdict)
    assertEquals(
      "…applying every class the push carried: $cycle",
      s.baselineClasses.size,
      cycle.appliedCount,
    )
    assertTrue(
      "…and the server must have NAMED a changed @Composable group key. Zero here would mean the " +
        "bytecode diff saw an edited body as unchanged, i.e. an applied reload that nothing would " +
        "recompose — the Android leg's silent-stale signature. reply=${cycle.reply}",
      (RealPusher.jsonInt(cycle.reply, "bodyChangedKeyCount") ?: 0) >= 1,
    )
  }

  // ── Refuse: a gate only ever seen to accept is not a gate ───────────────────────────────────────

  /** `buildId is blank`. The cheapest refusal, and it must change nothing. */
  @Test fun `a blank buildId is refused and the interpreter still runs the old body`() {
    val s = start(fixture("hello", 1))
    s.edit(fixture("reloaded", 1))

    val cycle = s.reload(buildId = "")

    assertEquals("the gate must refuse: $cycle", Verdict.FAILED, cycle.verdict)
    assertEquals("…naming the reason: $cycle", "buildId is blank", cycle.refusalText)
    assertEquals("and NOTHING may have changed on a refusal", "hello", greeting(s))
    assertEquals("a refused push never reaches the recompose post", 0, s.mainThread.posts)
  }

  /**
   * The classfile's own name disagrees with the map key it was sent under. Built through the real
   * writer by rewriting the map it serialises, so the refusal is reached over the wire rather than by
   * calling into the server.
   */
  @Test fun `a class sent under the wrong name is refused`() {
    val s = start(fixture("hello", 1))
    s.edit(fixture("reloaded", 1))

    val cycle = s.reload { classes -> classes.mapKeys { (k, _) -> k + "Impostor" } }

    assertEquals("the gate must refuse: $cycle", Verdict.FAILED, cycle.verdict)
    assertTrue(
      "…naming both halves of the mismatch: ${cycle.refusalText}",
      cycle.refusalText.startsWith("internalName mismatch:") &&
        "${FACADE}Impostor" in cycle.refusalText &&
        FACADE in cycle.refusalText,
    )
    assertEquals("the validation runs BEFORE any state is mutated", "hello", greeting(s))
  }

  /** Bytes ASM cannot parse. Same real writer; only the payload is corrupt. */
  @Test fun `bytes that are not a classfile are refused`() {
    val s = start(fixture("hello", 1))
    s.edit(fixture("reloaded", 1))

    val cycle = s.reload { classes ->
      classes.mapValues { java.util.Base64.getEncoder().encodeToString("not a class file".toByteArray()) }
    }

    assertEquals("the gate must refuse: $cycle", Verdict.FAILED, cycle.verdict)
    assertEquals("ASM parse failed for key=$FACADE", cycle.refusalText)
    assertEquals("hello", greeting(s))
  }

  /**
   * The buildId-mismatch guard, and the latch behind it.
   *
   * A second buildId inside one process means the host rebuilt, so every class this process holds may
   * be stale. The server drops the whole ClassTable and latches, so the next push is refused too however
   * well-formed it is. Both halves are asserted: a latch never seen to hold on a second push is not one.
   */
  @Test fun `a second buildId is refused as RestartRequired and latches the process`() {
    val s = start(fixture("hello", 1))
    s.edit(fixture("reloaded", 1))
    assertEquals("arrange: the first push must be accepted", Verdict.OK, s.reload().verdict)
    assertEquals("reloaded", greeting(s))

    val mismatched = s.reload(buildId = "a-different-build")

    assertEquals("$mismatched", Verdict.RESTART_REQUIRED, mismatched.verdict)
    assertTrue(
      "…naming both build ids: ${mismatched.refusalText}",
      mismatched.refusalText.startsWith("buildId mismatch:") && "a-different-build" in mismatched.refusalText,
    )
    assertEquals(
      "the guard WIPES the table — it does not just decline the push",
      emptyList<String>(),
      s.dispatcher!!.classTable.listInternalNames(),
    )

    val afterLatch = s.reload()
    assertEquals(
      "and the latch holds: the original, perfectly good buildId is refused too. $afterLatch",
      Verdict.RESTART_REQUIRED,
      afterLatch.verdict,
    )
    assertTrue(
      "…with the latch named rather than the mismatch repeated: ${afterLatch.refusalText}",
      "latched" in afterLatch.refusalText,
    )
  }

  /**
   * An unknown frame type. The one test here that writes its own bytes, deliberately: the shipped writer
   * only emits `0x11`, so a protocol-version mismatch is not reachable through it. The server must answer
   * with a named `0x12` `Failed` rather than dropping the connection silently.
   */
  @Test fun `an unknown frame type is answered before the connection closes`() {
    val s = start(fixture("hello", 1))
    val port = s.boundPort!!

    val (type, body) = Socket().use { socket ->
      socket.tcpNoDelay = true
      socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
      socket.soTimeout = 5_000
      socket.getOutputStream().apply {
        write(byteArrayOf(0x7F, 0, 0, 0, 0))
        flush()
      }
      val input = DataInputStream(socket.getInputStream())
      val t = input.readByte()
      val size = input.readInt()
      t to String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
    }

    assertEquals("the reply is still an interpreter-reload response frame", 0x12.toByte(), type)
    assertTrue("…carrying a named refusal: $body", "\"type\":\"failed\"" in body)
    assertTrue("…that says WHICH type and what it probably means: $body", "0x7f" in body && "mismatch" in body)
  }

  /**
   * A suite that flips a process-global must put it back.
   *
   * A session whose server never bound must leave Compose out of hot-reload mode, otherwise every later
   * test class in the JVM would compose under it: a coupling nothing pins that presents as an
   * unreproducible red.
   */
  @Test fun `a session whose server never bound puts Compose back out of hot-reload mode`() {
    assertFalse(
      "arrange: Compose must start out of hot-reload mode, or this test cannot tell a leak from the " +
        "state it inherited",
      composeHotReloadEnabled(),
    )
    val base = SocketReloadSession.freeLoopbackPort()
    squat(base)

    val s = start(fixture("hello", 1), portScanRange = 1, basePort = base)
    assertNull("arrange: this session must NOT have bound", s.boundPort)
    // The server arms Compose's hot-reload mode only on `tryBind`'s success path. Arming it before the
    // bind would leave a process whose reload server failed to bind armed for life, which silently
    // swallows composition errors in `Recomposer.processCompositionError`.
    assertFalse(
      "a server that never bound must not arm Compose's process-global hot-reload mode: the flag " +
        "means `this process owns a listening reload server`, and nothing owns one here",
      composeHotReloadEnabled(),
    )

    s.close()

    assertFalse(
      "…and closing an unbound session must still leave it clear. The harness disables on close " +
        "regardless, as belt-and-braces rather than as the only thing standing between a " +
        "failed bind and a permanently wedged process.",
      composeHotReloadEnabled(),
    )
  }

  // ── The recomposer-discovery walk ────────────────────────────────────────────────────────────────

  /**
   * Reads [state] so its restart scope subscribes, and counts its own runs in an `IntArray`: an unstable
   * parameter, so the function is never skipped and the count means what it says. Same shape as
   * `DrivenRecomposerProbeTest.Counter`, for the same reason.
   */
  @Composable
  private fun Counter(state: MutableState<Int>, runs: IntArray) {
    runs[0] = runs[0] + 1
    sink = state.value
  }

  /**
   * The product reaches its compositions by walking `Recomposer.getRunningRecomposers()` to
   * `_knownCompositions`, and a hand-driven composition is not a running one, so this test gives the
   * walk something to find: a real [Recomposer] running `runRecomposeAndApplyChanges` with a live
   * composition registered in it, while a real push arrives over the socket. The body must run again,
   * and only the server's own post reaching the composition through that walk can make it.
   *
   * Merely posting the invalidation is not enough: a `MainThreadExecutor` that dropped every action
   * would pass every other test in this class, because with no running composition the post is a no-op.
   *
   * Deliberately not `@Test(timeout = …)`: JUnit 4's `FailOnTimeout` abandons the test thread, so the
   * `finally` below might never run, leaving a live `Recomposer`, an undisposed `Composition` and their
   * global `Snapshot` observers behind (which would break `DrivenRecomposerProbeTest`'s exact
   * pending-set counts). `withTimeout` inside the coroutine unwinds instead, so the cleanup runs.
   */
  @Test
  fun `the push's invalidation reaches a live composition through the product's own discovery walk`() =
    runBlocking {
      val s = start(fixture("hello", 1))
      val loader = SocketRoundTripTest::class.java.classLoader!!
      val clock = BroadcastFrameClock()
      val recomposer = Recomposer(coroutineContext)
      val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
      // The runner is a coroutine on `runBlocking`'s own thread: without yielding to it here it has
      // not started, the recomposer is not in `Recomposer.getRunningRecomposers()`, and the product's
      // walk finds nothing.
      withTimeout(30_000) {
        while (recomposer.currentState.value < Recomposer.State.Idle) yield()
      }
      val composition = Composition(UnitApplier(), recomposer)
      val state = mutableStateOf(0)
      val runs = IntArray(1)
      composition.setContent { Counter(state, runs) }
      val before = runs[0]

      try {
        withTimeout(60_000) {
          assertEquals("arrange: the initial composition runs the body exactly once", 1, before)
          withTimeout(30_000) {
            while (RecomposerInvalidator.collectKnownCompositions(loader).isEmpty()) yield()
          }
          assertTrue(
            "arrange: the product's own walk must be able to SEE this composition, or the push below " +
              "would have nothing to reach and the assertion after it would be vacuous",
            RecomposerInvalidator.collectKnownCompositions(loader).isNotEmpty(),
          )

          s.edit(fixture("reloaded", 1))
          val cycle = s.reload()
          assertEquals("arrange: the push must be accepted: $cycle", Verdict.OK, cycle.verdict)
          assertTrue(
            "the invalidation post must not have thrown: ${s.mainThread.failures}",
            s.mainThread.failures.isEmpty(),
          )

          withTimeout(30_000) {
            // The recomposer asks for a frame only once it has seen the invalidation; sending one before
            // it awaits would be swallowed and this would measure the race instead of the walk.
            while (!clock.hasAwaiters) yield()
            clock.sendFrame(0L)
            recomposer.awaitIdle()
          }

          assertTrue(
            "the reload's invalidation, posted by the SERVER on its own socket thread, must have " +
              "reached this composition through `Recomposer.getRunningRecomposers()` → " +
              "`_knownCompositions`. runs before=$before after=${runs[0]}",
            runs[0] > before,
          )
        }
      } finally {
        // `runCatching`, because a `withTimeout` cancellation makes `join()` throw immediately: cleanup
        // must complete on the failing path, which is the only path it exists for.
        runCatching { composition.dispose() }
        recomposer.cancel()
        runCatching { runner.join() }
      }
    }

  // ── Port negotiation ───────────────────────────────────────────────────────────────────────────

  /**
   * `basePort` is held by another process, so the server's scan has to land elsewhere, and it publishes
   * where through `PortFilePersistence.writePort`, the call whose Android implementation writes the file
   * `adb shell run-as … cat` reads back. The push then goes to the negotiated port and is accepted, so
   * this covers the whole negotiation and not just its bookkeeping.
   */
  @Test fun `the server scans past a squatted port and publishes where it landed`() {
    val base = freeWindow(headroom = 3)
    squat(base)

    val s = start(fixture("hello", 1), portScanRange = 4, basePort = base)

    // The window is free when chosen, not reserved: another process can take `base + 1` before the server binds (seen
    // once in a release gate with builds running beside it, `base + 2` bound). So the claim is the scan's own: past the
    // squatted port, inside the range, and the port it took is the one it published.
    val bound = s.boundPort
    assertTrue("the scan must skip the squatted candidate and land inside its range, got $bound", bound != null && bound in (base + 1)..(base + 3))
    assertEquals("a scan publishes exactly the port it bound", listOf(bound), s.portFile.history)

    s.edit(fixture("reloaded", 1))
    val cycle = s.reload(port = s.boundPort!!)
    assertEquals("and the negotiated port is a working endpoint: $cycle", Verdict.OK, cycle.verdict)
    assertEquals("reloaded", greeting(s))
  }

  /**
   * The desktop leg's exact bind (`portScanRange = 1`) must not negotiate: a zombie JVM on the port
   * would absorb every reload while this process served nobody on the next one. So a taken port must
   * leave the server unbound, and because `start()` swallows the `BindException` the verdict is read
   * from the port file rather than from `start()` returning.
   */
  @Test fun `an exact bind does not negotiate — it stays unbound`() {
    val base = SocketReloadSession.freeLoopbackPort()
    squat(base)

    val s = start(fixture("hello", 1), portScanRange = 1, basePort = base)

    assertNull("an exact bind on a taken port must not land anywhere: ${s.portFile.history}", s.boundPort)
    assertEquals("…and must not have published a port at all", emptyList<Int>(), s.portFile.history)
  }

  // ── Will the real push path accept a JVM host as a target? ──────────────────────────────────────

  /**
   * Executes the shipped decision function rather than reading it.
   *
   * `hostPortFor` is the pusher's entire answer to "which port do I dial". With `useAdb = false` (the
   * JVM-desktop leg, and every push in this class) it returns the configured port verbatim, so an
   * ephemeral JVM host is a legal target with no `adb` involved.
   *
   * The `useAdb = true` row is the trap: an ephemeral port is clamped into the reserved 8640+ forward
   * band, so a test that left the flag on would dial a port nobody bound.
   */
  @Test fun `hostPortFor dials the configured port verbatim when adb is not in use`() {
    val ephemeral = SocketReloadSession.freeLoopbackPort()

    assertEquals(
      "no adb ⇒ the port is dialled as configured.",
      ephemeral,
      RealPusher.hostPortFor(useAdb = false, isLoopback = true, devicePort = ephemeral),
    )
    assertEquals(
      "a non-loopback host is the second, independent bypass",
      ephemeral,
      RealPusher.hostPortFor(useAdb = true, isLoopback = false, devicePort = ephemeral),
    )
    assertEquals(
      "the Android leg's own shape is unchanged: 8601 forwards from the reserved 8640 band",
      8640,
      RealPusher.hostPortFor(useAdb = true, isLoopback = true, devicePort = 8601),
    )
    assertEquals(
      "…and THAT is why the flag matters here: an ephemeral port is clamped into that band, so a " +
        "socket opened under it would go somewhere nothing is listening.",
      8640 + 19,
      RealPusher.hostPortFor(useAdb = true, isLoopback = true, devicePort = ephemeral),
    )
  }

  /**
   * What `adb` is actually for on the reload path: exactly one command, reading exactly one file (a
   * decimal port). No payload, no `run-as` of anything else, no `adb push`.
   */
  @Test fun `the only adb command on the reload path reads a port file`() {
    val argv = RealPusher.devicePortDiscoveryCommand("com.example.app", "PHONE000001")

    assertEquals(
      listOf(
        "adb",
        "-s",
        "PHONE000001",
        "shell",
        "run-as",
        "com.example.app",
        "cat",
        "files/hotswan_v2_port",
      ),
      argv,
    )
    assertFalse("nothing is pushed through adb", argv.any { it == "push" || it == "install" })
  }
}
