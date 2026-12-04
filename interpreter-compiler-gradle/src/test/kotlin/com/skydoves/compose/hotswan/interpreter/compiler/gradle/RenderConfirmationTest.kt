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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Host side of render confirmation: the pusher asks what the composition did, and every way that ask can
 * go wrong must degrade to the output the reload prints without it.
 *
 * The reload's `Ok` is written before the app's recompose is even posted to its main thread, so the
 * `applied` marker's `reloadedCount=N` is a receipt for the ClassTable, not for the screen. The
 * confirmation is a second round-trip made after the reply was consumed, so the only ways it can do harm
 * are turning a working reload into a red or hanging a push behind an app that will never answer.
 *
 * The contract is therefore asymmetric:
 *  - a device that says the composition threw produces a parseable `not-rendered` marker (the IDE folds
 *    it into its amber `partial:` channel);
 *  - every other shape (no answer, a truncated answer, a version-skewed frame, a timeout, an app that
 *    never settles) produces a headless `render-unconfirmed` line that matches no IDE regex, so the
 *    reload's outcome is unchanged.
 */
class RenderConfirmationTest {

  // ── parsing: every degradation shape lands on "unproven" ──────────────────────────────────

  @Test fun `a full confirm body parses every field`() {
    val c = parseRenderConfirmation(
      """{"generation":11,"settled":true,"recomposerIdle":true,"settleMs":326,""" +
        """"caughtCount":0,"firstErrorClass":"","firstErrorMessage":""}""",
    )
    assertNotNull(c)
    assertEquals(11L, c!!.generation)
    assertTrue(c.settled)
    assertTrue(c.recomposerIdle)
    assertEquals(326L, c.settleMs)
    assertEquals(0, c.caughtCount)
    assertTrue("settled + 0 caught is the only 'clean' shape", c.clean)
    assertFalse(c.threw)
  }

  @Test fun `a body carrying a caught throwable reads as THREW, with the cause`() {
    val c = parseRenderConfirmation(
      """{"generation":4,"settled":true,"recomposerIdle":true,"settleMs":210,""" +
        """"caughtCount":2,"firstErrorClass":"java.lang.ClassCastException","firstErrorMessage":"Fn1"}""",
    )!!
    assertTrue(c.threw)
    assertFalse(c.clean)
    assertEquals("java.lang.ClassCastException", c.firstErrorClass)
    assertEquals("Fn1", c.firstErrorMessage)
    assertEquals(2, c.caughtCount)
  }

  @Test fun `a reply that is not a confirm body at all is null, never a clean bill`() {
    // The shape a version-skewed server produces: a `Failed` InterpreterReloadResponse on 0x12.
    assertNull(parseRenderConfirmation("""{"type":"failed","message":"unknown frame type 0x1b"}"""))
    assertNull(parseRenderConfirmation(""))
    assertNull(parseRenderConfirmation("{}"))
  }

  @Test fun `an unsettled body is UNPROVEN — neither clean nor threw`() {
    val c = parseRenderConfirmation("""{"generation":-1,"settled":false,"caughtCount":-1}""")!!
    assertFalse("no answer is not a pass", c.clean)
    assertFalse("and it is emphatically not a failure", c.threw)
  }

  @Test fun `caughtCount is only believed together with settled`() {
    // The trap: a device that could not read the error list reports `caughtCount:-1`. Reading that
    // as "0 errors" is the false green; reading it as "errors!" is the false red. Neither.
    val c = parseRenderConfirmation("""{"settled":false,"caughtCount":3}""")!!
    assertFalse("an unsettled verdict may not be promoted to a failure", c.threw)
    assertFalse(c.clean)
  }

  // ── the marker text ───────────────────────────────────────────────────────────────────────

