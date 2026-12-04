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
package com.skydoves.compose.hotswan.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The interpreter `Ok` reply's process identity ([Messages.InterpreterReloadResponse.Ok.imageId]) and
 * refused-class list, and the compatibility rule that lets them ship without a coordinated rollout.
 *
 * The Android host keeps a stateful delivered set that is only valid while the process it was delivered
 * into is alive; when the app restarts, every swapped class reverts to its install-time body. The
 * identity is what lets the host detect that restart. iOS has the equivalent in
 * `OpStreamReloadResponse.Ok.imageId`.
 *
 * `Protocol.json` sets `ignoreUnknownKeys = true` and `encodeDefaults = true`, so the rule is JSON
 * additivity, not byte identity (the iOS codec needs byte identity because a positional binary codec has
 * no key names). In both directions:
 *  - a newer server's reply must still parse in an older host, and
 *  - an older server's reply must decode in a newer host as "not reported" (`null`), which is unproven:
 *    never "same process", never a success claim.
 */
class InterpreterReloadOkIdentityTest {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  /**
   * A stand-in for an older host that knows only `Ok`'s first three fields. Decoding a current reply
   * into this is the real backward-compatibility question, not a paraphrase of it.
   */
  @Serializable
  @SerialName("ok")
  private data class LegacyOk(
    val reloadedCount: Int,
    val skippedRClasses: List<String> = emptyList(),
    val message: String = "",
  )

  /**
   * The reply payload (the frame minus its `[type:1][size:4]` header). Encoded with a local `Json` that
   * has the same `ignoreUnknownKeys` and `encodeDefaults` settings as the private `Protocol.json`;
   * `a clean Ok is wire-compatible …` below cross-checks the two agree by asserting on the real frame.
   */
  private fun encode(response: Messages.InterpreterReloadResponse): String =
    json.encodeToString(response)

  // ── the identity itself ─────────────────────────────────────────────────────────────────────

  @Test fun `imageId and refusedClasses survive a round trip`() {
    val frame = Protocol.encodeInterpreterReloadResponse(
      Messages.InterpreterReloadResponse.Ok(
        reloadedCount = 1,
        message = "1 class(es) could not be swapped",
        imageId = "0xdeadbeefcafef00d@0",
        refusedClasses = listOf("com/app/UiState\$Idle"),
      ),
    )
    val decoded = Protocol.decodeInterpreterReloadResponse(frame)
      as Messages.InterpreterReloadResponse.Ok
    assertEquals(1, decoded.reloadedCount)
    assertEquals("0xdeadbeefcafef00d@0", decoded.imageId)
    assertEquals(listOf("com/app/UiState\$Idle"), decoded.refusedClasses)
  }

  /**
   * A reply with no `imageId` key (an app whose runtime predates the field) must decode to `null`,
   * "the device did not report", which the host treats as unproven. Decoding it to `""` or another
   * sentinel would let two unknowns compare equal and read as "same process, delivered set still valid".
   */
  @Test fun `an older server's reply decodes as not-reported, never as a match`() {
    val legacyPayload = """{"type":"ok","reloadedCount":3,"skippedRClasses":[],"message":""}"""
    val decoded = Protocol.decodeInterpreterReloadResponseFromPayload(
      legacyPayload.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(3, decoded.reloadedCount)
    assertNull("absent imageId MUST be null (= unproven), never a comparable value", decoded.imageId)
    assertTrue(decoded.refusedClasses.isEmpty())
    // Two unknowns must never satisfy the host's same-process test. Pinned as the rule, not as an
    // incidental property of null: `null == null` is true in Kotlin, so the host's condition must
    // require both sides to be non-null.
    val stored: String? = null
    val received: String? = decoded.imageId
    val provenSameImage = stored != null && received != null && stored == received
    assertFalse("unknown vs unknown is not a proven match", provenSameImage)
    val provenRestart = stored != null && received != null && stored != received
    assertFalse("…and it is not a proven restart either — it is simply unproven", provenRestart)
  }

  @Test fun `a default Ok reports no identity rather than a fabricated one`() {
    val ok = Messages.InterpreterReloadResponse.Ok(reloadedCount = 0)
    assertNull(ok.imageId)
    assertTrue(ok.refusedClasses.isEmpty())
  }

  // ── backward compatibility ──────────────────────────────────────────────────────────────────

  /**
   * A current reply, parsed by the older `Ok` schema. Both new keys must be ignorable, so an
   * already-shipped IDE or Gradle plugin (the Gradle side is pinned per project, so old versions stay in
   * use indefinitely) reads a rich reply exactly as it read the old one.
   */
  @Test fun `an older host parses a new reply unchanged`() {
    val payload = encode(
      Messages.InterpreterReloadResponse.Ok(
        reloadedCount = 2,
        skippedRClasses = listOf("com/app/Screen"),
        message = "reinstall needed",
        imageId = "0x0123456789abcdef@1",
        refusedClasses = listOf("com/app/UiState\$Idle", "com/app/UiState\$Busy"),
      ),
    )
    val legacy = json.decodeFromString<LegacyOk>(payload)
    assertEquals(2, legacy.reloadedCount)
    assertEquals(listOf("com/app/Screen"), legacy.skippedRClasses)
    assertEquals("reinstall needed", legacy.message)
  }

  /**
   * The sealed discriminator cannot be extended compatibly (kotlinx throws `SerializationException` on an
   * unknown subclass discriminator, and `ignoreUnknownKeys` does not cover it; see
   * `Messages.InterpreterReloadResponse`). Pinned so a new piece of data becomes another defaulted field
   * rather than a new `Ok`-like subclass.
   */
  @Test fun `the identity rides the existing ok discriminator, not a new subclass`() {
    val payload = encode(
      Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, imageId = "0xabc@0"),
    )
    assertTrue("discriminator must still be \"ok\". payload=$payload", payload.contains("\"ok\""))
    assertTrue(payload.contains("\"imageId\":\"0xabc@0\""))
  }

  /**
   * With `encodeDefaults = true` a clean `Ok` serializes the two new keys too, so the frame is
   * wire-compatible, not byte-identical (as for `skippedRClasses` / `message`). The iOS codec's
   * golden-vector rule does not transfer to JSON.
   */
  @Test fun `a clean Ok is wire-compatible but NOT byte-identical to the pre-identity frame`() {
    // Read off the real frame `Protocol` produces, so this pins the shipping encoder rather than the
    // test's local mirror of its settings.
    val frame = Protocol.encodeInterpreterReloadResponse(
      Messages.InterpreterReloadResponse.Ok(reloadedCount = 1),
    )
    val payload = String(frame, 5, frame.size - 5, Charsets.UTF_8)
    assertTrue("encodeDefaults=true serializes both new keys. payload=$payload", payload.contains("\"imageId\":null"))
    assertTrue(payload.contains("\"refusedClasses\":[]"))
    // It still parses in the old schema, which is the property that matters.
    val legacy = json.decodeFromString<LegacyOk>(payload)
    assertEquals(1, legacy.reloadedCount)
  }
}
