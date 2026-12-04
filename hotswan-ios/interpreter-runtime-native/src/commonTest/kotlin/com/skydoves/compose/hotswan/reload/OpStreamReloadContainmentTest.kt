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

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two ways a push could kill the app: an exception escaping the compose-thread hop, and unbounded
 * nested-const recursion.
 *
 * Both live at the same boundary. [OpStreamReloadHandler.handle] runs its installs inside
 * `runOnComposeThread`, which production supplies as `dispatch_sync(dispatch_get_main_queue(), block)`,
 * an Objective-C block. A Kotlin exception escaping into it is an undeclared exception at an ObjC
 * boundary, which Kotlin/Native answers with `abort()`, not with a failed reload. And
 * [OpStreamReloadCodec]'s `readConst → TAG_NESTED → readNestedOpStream → readConst` recursion needs a
 * bound: ~10 wire bytes per level against a 4 MB payload cap is ~400,000 reachable levels, and a
 * Kotlin/Native stack overflow is a guard-page SIGSEGV that `catch (Exception)` cannot see.
 */
class OpStreamReloadContainmentTest {

  @BeforeTest
  fun setUp() = IosReloadRejectionRecorder.resetForTest()

  @AfterTest
  fun tearDown() {
    IosReloadRejectionRecorder.resetForTest()
    // Leave no reason behind for the next test in this binary.
    OpStreamReloadCodec.consumeDecodeFailureReason()
  }

  private fun literalRequest(patches: Map<String, String>) = LiteralPatchReloadRequest(
    buildId = "containment",
    pluginVersion = "2.0.0",
    patches = patches,
    types = patches.mapValues { "String" },
  )

  private fun request(vararg funKeys: Int) = OpStreamReloadRequest(
    buildId = "containment",
    pluginVersion = "2.0.0",
    streams = funKeys.associateWith { OpStream(intArrayOf(1, 2), emptyArray()) },
    valueParamCounts = funKeys.associateWith { 1 },
  )

  // ── The installer may not escape the compose-thread hop ───────────────────────────────────────

  @Test
  fun anInstallerThatThrowsAnswersFailedInsteadOfEscapingTheHop() {
    val response = OpStreamReloadHandler.handle(
      request(11),
      install = { _, _, _ -> throw IllegalStateException("installer defect") },
    )
    assertTrue(response is OpStreamReloadResponse.Failed, "expected Failed, was $response")
    val message = response.message
    assertTrue("IllegalStateException" in message, message)
    assertTrue("installer defect" in message, message)
    assertTrue("baseline is kept" in message, message)
  }

  @Test
  fun aThrowFromTheHopIsContainedEvenWhenItRunsInsideARealSynchronousExecutor() {
    // The production executor takes the block and runs it; the containment must be inside that block,
    // not around the call to it (a `dispatch_sync` bridge has no Kotlin frame to catch in).
    var ranInsideExecutor = false
    val response = OpStreamReloadHandler.handle(
      request(12),
      install = { _, _, _ -> throw RuntimeException("boom") },
      runOnComposeThread = { block ->
        ranInsideExecutor = true
        block() // if anything escaped here, a real dispatch_sync would abort() the process
      },
    )
    assertTrue(ranInsideExecutor)
    assertTrue(response is OpStreamReloadResponse.Failed, "expected Failed, was $response")
  }

  @Test
  fun aThrowingInstallLeavesNoRejectionReasonBehindForTheNextPush() {
    OpStreamReloadHandler.handle(
      request(13),
      install = { funKey, _, _ ->
        IosReloadRejectionRecorder.record(funKey, "half-written reason")
        throw IllegalStateException("boom")
      },
    )
    assertNull(
      IosReloadRejectionRecorder.consume(13),
      "a reason must never outlive the push it belongs to and mis-explain the next one",
    )
  }

  @Test
  fun aHealthyPushIsUnaffectedByTheContainment() {
    val response = OpStreamReloadHandler.handle(request(14, 15), install = { _, _, _ -> true })
    assertTrue(response is OpStreamReloadResponse.Ok, "expected Ok, was $response")
    assertEquals(2, (response as OpStreamReloadResponse.Ok).installedCount)
  }

  // ── The same hop, on the literal fast path ────────────────────────────────────────────────────

