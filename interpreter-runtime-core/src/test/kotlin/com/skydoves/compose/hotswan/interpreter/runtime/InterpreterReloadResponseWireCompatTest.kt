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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire compatibility of `InterpreterReloadResponse.Ok` and its sibling frames.
 *
 * New information is added as defaulted fields on `Ok` (for example `skippedRClasses`, `message`)
 * rather than as a new sealed subclass: the Messages.kt KDoc warns that a new discriminator throws
 * on older readers. These tests pin:
 *  - a clean `Ok` round-trips and stays wire-compatible with the minimal
 *    `{"type":"ok","reloadedCount":N}` shape. It is not byte-identical (`Protocol.json` uses
 *    `encodeDefaults=true`, so the defaulted keys are emitted); older devices and IDEs read it via
 *    `ignoreUnknownKeys=true`;
 *  - a partial `Ok` round-trips with its extra fields intact;
 *  - a JSON without the newer keys decodes to the defaults (a newer IDE reading an older device);
 *  - an unknown extra key is ignored, and the other variants (RestartRequired/Failed) are unchanged.
 */
class InterpreterReloadResponseWireCompatTest {

  private fun roundTrip(r: Messages.InterpreterReloadResponse): Messages.InterpreterReloadResponse =
    Protocol.decodeInterpreterReloadResponse(Protocol.encodeInterpreterReloadResponse(r))

  @Test fun `clean Ok round-trips and is wire-compatible with the pre-59 shape`() {
    val ok = Messages.InterpreterReloadResponse.Ok(reloadedCount = 3)
    val back = roundTrip(ok)
    assertEquals(ok, back)
    back as Messages.InterpreterReloadResponse.Ok
    assertEquals(3, back.reloadedCount)
    assertTrue(back.skippedRClasses.isEmpty())
    assertEquals("", back.message)
    // The actual wire bytes: encodeDefaults=true puts the defaulted keys on the wire, so the reply
    // differs from the minimal `{"type":"ok","reloadedCount":3}`. Wire-compatible (old readers use
    // ignoreUnknownKeys), not byte-identical.
    val json = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue(
      "clean Ok serializes the defaulted keys (encodeDefaults=true): $json",
      json.contains("skippedRClasses") && json.contains("message"),
    )
  }

