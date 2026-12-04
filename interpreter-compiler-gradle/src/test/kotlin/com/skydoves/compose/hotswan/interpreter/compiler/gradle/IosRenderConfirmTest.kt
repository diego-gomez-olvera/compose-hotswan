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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The iOS socket reload asks the device whether an install was rendered, not only installed.
 *
 * `OpStreamReloadHandler` replies `Ok(installedCount)` before any render verdict exists, so that reply
 * only proves a registry insert. `HotSwanBlocks` arms a post-settle gate per install and consumes it on
 * the recomposition that runs the new body; the `0x1F`/`0x20` render confirm transmits that. Pinned here:
 *  - the decode of the device's `0x20` `opstream` body, against the KN encoder's exact bytes;
 *  - the whole verdict table, including the two states that are neither success nor failure and must
 *    never be folded into one (`NotObservable`, `PartlyObserved`);
 *  - both compat directions: an older runtime (no `opstream` channel, so it answers out of its literal
 *    ledger, or refuses the frame outright) must leave the host reporting what it reported without the
 *    confirm;
 *  - the wire the host actually writes: `channel:"opstream"` on a real loopback socket;
 *  - that the confirm reaches `Applied` and, from there, the reload line and the receipt.
 */
class IosRenderConfirmTest {

  // ── The device's own bytes ─────────────────────────────────────────────────────────────────────────

  /**
   * Byte-identical to `OpStreamRenderConfirmHandler.buildConfirmJson`'s output in `hotswan-ios` (a
   * separate Gradle build, so the shape is hand-mirrored here exactly as `CLEAN_HEALTH_JSON` mirrors the
   * `0x1E` encoder). A drift on either side must fail this decode rather than silently read zeros.
   */
  private fun deviceConfirmJson(
    generation: Long = 1_000_000_000L,
    installed: Int = 2,
    armed: Int = 2,
    consumed: Int = 2,
    reverted: Int = 0,
    ungated: Int = 0,
  ): String =
    """{"generation":$generation,"settled":true,"installedKeys":$installed,""" +
      """"gateArmedKeys":$armed,"gateConsumedKeys":$consumed,"gateRevertedKeys":$reverted,""" +
      """"ungatedComposedKeys":$ungated}"""

  @Test fun `the device's opstream confirm body decodes field for field`() {
    val confirm = checkNotNull(parseIosRenderConfirm(deviceConfirmJson(consumed = 1, reverted = 1)))
    assertEquals(1_000_000_000L, confirm.generation)
    assertTrue(confirm.settled)
    assertEquals(2, confirm.installedKeys)
    assertEquals(2, confirm.gateArmedKeys)
    assertEquals(1, confirm.gateConsumedKeys)
    assertEquals(1, confirm.gateRevertedKeys)
    assertEquals(0, confirm.ungatedComposedKeys)
    assertEquals(
      "a runtime that predates the third-state field reads 0 there, which is the pre-field meaning",
      0,
      checkNotNull(
        parseIosRenderConfirm(
          """{"generation":1000000000,"settled":true,"installedKeys":1,"gateArmedKeys":1,""" +
            """"gateConsumedKeys":1,"gateRevertedKeys":0}""",
        ),
      ).ungatedComposedKeys,
    )
  }

  @Test fun `the unadjudicated count decodes, and a body without it reads 0`() {
    // The device appends the field only when it is non-zero (`buildConfirmJson`).
    val withField = checkNotNull(parseIosRenderConfirm(deviceConfirmJson().dropLast(1) + ",\"gateUnadjudicatedKeys\":2}"))
    assertEquals(2, withField.gateUnadjudicatedKeys)
    assertEquals(0, checkNotNull(parseIosRenderConfirm(deviceConfirmJson())).gateUnadjudicatedKeys)
  }

  @Test fun `a keep nothing compared is a note beside the green, never a caveat`() {
    val unjudged = checkNotNull(parseIosRenderConfirm(deviceConfirmJson().dropLast(1) + ",\"gateUnadjudicatedKeys\":2}"))
    assertEquals("the body re-ran, so the verdict stays", true, iosRenderReachedScreen(iosRenderVerdict(unjudged)))
    val note = checkNotNull(iosUnadjudicatedNote(unjudged))
    assertTrue(note, note.startsWith("2 of the update(s) that re-ran") && note.contains("rebuild and relaunch"))
    assertNull("nothing unjudged", iosUnadjudicatedNote(checkNotNull(parseIosRenderConfirm(deviceConfirmJson()))))
    assertNull("no answer", iosUnadjudicatedNote(null))
    assertNull("no record", iosUnadjudicatedNote(unjudged.copy(settled = false)))
    assertNull("another channel's numbers", iosUnadjudicatedNote(unjudged.copy(generation = 7)))
  }