  @Test fun `a clean confirmation reports what it observed, never that the pixels changed`() {
    val line = HotReloadMarkers.renderConfirmation(
      settled = true,
      idle = true,
      settleMs = 232,
      caughtCount = 0,
      firstErrorClass = "",
      firstErrorMessage = "",
    )
    assertTrue(line.startsWith("hotReload: rendered — "))
    assertTrue("the measured settle time is the evidence: $line", line.contains("232ms"))
    assertTrue("it must still report the count it measured: $line", line.contains("0 caught"))
    // A claim the tree cannot back is worse than no claim: "settled + caught nothing" is measured; "on
    // screen" is not.
    assertFalse("must not promise a pixel: $line", line.contains("on screen"))
    // Behaviour, not wording: the IDE's `classifyLogColor` paints any line matching `\b(failed|error)\b` in
    // the error colour, and `error(` is a word-boundary match, so the success line would render as an error
    // and log a warning on every healthy reload. Whatever noun a future edit picks, it may not reintroduce
    // that shape.
    assertFalse(
      "the success line must not trip the IDE's failure regex: $line",
      Regex("""\b(failed|error)\b""").containsMatchIn(line.lowercase()),
    )
  }

  // ── HotSwan's own invalidation threw ──────────────────────────────────────────────────────

  @Test fun `the confirm body's invalidationError is parsed, not dropped`() {
    val c = parseRenderConfirmation(
      """{"generation":3,"settled":true,"recomposerIdle":true,"settleMs":120,"caughtCount":1,""" +
        """"firstErrorClass":"java.lang.IllegalStateException","firstErrorMessage":"boom",""" +
        """"invalidationError":"java.lang.IllegalStateException: boom"}""",
    )!!
    assertEquals("java.lang.IllegalStateException: boom", c.invalidationError)
    assertTrue("it must also read as THREW through the old fields", c.threw)
  }

  @Test fun `a runtime that does not report it leaves the field empty, changing nothing`() {
    val c = parseRenderConfirmation(
      """{"generation":3,"settled":true,"recomposerIdle":true,"settleMs":120,"caughtCount":0}""",
    )!!
    assertEquals("", c.invalidationError)
    // Likewise for the restart demand. A runtime without the field says nothing, and "said nothing" must read
    // as "no restart", never as one: this field fails the user's build.
    assertEquals("", c.restartReason)
    assertTrue("a clean reload stays clean", c.clean)
  }

  // ── the restart demand reaches the push that caused it ─────────────────────────────────────

  @Test fun `the restart demand is parsed off the confirm reply`() {
    val c = parseRenderConfirmation(
      """{"generation":3,"settled":true,"recomposerIdle":true,"settleMs":120,"caughtCount":1,""" +
        """"firstErrorClass":"java.lang.ArrayIndexOutOfBoundsException","firstErrorMessage":"length=-1",""" +
        """"restartReason":"HotSwan: the recompose after the last reload failed with X."}""",
    )!!
    assertEquals("HotSwan: the recompose after the last reload failed with X.", c.restartReason)
    assertTrue("it must also still read as THREW through the old fields", c.threw)
  }

  /**
   * The line the IDE acts on. `HotReloadService`'s `routeRestartRequired` matches this text to decide
   * whether to force-stop and relaunch the user's process, and `HotSwanService`'s `restartRequiredNotice`
   * raises its balloon off the same signal. The head and the `reason:` tail are frozen: they are shared
   * with the two other throw sites, and older IDE builds parse them identically.
   */
  @Test fun `the restart line keeps the frozen head and tail every consumer already parses`() {
    val line = restartRequiredFromConfirm("HotSwan: the node tree was left half-applied.")
    assertTrue(
      "the IDE matches this head verbatim: $line",
      line.startsWith("hotReload: server replied RESTART_REQUIRED — relaunch the app ("),
    )
    assertTrue("the reason must be delimited the same way: $line", line.contains("). reason: "))
    assertTrue("…and carried verbatim: $line", line.endsWith("HotSwan: the node tree was left half-applied."))
    assertFalse("a newline would truncate the IDE-side capture: $line", line.contains('\n'))
  }

  @Test fun `the restart line does not blame a class change it knows nothing about`() {
    // The other sites assert "an incompatible class change was detected at build time". For a reload whose
    // change list threw while mutating the node tree that is a confident falsehood, and it sends the user to
    // look at their class hierarchy.
    val line = restartRequiredFromConfirm("HotSwan: …")
    assertFalse("must not invent a class change: $line", line.contains("incompatible class change"))
    assertFalse("must not invent a buildId mismatch: $line", line.contains("buildId"))
  }

