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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import com.skydoves.compose.hotswan.reload.LiteralPatchConfirmHandler
import com.skydoves.compose.hotswan.reload.LiteralPatchConfirmRecord
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadCodec
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadHandler
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * A literal patch pushed at a composition that is gone must not read as a live one.
 *
 * In the user's steps: compose screen A (its wrapped literal reads key `K`, which self-registers in
 * [Interpreter]'s `registeredSites`), navigate to screen B (A's composition is disposed), then save an edit to
 * that literal. `registeredSites` is append-only and process-lifetime by design (it is the structural proof
 * that a consumer site exists on this runtime), so `K` is still in it; [Interpreter.applyLiteralPatch]
 * returns a non-zero consumable count and the `0x10` reply says `ok=true patched=1`, over a screen that
 * cannot show the change because nothing on it reads `K` any more.
 *
 * `patched` cannot be made honest here: it is a receipt for map insertions, written before the recompose it
 * schedules has been posted, so at that instant "did a live reader repaint?" is unknowable. A device-side
 * registry that self-corrects on the next patch cannot fix it either, because the first save after
 * navigating away is the symptom. The truthful answer needs a second question, asked after the composition
 * has had its turn: the `0x1F`/`0x20` render-confirm, triggered by the generation the reply carries.
 *
 * Everything below drives the real chain, end to end and in both directions:
 *  - a real [Recomposer], a real `Composition`, a real `dispose()`, real recomposition frames;
 *  - the real `0x0F` request bytes, [LiteralPatchReloadHandler] with the applier + generation probe the
 *    shipping `HotSwanReloadServer` wires into the socket server, and the real `0x10` reply bytes read back
 *    with the shipping IDE parse sequence plus the one tolerant trailer read;
 *  - the real `0x1F` request bytes, [LiteralPatchConfirmHandler] with the probe the shell wires, and the real
 *    `0x20` JSON the IDE's `literalPatchEvidence` parses.
 *
 * The two tests are a pair: the second proves the same machinery reports a live screen as live, so the first
 * cannot pass by simply never confirming anything.
 */
class InterpreterLiteralPatchLivenessTest {

  // ── the real headless Compose driver (same shape as :interpreter-testbed's TestHarness) ─────────

  private class NoOpApplier : AbstractApplier<Any>(Any()) {
    override fun insertTopDown(index: Int, instance: Any) {}
    override fun insertBottomUp(index: Int, instance: Any) {}
    override fun remove(index: Int, count: Int) {}
    override fun move(from: Int, to: Int, count: Int) {}
    override fun onClear() {}
  }

  private class Live(
    private val composition: Composition,
    private val recomposer: Recomposer,
    private val clock: BroadcastFrameClock,
  ) {
    fun setContent(content: @Composable () -> Unit) = composition.setContent(content)

    /** Tear this composition down mid-test: the navigate-away half of the scenario. Idempotent. */
    fun dispose() = composition.dispose()

    /** Flush snapshot writes, then drive frames until the recomposer is idle (or fail loudly). */
    suspend fun advance() {
      Snapshot.sendApplyNotifications()
      yield()
      var guard = 0
      while (recomposer.hasPendingWork && guard++ < MAX_FRAMES) {
        clock.sendFrame(guard.toLong())
        yield()
      }
      check(!recomposer.hasPendingWork) { "recomposer did not settle within $MAX_FRAMES frames" }
    }

    private companion object {
      const val MAX_FRAMES = 1000
    }
  }

  private fun composing(body: suspend Live.() -> Unit) = runBlocking {
    val clock = BroadcastFrameClock()
    withContext(clock) {
      val recomposer = Recomposer(coroutineContext)
      val runner = launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
      val composition = Composition(NoOpApplier(), recomposer)
      try {
        Live(composition, recomposer, clock).body()
      } finally {
        composition.dispose()
        recomposer.cancel()
        runner.cancel()
      }
    }
  }

  // ── the real `0x0F` / `0x10` wire ───────────────────────────────────────────────────────────────

