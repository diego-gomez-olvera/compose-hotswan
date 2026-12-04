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

import com.skydoves.compose.hotswan.reload.LiteralPatchReloadCodec
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadHandler
import com.skydoves.compose.hotswan.reload.LiteralPatchReloadRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reply-format backward-compatibility pin for the consumable-only `patched` count: an older JVM-side parser
 * reads the current device reply unchanged. [Interpreter.applyLiteralPatch] returns only keys with a
 * registered consumer site, and that is encoded within the existing `patched` field of the `0x10` grammar
 * (`[ok:1][patched:4][string message]`, positional binary), so the shipping IDE parser
 * (`HotReloadService.pushIosLiteralPatchTo`: read type, read+ignore payload size, read ok/patched/message)
 * needs no change and older plugins stay compatible.
 *
 * The chain under test is the real device chain: IDE-encoded `0x0F` frame bytes →
 * [LiteralPatchReloadCodec.decodeRequest] → [LiteralPatchReloadHandler] → the same applier composition
 * `HotSwanReloadServer.applyLiteralPatch` uses (`parseLiteralPatchValues` → `applyLiteralPatchWithGeneration`) →
 * [LiteralPatchReloadCodec.encodeResponse] bytes → the older parser's read sequence.
 *
 * The reply appends `[generation:8]` after the message. `patched` is a receipt for map insertions, written
 * before the recompose it schedules has been posted, so "did a live reader take it?" needs a second question,
 * and the host needs a generation to ask about; this is what makes the `0x1F`/`0x20` render-confirm
 * reachable on the iOS leg.
 *
 * Appending cannot move a field that is read before it, so [oldJvmParserRead] performs the shipping IDE read
 * sequence (type, read-and-ignore size, `ok`, `patched`, `msgLen`, `message`) and every assertion about those
 * values holds. Two explicit clauses cover the rest: the payload `size` header still covers the whole payload
 * (how a host tells a runtime that appends from one that does not), and what follows the message is exactly
 * the 8-byte generation.
 */
class InterpreterLiteralPatchWireCompatTest {

