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
package com.skydoves.compose.hotswan.reload

/**
 * What the composition did with one literal patch, as reported by the consumer's probe
 * (`Interpreter.literalPatchLiveness` in a real app).
 *
 * @property generation which patch these numbers describe.
 * @property keysPatched merged keys that have a registered consumer site on this runtime.
 * @property keysObserved of those, how many a live composition has re-read since the patch.
 */
class LiteralPatchConfirmRecord(
  val generation: Long,
  val keysPatched: Int,
  val keysObserved: Int,
) {
  /** Every patched key was re-read by a composition that is live right now. */
  val allKeysObserved: Boolean get() = keysPatched > 0 && keysObserved >= keysPatched
}

/** Reads the newest literal patch's [LiteralPatchConfirmRecord], or null while none has been armed. */
typealias LiteralPatchConfirmProbe = () -> LiteralPatchConfirmRecord?

/** Which ledger a `0x1F` frame asks about. Absent means [LITERAL], so older hosts are unaffected. */
enum class ReloadConfirmChannel(val token: String) {
  /** `Interpreter.literalPatchLiveness`: did a live reader re-read the patched literal? */
  LITERAL("literal"),

  /** [OpStreamRenderRecorder]: did the composition re-run the body a push installed? */
  OPSTREAM("opstream"),
  ;

  companion object {
    /**
     * The channel [raw] names: blank means [LITERAL], an unknown token `null`. Unknown is answered with "no
     * record" rather than from the literal ledger, since it comes from a newer host asking something else.
     */
    fun ofToken(raw: String?): ReloadConfirmChannel? {
      val token = raw?.trim().orEmpty()
      if (token.isEmpty()) return LITERAL
      return entries.firstOrNull { it.token == token }
    }
  }
}

/** What a `0x1F` request asked; [channel] is `null` for an unknown token. */
class LiteralPatchConfirmAsk(
  val generation: Long,
  val waitMs: Long,
  val channel: ReloadConfirmChannel? = ReloadConfirmChannel.LITERAL,
)

/**
 * Responder for the `0x1F` RELOAD_CONFIRM_REQUEST: "did the screen take it?". The `0x10` reply only confirms
 * map insertions, and `Interpreter.registeredSites` is append-only, so a screen the user left still counts as
 * patched; the host therefore asks again after the composition has had its turn, as on Android.
 *
 * `settled` means a record for the asked generation exists and was read, never that the edit is live; the
 * observed-vs-patched counts say that. Answered on the accept worker without a compose-thread hop, since the
 * job is to wait for the main thread; [sleepMs] is injected because `commonMain` has no sleep.
 */
object LiteralPatchConfirmHandler {

  // Must match `Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST/_RESPONSE (0x1F/0x20)` in `:protocol`.
  const val FRAME_TYPE_RELOAD_CONFIRM_REQUEST: Byte = 0x1F
  const val FRAME_TYPE_RELOAD_CONFIRM_RESPONSE: Byte = 0x20

  /** The `generation` echoed when there is no record (same as the JVM `Messages.ReloadConfirm()` default). */
  const val NO_SETTLE_RECORD_GENERATION: Long = -1L

  /** This runtime's cap on the wait, so a host cannot pin the accept worker; below the 10 s socket timeout. */
  const val MAX_CONFIRM_WAIT_MS: Long = 5_000L

  /** How often the poll loop re-reads the probe. */
  const val CONFIRM_POLL_MS: Long = 20L

  /** Answers one `0x1F` [frame] with a `0x20` frame. Never throws. */
  fun handleFrame(
    frame: ByteArray,
    probe: LiteralPatchConfirmProbe,
    sleepMs: (Long) -> Unit,
    opStreamProbe: () -> OpStreamRenderRecord? = OpStreamRenderRecorder::newest,
  ): ByteArray {
    val ask = parseAsk(frame)
    return when (ask.channel) {
      // The op-stream arm shares this frame, so an older runtime answers "no record" rather than
      // "unsupported frame type".
      ReloadConfirmChannel.OPSTREAM -> encodeResponse(
        OpStreamRenderConfirmHandler.buildConfirmJson(
          OpStreamRenderConfirmHandler.awaitConfirm(ask.generation, ask.waitMs, opStreamProbe, sleepMs),
        ),
      )
      ReloadConfirmChannel.LITERAL -> encodeResponse(
        buildConfirmJson(awaitConfirm(ask.generation, ask.waitMs, probe, sleepMs)),
      )
      // Unknown channel: "no record", never the literal ledger.
      null -> encodeResponse(buildConfirmJson(null))
    }
  }