  @Test
  fun aLiteralPatchApplierThatThrowsAnswersNotOkInsteadOfEscapingTheHop() {
    // `0x0F` LITERAL_PATCH is the default fast tier on iOS: it runs on nearly every save, over the same
    // `dispatch_sync` block. Containing only the op-stream hop would leave the likelier one open.
    val response = LiteralPatchReloadHandler.handle(
      literalRequest(mapOf("k" to "x")),
      apply = { throw IllegalStateException("applier defect") },
    )
    assertFalse(response.ok, "a throwing applier must answer a verdict, not propagate")
    assertEquals(0, response.patched)
    assertTrue("applier defect" in response.message, response.message)
  }

  @Test
  fun aHealthyLiteralPatchIsUnaffected() {
    val response = LiteralPatchReloadHandler.handle(
      literalRequest(mapOf("k" to "x", "j" to "y")),
      apply = { it.patches.size },
    )
    assertTrue(response.ok, response.message)
    assertEquals(2, response.patched)
  }

  // ── The nested-const depth cap ────────────────────────────────────────────────────────────────

  @Test
  fun aFrameNestedRightUpToTheCapStillDecodes() {
    assertNotNull(
      OpStreamReloadCodec.decodeRequest(nestedConstFrame(64)),
      "64 levels is the documented cap and must still be accepted",
    )
  }

  @Test
  fun aFrameOneLevelPastTheCapIsRefusedByName() {
    assertNull(OpStreamReloadCodec.decodeRequest(nestedConstFrame(65)), "65 levels must be refused")
    val reason = assertNotNull(
      OpStreamReloadCodec.consumeDecodeFailureReason(),
      "the refusal must carry its own name, not a bare null",
    )
    assertTrue("nests NESTED consts more than 64 deep" in reason, reason)
  }

  @Test
  fun aPathologicallyNestedFrameIsRefusedAndTheReasonReachesTheWire() {
    // 1,000 levels is ~10 KB, trivially reachable under the 4 MB socket payload cap (which admits
    // ~400,000 levels, the depth that walks the KN stack into its guard page). Kept modest on purpose:
    // the assertion is about the refusal, and a test that only passes by not crashing is not a test.
    val bytes = OpStreamReloadHandler.handleFrame(nestedConstFrame(1_000), install = { _, _, _ -> true })
    val text = bytes.decodeToString()
    assertTrue("OpStreamReloadRequest decode failed" in text, "the wire reply must still say it failed")
    assertTrue("nests NESTED consts more than 64 deep" in text, "and must NAME the refusal: $text")
  }

  @Test
  fun aNormallyNestedFrameIsUnaffected() {
    // One level of nesting is what the producer emits per content lambda; three is already generous.
    assertNotNull(OpStreamReloadCodec.decodeRequest(nestedConstFrame(3)))
    assertNull(OpStreamReloadCodec.consumeDecodeFailureReason(), "an accepted decode records no reason")
  }

  /**
   * A well-formed `OPSTREAM_RELOAD_REQUEST` frame carrying one stream whose single const is [depth]
   * `TAG_NESTED` levels deep, innermost const an `INT`. Hand-built (the shipping encoder lives in the
   * other build) and byte-exact against the shipping decoder's layout.
   */
  private fun nestedConstFrame(depth: Int): ByteArray {
    val payload = ArrayList<Byte>()
    fun putInt(v: Int) {
      payload.add((v ushr 24).toByte()); payload.add((v ushr 16).toByte())
      payload.add((v ushr 8).toByte()); payload.add(v.toByte())
    }
    fun putStr(s: String) {
      val b = s.encodeToByteArray(); putInt(b.size); for (x in b) payload.add(x)
    }
    putStr("nest") // buildId
    putStr("2.0.0") // pluginVersion
    putInt(1) // mapSize
    putInt(77) // funKey
    putInt(0) // opsCount
    putInt(1) // constCount: the single (nested) const
    repeat(depth) {
      payload.add(0x04) // TAG_NESTED
      putInt(0) // nested opsCount
      putInt(1) // nested constCount
    }
    payload.add(0x01); putInt(7) // innermost const: TAG_INT 7, terminates the recursion
    repeat(depth) { payload.add(0) } // each nested stream's trailing (decorative) valueParamCount
    payload.add(0) // the top-level stream's valueParamCount
    val frame = ByteArray(5 + payload.size)
    frame[0] = 0x1B
    frame[1] = (payload.size ushr 24).toByte(); frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte(); frame[4] = payload.size.toByte()
    for (i in payload.indices) frame[5 + i] = payload[i]
    return frame
  }
}
