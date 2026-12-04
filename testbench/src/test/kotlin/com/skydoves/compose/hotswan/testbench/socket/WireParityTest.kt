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
package com.skydoves.compose.hotswan.testbench.socket

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64

/**
 * Runs HotSwan's two wire implementations against each other.
 *
 * The reload wire has two independent implementations:
 *
 *  - `:protocol`'s [Protocol]: kotlinx-serialization, used by the device/desktop server and by every
 *    other leg;
 *  - the Gradle pusher's hand-rolled writer and regex parsers in `HotReloadTask.kt`: a streaming JSON
 *    emitter for the `0x11` request and three regexes for the `0x12` reply.
 *
 * Neither module depends on the other's tests, so each side otherwise tests against a hand-written
 * stand-in for the other (`LargeReloadPushStreamingTest` decodes a hand-typed copy of the pusher's JSON,
 * `HeldClassQueryWireTest` re-implements the pusher's regexes) and cannot catch a drift in the other's code.
 *
 * This test holds both: the shipped pusher, loaded by [RealPusher] from the real
 * `:interpreter-compiler-gradle` jar through an isolated parent-first classloader, and `:protocol` on this
 * module's own classpath. Every assertion crosses that boundary, and nothing here writes or parses a byte
 * of the wire itself.
 *
 * The duplication stays for structural reasons, written out at their sites in `HotReloadTask.kt`: a
 * length-prefixed frame needs its size before its body, so no `encodeToStream` shape can emit one without
 * materialising it, and the reply parsers must degrade rather than throw across a plugin and a runtime
 * that ship on separate cadences. The frame ids are shared `const val`s. This test keeps the duplication
 * from drifting.
 */
class WireParityTest {

  // ── request: the pusher writes it, `:protocol` reads it ──────────────────────────────────────

  /**
   * Deliberately adversarial for a hand-rolled emitter: a non-ASCII `buildId` (the size pass and the write
   * pass must agree in bytes, not characters) that also carries every character `jsonString` escapes (a
   * quote, a backslash, a tab and a control byte), plus a nested class name carrying `$`, Base64 bodies
   * using all three of `+`, `/` and `=`, and a negative group key.
   *
   * The escaping is the half only a real decoder can check: a `startsWith` on the emitted body passes over
   * a backslash the emitter forgot to double, while `:protocol` refuses to parse it, as the device does.
   */
  private val buildId = "build-éé-\\-\"q\"-\u0009-\u0001"
  private val pluginVersion = "2.3.21"
  private val classA = ByteArray(200) { (it * 251).toByte() }
  private val classB = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
  private val interpClasses = mapOf(
    "com/app/ScreenKt" to Base64.getEncoder().encodeToString(classA),
    "com/app/Outer\$Inner" to Base64.getEncoder().encodeToString(classB),
  )
  private val changedGroupKeys = listOf(7, -22, 0, Int.MIN_VALUE, Int.MAX_VALUE)

  @Test
  fun `the frame the shipped pusher writes is the frame protocol decodes`() {
    val frame = RealPusher.frameBytes(buildId, pluginVersion, interpClasses, changedGroupKeys)

    // The type byte the pusher emits is derived from this constant rather than copied, so this asserts the
    // derivation held through compilation, not that two literals still agree.
    assertEquals(Protocol.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST, frame[0])

    // All three of `:protocol`'s request decoders, over the same real bytes. The device uses the
    // streaming one; the other two are what every non-socket caller reaches for, and a grammar the
    // streaming decoder tolerates but the eager one rejects would be a trap for exactly them.
    val payload = frame.copyOfRange(5, frame.size)
    val eager = Protocol.decodeInterpreterReloadRequestFromPayload(payload)
    val whole = Protocol.decodeInterpreterReloadRequest(frame)
    val streamed = Protocol.readInterpreterReloadRequest(ByteArrayInputStream(payload), payload.size)

    for (decoded in listOf(eager, whole)) {
      assertEquals(buildId, decoded.buildId)
      assertEquals(pluginVersion, decoded.compilerPluginVersion)
      assertEquals(interpClasses, decoded.interpClasses)
      assertEquals(changedGroupKeys, decoded.changedGroupKeys)
      assertEquals(emptySet<String>(), decoded.removedClasses)
      assertEquals(emptySet<String>(), decoded.routedToArt)
    }
    assertEquals(buildId, streamed.buildId)
    assertEquals(pluginVersion, streamed.compilerPluginVersion)
    assertEquals(changedGroupKeys, streamed.changedGroupKeys)
    assertEquals(interpClasses.keys, streamed.interpClasses.keys)
    assertArrayEquals(classA, streamed.interpClasses["com/app/ScreenKt"])
    assertArrayEquals(classB, streamed.interpClasses["com/app/Outer\$Inner"])
  }