  @Test fun `when OUR invalidation threw, the line blames HotSwan and not the user`() {
    val line = HotReloadMarkers.renderConfirmation(
      // The fields a runtime that cannot report `invalidationError` sends for this very failure: settled,
      // nothing caught by Compose, i.e. exactly the false green.
      settled = true,
      idle = true,
      settleMs = 240,
      caughtCount = 0,
      firstErrorClass = "",
      firstErrorMessage = "",
      invalidationError = "java.lang.IllegalStateException: no running Recomposers",
    )
    assertTrue("must be the NOT-rendered outcome: $line", line.startsWith("hotReload: not-rendered — "))
    assertTrue("it must name the throwable: $line", line.contains("no running Recomposers"))
    assertTrue("and say the edit is not live: $line", line.contains("did NOT"))
    // What makes this different from the generic threw branch: the fault is HotSwan's, and telling a user
    // their composition threw when it did not sends them to debug their own code.
    assertTrue("must attribute the fault correctly: $line", line.contains("HOTSWAN"))
    assertFalse("must not blame the app's composition: $line", line.contains("the app's composition THREW"))
  }

  @Test fun `our own failure is reported even when the settle itself could not complete`() {
    // The worst sub-case: the invalidation threw and that stopped the settle from reading the error list.
    // Gating the report behind `settled` would re-open the hole exactly there.
    val line = HotReloadMarkers.renderConfirmation(
      settled = false,
      idle = false,
      settleMs = -1,
      caughtCount = -1,
      firstErrorClass = "",
      firstErrorMessage = "",
      invalidationError = "java.lang.IllegalStateException: boom",
    )
    assertTrue("must not degrade to UNKNOWN when we KNOW: $line", line.startsWith("hotReload: not-rendered — "))
  }

  @Test fun `the three shapes without an invalidation error keep their exact text`() {
    // Pins the literal text rather than comparing with `invalidationError = ""`, which is the default and so
    // could never fail. The one deliberate wording choice, `throwable(s)` rather than `error(s)`, keeps the
    // line clear of the IDE's `\berror\b` false red.
    assertEquals(
      "hotReload: rendered — the app re-composed and its composition settled in 232ms " +
        "with 0 caught throwable(s)",
      HotReloadMarkers.renderConfirmation(true, true, 232, 0, "", ""),
    )
    assertEquals(
      "hotReload: rendered — the app re-composed and its composition ran (it had not gone quiescent " +
        "when the app stopped waiting) in 2520ms with 0 caught throwable(s)",
      HotReloadMarkers.renderConfirmation(true, false, 2520, 0, "", ""),
    )
    assertEquals(
      "hotReload: render-unconfirmed — the app did not report what its composition did with this " +
        "reload (an older HotSwan runtime, a backgrounded or frozen app, or a newer reload overtook " +
        "this one), so whether your edit reached the screen is UNKNOWN",
      HotReloadMarkers.renderConfirmation(false, false, -1, -1, "", ""),
    )
    assertEquals(
      "hotReload: not-rendered — the class(es) were applied but the app's composition THREW while " +
        "re-composing them: java.lang.ClassCastException — Fn1. Your edit did NOT reach the screen; " +
        "the app is showing the pre-reload UI (or a blank one). " +
        "Check `adb logcat -s ComposeInternal:E`.",
      HotReloadMarkers.renderConfirmation(true, true, 300, 1, "java.lang.ClassCastException", "Fn1"),
    )
  }

  @Test fun `when Compose ALSO caught something, our line reports both and drops the false ordering`() {
    // `buildReloadConfirm` prioritises Compose's account into `firstError*` when it has one, and
    // `caughtCount` is then ours + theirs. Asserting "before the composition could re-run them" in that state
    // would be false (it did run), and the more specific account must not be dropped.
    val both = HotReloadMarkers.renderConfirmation(
      settled = true,
      idle = true,
      settleMs = 300,
      caughtCount = 2,
      firstErrorClass = "java.lang.ClassCastException",
      firstErrorMessage = "Fn1 cannot be cast",
      invalidationError = "java.lang.IllegalStateException: no running Recomposers",
    )
    assertTrue(both.startsWith("hotReload: not-rendered — "))
    assertTrue("ours must be named: $both", both.contains("no running Recomposers"))
    assertTrue("…and Compose's too: $both", both.contains("java.lang.ClassCastException"))
    assertTrue(both.contains("Fn1 cannot be cast"))
    assertFalse(
      "must not claim the composition never ran when it demonstrably did: $both",
      both.contains("before the composition could re-run"),
    )
    // ...while the ours-only shape keeps the ordering claim, which is true there.
    val oursOnly = HotReloadMarkers.renderConfirmation(
      settled = true,
      idle = true,
      settleMs = 300,
      caughtCount = 1,
      firstErrorClass = "",
      firstErrorMessage = "",
      invalidationError = "java.lang.IllegalStateException: boom",
    )
    assertTrue(oursOnly.contains("before the composition could re-run"))
  }

