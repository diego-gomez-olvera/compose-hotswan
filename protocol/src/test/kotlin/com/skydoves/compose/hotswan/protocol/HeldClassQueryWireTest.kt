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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The held-class query's wire contract (frames `0x21`/`0x22`).
 *
 * A session's first push carries the whole module, because the host's already-delivered filters only
 * apply after a successful push; an app whose heap cannot take that frame refuses it and gets an identical
 * push next time. The device usually already holds most of those classes, and this frame pair is how it
 * says so. Three properties matter, and each has a test here:
 *
 *  1. The reply is a skip list. Every degradation (a truncated body, an unknown key, a runtime that omits
 *     a field) must yield fewer skips, i.e. a bigger push. The inverse encoding would turn each of them
 *     into a silently withheld edit.
 *  2. Additive, defaulted fields only: an older peer's payload decodes, and a newer peer's extra keys are
 *     ignored.
 *  3. The Gradle plugin parses this reply with regexes, so the wire keys are a contract no compiler
 *     checks. They are pinned here against a copy of the parser that reads them.
 */
class HeldClassQueryWireTest {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  // ── frame ids ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun `the query and reply own 0x21 and 0x22, and collide with nothing`() {
    assertEquals(0x21.toByte(), Protocol.FRAME_TYPE_HELD_CLASS_QUERY)
    assertEquals(0x22.toByte(), Protocol.FRAME_TYPE_HELD_CLASS_REPLY)
    // A frame-id collision is not a compile error: the decoder would silently dispatch one frame's
    // payload to another frame's handler. So it is a test.
    val taken = listOf(
      Protocol.FRAME_TYPE_RELOAD_REQUEST, Protocol.FRAME_TYPE_RELOAD_RESPONSE,
      Protocol.FRAME_TYPE_HEARTBEAT, Protocol.FRAME_TYPE_SHUTDOWN,
      Protocol.FRAME_TYPE_BATCH_BEGIN, Protocol.FRAME_TYPE_BATCH_END,
      Protocol.FRAME_TYPE_VERSION_REQUEST, Protocol.FRAME_TYPE_VERSION_RESPONSE,
      Protocol.FRAME_TYPE_RESOURCE_RELOAD_REQUEST, Protocol.FRAME_TYPE_RESOURCE_RELOAD_RESPONSE,
      Protocol.FRAME_TYPE_POST_RELOAD_CHECK, Protocol.FRAME_TYPE_POST_RELOAD_STATUS,
      Protocol.FRAME_TYPE_INSPECTOR_REQUEST, Protocol.FRAME_TYPE_INSPECTOR_DATA,
      Protocol.FRAME_TYPE_LITERAL_PATCH, Protocol.FRAME_TYPE_LITERAL_PATCH_RESPONSE,
      Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST, Protocol.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE,
      Protocol.FRAME_TYPE_STATS_REQUEST, Protocol.FRAME_TYPE_STATS_RESPONSE,
      Protocol.FRAME_TYPE_RELOAD_HEALTH_REQUEST, Protocol.FRAME_TYPE_RELOAD_HEALTH_RESPONSE,
      Protocol.FRAME_TYPE_SEMANTICS_REQUEST, Protocol.FRAME_TYPE_SEMANTICS_DATA,
      Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST, Protocol.FRAME_TYPE_INPUT_ACTION_RESPONSE,
      Protocol.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST, Protocol.FRAME_TYPE_OPSTREAM_RELOAD_RESPONSE,
      Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST, Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE,
      Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE,
    )
    assertTrue("0x21 is already taken", Protocol.FRAME_TYPE_HELD_CLASS_QUERY !in taken)
    assertTrue("0x22 is already taken", Protocol.FRAME_TYPE_HELD_CLASS_REPLY !in taken)
    assertNotEquals(Protocol.FRAME_TYPE_HELD_CLASS_QUERY, Protocol.FRAME_TYPE_HELD_CLASS_REPLY)
  }

  // ── round trips ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun `a query round-trips its digests, and the frame carries the query type`() {
    val query = Messages.HeldClassQuery(
      digests = linkedMapOf(
        "com/example/app/ui/screens/IntroDialogKt" to "a".repeat(64),
        "com/example/app/App\$Companion\$forgetAccount\$1" to "b".repeat(64),
      ),
    )
    val frame = Protocol.encodeHeldClassQuery(query)
    assertEquals(Protocol.FRAME_TYPE_HELD_CLASS_QUERY, frame[0])
    assertEquals(query, Protocol.decodeHeldClassQuery(frame))
  }

  @Test
  fun `a reply round-trips its session and held list, and the frame carries the reply type`() {
    val reply = Messages.HeldClassReply(
      sessionId = "3f2a-session",
      held = listOf("a/B", "a/B\$Inner", "a/CKt"),
    )
    val frame = Protocol.encodeHeldClassReply(reply)
    assertEquals(Protocol.FRAME_TYPE_HELD_CLASS_REPLY, frame[0])
    assertEquals(reply, Protocol.decodeHeldClassReply(frame))
  }

  @Test
  fun `an empty query and an empty reply are legal, and mean nothing to skip`() {
    // The empty reply is the shape every failure of this exchange degrades to, so it must be a
    // first-class value, not an error: it means "skip nothing", i.e. a full push.
    assertEquals(emptyList<String>(), Protocol.decodeHeldClassReply(Protocol.encodeHeldClassReply(Messages.HeldClassReply())).held)
    assertEquals(emptyMap<String, String>(), Protocol.decodeHeldClassQuery(Protocol.encodeHeldClassQuery(Messages.HeldClassQuery())).digests)
  }

  // ── version skew, both directions ───────────────────────────────────────────────────────────

  @Test
  fun `a reply from a runtime that predates the session field decodes to the empty sentinel`() {
    // `""` is what the pusher reads as "cannot prove which process answered", and it then skips
    // nothing. Decoding a missing key to anything else, or failing to decode it, would turn a version
    // skew into either a stale screen or a failed build.
    val old = """{"held":["a/B"]}"""
    val decoded = Protocol.decodeHeldClassReplyFromPayload(old.toByteArray(Charsets.UTF_8))
    assertEquals("", decoded.sessionId)
    assertEquals(listOf("a/B"), decoded.held)
  }

  @Test
  fun `a reply from a NEWER runtime carrying keys this build has never heard of still decodes`() {
    val future = """{"sessionId":"s-1","held":["a/B"],"heldBytes":12345,"baselineGeneration":"x"}"""
    val decoded = Protocol.decodeHeldClassReplyFromPayload(future.toByteArray(Charsets.UTF_8))
    assertEquals("s-1", decoded.sessionId)
    assertEquals(listOf("a/B"), decoded.held)
  }

  /** The strongest backward-compat shape available: decode a current reply into an old host's type. */
  @Serializable
  private data class OldHostReply(val held: List<String> = emptyList())

  @Test
  fun `a host that only knows the held list can still read a current reply`() {
    val frame = Protocol.encodeHeldClassReply(Messages.HeldClassReply(sessionId = "s-9", held = listOf("a/B")))
    // `[type:1][size:4 BE][payload]`: the payload is everything past the 5-byte header.
    val current = String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)
    assertEquals(listOf("a/B"), json.decodeFromString<OldHostReply>(current).held)
  }

  // ── the key names the Gradle plugin greps for ───────────────────────────────────────────────

  @Test
  fun `the reply wire keys are exactly what the Gradle parser looks for`() {
    // `:interpreter-compiler-gradle` has `:protocol` on its classpath but deliberately reads this reply
    // with regexes; see `HotReloadTask.extractJsonStringArray` for why (never throw across
    // independently released peers, and no kotlinx-serialization class loading in the consumer's shared
    // buildscript classloader). A key rename is therefore invisible to every compiler and would
    // silently stop all skipping.
    //
    // This module cannot depend on the consumer, so the parsers below are copies: they pin the reply
    // shape, not the consumer's code. `:testbench`'s `WireParityTest` runs the shipped parsers from the
    // real jar over these same encoder outputs and would catch a drift in the regex itself. Keep both:
    // this one is fast and lives with the encoder.
    val replyFrame = Protocol.encodeHeldClassReply(
      Messages.HeldClassReply(sessionId = "sess-42", held = listOf("a/B", "a/C\$1")),
    )
    val wire = String(replyFrame.copyOfRange(5, replyFrame.size), Charsets.UTF_8)
    // HotReloadTask.extractJsonString, verbatim.
    val sessionId = Regex("\"" + Regex.escape("sessionId") + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
      .find(wire)?.groupValues?.get(1)
    assertEquals("sess-42", sessionId)
    // HotReloadTask.extractJsonStringArray, verbatim.
    val body = Regex("\"" + Regex.escape("held") + "\"\\s*:\\s*\\[([^\\]]*)\\]").find(wire)?.groupValues?.get(1)
    val held = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(body.orEmpty()).map { it.groupValues[1] }.toList()
    assertEquals(listOf("a/B", "a/C\$1"), held)
    // With `encodeDefaults = true` a default-valued reply still puts both keys on the wire, so the
    // regex parser sees "the app answered and holds nothing", never "the key was missing".
    val emptyFrame = Protocol.encodeHeldClassReply(Messages.HeldClassReply())
    val empty = String(emptyFrame.copyOfRange(5, emptyFrame.size), Charsets.UTF_8)
    assertTrue("sessionId must always be present: $empty", empty.contains("\"sessionId\""))
    assertTrue("held must always be present: $empty", empty.contains("\"held\""))
  }

  @Test
  fun `the query wire keys match what the plugin writes by hand`() {
    // The plugin builds the 0x21 body itself (`heldClassQueryPayload`), so the key name is a
    // contract in the other direction: this asserts the shape that decoder expects.
    val queryFrame = Protocol.encodeHeldClassQuery(Messages.HeldClassQuery(mapOf("a/B" to "ff".repeat(32))))
    val wire = String(queryFrame.copyOfRange(5, queryFrame.size), Charsets.UTF_8)
    assertTrue("the map must live under `digests`: $wire", wire.contains("\"digests\""))
    val handWritten = """{"digests":{"a/B":"${"ff".repeat(32)}"}}"""
    assertEquals(
      Messages.HeldClassQuery(mapOf("a/B" to "ff".repeat(32))),
      Protocol.decodeHeldClassQueryFromPayload(handWritten.toByteArray(Charsets.UTF_8)),
    )
  }
}