  /** IDE-side `0x0F` request encoder: the same bytes `HotReloadService.encodeIosLiteralFrame` produces. */
  private fun encodeRequest(entries: List<Triple<String, String, String>>): ByteArray {
    val out = ArrayList<Byte>()
    fun int(v: Int) {
      out.add((v ushr 24).toByte()); out.add((v ushr 16).toByte()); out.add((v ushr 8).toByte()); out.add(v.toByte())
    }
    fun str(s: String) {
      val b = s.encodeToByteArray(); int(b.size); for (x in b) out.add(x)
    }
    str("build-liveness")
    str("2.0.0-test")
    int(entries.size)
    for ((k, t, v) in entries) { str(k); str(t); str(v) }
    return frameOf(LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH, out.toByteArray())
  }

  private fun frameOf(type: Byte, payload: ByteArray): ByteArray {
    val frame = ByteArray(5 + payload.size)
    frame[0] = type
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  private class Reply(val ok: Boolean, val patched: Int, val message: String, val generation: Long)

  /**
   * The shipping IDE parse of a `0x10` reply (`HotReloadService.pushIosLiteralPatchTo`): type, the
   * read-and-ignored payload size, `ok`, `patched`, `msgLen`, `message`, plus the one tolerant read that makes
   * the render-confirm reachable: any bytes the payload declares beyond the message carry this patch's
   * generation. A device that appends nothing answers [LiteralPatchReloadCodec.NO_GENERATION], which is what
   * an older runtime looks like and what the IDE must read as "do not ask".
   */
  private fun readReply(frame: ByteArray): Reply {
    var pos = 0
    fun readByte(): Int = frame[pos++].toInt() and 0xFF
    fun readInt(): Int = (readByte() shl 24) or (readByte() shl 16) or (readByte() shl 8) or readByte()
    fun readLong(): Long = (readInt().toLong() and 0xFFFFFFFFL shl 32) or (readInt().toLong() and 0xFFFFFFFFL)
    assertEquals(LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH_RESPONSE, readByte().toByte())
    val payloadSize = readInt()
    val ok = readByte() != 0
    val patched = readInt()
    val msgLen = readInt()
    val message = frame.decodeToString(pos, pos + msgLen)
    pos += msgLen
    val remaining = payloadSize - (pos - 5)
    val generation = if (remaining >= 8) readLong() else LiteralPatchReloadCodec.NO_GENERATION
    return Reply(ok, patched, message, generation)
  }

  /** The generation the last [realApplier] call armed: the shell's own `lastLiteralPatchGeneration`. */
  private var lastGeneration: Long = LiteralPatchReloadCodec.NO_GENERATION

  /** The exact applier composition `HotSwanReloadServer.applyLiteralPatch` wires into the socket server. */
  private val realApplier: (LiteralPatchReloadRequest) -> Int = { request ->
    val applied = Interpreter.applyLiteralPatchWithGeneration(
      Interpreter.parseLiteralPatchValues(request.patches, request.types),
    )
    lastGeneration = applied.generation
    applied.patched
  }

  /** The `0x0F` arm of `HotSwanIosSocketServer`, byte-for-byte: applier + generation probe. */
  private fun push(key: String, value: String): Reply =
    readReply(
      LiteralPatchReloadHandler.handleFrame(
        encodeRequest(listOf(Triple(key, "int", value))),
        realApplier,
        { it() },
        { lastGeneration },
      ),
    )

  // ── the real `0x1F` / `0x20` wire ───────────────────────────────────────────────────────────────

  /** The probe `HotSwanReloadServer.literalPatchConfirmRecord` wires into the socket server. */
  private fun probe(): LiteralPatchConfirmRecord? =
    Interpreter.literalPatchLiveness()?.let {
      LiteralPatchConfirmRecord(it.generation, it.keysPatched, it.keysObserved)
    }

  /**
   * Ask the render-confirm about [generation] and return the `0x20` JSON body, the exact string the IDE's
   * `literalPatchEvidence` parses. [waitMs] is deliberately tiny: the real IDE asks for 2 500 ms, and the
   * clamping / budget / timeout behaviour of the wait is pinned deterministically by the transport module's
   * own `LiteralPatchConfirmHandlerTest`.
   */
  private fun confirm(generation: Long, waitMs: Long = 30L): String {
    val body = """{"generation":$generation,"waitMs":$waitMs}""".encodeToByteArray()
    val response = LiteralPatchConfirmHandler.handleFrame(
      frameOf(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, body),
      ::probe,
      { /* the poll granularity does not matter for a 30 ms budget in-process */ },
    )
    assertEquals(LiteralPatchConfirmHandler.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, response[0])
    return response.decodeToString(5, response.size)
  }

  // ── the gone composition ────────────────────────────────────────────────────────────────────────

  @Test
  fun aPatchPushedAtADisposedReaderIsNotReportedAsLive() {
    // `prime()` is what the shipping entry wrapper does before the first composition: it forces the
    // snapshot state to exist so an in-composition read establishes a real dependency.
    Interpreter.prime()
    val key = "app:DisposedScreen.kt:42"

    // 1. Screen A composes and its wrapped literal reads `key`, which registers the site.
    var seenWhileComposed = -1
    composing {
      setContent { seenWhileComposed = Interpreter.literalInt(key, 10) }
      advance()
      // 2. …and then the user navigates away: A's composition is disposed. Nothing reads `key` now.
      dispose()
    }
    assertEquals(10, seenWhileComposed, "precondition: the wrapper site really did read its slot")

    // 3. The IDE pushes the literal edit over the real `0x0F` wire.
    val reply = push(key, "99")

    // 4. The map-merge receipt is deliberately not evidence about the screen: the key is registered (screen A
    //    read it once), so `patched` is 1 and always will be.
    assertTrue(reply.ok, "the merge itself succeeds — the value really is in the overlay")
    assertEquals(1, reply.patched, "`patched` is a map receipt; it cannot answer the screen question")

    // 5. …so the reply must name a generation, or the IDE has nothing to ask a second question about.
    assertTrue(
      reply.generation >= 0,
      "the 0x10 reply must name this patch's generation so the IDE can ask what the composition did " +
        "with it; without one the iOS leg reports `patched=${reply.patched}` — a MAP receipt — as if it " +
        "were proof the screen changed, which is exactly the false green this test guards against. " +
        "generation=${reply.generation} message='${reply.message}'",
    )

    // 6. The verdict. The confirm measured this patch (`settled`), and what it measured is that nothing live
    //    consumed it. `literalKeysObserved: 0` against `literalKeysPatched: 1` is the pair the IDE renders as
    //    "none of the patched literal(s) was read while re-composing" instead of a bare green, and it can
    //    only be produced by a reader that is gone.
    val json = confirm(reply.generation)
    assertTrue("\"generation\":${reply.generation}" in json, "the confirm must answer about THIS push: $json")
    assertTrue("\"settled\":true" in json, "we measured — that is what `settled` means here: $json")
    assertTrue("\"literalKeysPatched\":1" in json, json)
    assertTrue(
      "\"literalKeysObserved\":0" in json,
      "the reader was disposed before the patch, so NO live wrapper site can have re-read the key; " +
        "a non-zero count here is the false green this test guards against: $json",
    )
  }

  // ── the control: the same machinery must still report a live screen as live ──────────────────────

  @Test
  fun aPatchALiveReaderRecomposesIsReportedAsLive() {
    Interpreter.prime()
    val key = "app:LiveScreen.kt:7"
    var seen = -1
    var reply: Reply? = null
    composing {
      setContent { seen = Interpreter.literalInt(key, 10) }
      advance()
      assertEquals(10, seen, "precondition: the wrapper site read its slot")
      // The save lands while the screen is still on screen …
      reply = push(key, "99")
      // … and the recompose that patch scheduled runs.
      advance()
      assertEquals(99, seen, "precondition: the live reader really did re-read the patched value")
    }
    val answered = reply!!
    assertTrue(answered.ok)
    assertEquals(1, answered.patched)
    assertTrue(answered.generation >= 0, "an armed batch names its generation")

    val json = confirm(answered.generation)
    assertTrue("\"generation\":${answered.generation}" in json, json)
    assertTrue("\"settled\":true" in json, json)
    assertTrue("\"literalKeysPatched\":1" in json, json)
    assertTrue(
      "\"literalKeysObserved\":1" in json,
      "a live composition DID re-read the patched key, so the confirm must say so — otherwise the check " +
        "above would be a blanket refusal rather than a measurement: $json",
    )
  }
}