  @Test fun `the no-record body decodes to a measured-nothing answer`() {
    val confirm = checkNotNull(parseIosRenderConfirm("""{"generation":-1,"settled":false}"""))
    assertEquals(-1L, confirm.generation)
    assertFalse(confirm.settled)
    assertEquals("an omitted count is 0, never 'unknown'", 0, confirm.installedKeys)
  }

  @Test fun `a body that is not a confirm reply decodes to null`() {
    assertNull(parseIosRenderConfirm("""{"containedCount":0,"reloadGeneration":3}"""))
    assertNull(parseIosRenderConfirm("not json"))
    assertNull(parseIosRenderConfirm("[]"))
  }

  // ── The verdict table ──────────────────────────────────────────────────────────────────────────────

  @Test fun `every installed update re-ran is the ONLY state that claims reachedScreen`() {
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson()))
    assertTrue("was $verdict", verdict is IosRenderVerdict.Rendered)
    assertEquals(true as Boolean?, iosRenderReachedScreen(verdict))
    assertEquals(2 as Int?, iosRenderedKeyCount(verdict))
  }

  @Test fun `nothing re-ran is NotRendered, never a false green`() {
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(consumed = 0)))
    assertTrue("was $verdict", verdict is IosRenderVerdict.NotRendered)
    assertEquals(
      "positive evidence that no installed body executed — the composable is off screen, or the main " +
        "thread is not running",
      false as Boolean?,
      iosRenderReachedScreen(verdict),
    )
    assertEquals(0 as Int?, iosRenderedKeyCount(verdict))
  }

  @Test fun `a composed-but-UNGATED install is its own state — not rendered and not off screen`() {
    // The third gate state. The composable is running the installed body and the device's gate accepted
    // it without comparing anything (`no-pending-mark`). Reading that as `Rendered` would be a false green;
    // reading it as `NotObservable` would tell the user the composable is off screen when it is on it.
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0, ungated = 2)))
    assertTrue("was $verdict", verdict is IosRenderVerdict.UngatedInstall)
    assertNull("an unchecked acceptance proves nothing either way", iosRenderReachedScreen(verdict))
    assertEquals("…and it is not a rendered update", 0 as Int?, iosRenderedKeyCount(verdict))
    val note = iosRenderNote(verdict)
    assertTrue(note, note.contains("without a safety gate"))
    assertFalse(
      "it must not say the composable has never been on screen — it has",
      note.contains("has been on screen in this app run"),
    )
    assertTrue(
      "…and it must differ from the never-composed sentence",
      note != iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0)))),
    )
  }

  @Test fun `a key that armed NO gate is its own state — never a success and never a failure`() {
    // The install landed on a composable this runtime holds no baseline for, so
    // nothing was ever scheduled to re-run it. `null` is the schema's "cannot tell", and the note says
    // exactly that rather than claiming or denying the edit is visible.
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0)))
    assertTrue("was $verdict", verdict is IosRenderVerdict.NotObservable)
    assertNull(iosRenderReachedScreen(verdict))
    val note = iosRenderNote(verdict)
    assertTrue(note, note.contains("none of those composables has been on screen"))
    assertFalse("it must not claim the edit landed", note.contains("re-ran the new body for all"))
  }

  @Test fun `a partial observation is reported with all three numbers and claims nothing`() {
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(installed = 3, armed = 2, consumed = 1)))
    assertTrue("was $verdict", verdict is IosRenderVerdict.PartlyObserved)
    assertNull("this host counts keys and cannot tell WHICH one the user edited", iosRenderReachedScreen(verdict))
    assertEquals(1 as Int?, iosRenderedKeyCount(verdict))
    val note = iosRenderNote(verdict)
    assertTrue(note, note.contains("1 of the 3") && note.contains("2 of them were on screen"))
  }

  @Test fun `an install that re-ran and was then reverted is not rendered`() {
    val verdict = iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(consumed = 2, reverted = 1)))
    assertTrue("was $verdict", verdict is IosRenderVerdict.Reverted)
    assertEquals(false as Boolean?, iosRenderReachedScreen(verdict))
    assertEquals("a reverted body is not a rendered one", 0 as Int?, iosRenderedKeyCount(verdict))
  }

  @Test fun `no reply at all leaves the leg unchanged`() {
    val verdict = iosRenderVerdict(null)
    assertTrue("was $verdict", verdict is IosRenderVerdict.Unanswered)
    assertNull("`null` is what this arm writes when no confirm answers", iosRenderReachedScreen(verdict))
    assertNull("and nothing measured a rendered count", iosRenderedKeyCount(verdict))
  }

  @Test fun `an OLDER RUNTIME answering from its LITERAL ledger is refused, not believed`() {
    // The compat direction that could mislead. A runtime that does not know `channel` answers every
    // `0x1F` out of `Interpreter.literalPatchLiveness`, whose generations are 1, 2, 3, ... Its body is
    // `settled:true` with the literal field names, so every op-stream count reads 0, which would classify
    // as `NotObservable` and print a sentence about composables that were never asked about. The disjoint
    // generation space is what makes it identifiable.
    val literalAnswer = parseIosRenderConfirm(
      """{"generation":3,"settled":true,"literalKeysPatched":2,"literalKeysObserved":2}""",
    )
    val verdict = iosRenderVerdict(literalAnswer)
    assertTrue("was $verdict", verdict is IosRenderVerdict.Unanswered)
    assertTrue((verdict as IosRenderVerdict.Unanswered).why, verdict.why.contains("predates"))
    assertNull("an older runtime must degrade to the unconfirmed behaviour, never to a claim", iosRenderReachedScreen(verdict))
  }

  @Test fun `a device with no record for this channel is unanswered, not a denial`() {
    val verdict = iosRenderVerdict(parseIosRenderConfirm("""{"generation":-1,"settled":false}"""))
    assertTrue("was $verdict", verdict is IosRenderVerdict.Unanswered)
    assertNull(iosRenderReachedScreen(verdict))
  }

  @Test fun `no note may promise a pixel`() {
    val notes = listOf(
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson()))),
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(installed = 3, armed = 2, consumed = 1)))),
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(consumed = 0)))),
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(reverted = 1)))),
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0)))),
      iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0, ungated = 2)))),
      iosRenderNote(iosRenderVerdict(null)),
    )
    for (note in notes) {
      assertTrue("every state must say something: $notes", note.isNotBlank())
      for (overclaim in listOf("is on screen", "is visible", "rendered on", "you can see")) {
        assertFalse("a consumed gate is not a pixel — offending note: $note", note.contains(overclaim))
      }
    }
    assertTrue(
      "a confirmed reload and an unconfirmed one must not print identically",
      notes.toSet().size == notes.size,
    )
  }

  // ── The wire the host actually writes ──────────────────────────────────────────────────────────────

  /** Answers one `0x1F` with [reply] (or refuses it as an older runtime does) and records the request. */
  private class FakeConfirmServer(
    private val reply: String?,
  ) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val request = AtomicReference<String>("")
    private val done = CountDownLatch(1)
    val port: Int get() = server.localPort

    init {
      thread(isDaemon = true) {
        try {
          server.accept().use { socket ->
            val input = DataInputStream(socket.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            request.set(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
            val out = socket.getOutputStream()
            if (reply == null) {
              // A runtime older than the frame answers the op-stream `0x1C Failed`, exactly as
              // `OpStreamReloadHandler.refuseUnknownFrameType` does.
              out.write(byteArrayOf(0x1C, 0, 0, 0, 0))
            } else {
              val payload = reply.toByteArray(Charsets.UTF_8)
              out.write(
                byteArrayOf(
                  0x20,
                  (payload.size ushr 24).toByte(),
                  (payload.size ushr 16).toByte(),
                  (payload.size ushr 8).toByte(),
                  payload.size.toByte(),
                ) + payload,
              )
            }
            out.flush()
            check(type == 0x1F.toByte()) { "expected a 0x1F confirm request, got 0x${type.toInt().and(0xFF).toString(16)}" }
          }
        } catch (_: Exception) {
          // a closed server is how the test ends
        } finally {
          done.countDown()
        }
      }
    }

    fun awaitDone() = done.await(10, TimeUnit.SECONDS)

    override fun close() = server.close()
  }

  @Test fun `the host asks the opstream channel by name and decodes the answer`() {
    FakeConfirmServer(deviceConfirmJson()).use { fake ->
      val confirm = confirmIosOpStreamRender(fake.port, waitMs = 10)
      fake.awaitDone()
      assertTrue(
        "the request must name the channel, or a runtime that serves BOTH would answer the literal " +
          "one: ${fake.request.get()}",
        fake.request.get().contains("\"channel\":\"opstream\""),
      )
      assertTrue(
        "…and ask for the newest push: ${fake.request.get()}",
        fake.request.get().contains("\"generation\":-1"),
      )
      assertEquals(1_000_000_000L, checkNotNull(confirm).generation)
    }
  }

  @Test fun `a runtime that refuses the frame yields null and changes nothing`() {
    FakeConfirmServer(reply = null).use { fake ->
      assertNull(
        "an older runtime answers 0x1C, which is 'unavailable' and never an error",
        confirmIosOpStreamRender(fake.port, waitMs = 10),
      )
      fake.awaitDone()
    }
  }

  @Test fun `an unreachable app yields null rather than throwing`() {
    val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertNull(confirmIosOpStreamRender(port, waitMs = 10, connectTimeoutMs = 150))
  }

  // ── The wiring: the verdict has to reach the line and the receipt ───────────────────────────────────

  @Test fun `the INSTANT arm reports the render verdict and does not overwrite either count`() {
    // The arm itself needs a simulator; its wiring does not. Same source-scan technique
    // `IosDeliveryAckTest.the marker inference must not claim reachedScreen` uses on the neighbouring arm.
    val src = iosTaskSource()
    val arm = src.substring(src.indexOf("FastDecision.APPLIED -> {"))
      .let { it.take(it.indexOf("containerProvenLive()")) }
    assertTrue(
      "the socket arm must classify the device's confirm",
      arm.contains("iosRenderVerdict(push.renderConfirm)"),
    )
    assertTrue("…say it out loud", arm.contains("iosRenderNote(renderVerdict)"))
    assertTrue("…and thread it into the receipt", arm.contains("reachedScreen = iosRenderReachedScreen(renderVerdict)"))
    assertTrue(
      "the RENDERED fact travels in its own field",
      arm.contains("renderedClasses = iosRenderedKeyCount(renderVerdict)"),
    )
    assertTrue(
      "`acceptedClasses` must stay the DEVICE's install count — the rendered count may not overwrite it",
      arm.contains("acceptedClasses = push.installedCount"),
    )
  }

  @Test fun `a proven no-op is the least a simulator can report, so a sibling's update wins the leg`() {
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":app:hotReloadIosSimulator")
    draft.mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.NO_CLASSES)
    assertEquals("the first real outcome displaces the empty draft", ReceiptLegOutcome.NO_CLASSES, draft.build().outcome)
    draft.mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.INSTANT, pushedClasses = 2, acceptedClasses = 2)
    val leg = draft.build()
    assertEquals("another simulator's update is what the leg reports", ReceiptLegOutcome.INSTANT, leg.outcome)
    assertEquals(2, leg.acceptedClasses)
    assertEquals(ReceiptLegOutcome.INSTANT, worseIosOutcome(ReceiptLegOutcome.INSTANT, ReceiptLegOutcome.NO_CLASSES))
    assertEquals(ReceiptLegOutcome.FAST_MISS, worseIosOutcome(ReceiptLegOutcome.NO_CLASSES, ReceiptLegOutcome.FAST_MISS))
  }

  @Test fun `the receipt carries the rendered count beside the accepted one`() {
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":app:hotReloadIosSimulator")
    draft.mergeIosSimulatorOutcome(
      outcome = ReceiptLegOutcome.INSTANT,
      pushedClasses = 3,
      acceptedClasses = 3,
      declinedClasses = 0,
      reachedScreen = true,
      renderedClasses = 2,
    )
    val leg = draft.build()
    assertEquals(3, leg.acceptedClasses)
    assertEquals(2 as Int?, leg.renderedClasses)
    assertEquals(true as Boolean?, leg.reachedScreen)
    val json = renderReloadReceipt(
      invocationId = "render-1",
      startedAtMs = 1,
      finishedAtMs = 2,
      legs = listOf(leg),
    )
    assertTrue(json, json.contains("\"renderedClasses\": 2"))
    assertTrue(json, json.contains("\"acceptedClasses\": 3"))
  }

  @Test fun `a leg that measured nothing writes a null rendered count`() {
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":app:hotReloadIosSimulator")
    draft.mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.INSTANT, pushedClasses = 1, acceptedClasses = 1)
    assertNull(draft.build().renderedClasses)
    assertTrue(
      renderReloadReceipt("render-1", 1, 2, listOf(draft.build())).contains("\"renderedClasses\": null"),
    )
  }

  // ── the verdicts a clean green would overclaim ─────────────────────────────────────────────────────

  @Test fun `exactly the four verdicts a green would overclaim carry a caveat`() {
    val byState = mapOf(
      "Rendered" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson())),
      "PartlyObserved" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(installed = 3, armed = 2, consumed = 1))),
      "NotRendered" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(consumed = 0))),
      "Reverted" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(reverted = 1))),
      "NotObservable" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0))),
      "UngatedInstall" to iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(armed = 0, consumed = 0, ungated = 2))),
      "Unanswered" to iosRenderVerdict(null),
    )
    // Each fixture reaches its own state, or its row below would say nothing.
    assertEquals(byState.keys, byState.values.map { it::class.simpleName }.toSet())
    assertEquals(
      setOf("NotRendered", "Reverted", "UngatedInstall", "Unanswered"),
      byState.filterValues { iosRenderNeedsCaveat(it) }.keys,
    )
  }

  @Test fun `a reverted note names the device's log and promises nothing about the next save`() {
    val note = iosRenderNote(iosRenderVerdict(parseIosRenderConfirm(deviceConfirmJson(reverted = 1))))
    assertTrue(note, note.contains("HOTSWAN reload REVERTED"))
    // The device's revert latch is consumed only by the next socket push; a next save on a delta reloads nothing in full.
    assertFalse(note, note.contains("next save"))
  }

  @Test fun `both arms print a caveat under render check and thread it into the receipt`() {
    val src = iosTaskSource()
    assertEquals(
      "the socket arm and the delta arm each print it once",
      2,
      Regex(Regex.escape("logger.quiet(\"hotswan-ios: render check — {}\"")).findAll(src).count(),
    )
    val socket = src.substring(src.indexOf("FastDecision.APPLIED -> {")).let { it.take(it.indexOf("containerProvenLive()")) }
    assertTrue("the socket arm hands the receipt the caveat it printed", socket.contains("renderCaveat = renderCaveat,"))
    val deltaAt = src.indexOf("val deltaRenderVerdict = iosRenderVerdict(deltaRender)")
    val delta = src.substring(deltaAt, src.indexOf("message = \"applied by the reload delta", deltaAt))
    assertTrue(
      "the delta arm says every verdict in prose, as the socket arm does",
      delta.contains("logger.quiet(\"hotswan-ios: note — {}\", iosRenderNote(deltaRenderVerdict))"),
    )
    assertTrue("…and hands the receipt its caveat", delta.contains("renderCaveat = deltaRenderCaveat,"))
  }

  @Test fun `any simulator's caveat makes the leg amber, whichever simulator wins the leg`() {
    for (order in listOf(listOf("stale", "clean"), listOf("clean", "stale"))) {
      val draft = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":app:hotReloadIosSimulator")
      for (sim in order) {
        draft.mergeIosSimulatorOutcome(
          outcome = ReceiptLegOutcome.INSTANT,
          pushedClasses = 1,
          acceptedClasses = 1,
          renderCaveat = if (sim == "stale") "nothing re-ran" else null,
        )
      }
      assertEquals("simulators in the order $order", "nothing re-ran", draft.build().renderCaveat)
    }
  }

  @Test fun `the receipt writes the caveat, and null when there is none`() {
    val amber = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":t").apply {
      mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.INSTANT, acceptedClasses = 1, renderCaveat = "nothing answered")
    }.build()
    val clean = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":t").apply {
      mergeIosSimulatorOutcome(outcome = ReceiptLegOutcome.INSTANT, acceptedClasses = 1)
    }.build()
    val amberJson = renderReloadReceipt("t3", 1, 2, listOf(amber))
    assertTrue(amberJson, amberJson.contains("\"renderCaveat\": \"nothing answered\""))
    val cleanJson = renderReloadReceipt("t3", 1, 2, listOf(clean))
    assertTrue(cleanJson, cleanJson.contains("\"renderCaveat\": null"))
  }

  private fun iosTaskSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    val relative =
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "HotReloadIosTask.kt"
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
