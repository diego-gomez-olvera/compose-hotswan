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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** A `0x1E` payload from a device with nothing to report, byte-identical to the KN encoder's output. */
internal const val CLEAN_HEALTH_JSON: String = """{"containedCount":0,"reloadGeneration":3}"""

/**
 * Build a `[0x1E][size:4 BE][json]` response frame exactly as the KN `IosReloadHealthHandler.encodeResponse`
 * does. Hand-rolled here rather than reused from `:protocol` (which has no encoder for this pair) so the
 * byte layout the host decodes is pinned against an independent writer.
 */
internal fun healthResponseFrame(json: String): ByteArray {
  val payload = json.toByteArray(Charsets.UTF_8)
  return byteArrayOf(
    Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE,
    (payload.size ushr 24).toByte(),
    (payload.size ushr 16).toByte(),
    (payload.size ushr 8).toByte(),
    payload.size.toByte(),
  ) + payload
}

/**
 * A `0x14` stats payload from an app that has never been instant-reloaded: the state every freshly
 * launched (and every freshly warm-restarted) app is in, in the KN `IosAgentDrivingHandler.buildStatsJson`
 * shape. The `reloadGeneration: 1` next to `installedStreams: 0` is not a typo: the warm-restart root
 * restore bumps the generation too, which is exactly why the installed-block decision keys on the
 * install counters and never on the generation.
 */
internal const val EMPTY_STATS_JSON: String =
  """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":1,""" +
    """"installedStreams":0,"installedKeys":0,"installedTopN":[],"containedCount":0}"""

/**
 * Build a `[0x14][size:4 BE][json]` stats response, hand-rolled like [healthResponseFrame] so the byte
 * layout the host decodes is pinned against an independent writer.
 *
 * Every fake device in this module answers this frame, because the shipped runtime does: its socket server
 * dispatches `0x13` from an atomic ledger on the accept worker. A fake that refuses it models a device that
 * does not exist, and would make the push path's first-save installed-block read look like a wire failure.
 */
internal fun statsResponseFrame(json: String = EMPTY_STATS_JSON): ByteArray {
  val payload = json.toByteArray(Charsets.UTF_8)
  return byteArrayOf(
    Protocol.FRAME_TYPE_STATS_RESPONSE,
    (payload.size ushr 24).toByte(),
    (payload.size ushr 16).toByte(),
    (payload.size ushr 8).toByte(),
    payload.size.toByte(),
  ) + payload
}

/**
 * The device's reload-health ledger, polled after a push.
 *
 * The device records two things that happen after it has already answered `Ok`: a state-safety revert (the
 * post-settle slot-shape gate discards an install the socket accepted) and a contained reload-attributed
 * crash. Both live in `IosReloadHealthRecorder`, answered over the `0x1D`/`0x1E` frame pair; without
 * reading it, a push the device threw away one frame later would still print `hotswan-ios: reloaded ...
 * instantly`. The contract:
 *  - a revert stamped at/after this push gives [OpStreamPushResult.Failed], whose reason carries
 *    [IOS_DEVICE_REVERT_MARKER] so it flows through the same `FastDecision.COPY -> Failed` arm as a latched
 *    revert (the full reload, which is the remedy) under the head that does not misattribute it;
 *  - a containment stamped at/after this push still gives [OpStreamPushResult.Applied] (the reload is live)
 *    plus a `hotswan-ios: note` diagnostic;
 *  - a revert/containment stamped before this push, a count with no stamp, an older runtime that does not
 *    answer `0x1D`, and an unreachable device all leave the push result unchanged.
 */
class IosReloadHealthPollTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 1. the payload reader
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test fun `parses the full payload the KN encoder emits, including the revert trio`() {
    // Exactly the shape `IosReloadHealthHandler.buildHealthJson` writes once a revert has happened.
    val json = """{"containedCount":1,"lastContainedAt":1754000000000,"lastContainedKey":"IllegalState",""" +
      """"reloadGeneration":4,"revertedCount":2,"lastRevertedAt":1754000009999,""" +
      """"lastRevertedKey":"funKey=27181 own-slot #4 diverges","imageId":"0x7f8e04@App.debug.dylib"}"""
    val health = parseIosReloadHealth(json) ?: error("the KN encoder's own payload must parse")
    assertEquals(1L, health.containedCount)
    assertEquals(1754000000000L, health.lastContainedAtUnixMs)
    assertEquals("IllegalState", health.lastContainedKey)
    assertEquals(4L, health.reloadGeneration)
    assertEquals(2L, health.revertedCount)
    assertEquals(1754000009999L, health.lastRevertedAtUnixMs)
    assertEquals("funKey=27181 own-slot #4 diverges", health.lastRevertedKey)
    assertEquals("0x7f8e04@App.debug.dylib", health.imageId)
  }

  @Test fun `a clean device omits the optional fields and reads as all-zero, never as unknown`() {
    // The KN encoder omits `revertedCount` and both `last*` stamps until the thing they describe happens.
    // Reading an omitted count as "unknown" (or failing the parse) would make every clean push undecidable.
    val health = parseIosReloadHealth(CLEAN_HEALTH_JSON)!!
    assertEquals(0L, health.containedCount)
    assertEquals(0L, health.revertedCount)
    assertNull(health.lastRevertedAtUnixMs)
    assertNull(health.imageId)
    assertEquals(3L, health.reloadGeneration)
  }

  @Test fun `an unknown field is ignored and a non-health payload is refused`() {
    // Tolerance in both directions: a newer device may add fields (ignored), while a payload with no
    // `containedCount` is not a health reply at all and must not be read as a clean device.
    assertEquals(2L, parseIosReloadHealth("""{"containedCount":2,"somethingNew":"x"}""")!!.containedCount)
    assertNull(parseIosReloadHealth("""{"reloadGeneration":3}"""))
    assertNull(parseIosReloadHealth("not json"))
    assertNull(parseIosReloadHealth("[1,2,3]"))
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 2. the verdict: attribution by timestamp
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * Without the ledger read this push would be a plain
   * [OpStreamPushResult.Applied] and the reload reports `reloaded … instantly` over a screen still running
   * the compiled body. `iosHealthVerdict` must call it a revert.
   */
  @Test fun `a revert stamped during this push is a Reverted verdict carrying the revert marker`() {
    val sentAt = 1_000L
    val verdict = iosHealthVerdict(
      IosReloadHealth(
        revertedCount = 1,
        lastRevertedAtUnixMs = 1_050L,
        lastRevertedKey = "funKey=27181 own-slot #4 diverges",
      ),
      pushSentAtUnixMs = sentAt,
    )
    val reverted = verdict as IosHealthVerdict.Reverted
    assertTrue(
      "the reason must carry the device's revert phrase so `isLatchedDeviceRevert` routes it to the " +
        "REVERTED head instead of `instant reload rejected` — the two halves are in lockstep by this " +
        "substring alone. Got: ${reverted.reason}",
      isLatchedDeviceRevert(reverted.reason),
    )
    assertTrue("it must name the discarded key", reverted.reason.contains("funKey=27181"))
    assertTrue("it must say the edit is not live", reverted.reason.contains("NOT on screen"))
  }

  @Test fun `a revert stamped BEFORE this push is Clean — never blame this push for an older one`() {
    // The counters are cumulative for the life of the app, so "revertedCount > 0" alone would jam the fast
    // path forever after one revert; and the previous push's revert already surfaces through the device's
    // own latch. Attributing it here would send the user to relink for an edit that did apply.
    assertEquals(
      IosHealthVerdict.Clean,
      iosHealthVerdict(
        IosReloadHealth(revertedCount = 4, lastRevertedAtUnixMs = 999L, lastRevertedKey = "old"),
        pushSentAtUnixMs = 1_000L,
      ),
    )
  }

  @Test fun `a containment reports the loop-guard pressure, and shouts only near the limit`() {
    // `containedCount` is cumulative for the life of the process, so it says nothing about how close the
    // backstop is to letting the next throw kill the app. That figure (the per-epoch count against the
    // loop-guard budget) has to travel on the ledger, or it stays in the device log.
    val now = 2_000L
    fun contained(n: Long, budget: Long) = iosHealthVerdict(
      IosReloadHealth(
        containedCount = 9,
        lastContainedAtUnixMs = now,
        lastContainedKey = "Boom",
        containsThisEpoch = n,
        containBudget = budget,
      ),
      pushSentAtUnixMs = 1_000L,
    ) as IosHealthVerdict.Contained

    // Early in an epoch: reported, but not alarming. A lone containment is the developer's own exception
    // on a live path, and a relaunch fixes nothing, which is why Contained does not downgrade the push.
    val calm = contained(3, 32).note
    assertTrue("it must carry the pressure. Got: $calm", calm.contains("3 of 32 contained since this reload"))
    assertFalse("…and must not cry abort at 3 of 32. Got: $calm", calm.contains("ABORTS"))

    // At or past half the budget the next throws are close to exhausting the guard, and past it the
    // backstop stops masking and the process dies, with no server left to report that it did.
    val loud = contained(16, 32).note
    assertTrue("at half the budget it must name the abort. Got: $loud", loud.contains("ABORTS"))
    assertTrue("…and the remedy that resets the epoch. Got: $loud", loud.contains("relaunch"))

    // An older runtime sends neither field, and must read exactly as a payload without them.
    val legacy = iosHealthVerdict(
      IosReloadHealth(containedCount = 1, lastContainedAtUnixMs = now, lastContainedKey = "Boom"),
      pushSentAtUnixMs = 1_000L,
    ) as IosHealthVerdict.Contained
    assertTrue("no fields, no suffix. Got: ${legacy.note}", !legacy.note.contains("contained since this reload"))
  }

  @Test fun `the parser reads the epoch pressure, and defaults it to zero`() {
    val withPressure = parseIosReloadHealth(
      """{"containedCount":4,"reloadGeneration":2,"containsThisEpoch":4,"containBudget":32}""",
    )
    assertEquals(4L, withPressure?.containsThisEpoch)
    assertEquals(32L, withPressure?.containBudget)
    // The device omits both whenever the epoch has contained nothing, so the clean payload is unchanged.
    val clean = parseIosReloadHealth("""{"containedCount":0,"reloadGeneration":0}""")
    assertEquals(0L, clean?.containsThisEpoch)
    assertEquals(0L, clean?.containBudget)
  }

  @Test fun `three quiet outcomes, and they are not the same fact`() {
    // A count with no stamp must not read as `Clean`: the device is reporting reverts it could not place
    // in time, and grading that "all is well" is how a real revert reads as all-clear. Three states, all
    // with the same outcome (attribution that cannot be made must never become a failure), each saying
    // something different about the world.

    // (1) the device never answered.
    val unheard = iosHealthVerdict(null, pushSentAtUnixMs = 1_000L)
    assertTrue("a null ledger must be Silent: got $unheard", unheard is IosHealthVerdict.Silent)
    assertTrue(
      "and it must say why, so the host can report a dark channel",
      (unheard as IosHealthVerdict.Silent).why.contains("did not answer"),
    )

    // (2) the device answered, its counters are zero: the only genuinely clean state.
    assertEquals(
      IosHealthVerdict.Clean,
      iosHealthVerdict(IosReloadHealth(containedCount = 0, revertedCount = 0), pushSentAtUnixMs = 1_000L),
    )

    // (3) the device answered with events it could not stamp. `lastRevertedAt` is optional in
    // `parseIosReloadHealth`, so this is reachable on any runtime older than the stamped ledger.
    val vague = iosHealthVerdict(
      IosReloadHealth(revertedCount = 1, containedCount = 1),
      pushSentAtUnixMs = 1_000L,
    )
    assertTrue(
      "a count with NO stamp cannot be placed either way, so it is not Clean: got $vague",
      vague is IosHealthVerdict.Inconclusive,
    )
    assertTrue(
      "…and it must name what it could not place. Got: ${(vague as IosHealthVerdict.Inconclusive).why}",
      vague.why.contains("1 revert(s)") && vague.why.contains("no timestamp"),
    )

    // (4) an older stamp is different again, and stays Clean: that event provably belongs to an earlier
    // push, so this one really is clear. Attributing it here would send the user to relink for an edit
    // that already applied.
    assertEquals(
      IosHealthVerdict.Clean,
      iosHealthVerdict(
        IosReloadHealth(revertedCount = 4, lastRevertedAtUnixMs = 999L, lastRevertedKey = "old"),
        pushSentAtUnixMs = 1_000L,
      ),
    )

    assertNotEquals(
      "Silent, Clean and Inconclusive must not collapse — that collapse is the defect",
      IosHealthVerdict.Clean as IosHealthVerdict,
      vague as IosHealthVerdict,
    )
  }

  @Test fun `a containment during this push is reported but does NOT downgrade the push`() {
    // Asymmetry on purpose: a revert means the install was thrown away (relinking applies it), a
    // containment means the install is live and its body threw (relinking would not change that).
    val verdict = iosHealthVerdict(
      IosReloadHealth(containedCount = 1, lastContainedAtUnixMs = 1_200L, lastContainedKey = "IllegalState"),
      pushSentAtUnixMs = 1_000L,
    )
    val contained = verdict as IosHealthVerdict.Contained
    assertTrue(contained.note.contains("IllegalState"))
    assertTrue("it must not claim the reload failed", contained.note.contains("reload IS live"))
    assertTrue(
      "a containment must never carry the revert phrase — that would print the REVERTED head for a live " +
        "reload. Got: ${contained.note}",
      !isLatchedDeviceRevert(contained.note),
    )
  }

  @Test fun `a revert wins over a containment recorded in the same window`() {
    // Both can be stamped inside one push (the gate reverts, the backstop contains). The revert is the
    // stronger fact (it says the code on screen is not the user's edit), so it must decide the outcome.
    val verdict = iosHealthVerdict(
      IosReloadHealth(
        containedCount = 1,
        lastContainedAtUnixMs = 1_100L,
        revertedCount = 1,
        lastRevertedAtUnixMs = 1_100L,
      ),
      pushSentAtUnixMs = 1_000L,
    )
    assertTrue("got $verdict", verdict is IosHealthVerdict.Reverted)
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 3. the wire: a real `0x1D` round trip
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 15_000)
  fun `pollIosReloadHealth speaks the 0x1D-0x1E frame pair over a real socket`() {
    FakeHealthServer(healthResponseFrame("""{"containedCount":7,"reloadGeneration":2}""")).use { server ->
      server.start()
      val health = pollIosReloadHealth(server.port, settleMs = 0)
      assertEquals(7L, health?.containedCount)
      assertEquals(
        "the request must be the no-payload 0x1D control frame the KN handler expects",
        byteArrayOf(Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, 0, 0, 0, 0).toList(),
        server.request.take(5),
      )
    }
  }

  @Test(timeout = 15_000)
  fun `a runtime that answers something else, or nothing at all, is unavailable and never an error`() {
    // An older KN runtime answers the 0x1D with a `0x1C` op-stream Failed (its default arm); a dead port
    // answers nothing. Both must be null: a diagnostic may never fail a reload that already succeeded.
    FakeHealthServer(Protocol.encodeOpStreamReloadResponse(Messages.OpStreamReloadResponse.Failed("?")))
      .use { server ->
        server.start()
        assertNull(pollIosReloadHealth(server.port, settleMs = 0))
      }
    val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertNull(pollIosReloadHealth(dead, settleMs = 0, connectTimeoutMs = 150, readTimeoutMs = 150))
  }

  /** A delta's ack is withheld until the device's own settle pass, so its route reads the ledger at once. */
  @Test(timeout = 15_000)
  fun `the delta route reads the ledger without the socket arm's sleep, and the switch puts the sleep back`() {
    fun timedDeltaPoll(): Pair<IosReloadHealth?, Long> =
      FakeHealthServer(healthResponseFrame("""{"containedCount":1}""")).use { server ->
        server.start()
        val t0 = System.nanoTime()
        pollIosDeltaReloadHealth(server.port) to (System.nanoTime() - t0) / 1_000_000
      }
    val (health, ms) = timedDeltaPoll()
    assertEquals("the read itself must still happen", 1L, health?.containedCount)
    assertTrue("the delta route slept $ms ms before its read", ms < IOS_HEALTH_SETTLE_MS / 2)
    try {
      System.setProperty("hotswan.test.iosDeltaHealthSettleMs", "$IOS_HEALTH_SETTLE_MS")
      val (restored, slept) = timedDeltaPoll()
      assertEquals(1L, restored?.containedCount)
      assertTrue(
        "the switch must restore the ${IOS_HEALTH_SETTLE_MS} ms sleep, took $slept ms",
        slept >= IOS_HEALTH_SETTLE_MS,
      )
    } finally {
      System.clearProperty("hotswan.test.iosDeltaHealthSettleMs")
    }
  }

  // ── a containment that lands after a save's read is reported by the next read ───────────────

  private val lateHealth = IosReloadHealth(
    containedCount = 1,
    lastContainedAtUnixMs = 1_000L,
    lastContainedKey = "IllegalStateException",
  )

  @Test fun `a containment older than this push that the last read had not seen is reported as an earlier reload's`() {
    val seen = IosLedgerSeen(launchStamp = 7L, containedCount = 0)
    val note = iosLateContainmentNote(seen, lateHealth, launchStamp = 7L, pushSentAtUnixMs = 2_000L)
    assertNotNull(note)
    assertTrue(note!!, note.contains("after an earlier reload of this app was reported"))
    assertTrue(note, note.contains("(IllegalStateException)"))
    assertTrue(note, note.contains("CONTAINED 1 crash(es)"))
    assertFalse(
      "the device may have reverted that reload since, so the note must not call it live",
      Regex("\\blive\\b", RegexOption.IGNORE_CASE).containsMatchIn(note),
    )
    assertTrue(
      iosLateContainmentNote(seen, lateHealth.copy(containedCount = 2), 7L, 2_000L)!!.contains("CONTAINED 2 crash(es)"),
    )
  }

  @Test fun `nothing is reported without a read of the same process to compare with, or without a new containment`() {
    val seen = IosLedgerSeen(launchStamp = 7L, containedCount = 0)
    assertNull("no earlier read", iosLateContainmentNote(null, lateHealth, 7L, 2_000L))
    assertNull("no answer now", iosLateContainmentNote(seen, null, 7L, 2_000L))
    assertNull("no launch stamp", iosLateContainmentNote(seen, lateHealth, 0L, 2_000L))
    assertNull("another process", iosLateContainmentNote(seen, lateHealth, 8L, 2_000L))
    assertNull("already seen", iosLateContainmentNote(seen.copy(containedCount = 1), lateHealth, 7L, 2_000L))
    assertNull(
      "stamped at or after this push: this push's own Contained verdict reports it",
      iosLateContainmentNote(seen, lateHealth, 7L, pushSentAtUnixMs = 1_000L),
    )
    assertNull(
      "a count with no stamp cannot be placed",
      iosLateContainmentNote(seen, lateHealth.copy(lastContainedAtUnixMs = null), 7L, 2_000L),
    )
  }

  @Test fun `each read is remembered per app process, so a containment is reported once and a relaunch starts over`() {
    resetHotReloadDaemonStateForTesting()
    try {
      val documents = tmp.newFolder("Documents-late")
      val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply {
        writeText("")
        setLastModified(1_790_000_000_000L)
      }
      assertNull(
        "the first read has nothing to compare with",
        takeIosLateContainmentNote(documents, IosReloadHealth(), 500L),
      )
      assertNotNull(
        "the next read sees the containment the first one missed",
        takeIosLateContainmentNote(documents, lateHealth, 2_000L),
      )
      assertNull("and only once", takeIosLateContainmentNote(documents, lateHealth, 3_000L))
      marker.setLastModified(1_790_000_100_000L)
      assertNull(
        "a relaunch is a new process: its first read only records",
        takeIosLateContainmentNote(documents, IosReloadHealth(), 4_000L),
      )
      assertNotNull(takeIosLateContainmentNote(documents, lateHealth.copy(lastContainedAtUnixMs = 4_500L), 5_000L))
    } finally {
      resetHotReloadDaemonStateForTesting()
    }
  }

  // ── a stopped composition: no recomposer running ─────────────────────────────────────────────

  @Test fun `the device's running-recomposer count is read, and absent means it did not say`() {
    assertEquals(0L, parseIosReloadHealth("""{"containedCount":1,"runningRecomposers":0}""")!!.runningRecomposers)
    assertNull(parseIosReloadHealth("""{"containedCount":1}""")!!.runningRecomposers)
  }

  @Test fun `a stopped composition is this push's doing when its crash is stamped after the push, else an earlier one`() {
    val stopped = IosReloadHealth(
      containedCount = 1,
      lastContainedAtUnixMs = 1_000L,
      lastContainedKey = "IllegalStateException",
      runningRecomposers = 0,
    )
    val earlier = iosCompositionStopped(stopped, pushSentAtUnixMs = 2_000L)!!
    assertFalse(earlier.byThisPush)
    assertTrue(earlier.message, earlier.message.contains("full reload restarts it"))
    assertTrue(earlier.message, earlier.message.contains("IllegalStateException"))
    val own = iosCompositionStopped(stopped, pushSentAtUnixMs = 500L)!!
    assertTrue(own.byThisPush)
    assertTrue(own.message, own.message.contains("Fix the throw"))
    assertNull("a recomposer runs", iosCompositionStopped(stopped.copy(runningRecomposers = 1), 2_000L))
    assertNull("the runtime does not say", iosCompositionStopped(stopped.copy(runningRecomposers = null), 2_000L))
    assertNull(iosCompositionStopped(null, 2_000L))
    assertFalse(
      "no containment at all still stops the push, with no cause to name",
      iosCompositionStopped(IosReloadHealth(runningRecomposers = 0), 2_000L)!!.byThisPush,
    )
  }

  @Test(timeout = 15_000)
  fun `the socket arm sends a push to a stopped composition to the full reload`() {
    val (result, _) = pushWithHealth(
      IosReloadHealth(
        containedCount = 1,
        lastContainedAtUnixMs = PUSH_AT - 5_000,
        lastContainedKey = "IllegalStateException",
        runningRecomposers = 0,
      ),
    )
    val failed = result as? OpStreamPushResult.Failed
    assertNotNull("got $result", failed)
    assertTrue(failed!!.reason, failed.reason.contains("composition has stopped"))
    val (own, notes) = pushWithHealth(
      IosReloadHealth(
        containedCount = 1,
        lastContainedAtUnixMs = PUSH_AT + 5,
        lastContainedKey = "IllegalStateException",
        runningRecomposers = 0,
      ),
    )
    assertTrue("its own throw: the push stands, got $own", own is OpStreamPushResult.Applied)
    // Carried to the outcome for the amber render check, not a neutral note.
    assertTrue("$own", (own as OpStreamPushResult.Applied).compositionStoppedNote!!.contains("Fix the throw"))
    assertFalse(notes.joinToString(), notes.any { it.contains("Fix the throw") })
  }

  @Test fun `both arms print the state notes and fold their own stop into the render caveat`() {
    val code = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
      .flatMap { dir ->
        listOf("src/main/kotlin", "interpreter-compiler-gradle/src/main/kotlin").asSequence()
          .map { File(dir, "$it/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt") }
      }
      .first { it.isFile }
      .readText()
    val delta = code.substringAfter("internal fun routeAndShipIosReloadDelta(").substringBefore("\ninternal fun ")
    val success = delta.indexOf("applied by the reload delta")
    val deltaNotes = listOf(
      "iosStateResetNote(read.health, shippedAtUnixMs)",
      "iosUnsaveableStateNote(read.health)",
      "iosUnadjudicatedNote(deltaRender)",
    )
    for (call in deltaNotes) {
      assertTrue("the delta arm prints $call after its success line", delta.indexOf(call) > success && success > 0)
    }
    val applied = code.substringAfter("FastDecision.APPLIED -> {").substringBefore("FastDecision.")
    assertTrue(applied.contains("listOfNotNull(push.compositionStoppedNote, renderOnlyCaveat)"))
    assertTrue(applied.contains("renderCaveat = renderCaveat,"))
    assertTrue("the socket arm prints it too", applied.contains("iosUnadjudicatedNote(push.renderConfirm)"))
  }

  @Test(timeout = 15_000)
  fun `a composition that had stopped before the save sends it to the full reload before anything is pushed`() {
    val documents = tmp.newFolder("Documents-stopped")
    // A port nothing listens on: reaching the push would not answer, so a Failed carrying the reason is the pre-check's.
    val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(dead.toString())
    val manifest = tmp.newFile().apply {
      writeText("""{"schemaVersion": 1, "count": 1, "composables": [{"funKey": 101, "valueParamCount": 0, "ops": [1, 2], "consts": []}]}""")
    }
    fun push(ledger: IosReloadHealth?) = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = manifest,
      buildId = "hotswanreload7",
      pluginVersion = "9.9.9-test",
      sessionLedger = { ledger },
      clock = { PUSH_AT },
    )
    val stopped = push(
      IosReloadHealth(
        containedCount = 1,
        lastContainedAtUnixMs = PUSH_AT - 1_000,
        lastContainedKey = "IllegalStateException",
        runningRecomposers = 0,
      ),
    )
    assertTrue("got $stopped", stopped is OpStreamPushResult.Failed)
    assertTrue((stopped as OpStreamPushResult.Failed).reason, stopped.reason.contains("composition has stopped"))
    val control = push(null)
    assertFalse(
      "a runtime that does not say is not a stopped composition: $control",
      control is OpStreamPushResult.Failed && control.reason.contains("composition has stopped"),
    )
  }

  @Test fun `the delta settle switch takes a bounded number of milliseconds and nothing else`() {
    try {
      for ((value, expected) in listOf(
        null to 0L,
        "200" to 200L,
        "0" to 0L,
        "-1" to 0L,
        "later" to 0L,
        "${IOS_DELTA_HEALTH_SETTLE_CAP_MS + 1}" to 0L,
      )) {
        if (value == null) {
          System.clearProperty("hotswan.test.iosDeltaHealthSettleMs")
        } else {
          System.setProperty("hotswan.test.iosDeltaHealthSettleMs", value)
        }
        assertEquals("for $value", expected, iosDeltaHealthSettleMs())
      }
    } finally {
      System.clearProperty("hotswan.test.iosDeltaHealthSettleMs")
    }
  }

  // ──────────────────────────────────────────────────────────────────────────────────────────────
  // 4. folded into the push outcome
  // ──────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * The wiring: without the ledger fold this setup would return `Applied`, reporting `reloaded ...
   * instantly (1 update(s))` while the device had already thrown the install away.
   */
  @Test(timeout = 15_000)
  fun `a push the device reverted comes back Failed and routes to the full reload`() {
    val result = pushWithHealth(
      IosReloadHealth(revertedCount = 1, lastRevertedAtUnixMs = PUSH_AT + 5, lastRevertedKey = "funKey=99"),
    )
    val failed = result.first as? OpStreamPushResult.Failed
      ?: error("expected Failed (⇒ the full reload), got ${result.first}")
    assertTrue(isLatchedDeviceRevert(failed.reason))
    assertEquals(
      "a Failed on the FULL task must route to the framework copy, which relinks and actually applies " +
        "the edit",
      FastDecision.COPY,
      fastPathDecision(failed, fastPathOnly = false),
    )
  }

  @Test(timeout = 15_000)
  fun `a contained crash keeps the push Applied and rides the diagnostic note head`() {
    val (result, notes) = pushWithHealth(
      IosReloadHealth(containedCount = 1, lastContainedAtUnixMs = PUSH_AT + 5, lastContainedKey = "Npe"),
    )
    assertTrue("the reload is live — it must stay Applied. Got: $result", result is OpStreamPushResult.Applied)
    assertEquals(1, notes.size)
    assertTrue(
      "the note must ride `hotswan-ios: note — `: the IDE streams that family and excludes it from " +
        "failure-reason picking, which is exactly right for a reload that succeeded. Got: ${notes.single()}",
      notes.single().startsWith(IOS_DIAGNOSTIC_NOTE_HEAD),
    )
    assertTrue(notes.single().contains("Npe"))
  }

  @Test(timeout = 15_000)
  fun `a clean ledger leaves the push byte-for-byte unchanged`() {
    val (result, notes) = pushWithHealth(IosReloadHealth(containedCount = 0, reloadGeneration = 9))
    assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = lastPort, pushedCount = 1), result)
    assertTrue("a clean ledger says nothing at all, got $notes", notes.isEmpty())
  }

  @Test(timeout = 15_000)
  fun `an older device that does not answer 0x1D leaves the push untouched`() {
    // The whole feature is additive: with `reloadHealth` yielding null (unreachable or pre-0x1D runtime)
    // the outcome must be the plain push result.
    val (result, notes) = pushWithHealth(health = null)
    assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = lastPort, pushedCount = 1), result)
    assertTrue(notes.isEmpty())
  }

  // ── the render confirm rides the same push, and never costs the revert path a socket ───────────

  @Test(timeout = 15_000)
  fun `the device's render confirm reaches the push result`() {
    // The confirm is a second round trip made after the ledger read, and its answer has to survive to the
    // caller or the reload line has nothing to report. Carried on `Applied` rather than reported inside
    // the helper, so `installedCount` (what the wire said) and the render verdict (what a later ask said)
    // stay two separate facts.
    val answer = IosRenderConfirm(
      generation = IOS_OPSTREAM_RENDER_GENERATION_BASE,
      settled = true,
      installedKeys = 1,
      gateArmedKeys = 1,
      gateConsumedKeys = 1,
    )
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      renderConfirm = { _, _ -> answer },
    )
    assertEquals(
      OpStreamPushResult.Applied(installedCount = 1, port = lastPort, pushedCount = 1, renderConfirm = answer),
      result,
    )
    assertEquals(true, iosRenderReachedScreen(iosRenderVerdict((result as OpStreamPushResult.Applied).renderConfirm)))
  }

  @Test(timeout = 15_000)
  fun `a reverted ledger becomes a Failed and spends no report socket`() {
    // The revert verdict already routes this save to the full reload; re-describing it over a second
    // socket would only add latency to the slow path. The settle ask comes before the ledger is known.
    val asked = mutableListOf<Long>()
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(
        containedCount = 0,
        reloadGeneration = 9,
        revertedCount = 1,
        lastRevertedAtUnixMs = PUSH_AT + 5,
        lastRevertedKey = "funKey=101 slot-shape",
      ),
      renderConfirm = { _, waitMs ->
        asked += waitMs
        null
      },
    )
    assertTrue("a device revert must still route to the full reload, was $result", result is OpStreamPushResult.Failed)
    assertEquals("the revert path asks only the settle, never the report", listOf(IOS_HEALTH_SETTLE_MS), asked)
  }

  // ── the settle is the render confirm, and the ledger is read the moment it says the gates are judged ──

  private fun judgedAnswer(armed: Int = 1, consumed: Int = armed, reverted: Int = 0) = IosRenderConfirm(
    generation = IOS_OPSTREAM_RENDER_GENERATION_BASE + 3,
    settled = true,
    installedKeys = armed,
    gateArmedKeys = armed,
    gateConsumedKeys = consumed,
    gateRevertedKeys = reverted,
  )

  @Test fun `the gates are judged only when an op-stream answer counts every armed gate consumed`() {
    assertTrue(iosGatesJudged(judgedAnswer()))
    assertTrue("more consumed than armed is still all of them", iosGatesJudged(judgedAnswer(armed = 2, consumed = 3)))
    assertFalse("no answer", iosGatesJudged(null))
    assertFalse("a gate still pending", iosGatesJudged(judgedAnswer(armed = 2, consumed = 1)))
    assertFalse("nothing armed: an ungated key re-runs on the next frame", iosGatesJudged(judgedAnswer(armed = 0)))
    assertFalse("no record", iosGatesJudged(judgedAnswer().copy(settled = false)))
    assertFalse(
      "an older runtime answering from the literal ledger",
      iosGatesJudged(judgedAnswer().copy(generation = IOS_OPSTREAM_RENDER_GENERATION_BASE - 1)),
    )
  }

  @Test(timeout = 15_000)
  fun `judged gates read the ledger at once, and the settle answer is the report`() {
    val asked = mutableListOf<Long>()
    val reads = mutableListOf<Long>()
    val answer = judgedAnswer()
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      renderConfirm = { _, waitMs ->
        asked += waitMs
        answer
      },
      ledgerReads = reads,
    )
    assertEquals("one ask, capped at the old sleep", listOf(IOS_HEALTH_SETTLE_MS), asked)
    assertEquals("no sleep before the ledger read", listOf(0L), reads)
    assertEquals(answer, (result as OpStreamPushResult.Applied).renderConfirm)
  }

  @Test(timeout = 15_000)
  fun `an answer that cannot judge the gates keeps the sleep and asks for the report`() {
    for ((case, first) in listOf("no answer" to null, "nothing armed" to judgedAnswer(armed = 0), "a gate pending" to judgedAnswer(armed = 2, consumed = 1))) {
      val asked = mutableListOf<Long>()
      val reads = mutableListOf<Long>()
      pushWithHealth(
        health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
        renderConfirm = { _, waitMs ->
          asked += waitMs
          if (asked.size == 1) first else judgedAnswer()
        },
        ledgerReads = reads,
      )
      assertEquals(case, listOf(IOS_HEALTH_SETTLE_MS, IOS_RENDER_CONFIRM_WAIT_MS), asked)
      assertEquals(case, 1, reads.size)
      assertTrue("$case: the rest of the sleep, got ${reads.single()}", reads.single() in 150L..IOS_HEALTH_SETTLE_MS)
    }
  }

  @Test(timeout = 15_000)
  fun `a revert the judged gates made is in the ledger read after them, and fails the push`() {
    val asked = mutableListOf<Long>()
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(
        containedCount = 0,
        reloadGeneration = 9,
        revertedCount = 1,
        lastRevertedAtUnixMs = PUSH_AT + 40,
        lastRevertedKey = "funKey=101 slot-shape",
      ),
      renderConfirm = { _, waitMs ->
        asked += waitMs
        judgedAnswer(reverted = 1)
      },
    )
    assertTrue("got $result", result is OpStreamPushResult.Failed)
    assertEquals(listOf(IOS_HEALTH_SETTLE_MS), asked)
  }

  @Test(timeout = 15_000)
  fun `the switch off sleeps before the ledger read and asks the report after it`() {
    val calls = mutableListOf<String>()
    pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      renderConfirm = { _, waitMs ->
        calls += "confirm $waitMs"
        judgedAnswer()
      },
      reloadHealthCall = { calls += "ledger $it" },
      settleByConfirm = false,
    )
    assertEquals(listOf("ledger $IOS_HEALTH_SETTLE_MS", "confirm $IOS_RENDER_CONFIRM_WAIT_MS"), calls)
  }

  @Test(timeout = 15_000)
  fun `late revert - a revert only the report saw fails the push, with the ledger's reason when a second read has it`() {
    val reverted = IosReloadHealth(
      containedCount = 0,
      reloadGeneration = 9,
      revertedCount = 1,
      lastRevertedAtUnixMs = PUSH_AT + 400,
      lastRevertedKey = "funKey=101 slot-shape",
    )
    val reads = mutableListOf<Long>()
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      laterHealth = reverted,
      renderConfirm = { _, waitMs -> if (waitMs == IOS_HEALTH_SETTLE_MS) null else judgedAnswer(reverted = 1) },
      ledgerReads = reads,
    )
    val failed = result as? OpStreamPushResult.Failed
    assertNotNull("a late revert must take the ledger's route, got $result", failed)
    assertTrue(failed!!.reason, failed.reason.contains("funKey=101 slot-shape"))
    assertEquals("the settle's read, then one more for the reason", 2, reads.size)
    assertEquals(0L, reads[1])
  }

  @Test(timeout = 15_000)
  fun `late revert - a revert only the report saw fails the push even when the ledger never says so`() {
    val (late, _) = pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      renderConfirm = { _, waitMs -> if (waitMs == IOS_HEALTH_SETTLE_MS) null else judgedAnswer(armed = 3, reverted = 2) },
    )
    assertEquals(OpStreamPushResult.Failed(iosReportedRevertReason(judgedAnswer(armed = 3, reverted = 2))), late)
    assertTrue(iosReportedRevertReason(judgedAnswer(armed = 3, reverted = 2)).contains("2 of the 3 update(s)"))
    // A judged settle answer that already says reverted, over a ledger that did not answer.
    val (judged, _) = pushWithHealth(health = null, renderConfirm = { _, _ -> judgedAnswer(reverted = 1) })
    assertTrue("got $judged", judged is OpStreamPushResult.Failed)
  }

  @Test(timeout = 15_000)
  fun `late revert - a report that is not a revert leaves the push applied`() {
    val notRerun = judgedAnswer(armed = 1, consumed = 0)
    val (result, _) = pushWithHealth(
      health = IosReloadHealth(containedCount = 0, reloadGeneration = 9),
      renderConfirm = { _, _ -> notRerun },
    )
    assertEquals(notRerun, (result as OpStreamPushResult.Applied).renderConfirm)
  }

  @Test fun `the settle-by-confirm switch reads its property`() {
    assertTrue(iosSettleByConfirm())
    System.setProperty("hotswan.test.iosSettleByConfirm", "false")
    try {
      assertFalse(iosSettleByConfirm())
    } finally {
      System.clearProperty("hotswan.test.iosSettleByConfirm")
    }
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────

  private companion object {
    /** The wall-clock instant the injected clock reports when the push leaves. */
    const val PUSH_AT: Long = 1_700_000_000_000L
  }

  private var lastPort: Int = 0

  /**
   * Run one real socket push against a fake device that answers `Ok(1)`, with the ledger read stubbed to
   * [health], and return the outcome plus the notes it emitted.
   */
  private fun pushWithHealth(
    health: IosReloadHealth?,
    // Default null = "the device answered no render confirm", which keeps every other assertion in this
    // file independent of the confirm. Injected rather than left to the real socket ask so no test in
    // here opens a second connection to a fake that is already done.
    renderConfirm: (Int, Long) -> IosRenderConfirm? = { _, _ -> null },
    // The wait each ledger read was asked to make, in order.
    ledgerReads: MutableList<Long>? = null,
    // What every read after the first answers.
    laterHealth: IosReloadHealth? = health,
    reloadHealthCall: (Long) -> Unit = {},
    settleByConfirm: Boolean = true,
  ): Pair<OpStreamPushResult, List<String>> {
    val json = """{"schemaVersion": 1, "count": 1, "composables": [""" +
      """{"funKey": 101, "valueParamCount": 0, "ops": [1, 2], "consts": []}]}"""
    val notes = mutableListOf<String>()
    var reads = 0
    FakeHealthPushServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      lastPort = server.port
      val documents = tmp.newFolder("Documents-${System.nanoTime()}")
      File(documents, HOTSWAN_PORT_FILE_NAME).writeText(server.port.toString())
      val result = pushOpStreamReloadOverSocket(
        documents = documents,
        manifestFile = tmp.newFile().apply { writeText(json) },
        buildId = "hotswanreload7",
        pluginVersion = "9.9.9-test",
        note = notes::add,
        reloadHealth = { _, settleMs ->
          val first = reads++ == 0
          ledgerReads?.add(settleMs)
          reloadHealthCall(settleMs)
          if (first) health else laterHealth
        },
        renderConfirm = renderConfirm,
        clock = { PUSH_AT },
        settleByConfirm = settleByConfirm,
      )
      server.awaitDone()
      return result to notes
    }
  }

  /**
   * Answers the `0x1B` push with [response]; the health arm is stubbed out via `reloadHealth`.
   *
   * It also answers `0x13` with [EMPTY_STATS_JSON] and keeps accepting, because the real server does both
   * on the one port: the push path asks an app it holds no record for what it has installed, so a
   * single-accept fake would swallow that read and leave the push itself unanswered.
   */
  private class FakeHealthPushServer(private val response: Messages.OpStreamReloadResponse) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val done = CountDownLatch(1)
    val port: Int get() = server.localPort

    fun start() {
      thread(isDaemon = true, name = "fake-health-push-server") {
        try {
          while (!server.isClosed) {
            server.accept().use { socket ->
              val input = DataInputStream(socket.getInputStream())
              val type = input.readByte()
              val size = input.readInt()
              input.readFully(ByteArray(size))
              socket.getOutputStream().apply {
                write(
                  if (type == Protocol.FRAME_TYPE_STATS_REQUEST) {
                    statsResponseFrame()
                  } else {
                    Protocol.encodeOpStreamReloadResponse(response)
                  },
                )
                flush()
              }
              if (type != Protocol.FRAME_TYPE_STATS_REQUEST) done.countDown()
            }
          }
        } catch (_: Exception) {
          // Swallowed: the assertions are on the helper's return value.
        } finally {
          done.countDown()
        }
      }
    }

    fun awaitDone() {
      done.await(3, TimeUnit.SECONDS)
    }

    override fun close() {
      runCatching { server.close() }
    }
  }

  /** Answers one frame of any type with [reply], recording the bytes it was asked with. */
  private class FakeHealthServer(private val reply: ByteArray) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val done = CountDownLatch(1)
    private val requested = AtomicReference<List<Byte>>(emptyList())
    val request: List<Byte> get() = requested.get()
    val port: Int get() = server.localPort

    fun start() {
      thread(isDaemon = true, name = "fake-health-server") {
        try {
          server.accept().use { socket ->
            val input = DataInputStream(socket.getInputStream())
            requested.set(ByteArray(5).also { input.readFully(it) }.toList())
            socket.getOutputStream().apply {
              write(reply)
              flush()
            }
          }
        } catch (_: Exception) {
          // Swallowed: the assertions are on the helper's return value.
        } finally {
          done.countDown()
        }
      }
    }

    override fun close() {
      done.await(3, TimeUnit.SECONDS)
      runCatching { server.close() }
    }
  }

  // ── the host must not print a plain success over a save that reset state ───────────────────────
  //
  // The gate's keep-with-bash arm lands the edit and re-initialises that composable's own `remember`s and
  // every `remember` in what it composes. The device's own log is not read by the host, so the ledger must
  // carry it or the lost state is announced nowhere the user would look.

  @Test fun `the host parses the state-reset channel the device only just gained`() {
    val health = parseIosReloadHealth(
      """{"containedCount":0,"reloadGeneration":3,"stateResetCount":1,""" +
        """"lastStateResetAt":1700000000000,"lastStateResetKey":"funKey=4242"}""",
    )
    assertNotNull(health)
    assertEquals(1L, health!!.stateResetCount)
    assertEquals("funKey=4242", health.lastStateResetKey)
    assertEquals(1_700_000_000_000L, health.lastStateResetAtUnixMs)
  }

  @Test fun `a reload that bashed to land the edit is reported, and names what it cost`() {
    val health = IosReloadHealth(
      stateResetCount = 1,
      lastStateResetAtUnixMs = 2_000L,
      lastStateResetKey = "funKey=4242",
    )
    val note = iosStateResetNote(health, pushSentAtUnixMs = 1_000L)
    assertNotNull("a bash that landed THIS reload must be reported, not left in the device log", note)
    assertTrue(note, note!!.contains("RESET THIS COMPOSABLE'S STATE"))
    assertTrue("names the composable: $note", note.contains("funKey=4242"))
    // It must not read as a failure: the edit did land. That distinction is the whole point of it being
    // a note beside a success rather than a verdict arm.
    assertTrue("the edit IS on screen must survive: $note", note.contains("the edit IS on screen"))
    assertTrue("the caller's state is not lost, and saying so prevents a panic: $note", note.contains("CALLER"))
  }

  @Test fun `a reload that bashed nothing says nothing`() {
    assertNull(iosStateResetNote(IosReloadHealth(), pushSentAtUnixMs = 1_000L))
    assertNull(
      "an older runtime omits the field, and silence is what it always was",
      iosStateResetNote(parseIosReloadHealth("""{"containedCount":0,"reloadGeneration":1}"""), 1_000L),
    )
    assertNull("no health answer at all cannot invent a state loss", iosStateResetNote(null, 1_000L))
  }

  @Test fun `a bash from BEFORE this push is not attributed to it`() {
    // `stateResetCount` is cumulative, exactly like `revertedCount`. Without the stamp comparison every
    // later save in the session would re-report one bash forever.
    val stale = IosReloadHealth(
      stateResetCount = 1,
      lastStateResetAtUnixMs = 500L,
      lastStateResetKey = "funKey=1",
    )
    assertNull(iosStateResetNote(stale, pushSentAtUnixMs = 1_000L))
  }

  // ── state the codec cannot save is a host fact, not just a device log line ─────────────────────
  //
  // `canBeSaved` returns true unconditionally (rejecting would crash the composition), so the real filter
  // is `encode`'s `else -> T_NULL`. That value restores as its `init()` default after the next warm
  // restart. The device logs each drop with its slot path, but the host never reads that log, so the
  // ledger must carry it or a plain success hides a quietly unsaveable rememberSaveable.

  @Test fun `the host parses the unsaveable-state level`() {
    val health = parseIosReloadHealth("""{"containedCount":0,"reloadGeneration":2,"unsaveableStateKinds":3}""")
    assertNotNull(health)
    assertEquals(3L, health!!.unsaveableStateKinds)
  }

  @Test fun `an app with unsaveable state is told, and told it is not this reload's doing`() {
    val note = iosUnsaveableStateNote(IosReloadHealth(unsaveableStateKinds = 2))
    assertNotNull(note)
    assertTrue(note, note!!.contains("2 kind(s)"))
    assertTrue("it must name the consequence, not just the count: $note", note.contains("init()"))
    // The distinction that keeps this from reading as a failure: the reload worked.
    assertTrue("must not blame the reload: $note", note.contains("did not cause this"))
    assertTrue("and must scope it — the fast tiers do not save at all: $note", note.contains("warm restart"))
  }

  @Test fun `an app whose state all round-trips is told nothing`() {
    assertNull(iosUnsaveableStateNote(IosReloadHealth()))
    assertNull(
      "an older runtime omits the field and reads 0, which is the silence it always was",
      iosUnsaveableStateNote(parseIosReloadHealth("""{"containedCount":0,"reloadGeneration":1}""")),
    )
    assertNull(iosUnsaveableStateNote(null))
  }

  /**
   * The caller, not just the seam.
   *
   * The tests above prove the host parses the level and `HotSwanStateCodecTest` proves a real codec drop
   * reaches the `0x1D` bytes. Neither proves the save loop publishes it: both drive
   * `recordUnsaveableStateKinds` themselves. So the call site is pinned here, by reading the runtime's
   * source, the same cross-build idiom `IosDeliveryAckTest` uses for the container's ack name.
   *
   * Deleting the publish makes the whole channel silently dead while every other test in the chain stays
   * green, which is precisely the failure this guards.
   */
  @Test fun `the save loop actually publishes the unsaveable-state level`() {
    val root = File("../hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadableRoot.kt")
    assertTrue("runtime source not found at ${root.absolutePath}", root.isFile)
    val text = root.readText()
    assertTrue(
      "the save loop must publish the codec's level, or the 0x1D field is never non-zero on a real app " +
        "and every host-side test above passes over a dead channel",
      text.contains("IosReloadHealthRecorder.recordUnsaveableStateKinds(HotSwanStateCodec.dropKindCount()"),
    )
  }
}