  @Test fun `a confirmation about a DIFFERENT generation is unproven, never this push's verdict`() {
    // The device answers about the newest settle whose generation is `>=` the ask, so a newer push's settle
    // legitimately answers an older one. The echoed generation prevents misattribution; the rule the call
    // site applies:
    val asked = 7L
    val answeredAboutSomethingElse = parseRenderConfirmation(
      """{"generation":9,"settled":true,"recomposerIdle":true,"settleMs":100,"caughtCount":0}""",
    )!!
    assertNull(
      "a verdict about generation 9 may not be reported as generation 7's",
      answeredAboutSomethingElse.takeIf { it.generation == asked },
    )
    val answeredAboutOurs = parseRenderConfirmation(
      """{"generation":7,"settled":true,"recomposerIdle":true,"settleMs":100,"caughtCount":0}""",
    )!!
    assertNotNull(
      "…and the matching one is still accepted, or the whole feature would go dark",
      answeredAboutOurs.takeIf { it.generation == asked },
    )
    // And the line a dropped confirmation produces must be the headless unproven shape.
    val line = HotReloadMarkers.renderConfirmation(
      settled = false,
      idle = false,
      settleMs = -1,
      caughtCount = -1,
      firstErrorClass = "",
      firstErrorMessage = "",
    )
    assertTrue(line.startsWith("hotReload: render-unconfirmed — "))
  }

  @Test fun `an unknown settleMs is not rendered as a duration`() {
    // `-1` is the protocol's "unknown" (Messages.kt sanctions it explicitly), so a `settled:true,
    // caughtCount:0` reply with an unparseable settleMs must not print `… settled in -1ms with 0 caught …`.
    val line = HotReloadMarkers.renderConfirmation(true, true, -1, 0, "", "")
    assertFalse("must not print a negative duration: $line", line.contains("-1ms"))
    assertTrue("…and must still be the rendered outcome: $line", line.startsWith("hotReload: rendered — "))
  }

  @Test fun `a cap-ended drain still confirms, but drops the quiescence claim`() {
    val capped = HotReloadMarkers.renderConfirmation(true, idle = false, settleMs = 2520, caughtCount = 0, firstErrorClass = "", firstErrorMessage = "")
    assertTrue(capped.startsWith("hotReload: rendered — "))
    assertTrue("it must say it had not gone quiescent: $capped", capped.contains("not gone quiescent"))
    val idle = HotReloadMarkers.renderConfirmation(true, idle = true, settleMs = 240, caughtCount = 0, firstErrorClass = "", firstErrorMessage = "")
    assertFalse(idle.contains("not gone quiescent"))
  }

  @Test fun `a composition that THREW is named, and says the edit is NOT on screen`() {
    val line = HotReloadMarkers.renderConfirmation(
      settled = true,
      idle = true,
      settleMs = 300,
      caughtCount = 1,
      firstErrorClass = "java.lang.IllegalStateException",
      firstErrorMessage = "HOTSWAN-THROW",
    )
    assertTrue(line.startsWith("hotReload: not-rendered — "))
    assertTrue(line.contains("java.lang.IllegalStateException"))
    assertTrue(line.contains("HOTSWAN-THROW"))
    assertTrue("the user must be told the edit did NOT land: $line", line.contains("did NOT reach the screen"))
    // Compose prints the full stack under this tag; point the user at it.
    assertTrue(line.contains("ComposeInternal"))
  }

  @Test fun `more than one caught error is counted, not hidden`() {
    val line = HotReloadMarkers.renderConfirmation(true, true, 300, 3, "java.lang.NullPointerException", "")
    assertTrue("$line", line.contains("(and 2 more)"))
    // A blank message must not leave a dangling separator.
    assertFalse(line.contains("—  "))
  }