  /** IDE-side `0x0F` request encoder: the same wire bytes `HotReloadService.encodeIosLiteralFrame`
   *  produces (mirrors the encoder in `LiteralPatchReloadCodecTest`). */
  private fun encodeRequest(entries: List<Triple<String, String, String>>): ByteArray {
    val out = ArrayList<Byte>()
    fun int(v: Int) {
      out.add((v ushr 24).toByte()); out.add((v ushr 16).toByte()); out.add((v ushr 8).toByte()); out.add(v.toByte())
    }
    fun str(s: String) {
      val b = s.encodeToByteArray(); int(b.size); for (x in b) out.add(x)
    }
    str("build-wire")
    str("2.0.0-test")
    int(entries.size)
    for ((k, t, v) in entries) { str(k); str(t); str(v) }
    val payload = out.toByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  private class OldParserReply(
    val ok: Boolean,
    val patched: Int,
    val message: String,
    /** Read by the generation clause below, not by the older sequence; see this class's KDoc. */
    val generation: Long,
  )

  /**
   * The shipping JVM parse sequence from `HotReloadService.pushIosLiteralPatchTo`
   * (plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt): `readByte` type (must be
   * `0x10`), `readInt` payload size (read-and-ignore, "fields below are self-delimiting"), `readByte` ok,
   * `readInt` patched, `readInt` msgLen, `readFully` message, and then it stops. That is the compatibility
   * claim: a field appended after `message` is invisible to it, so its three values are unchanged.
   *
   * Two further assertions state the grammar: the payload `size` still covers everything (how a host tells a
   * generation-appending runtime from an older one), and exactly 8 bytes of generation follow the message.
   */
  private fun oldJvmParserRead(frame: ByteArray): OldParserReply {
    var pos = 0
    fun readByte(): Int = frame[pos++].toInt() and 0xFF
    fun readInt(): Int = (readByte() shl 24) or (readByte() shl 16) or (readByte() shl 8) or readByte()
    val type = readByte().toByte()
    assertEquals(LiteralPatchReloadCodec.FRAME_TYPE_LITERAL_PATCH_RESPONSE, type)
    val payloadSize = readInt() // the shipping parser reads-and-ignores this
    val ok = readByte() != 0
    val patched = readInt()
    val msgLen = readInt()
    val message = frame.decodeToString(pos, pos + msgLen)
    pos += msgLen
    // ── the shipping parser stops here; everything above is its own sequence ────────────────────────
    assertEquals(frame.size - 5, payloadSize) // the read-and-ignored size still covers the whole payload
    assertEquals(8, frame.size - pos, "exactly the 8-byte generation follows the message, nothing else")
    val generation = (readInt().toLong() and 0xFFFFFFFFL shl 32) or (readInt().toLong() and 0xFFFFFFFFL)
    assertEquals(frame.size, pos)
    return OldParserReply(ok, patched, message, generation)
  }

  /** The generation the last [realApplier] call armed: the shell's own `lastLiteralPatchGeneration`,
   *  read back inside the same (here, inline) compose-thread hop. */
  private var lastGeneration: Long = LiteralPatchReloadCodec.NO_GENERATION

  /** The exact applier composition `HotSwanReloadServer.applyLiteralPatch` wires into the socket server. */
  private val realApplier: (LiteralPatchReloadRequest) -> Int = { request ->
    val applied = Interpreter.applyLiteralPatchWithGeneration(
      Interpreter.parseLiteralPatchValues(request.patches, request.types),
    )
    lastGeneration = applied.generation
    applied.patched
  }

  /** The whole shipping wiring in one call (applier + generation probe), exactly as the socket server
   *  passes them (`HotSwanIosSocketServer`'s `0x0F` arm). */
  private fun serve(frame: ByteArray): ByteArray =
    LiteralPatchReloadHandler.handleFrame(frame, realApplier, { it() }, { lastGeneration })

  @Test
  fun resOnlyPush_oldParserReadsHonestZero() {
    // A mixed-session Android resource edit: only `res:*` keys ride the frame. No consumer exists on this
    // runtime, so the reply must be ok=true / patched=0, and the IDE's `applied >= changes.size` gate then
    // falls back to a full reload instead of a false green (patched=2).
    val frame = encodeRequest(
      listOf(
        Triple("res:string:app_name", "string", "HotSwan"),
        Triple("res:integer:grid_columns", "int", "3"),
      ),
    )
    val reply = oldJvmParserRead(serve(frame))
    assertTrue(reply.ok)
    assertEquals(0, reply.patched)
    assertTrue(reply.message.isNotEmpty()) // the message string still parses under the older parser's sequence
    // …and a batch that armed nothing names no generation, so the host does not ask a confirm that could
    // only be answered about the previous patch (the same rule the Android leg's `patchGeneration` keeps).
    assertEquals(LiteralPatchReloadCodec.NO_GENERATION, reply.generation)
  }

  @Test
  fun mixedPush_oldParserReadsWrapperMatchingCountOnly() {
    // Register one wrapper site the way a composed screen does (its wrapped literal read its slot) …
    assertEquals(24, Interpreter.literalInt("w1:WireScreen.kt:77", 24))
    // … then push that key alongside a `res:*` key and a never-read literal key.
    val frame = encodeRequest(
      listOf(
        Triple("w1:WireScreen.kt:77", "int", "48"),
        Triple("res:color:primary", "long", "0xFF112233"),
        Triple("w1:Unmounted.kt:5", "int", "1"),
      ),
    )
    val reply = oldJvmParserRead(serve(frame))
    assertTrue(reply.ok)
    assertEquals(1, reply.patched) // only the registered site counts; 3 would be a false green
    // The consumable key really applied, and the deferred literal key was still stored (late-mount).
    assertEquals(48, Interpreter.literalInt("w1:WireScreen.kt:77", 24))
    assertEquals(1, Interpreter.literalInt("w1:Unmounted.kt:5", 9))
    // A batch that did arm a window names its generation, which is what makes the render-confirm reachable
    // on this leg. Without it the host cannot ask, and `patched=1` (a map receipt) is all it has to print a
    // verdict from.
    assertTrue(reply.generation >= 0, "the armed batch must name its generation: ${reply.generation}")
  }
}