  /**
   * Polls [probe] until the patch [generation] is fully read or [waitMs] runs out; a record for another
   * generation is returned immediately.
   */
  fun awaitConfirm(
    generation: Long,
    waitMs: Long,
    probe: LiteralPatchConfirmProbe,
    sleepMs: (Long) -> Unit,
  ): LiteralPatchConfirmRecord? {
    return awaitReloadConfirmRecord(
      read = probe,
      stillOurs = { it.generation == generation },
      settled = { it.allKeysObserved },
      waitMs = waitMs,
      sleepMs = sleepMs,
    )
  }

  /**
   * The `0x20` payload in the field names the host's `literalPatchEvidence` parses. Fields this leg does not
   * measure (`recomposerIdle`, `settleMs`, caught errors) are omitted rather than invented.
   */
  fun buildConfirmJson(record: LiteralPatchConfirmRecord?): String = when {
    // No record (a new image behind this port, or an older runtime).
    record == null -> "{\"generation\":$NO_SETTLE_RECORD_GENERATION,\"settled\":false}"
    else ->
      "{\"generation\":${record.generation},\"settled\":true," +
        "\"literalKeysPatched\":${record.keysPatched}," +
        "\"literalKeysObserved\":${record.keysObserved}}"
  }

  /** Parses `{"generation":G,"waitMs":W}`; an unparseable ask means "no generation, no wait". Never throws. */
  fun parseAsk(frame: ByteArray): LiteralPatchConfirmAsk {
    val body = try {
      if (frame.size <= FRAME_HEADER_SIZE) {
        ""
      } else {
        // Trust the declared payload size, clamped both ways.
        val declared = ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
          ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF)
        val end = (FRAME_HEADER_SIZE + declared.coerceAtLeast(0)).coerceAtMost(frame.size)
        frame.decodeToString(FRAME_HEADER_SIZE, end)
      }
    } catch (_: Throwable) {
      ""
    }
    return LiteralPatchConfirmAsk(
      generation = longField(body, "generation") ?: NO_SETTLE_RECORD_GENERATION,
      waitMs = (longField(body, "waitMs") ?: 0L).coerceIn(0L, MAX_CONFIRM_WAIT_MS),
      // Absent means LITERAL, for hosts that send no channel.
      channel = ReloadConfirmChannel.ofToken(stringField(body, "channel")),
    )
  }

  /** Encodes [payload] as a full `[0x20][size:4 BE][json]` response frame. */
  fun encodeResponse(payload: String): ByteArray {
    val bytes = payload.encodeToByteArray()
    val frame = ByteArray(FRAME_HEADER_SIZE + bytes.size)
    frame[0] = FRAME_TYPE_RELOAD_CONFIRM_RESPONSE
    frame[1] = (bytes.size ushr 24).toByte()
    frame[2] = (bytes.size ushr 16).toByte()
    frame[3] = (bytes.size ushr 8).toByte()
    frame[4] = bytes.size.toByte()
    bytes.copyInto(frame, FRAME_HEADER_SIZE)
    return frame
  }

  private const val FRAME_HEADER_SIZE: Int = 5

  private fun longField(json: String, field: String): Long? =
    Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*(-?\\d+)")
      .find(json)?.groupValues?.get(1)?.toLongOrNull()

  /** `"field":"value"` from the ask body; null when absent. */
  private fun stringField(json: String, field: String): String? =
    Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*\"([^\"]*)\"")
      .find(json)?.groupValues?.get(1)
}
