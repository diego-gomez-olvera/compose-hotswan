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
 * An op-stream install may not abort the host app.
 *
 * `HotSwanBlocks.install` runs inside `OpStreamReloadHandler`'s compose-thread hop, which on a device is
 * `dispatch_sync(dispatch_get_main_queue(), block)`. That lambda is handed to Objective-C as a
 * `dispatch_block_t`, and a Kotlin exception escaping a Kotlin lambda across an ObjC block boundary is an
 * undeclared exception: Kotlin/Native traps it (`trapOnUndeclaredException` →
 * `terminateWithUnhandledException` → `abort()`), so the reload would kill the user's app instead of
 * failing. The same boundary is why `HotSwanEntryThrowContainment` exists.
 *
 * Two escape routes are closed here:
 *  1. [opStreamRejectionOf] must not re-throw after disarming its trace;
 *  2. `HotSwanBlocks.install` contains validation, block construction, `armRememberFactoryReinit`,
 *     `commitBlock` and the diagnostic tail.
 *
 * The refusal vocabulary is part of the contract: a specific reason must stay specific
 * (see [aRejectionKeepsItsSpecificReasonEvenWhenReportingItThrows]).
 */
class InstallContainmentTest {

  @BeforeTest
  fun setUp() {
    IosReloadRejectionRecorder.resetForTest()
    HotSwanReloadDiag.sink = null
  }

  @AfterTest
  fun tearDown() {
    HotSwanReloadDiag.sink = null
    IosReloadRejectionRecorder.resetForTest()
    HotSwanBlocks.clear()
  }

  // ── (1) opStreamRejectionOf is total ──────────────────────────────────────────────────────────

  @Test
  fun aValidatorThatThrowsIsARefusalNotARethrow() {
    val rejection = assertNotNull(
      opStreamRejectionOf { throw IllegalStateException("simulated validator defect") },
      "a throwing validator must produce a REFUSAL, not propagate",
    )
    assertTrue("IllegalStateException" in rejection.detail, rejection.detail)
    assertTrue("simulated validator defect" in rejection.detail, rejection.detail)
    assertTrue("baseline kept" in rejection.detail, rejection.detail)
  }

  @Test
  fun aThrowIsNotDressedUpAsAnOperandProblem() {
    // The catch-all "its operands are malformed…" sentence belongs to the operand checks. A throw has a
    // different cause and a different remedy, so it must not borrow that sentence.
    val rejection = assertNotNull(opStreamRejectionOf { throw RuntimeException("boom") })
    // The literal head of the catch-all operand sentence (the trace object itself is module-internal).
    assertFalse(
      "its operands are malformed for this opcode" in rejection.detail,
      "a throw must not be reported as an operand problem: ${rejection.detail}",
    )
  }

  @Test
  fun theTraceIsLeftDisarmedAfterAThrowSoTheNextRunIsClean() {
    opStreamRejectionOf { throw IllegalStateException("first") }
    // If `disarm()` had not run, this accepted stream would inherit the previous run's residue.
    assertNull(
      opStreamRejectionOf { validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray())) },
      "a clean, accepted validation after a throwing one must still report NO rejection",
    )
  }

  // ── (2) HotSwanBlocks.install is total ────────────────────────────────────────────────────────

  /**
   * The one throw that is injectable into `install` from outside it: [HotSwanReloadDiag.sink] is a
   * documented consumer seam ("a host embedding HotSwan may route the stream elsewhere") and
   * `HotSwanReloadDiag.write` calls it unguarded, so a throwing sink raises straight out of
   * `reportRejection`, on the rejection path, i.e. the common one for a version-skewed push.
   */
  @Test
  fun installNeverEscapesWhenTheDiagnosticSinkThrows() {
    HotSwanReloadDiag.sink = { throw IllegalStateException("host log sink is down") }
    // opcode 4242 does not exist in this runtime -> a rejection -> reportRejection -> the sink throws.
    val accepted = HotSwanBlocks.install(4711, OpStream(intArrayOf(4242), emptyArray()), valueParamCount = 1)
    assertFalse(accepted, "install must answer a verdict, never propagate")
    assertFalse(HotSwanBlocks.isInstalled(4711), "the baseline must be kept")
  }

  @Test
  fun aRejectionKeepsItsSpecificReasonEvenWhenReportingItThrows() {
    HotSwanReloadDiag.sink = { throw IllegalStateException("host log sink is down") }
    assertFalse(HotSwanBlocks.install(4712, OpStream(intArrayOf(4242), emptyArray()), valueParamCount = 1))
    val why = assertNotNull(
      IosReloadRejectionRecorder.consume(4712),
      "the WHY must still reach the wire — the recorder is written before the sink is touched",
    )
    assertTrue("4242" in why, why)
    assertTrue("UNKNOWN to this app's HotSwan runtime" in why, "the SPECIFIC reason must survive: $why")
  }

  @Test
  fun theArityCeilingRefusalIsUnchanged() {
    // A named refusal that has nothing to do with containment, pinned so the `try` cannot swallow one of
    // the existing vocabulary entries and replace it with the generic "installing it threw" one.
    assertFalse(HotSwanBlocks.install(4713, OpStream(intArrayOf(OP_REMEMBER_STATE, 7), emptyArray()), 19))
    val why = assertNotNull(IosReloadRejectionRecorder.consume(4713))
    assertTrue("stops at 18" in why, why)
    assertEquals(false, "installing it threw" in why, "a plain refusal must not be reported as a throw: $why")
  }
}