  @Test fun `every unproven shape produces a HEADLESS line that no IDE regex can match`() {
    val unproven = listOf(
      // the device never answered
      HotReloadMarkers.renderConfirmation(false, false, -1, -1, "", ""),
      // it answered, but its error list was never read (a newer reload overtook this one)
      HotReloadMarkers.renderConfirmation(true, true, 240, -1, "", ""),
      // it answered "unsettled" with a stale count still in the field
      HotReloadMarkers.renderConfirmation(false, true, 240, 4, "java.lang.Error", "x"),
    )
    for (line in unproven) {
      assertTrue("must be the unconfirmed shape: $line", line.startsWith("hotReload: render-unconfirmed — "))
      assertTrue("it must say UNKNOWN rather than guess: $line", line.contains("UNKNOWN"))
      // These are the four heads `HotReloadService.parseReloadSignals` anchors on. Matching any of them would
      // let a device that could not answer change the reload's outcome (the false red).
      for (head in listOf(
        "hotReload: applied",
        "hotReload: nothing-applied",
        "hotReload: partial",
        "hotReload: no-classes",
        "hotReload: not-rendered",
        "hotReload: withheld",
      )) {
        assertFalse("an unproven confirmation must not match `$head`: $line", line.contains(head))
      }
    }
  }

  @Test fun `no shape of the confirmation perturbs the applied-count regex`() {
    // The IDE's success parse is `hotReload: applied[^\n]*?reloadedCount=(\d+)` over the whole combined
    // stdout, so a new `hotReload: …` line must never contribute a match, or a multi-leg reload's class count
    // silently changes meaning.
    val shapes = listOf(
      HotReloadMarkers.renderConfirmation(true, true, 232, 0, "", ""),
      HotReloadMarkers.renderConfirmation(true, false, 2520, 0, "", ""),
      HotReloadMarkers.renderConfirmation(true, true, 300, 1, "java.lang.IllegalStateException", "reloadedCount=99"),
      HotReloadMarkers.renderConfirmation(false, false, -1, -1, "", ""),
    )
    for (line in shapes) {
      assertNull(
        "must not register as an applied marker: $line",
        Regex("hotReload: applied[^\\n]*?reloadedCount=(\\d+)").find(line),
      )
    }
  }

  // ── the socket: the ask can never harm the push ───────────────────────────────────────────