  @Test fun `partial Ok round-trips with skipped classes and message`() {
    val ok = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 2,
      skippedRClasses = listOf("com/x/AKt", "com/x/BKt"),
      message = "2 class(es) reference new resources; reinstall to pick up: com/x/AKt, com/x/BKt",
    )
    val back = roundTrip(ok) as Messages.InterpreterReloadResponse.Ok
    assertEquals(2, back.reloadedCount)
    assertEquals(listOf("com/x/AKt", "com/x/BKt"), back.skippedRClasses)
    assertTrue(back.message.contains("reinstall"))
  }

  @Test fun `OLD-shape Ok JSON (no new keys) decodes to defaults`() {
    // What a device without the newer fields emits for `Ok(reloadedCount=5)`, decoded through the
    // same payload path the server and IDE use off the socket.
    val oldJson = """{"type":"ok","reloadedCount":5}"""
    val back = Protocol.decodeInterpreterReloadResponseFromPayload(
      oldJson.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(5, back.reloadedCount)
    assertTrue(back.skippedRClasses.isEmpty())
    assertEquals("", back.message)
  }

  /**
   * The device-verdict counters are additive in the same way.
   *
   * The push line's verdict comes from the app's own `structuralKeyCount` / `bodyChangedKeyCount` /
   * `rememberReinitCount` on `Ok`, because the client's `changedGroupKeys` is always empty. This
   * pins skew in both directions, since the Gradle plugin is project-pinned while the IDE plugin
   * updates independently.
   */
  @Test fun `device-verdict counters round-trip and default to -1, never 0, on an old runtime`() {
    val ok = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 3,
      appliedCount = 3,
      structuralKeyCount = 1,
      bodyChangedKeyCount = 10,
      rememberReinitCount = 0,
    )
    val back = roundTrip(ok) as Messages.InterpreterReloadResponse.Ok
    assertEquals(1, back.structuralKeyCount)
    assertEquals(10, back.bodyChangedKeyCount)
    assertEquals(0, back.rememberReinitCount)

    // An `Ok` from a runtime that predates the counters must decode to -1 ("not reported"), not to
    // 0, which would read as "the app looked and found nothing changed" (a false green).
    val oldJson = """{"type":"ok","reloadedCount":5,"skippedRClasses":[],"message":"","appliedCount":5}"""
    val old = Protocol.decodeInterpreterReloadResponseFromPayload(
      oldJson.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(5, old.reloadedCount)
    assertEquals(-1, old.structuralKeyCount)
    assertEquals(-1, old.bodyChangedKeyCount)
    assertEquals(-1, old.rememberReinitCount)

    // The other skew direction: an old reader (`ignoreUnknownKeys`) still parses a new `Ok`.
    val newJson = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue("the counters must actually be on the wire: $newJson", newJson.contains("structuralKeyCount"))
    // The Gradle task has no `:protocol` on its classpath and reads these with a hand-rolled
    // `"key"\s*:\s*(-?\d+)` regex (`HotReloadTask.extractJsonInt`): pin that the emitted shape
    // matches it, negatives included.
    for (key in listOf("structuralKeyCount", "bodyChangedKeyCount", "rememberReinitCount")) {
      assertTrue(
        "`$key` must be a bare JSON int for HotReloadTask.extractJsonInt: $newJson",
        Regex("\"$key\"\\s*:\\s*(-?\\d+)").containsMatchIn(newJson),
      )
    }
    val notReported = String(
      Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Ok(reloadedCount = 1)),
      Charsets.UTF_8,
    )
    assertTrue(
      "the -1 sentinel must survive the same regex, sign included: $notReported",
      Regex("\"structuralKeyCount\"\\s*:\\s*(-?\\d+)").find(notReported)?.groupValues?.get(1) == "-1",
    )
  }

  /**
   * The keyless and static-init change counters, which keep the verdict line from claiming that
   * nothing changed.
   *
   * `keylessBodyChangedClasses` (a `lambda$N$M` composable-lambda helper or an inner lambda's
   * `invoke`, for which Compose >= 1.9 emits no `@FunctionKeyMeta`) and `staticInitChangedClasses`
   * (a top-level `val PrimaryColor = Color(0x…)`) are counted on the device. Without them on the
   * reply the pusher sees `structural=0, bodyChanged=0, reinit=0` and reports that nothing on
   * screen can have changed over a reload that did change something.
   *
   * Both skew directions matter, as for every field above: the Gradle plugin is project-pinned
   * while the app's runtime is whatever the project resolved.
   */
  @Test fun `the unkeyed change counters round-trip and default to -1, never 0, on an old runtime`() {
    val ok = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 1,
      appliedCount = 1,
      structuralKeyCount = 0,
      bodyChangedKeyCount = 0,
      rememberReinitCount = 0,
      keylessBodyChangedCount = 2,
      staticInitChangedCount = 1,
    )
    val back = roundTrip(ok) as Messages.InterpreterReloadResponse.Ok
    assertEquals(2, back.keylessBodyChangedCount)
    assertEquals(1, back.staticInitChangedCount)

    // A runtime that predates only these two must decode them to -1. `0` would read as "the app
    // looked and found no keyless change", the false-clean this pair exists to prevent.
    val oldJson = """{"type":"ok","reloadedCount":5,"skippedRClasses":[],"message":"","appliedCount":5,""" +
      """"structuralKeyCount":0,"bodyChangedKeyCount":0,"rememberReinitCount":0}"""
    val old = Protocol.decodeInterpreterReloadResponseFromPayload(
      oldJson.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals("the key counters it DID send must still be read as reported", 0, old.structuralKeyCount)
    assertEquals(-1, old.keylessBodyChangedCount)
    assertEquals(-1, old.staticInitChangedCount)

    // The other direction: an old host (`ignoreUnknownKeys`) still parses a new reply. Pinned on the
    // bytes, since otherwise the whole frame would fail to decode and take the reload's report with it.
    val newJson = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue("both counters must be on the wire: $newJson", newJson.contains("keylessBodyChangedCount"))
    assertTrue(newJson.contains("staticInitChangedCount"))
  }

  /**
   * The exact wire keys, asserted on the bytes and through the consumer's own regex.
   * `interpreter-compiler-gradle` has no `:protocol` on its classpath and scrapes these with a
   * hand-rolled `"key"\s*:\s*(-?\d+)`, so the spelling is an untyped cross-module contract: a rename
   * would compile on both sides while silently bringing back the wrong "nothing changed" sentence.
   */
  @Test fun `the unkeyed counter wire keys are exactly what the Gradle parser looks for`() {
    val json = String(
      Protocol.encodeInterpreterReloadResponse(
        Messages.InterpreterReloadResponse.Ok(
          reloadedCount = 1,
          keylessBodyChangedCount = 3,
          staticInitChangedCount = 0,
        ),
      ),
      Charsets.UTF_8,
    )

    // `HotReloadTask.extractJsonInt`, verbatim.
    fun extract(key: String): String? = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
      .find(json)?.groupValues?.get(1)
    assertEquals("3", extract("keylessBodyChangedCount"))
    assertEquals("0", extract("staticInitChangedCount"))
    // The `-1` sentinel must survive the same regex, sign included: it is what tells the host to say
    // "unknown" rather than "the app found none".
    val clean = String(
      Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Ok(reloadedCount = 1)),
      Charsets.UTF_8,
    )
    assertTrue(
      "a clean Ok must carry -1, not omit the key: $clean",
      Regex("\"keylessBodyChangedCount\"\\s*:\\s*-1").containsMatchIn(clean) &&
        Regex("\"staticInitChangedCount\"\\s*:\\s*-1").containsMatchIn(clean),
    )
  }

  /**
   * The wiring. Every test above stays green if the server's two assignments are deleted (the
   * fields still round-trip, they just never carry the device's counts). Same source-policy shape as
   * `the server actually collects reconciled methods into the reply`.
   */
  @Test fun `the server actually sends the unkeyed change counters it already computes`() {
    val src = serverSource()
    assertTrue(
      "HotSwanV2Server no longer puts the keyless-body count on the reply — the verdict line goes " +
        "back to reporting a keyless edit as 'nothing on screen can have changed'",
      Regex("""keylessBodyChangedCount\s*=\s*keylessBodyChangedClasses\.size""").containsMatchIn(src),
    )
    assertTrue(
      "…and the same for the <clinit> count (a theme-token edit)",
      Regex("""staticInitChangedCount\s*=\s*staticInitChangedClasses\.size""").containsMatchIn(src),
    )
    // Guards the guard: if the two sets were themselves renamed away, the regexes above would pass
    // vacuously against a reply that carries a constant.
    assertTrue(
      "the aggregation these counts describe must still exist",
      src.contains("keylessBodyChangedClasses += delta.keylessBodyChangedClasses") &&
        src.contains("staticInitChangedClasses += delta.staticInitChangedClasses"),
    )
  }

  @Test fun `unknown extra key is ignored and other variants unaffected`() {
    val futureJson = """{"type":"ok","reloadedCount":1,"skippedRClasses":[],"message":"","someFutureKey":42}"""
    val back = Protocol.decodeInterpreterReloadResponseFromPayload(
      futureJson.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(1, back.reloadedCount)

    val rr = roundTrip(Messages.InterpreterReloadResponse.RestartRequired("buildId mismatch"))
    assertTrue(rr is Messages.InterpreterReloadResponse.RestartRequired)
    assertEquals("buildId mismatch", (rr as Messages.InterpreterReloadResponse.RestartRequired).reason)

    val f = roundTrip(Messages.InterpreterReloadResponse.Failed("boom"))
    assertEquals("boom", (f as Messages.InterpreterReloadResponse.Failed).message)
  }

  /**
   * `processSessionId` is additive in the same way as `appliedCount`.
   *
   * It names the app process that took the push, so the pusher can stamp its already-delivered
   * record with a checkable claim. The distinction that matters is `""` (this runtime does not
   * report it, an older device) versus any real id: a pusher must read the first as "cannot prove"
   * and stop dropping classes, never as a session that happens to differ.
   */
  @Test fun `processSessionId round-trips and an OLD-shape Ok decodes to the not-reported sentinel`() {
    val ok = Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, processSessionId = "sess-9f2c")
    assertEquals("sess-9f2c", (roundTrip(ok) as Messages.InterpreterReloadResponse.Ok).processSessionId)

    // A device whose runtime predates the field emits no key at all.
    val oldJson = """{"type":"ok","reloadedCount":5,"skippedRClasses":[],"message":""}"""
    val back = Protocol.decodeInterpreterReloadResponseFromPayload(oldJson.toByteArray(Charsets.UTF_8))
      as Messages.InterpreterReloadResponse.Ok
    assertEquals("absent ⇒ the not-reported sentinel, never a spurious id", "", back.processSessionId)
    assertEquals(5, back.reloadedCount)

    // And the field IS on the wire for a current runtime (encodeDefaults=true), so the Gradle
    // side's hand-rolled `extractJsonString(response, "processSessionId")` finds it.
    val json = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue("processSessionId must be serialized: $json", json.contains("\"processSessionId\":\"sess-9f2c\""))
  }

  /**
   * The heartbeat is the pusher's pre-push probe because every runtime already answers it. An older
   * runtime's heartbeat carries no id and must decode to `""`.
   */
  @Test fun `Heartbeat carries a session id and an old heartbeat decodes to blank`() {
    val hb = Messages.Heartbeat(timestamp = 1770000000000L, sessionId = "sess-abc")
    val back = Protocol.decodeHeartbeat(Protocol.encodeHeartbeat(hb))
    assertEquals("sess-abc", back.sessionId)
    assertEquals(1770000000000L, back.timestamp)
    val json = String(Protocol.encodeHeartbeat(hb), Charsets.UTF_8)
    assertTrue("sessionId must be on the wire: $json", json.contains("\"sessionId\":\"sess-abc\""))
    assertEquals("", Messages.Heartbeat(timestamp = 1L).sessionId)
  }

  /**
   * `reloadGeneration` is both the correlation key and the capability signal.
   *
   * The reply is written before the recompose is posted, so the confirmation has to be a second
   * round-trip; this field names the reload it should report on. `-1` is what an older runtime
   * yields, and the pusher must read it as "do not ask": an old server answers an unknown frame
   * type with a `Failed` and closes, so probing it costs a connection for an answer that never comes.
   */
  @Test fun `reloadGeneration round-trips and an OLD-shape Ok decodes to the do-not-ask sentinel`() {
    val ok = Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, reloadGeneration = 42)
    assertEquals(42L, (roundTrip(ok) as Messages.InterpreterReloadResponse.Ok).reloadGeneration)

    val oldJson = """{"type":"ok","reloadedCount":5,"skippedRClasses":[],"message":"","processSessionId":"s"}"""
    val back = Protocol.decodeInterpreterReloadResponseFromPayload(oldJson.toByteArray(Charsets.UTF_8))
      as Messages.InterpreterReloadResponse.Ok
    assertEquals("absent ⇒ do not ask, never generation 0", -1L, back.reloadGeneration)

    // On the wire for a current runtime, so the pusher's hand-rolled extractor finds it. Generation
    // 0 must be distinguishable from "absent": the first reload of a process is generation 1, so 0
    // can only ever come from a runtime that reported one.
    val json = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue("reloadGeneration must be serialized: $json", json.contains("\"reloadGeneration\":42"))
  }

  /**
   * The confirm frames are their own wire pair, and their defaults all read as "unproven".
   *
   * A confirmation must never turn a working reload red, so every field on the default-constructed
   * reply must read as "nothing was established": a garbled or truncated answer decodes to exactly
   * this.
   */
  @Test fun `ReloadConfirm defaults are all UNPROVEN, and the pair round-trips`() {
    val blank = Messages.ReloadConfirm()
    assertFalse("a default reply must not claim a settle", blank.settled)
    assertEquals("and must not read as 'Compose caught nothing'", -1, blank.caughtCount)
    assertEquals(-1L, blank.generation)
    assertEquals(-1L, blank.settleMs)
    assertEquals("", blank.firstErrorClass)

    val confirm = Messages.ReloadConfirm(
      generation = 11,
      settled = true,
      recomposerIdle = true,
      settleMs = 326,
      caughtCount = 1,
      firstErrorClass = "java.lang.ClassCastException",
      firstErrorMessage = "Fn1",
    )
    val frame = Protocol.encodeReloadConfirmResponse(confirm)
    assertEquals(Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, frame[0])
    assertEquals(confirm, Protocol.decodeReloadConfirmFromPayload(frame.copyOfRange(5, frame.size)))

    val ask = Messages.ReloadConfirmRequest(generation = 11, waitMs = 3_000)
    val askFrame = Protocol.encodeReloadConfirmRequest(ask)
    assertEquals(Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST, askFrame[0])
    assertEquals(ask, Protocol.decodeReloadConfirmRequestFromPayload(askFrame.copyOfRange(5, askFrame.size)))

    // A garbled ask must degrade to "answer immediately about whatever you have", never throw on
    // the connection thread: the pusher is already past the point where anything can be undone.
    val junk = Protocol.decodeReloadConfirmRequestFromPayload("not json".toByteArray(Charsets.UTF_8))
    assertEquals(-1L, junk.generation)
    assertEquals("a garbled ask must never license a blocking wait", 0L, junk.waitMs)
  }

  /**
   * The reconciliation channel, and why it is not `message`.
   *
   * The pusher renders [Messages.InterpreterReloadResponse.Ok.message] as `hotReload: partial ...`
   * in amber, meaning "part of your edit is not live". A reconciled method (a repaired `$dirty`
   * short circuit) is live and did render, so reporting it there would invert the signal on a clean
   * push.
   *
   * The field is additive like every field above it, and both skew directions matter because the
   * Gradle plugin is project-pinned while the IDE plugin updates independently.
   */
  @Test fun `reconciledMethods round-trips, defaults to empty, and never touches message`() {
    val ok = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 2,
      appliedCount = 2,
      reconciledMethods = listOf("com/x/AKt.ForYouScreen", "com/x/AKt.TopicSelection"),
    )
    val back = roundTrip(ok) as Messages.InterpreterReloadResponse.Ok
    assertEquals(listOf("com/x/AKt.ForYouScreen", "com/x/AKt.TopicSelection"), back.reconciledMethods)
    // The decision this field exists to make: a reconciliation must not arrive on the channel the
    // pusher paints amber.
    assertEquals("a reconciliation must never ride the partial channel", "", back.message)
    assertTrue(back.skippedRClasses.isEmpty())

    // A runtime without this field omits the key. It must decode to empty ("none to report"), which
    // is also what an up-to-date runtime sends on every ordinary push, so a consumer prints nothing
    // either way and no version skew can invent a reconciliation that did not happen.
    val oldJson = """{"type":"ok","reloadedCount":5,"skippedRClasses":[],"message":"","appliedCount":5}"""
    val old = Protocol.decodeInterpreterReloadResponseFromPayload(
      oldJson.toByteArray(Charsets.UTF_8),
    ) as Messages.InterpreterReloadResponse.Ok
    assertTrue("an old runtime must report NO reconciliation, not an unknown one", old.reconciledMethods.isEmpty())
  }

  /**
   * The exact wire key, asserted on the bytes. `HotReloadTask` (a module that does not depend on
   * `protocol`) reads it with a hand-rolled `"reconciledMethods"\s*:\s*\[…\]` regex, so the name is an
   * untyped cross-module contract: renaming the Kotlin property would compile everywhere and silently
   * stop the line from ever printing. The consumer half is pinned by
   * `interpreter-compiler-gradle`'s `ReconciledMarkerTest`.
   */
  @Test fun `the reconciledMethods wire key is exactly what the Gradle parser looks for`() {
    val json = String(
      Protocol.encodeInterpreterReloadResponse(
        Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, reconciledMethods = listOf("com/x/AKt.f")),
      ),
      Charsets.UTF_8,
    )
    assertTrue("the key must be spelled `reconciledMethods`: $json", json.contains("\"reconciledMethods\""))
    assertEquals(
      "the Gradle side's own regex must find it in these bytes",
      listOf("com/x/AKt.f"),
      Regex("\"reconciledMethods\"\\s*:\\s*\\[([^\\]]*)\\]").find(json)?.groupValues?.get(1)
        ?.let { body -> Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(body).map { it.groupValues[1] }.toList() },
    )
    // `encodeDefaults = true` ⇒ a clean Ok emits the key as an empty array, never omits it.
    val clean = String(
      Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Ok(reloadedCount = 1)),
      Charsets.UTF_8,
    )
    assertTrue("a clean Ok still carries the key, empty: $clean", clean.contains("\"reconciledMethods\":[]"))
  }

  /**
   * The wiring. `HotSwanV2Server` must copy each class's `delta.reconciledMethods` into the reply;
   * deleting that one line leaves every test above green (the field still round-trips, it is just
   * always empty) and the user never learns their body was rewritten. Same source-policy shape as
   * `DurableLogContractTest`.
   */
  @Test fun `the server actually collects reconciled methods into the reply`() {
    val src = serverSource()
    assertTrue(
      "HotSwanV2Server no longer accumulates `delta.reconciledMethods` — the reply field would be " +
        "permanently empty and the user would never learn their body was rewritten",
      src.contains("reconciledMethods += delta.reconciledMethods"),
    )
    assertTrue(
      "…and no longer puts them on the reply",
      Regex("""reconciledMethods\s*=\s*reconciledMethods""").containsMatchIn(src),
    )
  }

  // ── refused classes, own-invalidation errors and literal read counts ──────────────────────

  @Test fun `refusedClasses round-trips, defaults to empty, and an OLD-shape Ok still decodes`() {
    val named = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 2,
      appliedCount = 0,
      refusedClasses = listOf("a/State", "a/Holder"),
    )
    val back = Protocol.decodeInterpreterReloadResponse(Protocol.encodeInterpreterReloadResponse(named))
      as Messages.InterpreterReloadResponse.Ok
    assertEquals(listOf("a/State", "a/Holder"), back.refusedClasses)
    // `encodeDefaults = true` ⇒ the key is always present, so the Gradle side's regex parser can
    // rely on it; and it must be empty on a clean push, because its only consumer subtracts it.
    val clean = String(
      Protocol.encodeInterpreterReloadResponse(Messages.InterpreterReloadResponse.Ok(reloadedCount = 1)),
      Charsets.UTF_8,
    )
    assertTrue("a clean Ok carries the key, empty: $clean", clean.contains("\"refusedClasses\":[]"))
    // An older runtime omits it entirely: the consumer must then subtract nothing (fail-safe), not
    // crash, and not treat absence as "everything was refused".
    val oldShape = """{"type":"ok","reloadedCount":3,"skippedRClasses":[],"message":""}"""
    val decoded = Protocol.decodeInterpreterReloadResponseFromPayload(oldShape.toByteArray(Charsets.UTF_8))
      as Messages.InterpreterReloadResponse.Ok
    assertTrue("absence must mean 'nothing to subtract'", decoded.refusedClasses.isEmpty())
    assertEquals("…and appliedCount stays the DID-NOT-REPORT sentinel", -1, decoded.appliedCount)
  }

  @Test fun `the refusedClasses wire key is exactly what the Gradle parser looks for`() {
    // `interpreter-compiler-gradle` cannot depend on `:protocol`, so it scrapes the key by name with
    // its own regex. A rename here is invisible to both compilers and silently breaks that parse.
    val json = String(
      Protocol.encodeInterpreterReloadResponse(
        Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, refusedClasses = listOf("a/X")),
      ),
      Charsets.UTF_8,
    )
    assertTrue(json, Regex(""""refusedClasses"\s*:\s*\[""").containsMatchIn(json))
    assertTrue(json, Regex(""""appliedCount"\s*:\s*-?\d+""").containsMatchIn(json))
  }

  @Test fun `ReloadConfirm's new fields round-trip and default to the UNPROVEN sentinels`() {
    val emptyFrame = Protocol.encodeReloadConfirmResponse(Messages.ReloadConfirm())
    val empty = Protocol.decodeReloadConfirmFromPayload(emptyFrame.copyOfRange(5, emptyFrame.size))
    assertEquals("no accusation by default", "", empty.invalidationError)
    assertEquals("not a literal patch ⇒ not measured, never 0", -1, empty.literalKeysPatched)
    assertEquals(-1, empty.literalKeysObserved)

    val full = Messages.ReloadConfirm(
      generation = 5,
      settled = true,
      recomposerIdle = true,
      settleMs = 90,
      caughtCount = 1,
      invalidationError = "java.lang.IllegalStateException: boom",
      literalKeysPatched = 4,
      literalKeysObserved = 1,
    )
    val fullFrame = Protocol.encodeReloadConfirmResponse(full)
    assertEquals(full, Protocol.decodeReloadConfirmFromPayload(fullFrame.copyOfRange(5, fullFrame.size)))
  }

  @Test fun `an OLD-shape ReloadConfirm body decodes to the new fields' UNPROVEN defaults`() {
    // An older runtime answers the confirm frame without the three newer keys. The pusher must read
    // "nothing to report", never "nothing was wrong" and never "0 observed".
    val old = """{"generation":4,"settled":true,"recomposerIdle":true,"settleMs":120,"caughtCount":0,""" +
      """"firstErrorClass":"","firstErrorMessage":""}"""
    val back = Protocol.decodeReloadConfirmFromPayload(old.toByteArray(Charsets.UTF_8))
    assertEquals("", back.invalidationError)
    assertEquals(-1, back.literalKeysPatched)
    assertEquals(-1, back.literalKeysObserved)
    // An older runtime cannot demand a restart, and the absent key must never read as one: a
    // spurious restart costs the user their whole session.
    assertEquals("", back.restartReason)
    assertTrue("…and the reload it describes is still clean", back.settled && back.caughtCount == 0)
  }

  /**
   * The restart demand round-trips, and its key is on the wire under the exact name the Gradle
   * pusher's hand-rolled regex looks for.
   *
   * `:interpreter-compiler-gradle` cannot depend on `:protocol` (it scrapes the body by key name),
   * so renaming this property is invisible to both compilers and would silently drop every restart
   * demand, the same trap `refusedClasses` documents above.
   */
  @Test fun `ReloadConfirm carries a restart demand, and its wire key matches the Gradle scraper`() {
    val demanded = Messages.ReloadConfirm(
      generation = 7,
      settled = true,
      recomposerIdle = true,
      settleMs = 300,
      caughtCount = 1,
      firstErrorClass = "java.lang.ArrayIndexOutOfBoundsException",
      restartReason = "HotSwan: the recompose after the last reload failed with …",
    )
    val frame = Protocol.encodeReloadConfirmResponse(demanded)
    val body = String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)
    assertEquals(demanded, Protocol.decodeReloadConfirmFromPayload(frame.copyOfRange(5, frame.size)))
    assertTrue(
      "the key must be a bare quoted string for HotReloadTask.confirmString: $body",
      Regex(""""restartReason"\s*:\s*"""").containsMatchIn(body),
    )
    // Default stays the not-demanded sentinel.
    assertEquals("", Messages.ReloadConfirm().restartReason)
  }

  /**
   * The half of the compatibility convention that is not "add a defaulted field" (see the
   * `invalidationError` KDoc in `Messages.kt`): a pusher older than `restartReason` cannot see the
   * demand, so the fields it does read must already lead it to a safe verdict.
   *
   * They do by construction: the runtime only demands a restart for a throwable Compose caught, so
   * that throwable is in `getCurrentErrors()` and `caughtCount >= 1`, and an old pusher prints
   * `not-rendered`. It loses the restart offer but never shows a false green.
   */
  @Test fun `an OLD pusher that cannot read restartReason still lands on not-rendered`() {
    val demanded = Messages.ReloadConfirm(
      generation = 7,
      settled = true,
      caughtCount = 1,
      firstErrorClass = "java.lang.ArrayIndexOutOfBoundsException",
      restartReason = "HotSwan: …",
    )
    assertTrue(
      "a restart demand must never ride a reply whose old fields read as clean",
      demanded.settled && demanded.caughtCount > 0,
    )
  }

  @Test fun `LiteralPatchResponse carries a generation, and an OLD reply decodes to do-not-ask`() {
    val withGen = Messages.LiteralPatchResponse(ok = true, patched = 3, reloadGeneration = 11)
    val back = Protocol.decodeLiteralPatchResponse(Protocol.encodeLiteralPatchResponse(withGen))
    assertEquals(11L, back.reloadGeneration)
    // The capability signal: a pusher reading `-1` must not open the confirm socket at all.
    assertEquals(-1L, Messages.LiteralPatchResponse(ok = true, patched = 1).reloadGeneration)
    val oldFrame = Protocol.encodeLiteralPatchResponse(Messages.LiteralPatchResponse(ok = true, patched = 2))
    val decodedOld = Protocol.decodeLiteralPatchResponse(oldFrame)
    assertEquals("an older runtime's reply must read as do-not-ask", -1L, decodedOld.reloadGeneration)
    // …and the key must be on the wire for the IDE's hand-rolled regex parser to find.
    assertTrue(
      String(oldFrame, Charsets.UTF_8),
      Regex(""""reloadGeneration"\s*:\s*-?\d+""").containsMatchIn(String(oldFrame, Charsets.UTF_8)),
    )
  }

  @Test fun `the server actually names the classes it refused, and arms the literal read probe`() {
    // Same source-policy shape as the reconciledMethods wiring test above, for the same reason:
    // every round-trip test stays green when the producer line is deleted, because the field simply
    // becomes permanently empty.
    //
    // This is a rename guard, not a behaviour guard: `if (false) refusedClasses += internalName`
    // satisfies it. The behaviour itself is pinned by `OwnInvalidationFailureTest`'s driven
    // `handleReload`; this only stops a rename from making that test's producer unreachable.
    val src = serverSource()
    assertTrue(
      "HotSwanV2Server no longer collects the refused class names — `refusedClasses` would be " +
        "permanently empty and the pusher would promote a refused class as delivered again",
      src.contains("refusedClasses += internalName"),
    )
    assertTrue(
      "…and no longer puts them on the reply",
      Regex("""refusedClasses\s*=\s*\(?refusedClasses""").containsMatchIn(src),
    )
    // The same guard for the withholding wiring. Each of these three lines can be deleted with every
    // other test staying green, and each deletion breaks something different: dropping the partition
    // re-installs the lambdas of a declined method (a crash), dropping the revert leaves an earlier
    // reload's lambda newer than the parent rolled back under it, and dropping the reply entry makes
    // the pusher record a withheld class as delivered so it is never re-sent.
    assertTrue(
      "HotSwanV2Server no longer partitions the batch by the declined closure — a declined method's " +
        "lambdas would be installed over the retained installed-build body again",
      Regex("""DeclinedClosurePartition\.partition""").containsMatchIn(src),
    )
    assertTrue(
      "…no longer rolls the withheld classes back to the installed build",
      Regex("""classTable\.revertToBaseline\(""").containsMatchIn(src),
    )
    assertTrue(
      "…and no longer names the withheld classes on the reply, so the pusher would promote them " +
        "as delivered and never re-send them; nor the classes of a file held back for want of a rebuild",
      Regex("""refusedClasses\s*=\s*\(refusedClasses \+ withheldLambdaClasses \+ heldBackClasses\)""").containsMatchIn(src),
    )
    assertTrue(
      "the literal fast path no longer arms the read probe — `literalKeysObserved` would be -1 forever",
      src.contains("Interpreter.armLiteralReadProbe()"),
    )
    assertTrue(
      "…and no longer records our own invalidation throwable on either path",
      Regex("""describeOwnFailure\(e\)""").findAll(src).count() >= 2,
    )
  }

  private fun serverSource(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/runtime/HotSwanV2Server.kt"
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      java.io.File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      java.io.File(dir, "interpreter-runtime-core/$rel").takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("HotSwanV2Server.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
