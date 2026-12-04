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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A rejected op-stream carries a reason.
 *
 * The two most common causes of a rejection have opposite remedies: "this app's runtime does not
 * know that opcode" (the app binary is older than the plugin, so rebuild) versus "that id is not in
 * this build's registry" (the edit reaches a target this build never exposed, so the call is not
 * instant-reloadable yet). [opStreamRejectionOf] reports the op index and a sentence that tells them
 * apart.
 */
class OpStreamRejectionReasonTest {

  @BeforeTest
  fun setUp() = IosReloadRejectionRecorder.resetForTest()

  @AfterTest
  fun tearDown() {
    IosReloadRejectionRecorder.resetForTest()
    HotSwanBlocks.clear()
  }

  // ── the reasons ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun anAcceptedStreamHasNoRejection() {
    assertNull(opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray())) })
  }

  @Test
  fun anUnknownOpcodeNamesItsIndexAndSaysTheAppIsOlderThanThePlugin() {
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7, 4242), emptyArray())) },
    )
    assertEquals(2, rejection.opIndex, "the third op is the unknown one")
    assertEquals(4242, rejection.opcode)
    assertTrue("UNKNOWN to this app's HotSwan runtime" in rejection.detail, rejection.detail)
    assertTrue("op #2 (opcode 4242)" in rejection.describe(), rejection.describe())
  }

  @Test
  fun anUnregisteredExitNamesTheIdAndTheOpThatUsesIt() {
    val stream = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, 777, 1), arrayOf<Any?>("hi"))
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(stream, valueParamCount = 1, isRegistered = { false }) },
    )
    assertEquals(2, rejection.opIndex)
    assertTrue("id 777" in rejection.detail, rejection.detail)
    assertTrue("NOT registered in this build" in rejection.detail, rejection.detail)
  }

  @Test
  fun anUnregisteredGetterIsNamedAsAGetterNotAsAnExit() {
    // The kind is what separates "rebuild the app" from "that call is not reloadable yet", so each
    // registry gets its own word rather than one generic "unregistered id".
    val stream = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_GETTER, 31), arrayOf<Any?>("recv"))
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(stream, valueParamCount = 1, isGetterRegistered = { false }) },
    )
    assertTrue("getter id 31" in rejection.detail, rejection.detail)
  }

  @Test
  fun aMalformedOperandStillReportsItsExactPosition() {
    // No site-specific sentence, but the op index and opcode are the half a user cannot reconstruct.
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_EMIT, 5), arrayOf<Any?>("x"))) },
    )
    assertEquals(0, rejection.opIndex)
    assertEquals(OP_EMIT, rejection.opcode)
    assertTrue(rejection.detail.startsWith(MALFORMED_OPERAND_MARKER), rejection.detail)
  }

  @Test
  fun anUnbalancedStackIsAWholeStreamVerdictWithNoSingleOpToBlame() {
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf<Any?>("x"))) },
    )
    assertEquals(-1, rejection.opIndex, "no single op owns 'the stream does not balance'")
    assertTrue("value stack does not balance" in rejection.detail, rejection.detail)
    assertEquals(rejection.detail, rejection.describe(), "a whole-stream verdict renders without a position")
  }

  @Test
  fun anUnclosedGroupIsNamedAsSuch() {
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_START_REPLACE_GROUP, 0x1), emptyArray())) },
    )
    assertTrue("group(s) OPEN" in rejection.detail, rejection.detail)
  }

  @Test
  fun aFailureInsideANestedContentStreamReportsTheNestedPosition() {
    // The same engine walks a nested sub-stream, so the reported index is the innermost one, not
    // "somewhere under the content lambda".
    val nested = OpStream(intArrayOf(OP_REMEMBER_STATE, 7, 4242), emptyArray())
    val outer = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, 5, 0), arrayOf<Any?>(nested))
    val rejection = assertNotNull(opStreamRejectionOf { validateOpStream(outer, valueParamCount = 1) })
    assertEquals(2, rejection.opIndex, "index inside the NESTED stream")
    assertEquals(4242, rejection.opcode)
  }

  // ── the trace never leaks into the plain Boolean API ──────────────────────────────────────────

  @Test
  fun thePlainBooleanApiIsUnchangedAndLeavesNoResidue() {
    assertTrue(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray())))
    assertTrue(!validateOpStream(OpStream(intArrayOf(4242), emptyArray())))
    // A traced run right after an untraced one must see only its own evidence.
    val rejection = assertNotNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7, 99), emptyArray())) },
    )
    assertEquals(99, rejection.opcode, "the previous untraced run must not have left a stale opcode")
  }

  @Test
  fun aNestedAcceptedSubStreamDoesNotStealTheBlameFromALaterOp() {
    val nested = OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray())
    val outer = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, 5, 0, 4242), arrayOf<Any?>(nested))
    val rejection = assertNotNull(opStreamRejectionOf { validateOpStream(outer, valueParamCount = 1) })
    assertEquals(3, rejection.opIndex, "the OUTER op that actually failed, not the accepted nested one")
    assertEquals(4242, rejection.opcode)
  }

  // ── and the reason reaches the reply ──────────────────────────────────────────────────────────

  @Test
  fun aRefusedInstallPublishesItsReasonForTheReply() {
    val funKey = 60_001
    // A refused install must record its reason, or the reply could name the funKey but never say why.
    assertTrue(!HotSwanBlocks.install(funKey, OpStream(intArrayOf(4242), emptyArray()), valueParamCount = 1))
    val reason = assertNotNull(IosReloadRejectionRecorder.consume(funKey), "install must publish its reason")
    assertTrue("UNKNOWN to this app's HotSwan runtime" in reason, reason)
    assertTrue("op #0 (opcode 4242)" in reason, reason)
  }

  @Test
  fun anArityBeyondTheInterpreterCeilingExplainsItself() {
    val funKey = 60_002
    assertTrue(!HotSwanBlocks.install(funKey, OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray()), 19))
    val reason = assertNotNull(IosReloadRejectionRecorder.consume(funKey))
    assertTrue("stops at 18" in reason, reason)
  }

  @Test
  fun anAcceptedInstallPublishesNothing() {
    val funKey = 60_003
    assertTrue(HotSwanBlocks.install(funKey, OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray()), 1))
    assertNull(IosReloadRejectionRecorder.consume(funKey))
  }

  private companion object {
    /** Mirror of the validator's catch-all sentence prefix (the trace object itself is module-internal). */
    const val MALFORMED_OPERAND_MARKER: String = "its operands are malformed"
  }
}
