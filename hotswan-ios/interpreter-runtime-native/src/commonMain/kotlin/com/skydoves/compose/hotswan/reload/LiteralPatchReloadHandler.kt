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
 * Applies one decoded literal-patch request to the runtime's literal map and returns the merged count.
 * Supplied by the consumer; runs synchronously inside [LiteralPatchReloadHandler]'s compose-thread hop.
 */
typealias LiteralPatchApplier = (request: LiteralPatchReloadRequest) -> Int

/**
 * The generation the last apply armed, read in the same compose-thread hop and reported in the `0x10` reply
 * for the `0x1F` render confirm. A batch that armed nothing must report [LiteralPatchReloadCodec.NO_GENERATION],
 * never the previous patch's number.
 */
typealias LiteralPatchGenerationProbe = () -> Long

/**
 * Receive side of the LITERAL_PATCH wire (`0x0F` request, `0x10` reply); the sibling of
 * [OpStreamReloadHandler]. The applier runs synchronously on the Compose main thread via [runOnComposeThread].
 *
 * Replies `ok=false` (nothing merged) on a decode failure, when this image no longer owns the port file
 * (a superseded image would still report its keys as patched), or when the applier throws. Otherwise
 * `ok=true` with the merged count and the generation to confirm against. A merged patch is not proof the
 * screen changed (registered sites outlive their screens); the render confirm answers that.
 */
object LiteralPatchReloadHandler {

  /** Decodes [frame], applies it on the compose thread, and returns the `0x10` reply bytes. */
  fun handleFrame(
    frame: ByteArray,
    apply: LiteralPatchApplier,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
    generationOfLastApply: LiteralPatchGenerationProbe = { LiteralPatchReloadCodec.NO_GENERATION },
  ): ByteArray {
    val request = LiteralPatchReloadCodec.decodeRequest(frame)
      ?: return LiteralPatchReloadCodec.encodeResponse(
        LiteralPatchReloadResponse(ok = false, patched = 0, message = "LiteralPatchRequest decode failed"),
      )
    return LiteralPatchReloadCodec.encodeResponse(
      handle(request, apply, runOnComposeThread, generationOfLastApply),
    )
  }

  /** Applies an already-decoded [request]; [handleFrame] is the wire entry point. */
  fun handle(
    request: LiteralPatchReloadRequest,
    apply: LiteralPatchApplier,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
    generationOfLastApply: LiteralPatchGenerationProbe = { LiteralPatchReloadCodec.NO_GENERATION },
  ): LiteralPatchReloadResponse {
    // Same fail-open image guard as the op-stream handler.
    val ownership = HotSwanImageIdentity.ownershipVerdict()
    if (ownership is HotSwanImageOwnership.Superseded) {
      return LiteralPatchReloadResponse(
        ok = false,
        patched = 0,
        message = "superseded image: this server is image ${HotSwanImageIdentity.token}, but the port " +
          "file now names image ${ownership.ownerToken} — patching here would change nothing on screen",
      )
    }
    var patched = 0
    // Stays NO_GENERATION on a refusal or a throw.
    var generation = LiteralPatchReloadCodec.NO_GENERATION
    // Nothing may escape this ObjC block (see [OpStreamReloadHandler.handle]); the applier is injected, so
    // containment lives here.
    var threw: String? = null
    runOnComposeThread {
      try {
        patched = apply(request)
        // Read inside the hop, so no other patch can arm a newer window in between.
        generation = generationOfLastApply()
      } catch (t: Throwable) {
        threw = "applying the literal patch threw ${t::class.simpleName ?: "a throwable"}" +
          (t.message?.let { ": $it" } ?: "") +
          " — nothing was patched and the baseline is kept"
      }
    }
    threw?.let { return LiteralPatchReloadResponse(ok = false, patched = 0, message = it) }
    return LiteralPatchReloadResponse(
      ok = true,
      patched = patched,
      message = "patched $patched literal(s) via 0x0F",
      generation = generation,
    )
  }
}
