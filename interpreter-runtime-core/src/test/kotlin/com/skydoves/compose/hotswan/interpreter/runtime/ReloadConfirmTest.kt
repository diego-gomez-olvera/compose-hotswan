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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The reload reply precedes the recompose, so the runtime has to be askable afterwards.
 *
 * `handleReload` writes its `Ok` before the recompose is even posted to the main thread, and that
 * ordering is correct: SlotTables are main-thread-confined, and blocking the socket until the
 * recompose drains would exceed the pusher's read timeout and surface in the IDE as a spurious
 * `SocketTimeoutException` over a healthy reload. So the reply stays where it is and the
 * confirmation is a second round-trip, answered from the record the settle publishes at the end of
 * the drain.
 *
 * These tests pin the decision table that makes that safe, because the failure mode of a
 * confirmation is not "it says nothing" but "it says the wrong thing about a reload that worked":
 *
 *  - a settle that was never recorded, or whose error list was never read, or that a newer reload
 *    superseded: unproven, distinct from "clean", and never a failure;
 *  - a settle that read the list and found it empty: clean;
 *  - a settle that found a throwable: threw, carrying enough to name it.
 *
 * The unit suite stubs every ART crossing, so a live Recomposer is out of reach here. The seam
 * driven instead is the one production uses: [HotSwanV2Server.publishSettle] is what
 * `finishReloadSettle` calls, and [HotSwanV2Server.buildReloadConfirm] is what the reload-confirm
 * request handler calls. The wire half is driven over a real socket.
 */
class ReloadConfirmTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  private fun server() = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = freePort(),
    mainThread = ImmediateMainThread,
  )

  private fun error(cls: String, message: String = "", detail: String = "") =
    RecomposerInvalidator.CaughtLiveEditError(
      exceptionClass = cls,
      recoverable = false,
      reloadAttributable = detail.isNotEmpty(),
      detail = detail,
      message = message,
    )

  private fun record(
    generation: Long = 7,
    superseded: Boolean = false,
    recomposerIdle: Boolean = true,
    settleMs: Long = 240,
    caught: List<RecomposerInvalidator.CaughtLiveEditError>? = emptyList(),
    restartReason: String = "",
  ) = HotSwanV2Server.ReloadSettleRecord(
    generation,
    superseded,
    recomposerIdle,
    settleMs,
    caught,
    restartReason = restartReason,
  )

  // ── the restart verdict rides the reply of the reload that earned it ──────────────────

  @Test fun `a settle that latched a restart reports it on this reload's own confirm`() {
    val c = server().buildReloadConfirm(
      record(
        caught = listOf(error("java.lang.ArrayIndexOutOfBoundsException", detail = "node tree half-applied")),
        restartReason = "HotSwan: the recompose after the last reload failed with X.",
      ),
    )
    assertEquals("HotSwan: the recompose after the last reload failed with X.", c.restartReason)
    // The other half of the wire convention: a pusher too old to read the field must still be
    // pushed off the green by the fields it does read.
    assertTrue("an old pusher must still see a thrown composition", c.settled && c.caughtCount > 0)
  }

  @Test fun `a clean settle demands no restart`() {
    assertEquals("", server().buildReloadConfirm(record(caught = emptyList())).restartReason)
    assertEquals("", server().buildReloadConfirm(null).restartReason)
  }

  /**
   * A newer reload having landed says nothing about whether this process is running on a
   * half-applied node tree. The demand is peeked rather than consumed, so repeating it costs a
   * duplicate line at worst, while dropping it costs the crash.
   */
  @Test fun `a superseded settle still carries the restart demand`() {
    val c = server().buildReloadConfirm(
      record(superseded = true, caught = emptyList(), restartReason = "HotSwan: …"),
    )
    assertEquals("HotSwan: …", c.restartReason)
    assertFalse("…while still reporting itself as unproven", c.settled)
  }

  /**
   * Publishing a settle is what stamps the pending demand onto it, rather than the reload path
   * remembering to. Drives the real seam (`publishSettle` → `awaitSettle` → `buildReloadConfirm`)
   * with the latch armed, which is the only way to catch a settle that never asks.
   */
  @Test fun `publishing a settle stamps the pending restart demand onto it`() {
    ReloadCrashBackstop.resetForTest()
    try {
      val s = server()
      ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.ArrayIndexOutOfBoundsException", "half-applied")
      s.publishSettle(record(generation = 12, caught = emptyList()))
      val c = s.buildReloadConfirm(s.awaitSettle(12, 0))
      assertTrue("the settle must ASK the backstop: ${c.restartReason}", c.restartReason.contains("half-applied"))
      assertTrue(
        "…and reporting it must not disarm the next handleReload",
        ReloadCrashBackstop.consumeLatchedRestartReason() != null,
      )
    } finally {
      ReloadCrashBackstop.resetForTest()
    }
  }

  /**
   * Because the stamp happens in `publishSettle`, a `0x0F` literal save landing after a corrupting
   * reload cannot confirm itself clean while a restart is pending.
   */
  @Test fun `a literal-patch settle carries the pending demand too`() {
    ReloadCrashBackstop.resetForTest()
    try {
      val s = server()
      ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.ArrayIndexOutOfBoundsException", "half-applied")
      val literalGen = HotSwanV2Server.LITERAL_GENERATION_BASE + 3
      s.publishSettle(record(generation = literalGen, caught = emptyList()))
      val c = s.buildReloadConfirm(s.awaitSettle(literalGen, 0))
      assertTrue("a literal save must not confirm clean over a pending restart", c.restartReason.isNotBlank())
    } finally {
      ReloadCrashBackstop.resetForTest()
    }
  }

  @Test fun `a settle published with no pending demand stays silent`() {
    ReloadCrashBackstop.resetForTest()
    val s = server()
    s.publishSettle(record(generation = 13, caught = emptyList()))
    assertEquals("", s.buildReloadConfirm(s.awaitSettle(13, 0)).restartReason)
  }

  // ── the decision table ────────────────────────────────────────────────────────────────────

  @Test
  fun `no settle recorded at all is UNPROVEN, and is not a clean bill`() {
    val c = server().buildReloadConfirm(null)
    assertFalse("nothing was measured, so nothing may be claimed", c.settled)
    // `0` would say "the app looked and Compose caught nothing": the false green this feature
    // exists to remove. `-1` is the established "did not report" sentinel.
    assertEquals(-1, c.caughtCount)
    assertEquals(-1L, c.generation)
  }

  @Test
  fun `a settle whose error list was never read is UNPROVEN, not clean`() {
    // `caught == null` is what a settle that a newer reload re-armed leaves behind: the drain ran,
    // but the block that reads Compose's caught-error list is generation-guarded and was skipped.
    val c = server().buildReloadConfirm(record(caught = null))
    assertFalse("the list was not read, so 'no errors' is not a finding", c.settled)
    assertEquals(-1, c.caughtCount)
  }

  @Test
  fun `a settle a newer reload superseded is UNPROVEN — it describes a different push`() {
    val c = server().buildReloadConfirm(record(superseded = true, caught = emptyList()))
    assertFalse("a superseded settle proves nothing about THIS push", c.settled)
  }

  @Test
  fun `a settle that read the list and found nothing is CLEAN`() {
    val c = server().buildReloadConfirm(record(caught = emptyList(), settleMs = 651))
    assertTrue(c.settled)
    assertEquals("found none is a real finding, and it is not -1", 0, c.caughtCount)
    assertEquals(651L, c.settleMs)
    assertEquals(7L, c.generation)
    assertTrue(c.recomposerIdle)
    assertEquals("", c.firstErrorClass)
  }

  @Test
  fun `a composition that THREW is reported with enough to name it`() {
    val c = server().buildReloadConfirm(
      record(caught = listOf(error("java.lang.ClassCastException", message = "Fn1 cannot be cast"))),
    )
    assertTrue(c.settled)
    assertEquals(1, c.caughtCount)
    assertEquals("java.lang.ClassCastException", c.firstErrorClass)
    assertEquals("Fn1 cannot be cast", c.firstErrorMessage)
  }

  @Test
  fun `the derived account wins over the raw message when there is one`() {
    // `detail` names the member the VM could not resolve, which is strictly more
    // actionable than the throwable's own text. The raw message is the fallback, not the choice.
    val c = server().buildReloadConfirm(
      record(
        caught = listOf(
          error("java.lang.NoSuchFieldError", message = "raw text", detail = "no field lambda\$7 in ComposableSingletons"),
        ),
      ),
    )
    assertEquals("no field lambda\$7 in ComposableSingletons", c.firstErrorMessage)
  }

  @Test
  fun `a drain that ended at its poll cap still settles, but does not claim quiescence`() {
    val c = server().buildReloadConfirm(record(recomposerIdle = false, caught = emptyList()))
    assertTrue("the error list was still read — that verdict stands", c.settled)
    assertFalse("but the Recomposer never proved it was idle", c.recomposerIdle)
  }

  // ── the wait ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `a zero budget never blocks and answers UNPROVEN`() {
    val s = server()
    val t0 = System.nanoTime()
    assertNull(s.awaitSettle(generation = 3, waitMs = 0))
    assertTrue("waitMs=0 must not sleep", (System.nanoTime() - t0) / 1_000_000 < 200)
  }

  @Test
  fun `an OLDER settle never answers a NEWER reload's question`() {
    val s = server()
    s.publishSettle(record(generation = 4, caught = emptyList()))
    // Generation 5's push must not be handed generation 4's verdict: that is how a stale "clean"
    // would get attributed to the edit the user is actually waiting on.
    assertNull("gen 4's record may not answer gen 5", s.awaitSettle(generation = 5, waitMs = 120))
    // …and the same record does answer its own generation, so the guard is a filter, not a wall.
    assertEquals(4L, s.awaitSettle(generation = 4, waitMs = 0)?.generation)
  }

  @Test
  fun `the wait really waits — a settle published mid-flight is returned`() {
    val s = server()
    val publisher = Thread {
      Thread.sleep(150)
      s.publishSettle(record(generation = 9, caught = emptyList()))
    }.apply {
      isDaemon = true
      start()
    }
    val t0 = System.nanoTime()
    val got = s.awaitSettle(generation = 9, waitMs = 2_000)
    val waitedMs = (System.nanoTime() - t0) / 1_000_000
    publisher.join(2_000)
    assertEquals("the settle that arrived DURING the wait must be the answer", 9L, got?.generation)
    assertTrue("it must have actually blocked for it, not returned early: ${waitedMs}ms", waitedMs >= 100)
    assertTrue("and it must return as soon as it arrives, not burn the budget: ${waitedMs}ms", waitedMs < 1_500)
  }

  @Test
  fun `a host asking for an unbounded wait is CLAMPED, not overflowed into an instant answer`() {
    // The runtime, not the caller, decides how long a connection thread may be held. The failure
    // shape that makes this non-obvious: without the clamp, `deadline = nanoTime + waitMs * 1e6`
    // overflows for a large ask, the loop condition is immediately false, and the wait silently
    // becomes zero, a "hardening" bug that presents as the feature never working. So the assertion
    // is that a huge ask still blocks (and is then released by a real settle), which discriminates
    // against the overflow without costing the full ceiling in wall-clock.
    val s = server()
    val done = java.util.concurrent.CountDownLatch(1)
    Thread {
      s.awaitSettle(generation = 1, waitMs = Long.MAX_VALUE)
      done.countDown()
    }.apply {
      isDaemon = true
      start()
    }
    assertFalse(
      "an unbounded ask must be clamped to a real budget, not overflowed to zero",
      done.await(600, java.util.concurrent.TimeUnit.MILLISECONDS),
    )
    s.publishSettle(record(generation = 1, caught = emptyList()))
    assertTrue("and it must be released the moment the settle lands", done.await(3, java.util.concurrent.TimeUnit.SECONDS))
  }

  @Test
  fun `a negative budget is coerced to zero, never to a wait`() {
    val t0 = System.nanoTime()
    assertNull(server().awaitSettle(generation = 1, waitMs = -5_000))
    assertTrue("a negative ask must not sleep", (System.nanoTime() - t0) / 1_000_000 < 200)
  }

  @Test
  fun `the runtime ceiling covers a pathological worst-case settle and stays inside the connection timeout`() {
    // `DRAIN_DELAY_BUDGET_MS` (2 520ms of poll delay) is a floor on the settle, not a ceiling: every
    // poll is a `postDelayed` on the main thread, which is also running the recompose. A push whose
    // composition throws can settle about 3.8 s after the trigger because the recompose spends about
    // 2 s inside the interpreter, so a ceiling derived from the poll arithmetic alone would answer
    // "unproven" before the answer exists.
    assertTrue(
      "must cover the measured 3780ms pathological settle with margin",
      HotSwanV2Server.MAX_SETTLE_WAIT_MS >= 6_000,
    )
    assertTrue(
      "…but a waiter may never outlive the connection it holds (CONNECTION_READ_TIMEOUT_MS = 30s)",
      HotSwanV2Server.MAX_SETTLE_WAIT_MS < 30_000,
    )
  }

  // ── the wire ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `the confirm frame round-trips over a real socket and carries the settle's verdict`() {
    val s = server()
    s.start()
    try {
      assertTrue("server must actually be listening", s.isBound)
      s.publishSettle(
        record(generation = 11, settleMs = 326, caught = listOf(error("java.lang.IllegalStateException", "boom"))),
      )
      val reply = Socket(InetAddress.getByName("127.0.0.1"), s.boundPort).use { socket ->
        socket.soTimeout = 8_000
        val frame = Protocol.encodeReloadConfirmRequest(Messages.ReloadConfirmRequest(generation = 11, waitMs = 0))
        assertEquals("the encoder must produce a 0x1F frame (0x1B is the iOS op-stream request)", Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, frame[0])
        socket.getOutputStream().apply {
          write(frame)
          flush()
        }
        val input = DataInputStream(socket.getInputStream())
        assertEquals(Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, input.readByte())
        val size = input.readInt()
        Protocol.decodeReloadConfirmFromPayload(ByteArray(size).also { input.readFully(it) })
      }
      assertEquals(11L, reply.generation)
      assertTrue(reply.settled)
      assertEquals(1, reply.caughtCount)
      assertEquals("java.lang.IllegalStateException", reply.firstErrorClass)
      assertEquals(326L, reply.settleMs)
    } finally {
      s.stop()
    }
  }

  @Test
  fun `a garbled ask is answered, not dropped — the pusher is already past the point of no return`() {
    val s = server()
    s.start()
    try {
      val reply = Socket(InetAddress.getByName("127.0.0.1"), s.boundPort).use { socket ->
        socket.soTimeout = 8_000
        val junk = "not json at all".toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
          write(
            byteArrayOf(
              Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST,
              0, 0, 0, junk.size.toByte(),
            ) + junk,
          )
          flush()
        }
        val input = DataInputStream(socket.getInputStream())
        assertEquals(
          "a bad payload must still get a confirm reply, never a closed socket",
          Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE,
          input.readByte(),
        )
        val size = input.readInt()
        Protocol.decodeReloadConfirmFromPayload(ByteArray(size).also { input.readFully(it) })
      }
      // Defaults: generation -1, waitMs 0 ⇒ no settle recorded ⇒ unproven, immediately.
      assertFalse(reply.settled)
      assertEquals(-1, reply.caughtCount)
    } finally {
      s.stop()
    }
  }
}