  @Test
  fun `the length prefix the pusher declares is the payload protocol consumes`() {
    // The size pass and the write pass are separate functions over one emitter; if they disagreed by a
    // single byte the device's frame loop would desynchronise silently (the next frame would be read from
    // the middle of this one). So the prefix is checked against the streaming decoder's own idea of where
    // the frame ends, with a second frame parked behind it.
    val frame = RealPusher.frameBytes(buildId, pluginVersion, interpClasses, changedGroupKeys)
    val declared = RealPusher.requestPayloadSize(buildId, pluginVersion, interpClasses, changedGroupKeys)
    assertEquals(declared, (frame.size - 5).toLong())

    val prefix = ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF)
    assertEquals(declared, prefix.toLong())

    val trailer = Protocol.encodeHeartbeat(Messages.Heartbeat(timestamp = 42L))
    val wire = ByteArrayInputStream(frame.copyOfRange(5, frame.size) + trailer)
    Protocol.readInterpreterReloadRequest(wire, prefix)
    assertEquals(
      "the decoder must land exactly on the next frame's type byte",
      Protocol.FRAME_TYPE_HEARTBEAT,
      wire.read().toByte(),
    )
  }

  // ── reply: `:protocol` writes it, the pusher reads it ────────────────────────────────────────

  /**
   * Every reply key the pusher reads, the variant that carries it, and the value it must read back.
   *
   * The key set is checked against the pusher's real source below, so this table cannot silently fall
   * behind the code it describes; the values are checked against `:protocol`'s real encoder. Together that
   * is the whole contract: the pusher asks for a name, the encoder emits that name, and the shape the
   * encoder emits it in is one the pusher's regex can read.
   */
  private enum class Kind { STRING, INT, ARRAY }

  private data class Expect(val variant: String, val kind: Kind, val value: Any)

  private val expectations: Map<String, Expect> = mapOf(
    // `Ok`, the applied path. Distinct values throughout, so a parser that reads the right key by accident
    // (a regex matching a neighbouring field) still fails.
    "reloadedCount" to Expect("ok", Kind.INT, 7),
    "appliedCount" to Expect("ok", Kind.INT, 5),
    "structuralKeyCount" to Expect("ok", Kind.INT, 11),
    "bodyChangedKeyCount" to Expect("ok", Kind.INT, 13),
    "rememberReinitCount" to Expect("ok", Kind.INT, 17),
    "keylessBodyChangedCount" to Expect("ok", Kind.INT, 19),
    "staticInitChangedCount" to Expect("ok", Kind.INT, 23),
    // Read as a Long by the pusher (`toLongOrNull`); kept inside Int range only because
    // `RealPusher.jsonInt` narrows, and what is being pinned here is the key and its bare-int
    // shape, which `extractJsonInt`'s `(-?\d+)` reads identically at either width.
    "reloadGeneration" to Expect("ok", Kind.INT, 29),
    "processSessionId" to Expect("ok", Kind.STRING, "sess-parity-42"),
    "invalidation" to Expect("ok", Kind.STRING, "code-tokens"),
    "skippedRClasses" to Expect("ok", Kind.ARRAY, listOf("com/app/R\$id", "com/app/R\$string")),
    "reconciledMethods" to Expect("ok", Kind.ARRAY, listOf("com/app/Kt.render(I)V", "com/app/Kt.x()V")),
    "refusedClasses" to Expect("ok", Kind.ARRAY, listOf("com/app/DexResident")),
    "message" to Expect("ok", Kind.STRING, "2 class(es) skipped — reinstall for them"),
    // `RestartRequired`: the refuse path the pusher turns into a build failure naming the reason.
    "reason" to Expect("restart_required", Kind.STRING, "buildId mismatch: latched by an earlier push"),
  )

  private val okFrame = Protocol.encodeInterpreterReloadResponse(
    Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 7,
      appliedCount = 5,
      structuralKeyCount = 11,
      bodyChangedKeyCount = 13,
      rememberReinitCount = 17,
      keylessBodyChangedCount = 19,
      staticInitChangedCount = 23,
      reloadGeneration = 29L,
      processSessionId = "sess-parity-42",
      invalidation = "code-tokens",
      skippedRClasses = listOf("com/app/R\$id", "com/app/R\$string"),
      reconciledMethods = listOf("com/app/Kt.render(I)V", "com/app/Kt.x()V"),
      refusedClasses = listOf("com/app/DexResident"),
      message = "2 class(es) skipped — reinstall for them",
    ),
  )

  private val restartFrame = Protocol.encodeInterpreterReloadResponse(
    Messages.InterpreterReloadResponse.RestartRequired("buildId mismatch: latched by an earlier push"),
  )

  private val failedFrame = Protocol.encodeInterpreterReloadResponse(
    Messages.InterpreterReloadResponse.Failed("ASM parse failed for key=com/app/ScreenKt"),
  )

  private fun bodyOf(frame: ByteArray) = String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)

  private fun bodyFor(variant: String) = when (variant) {
    "ok" -> bodyOf(okFrame)
    "restart_required" -> bodyOf(restartFrame)
    else -> bodyOf(failedFrame)
  }

  @Test
  fun `every reply field the shipped pusher reads is one protocol actually emits`() {
    for ((key, expect) in expectations) {
      val body = bodyFor(expect.variant)
      val actual: Any? = when (expect.kind) {
        Kind.STRING -> RealPusher.jsonString(body, key)
        Kind.INT -> RealPusher.jsonInt(body, key)
        Kind.ARRAY -> RealPusher.jsonStringArray(body, key)
      }
      assertNotNull("the pusher read nothing for `$key` out of $body", actual)
      assertEquals("`$key` in the ${expect.variant} reply", expect.value, actual)
    }
    // `Failed.message` is the same key name on a different variant, and the pusher reads it on a path that
    // fails the build, so it gets its own assertion rather than sharing the `Ok` row.
    assertEquals(
      "ASM parse failed for key=com/app/ScreenKt",
      RealPusher.jsonString(bodyOf(failedFrame), "message"),
    )
  }

  /**
   * The half a value-only test cannot reach: that [expectations] still describes the pusher, not a
   * snapshot of it. The keys are scraped out of `HotReloadTask.kt`'s real reply-parsing call sites, so a
   * field added there without a matching `Messages` field (or renamed on either side) turns this red
   * instead of degrading to a silent `-1` on a user's machine.
   */
  @Test
  fun `the reply keys checked here are the ones the pusher actually asks for`() {
    val source = File(repoRoot(), PUSHER_SOURCE)
    assertTrue("pusher source not found at $source", source.isFile)
    val scraped = Regex("""extractJson(?:String|Int|StringArray)\(\s*response\s*,\s*"([A-Za-z0-9_]+)"\s*\)""")
      .findAll(source.readText())
      .map { it.groupValues[1] }
      .toSortedSet()

    // A scrape that matches nothing prints green in every other respect, so it is failed first and
    // by name. The floor is the count at the time of writing; it is a floor, not an equality, so
    // adding a field is caught by the set comparison below and not by an arithmetic tripwire.
    assertTrue("the scrape found no reply keys at all — the parse call shape moved", scraped.size >= 14)
    assertEquals(
      "a reply key the pusher reads is not covered by this test's expectations",
      scraped,
      expectations.keys.toSortedSet(),
    )
  }

  @Test
  fun `the three variant discriminators the pusher dispatches on are distinct`() {
    // The pusher's `when` is three `String.contains` over the whole reply body, in this order. Reproduced
    // here on purpose (the one thing in this file that copies the pusher) so the ordering assumption is
    // pinned against real encoder output.
    assertTrue(bodyOf(okFrame).contains("\"ok\""))
    assertTrue(bodyOf(restartFrame).contains("\"restart_required\""))
    assertTrue(bodyOf(failedFrame).contains("\"failed\""))

    // An `Ok` must not contain either refusal token, or a successful reload would be reported as a
    // failure. True for every field the server populates today...
    assertTrue(!bodyOf(okFrame).contains("\"restart_required\""))
    assertTrue(!bodyOf(okFrame).contains("\"failed\""))

    // ...and here is the exact boundary of that guarantee. Matching `"failed"` against the whole body looks
    // like it would collide with device-authored text quoting the word, but JSON escaping prevents it:
    // kotlinx writes `\"failed\"` inside a string value, so the bare token never appears.
    val quoted = Protocol.encodeInterpreterReloadResponse(
      Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, message = "the applier \"failed\" once"),
    )
    assertTrue(
      "a quoted refusal token inside Ok.message must stay escaped and NOT read as a Failed reply",
      !bodyOf(quoted).contains("\"failed\""),
    )

    // What does collide is narrower, and it is a real property of a `contains`-based dispatch: a string
    // value equal to the token exactly, which serialises with its own unescaped quotes. No shipped runtime
    // emits such a message, so this is a latent hazard, recorded so it is a known property of the dispatch
    // rather than a `server replied FAILED` surprise over a reload that worked.
    val exact = Protocol.encodeInterpreterReloadResponse(
      Messages.InterpreterReloadResponse.Ok(reloadedCount = 1, message = "failed"),
    )
    assertTrue(
      "recorded hazard: an Ok field whose value IS the token is indistinguishable from a refusal",
      bodyOf(exact).contains("\"failed\""),
    )
  }

  private companion object {
    const val PUSHER_SOURCE =
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/" +
        "interpreter/compiler/gradle/HotReloadTask.kt"

    /** Walk up to the build root, the way `ReleasePackagingContractTest` does. */
    fun repoRoot(): File {
      var dir: File? = File(".").absoluteFile
      while (dir != null) {
        if (File(dir, "settings.gradle.kts").isFile && File(dir, "interpreter-compiler-gradle").isDirectory) {
          return dir
        }
        dir = dir.parentFile
      }
      throw AssertionError("could not locate the build root from ${File(".").absolutePath}")
    }
  }
}