  /** A one-shot fake server that replies with [reply] bytes to whatever it is sent. */
  private fun fakeServer(reply: (ByteArray) -> ByteArray?): Pair<Int, ServerSocket> {
    val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val ready = CountDownLatch(1)
    Thread {
      ready.countDown()
      runCatching {
        server.accept().use { s ->
          val input = DataInputStream(s.getInputStream())
          val type = input.readByte()
          val size = input.readInt()
          val body = ByteArray(size).also { input.readFully(it) }
          reply(byteArrayOf(type) + body)?.let {
            s.getOutputStream().apply {
              write(it)
              flush()
            }
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }
    ready.await(2, TimeUnit.SECONDS)
    return server.localPort to server
  }

  private fun confirmFrame(json: String): ByteArray =
    buildFrameBytes(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, json.toByteArray(Charsets.UTF_8))

  @Test fun `a real round-trip carries the ask and returns the verdict`() {
    var asked: String? = null
    val (port, server) = fakeServer { req ->
      assertEquals("the pusher must send a 0x1B frame", FRAME_TYPE_RELOAD_CONFIRM_REQUEST, req[0])
      asked = String(req, 1, req.size - 1, Charsets.UTF_8)
      confirmFrame("""{"generation":11,"settled":true,"recomposerIdle":true,"settleMs":326,"caughtCount":0}""")
    }
    try {
      val c = confirmRender("127.0.0.1", port, generation = 11, waitMs = 500)
      assertNotNull(c)
      assertTrue(c!!.clean)
      assertEquals(326L, c.settleMs)
      assertTrue("the ask must name the generation: $asked", asked!!.contains("\"generation\":11"))
      assertTrue("and the budget it grants: $asked", asked!!.contains("\"waitMs\":500"))
    } finally {
      server.close()
    }
  }

  @Test fun `an old runtime answering an unknown frame type yields UNPROVEN, never a throw`() {
    // What a server without the confirm frame does with 0x1B: writes a `Failed` InterpreterReloadResponse
    // (frame 0x12) and closes. Nothing here may propagate: the push is already complete.
    val (port, server) = fakeServer {
      buildFrameBytes(0x12, """{"type":"failed","message":"unknown frame type 0x1b"}""".toByteArray())
    }
    try {
      assertNull(confirmRender("127.0.0.1", port, generation = 1, waitMs = 200))
    } finally {
      server.close()
    }
  }

  @Test fun `an app that closes without replying yields UNPROVEN, never a throw`() {
    val (port, server) = fakeServer { null }
    try {
      assertNull(confirmRender("127.0.0.1", port, generation = 1, waitMs = 200))
    } finally {
      server.close()
    }
  }

  @Test fun `nothing listening yields UNPROVEN, never a throw`() {
    val dead = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertNull(confirmRender("127.0.0.1", dead, generation = 1, waitMs = 200))
  }

  @Test fun `a truncated or oversized reply yields UNPROVEN, never a throw`() {
    val (port, server) = fakeServer {
      // A 0x1C frame that promises more bytes than it sends: the read must time out, not hang forever and not
      // blow up.
      byteArrayOf(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, 0, 0, 0, 120) + "{\"settled\":true".toByteArray()
    }
    try {
      assertNull(confirmRender("127.0.0.1", port, generation = 1, waitMs = 200))
    } finally {
      server.close()
    }
  }

  @Test fun `the wait budget is bounded — a silent app cannot pin the push`() {
    // The app accepted the connection and then went away. The reload is already done and reported; this must
    // add its own small budget and no more.
    val (port, server) = fakeServer {
      Thread.sleep(30_000)
      null
    }
    try {
      val t0 = System.nanoTime()
      assertNull(confirmRender("127.0.0.1", port, generation = 1, waitMs = 300))
      val waitedMs = (System.nanoTime() - t0) / 1_000_000
      assertTrue("must not inherit the 60s reload timeout: ${waitedMs}ms", waitedMs < 10_000)
    } finally {
      server.close()
    }
  }

  @Test fun `the default budget covers the worst observed settle, not the drain arithmetic`() {
    // `MAX_DRAIN_POLLS × DRAIN_POLL_MS` looks like the device's settle ceiling but is a floor: each poll is a
    // `postDelayed(120)` on the main thread, which is also running the recompose. A push whose composition
    // threw can settle near 3.8 s, and that is exactly the case the feature exists for.
    assertTrue(
      "must cover a 3780ms pathological settle with margin",
      RENDER_CONFIRM_WAIT_MS >= 6_000,
    )
    // ...and must stay far under the reload socket's own read timeout, so the confirmation can never be
    // mistaken for the reload hanging.
    assertTrue("must stay far under the 60s reload read timeout", RENDER_CONFIRM_WAIT_MS <= 20_000)
  }

  @Test fun `the frame builder writes type-then-big-endian-size with no outer prefix`() {
    // Framing comes from a pure builder so it can be tested: an extra length prefix would be parsed by the
    // server as frame type 0x00, which then blocks until its idle timeout.
    val f = buildFrameBytes(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, ByteArray(300) { 7 })
    assertEquals(FRAME_TYPE_RELOAD_CONFIRM_REQUEST, f[0])
    assertEquals(0, f[1].toInt())
    assertEquals(0, f[2].toInt())
    assertEquals(1, f[3].toInt()) // 300 ushr 8 == 1
    assertEquals(44, f[4].toInt()) // 300 and 0xFF == 44
    assertEquals(305, f.size)
    assertEquals(7, f[5].toInt())
  }

  // ── the endpoint: the confirmation must be asked on the port the push was sent to ─────────────

  /**
   * The render confirmation must be asked on the port the push was sent to. On Android the host end of the
   * `adb forward` ([androidLocalForwardPort], 8640+) differs from the device port, so the confirm has to go
   * through [hostPortFor] like every other connect. `confirmRender` never throws, so a wrong-port confirm
   * collapses silently to `render-unconfirmed` and makes the `not-rendered` verdict unreachable.
   *
   * Pinned by observing the device end rather than the log: the fake app records whether a
   * [FRAME_TYPE_RELOAD_CONFIRM_REQUEST] (`0x1F`; `0x1B` is the iOS op-stream request) ever arrived. A
   * wrong-port confirm is silent by construction, so only the app can say whether it was asked.
   */
  private class ConfirmingApp(bindPort: Int) : AutoCloseable {
    val socket = ServerSocket(bindPort, 50, InetAddress.getLoopbackAddress())

    @Volatile var sawConfirmRequest = false
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val s = socket.accept()
          val input = DataInputStream(s.getInputStream())
          val type = input.readByte()
          val size = input.readInt()
          input.readFully(ByteArray(size))
          when (type) {
            FRAME_TYPE_RELOAD_CONFIRM_REQUEST -> {
              sawConfirmRequest = true
              s.getOutputStream().apply {
                write(
                  buildFrameBytes(
                    FRAME_TYPE_RELOAD_CONFIRM_RESPONSE,
                    """{"generation":7,"settled":true,"recomposerIdle":true,"settleMs":12,"caughtCount":0}"""
                      .toByteArray(Charsets.UTF_8),
                  ),
                )
                flush()
              }
            }
            // The reload itself: answer `ok` and name a generation, which is what makes the pusher ask.
            else -> s.getOutputStream().apply {
              write(
                buildFrameBytes(
                  0x12,
                  """{"type":"ok","reloadedCount":1,"appliedCount":1,"reloadGeneration":7}"""
                    .toByteArray(Charsets.UTF_8),
                ),
              )
              flush()
            }
          }
          s.close()
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    override fun close() {
      runCatching { socket.close() }
      thread.interrupt()
    }
  }

  @get:Rule val tmp = TemporaryFolder()

  @Test(timeout = 60_000)
  fun `the render confirmation is asked on the FORWARDED host port, not the device port`() {
    // Bind the fake app inside the Android forward band and derive the device port that maps onto it, so
    // `hostPortFor(useAdb = true, isLoopback = true, devicePort)` is exactly where it is listening. Nothing
    // else may hold this band: it is the range `ANDROID_LOCAL_FORWARD_BASE` reserves.
    val app = (0 until HOTSWAN_PORT_SCAN_RANGE)
      .firstNotNullOfOrNull { runCatching { ConfirmingApp(ANDROID_LOCAL_FORWARD_BASE + it) }.getOrNull() }
      ?: error("no free port in the reserved android forward band ${ANDROID_LOCAL_FORWARD_BASE}+")
    app.use {
      val devicePort = HOTSWAN_PORT_SCAN_START + (app.socket.localPort - ANDROID_LOCAL_FORWARD_BASE)
      assertEquals(
        "the harness must model the real android mapping",
        app.socket.localPort,
        hostPortFor(useAdb = true, isLoopback = true, devicePort = devicePort),
      )
      val classDir = tmp.newFolder("interp", "debug")
      File(classDir, "com/example/ProbeKt.class").apply {
        parentFile.mkdirs()
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/ProbeKt", null, "java/lang/Object", null)
        cw.visitSource("Probe.kt", null)
        cw.visitEnd()
        writeBytes(cw.toByteArray())
      }
      val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
      val task = project.tasks.register("hotReloadConfirmProbe", HotReloadTask::class.java).get()
      task.classDirs.from(classDir)
      task.host.set("127.0.0.1")
      task.port.set(devicePort)
      // The Android leg: the only shape in which host port and device port differ.
      task.useAdbForwarding.set(true)
      task.buildId.set("test-build")
      task.compilerPluginVersion.set("test")
      task.readTimeoutMs.set(10_000)
      task.expectedApplicationIds.set(emptySet<String>())
      // Pre-arm the daemon-scoped forward memo, the state of every push after the first in a session. Without
      // it the task spawns a real `adb forward`, which this test does not need.
      task.sessionCache.get().markForwarded(System.getenv("ANDROID_SERIAL").orEmpty(), devicePort)

      task.push()

      assertTrue(
        "the confirmation must reach the app: dialling the DEVICE port instead of the forward leaves " +
          "`not-rendered` unreachable on android, and the failure is silent (`runCatching` ⇒ null ⇒ " +
          "`render-unconfirmed`)",
        app.sawConfirmRequest,
      )
    }
  }
}
