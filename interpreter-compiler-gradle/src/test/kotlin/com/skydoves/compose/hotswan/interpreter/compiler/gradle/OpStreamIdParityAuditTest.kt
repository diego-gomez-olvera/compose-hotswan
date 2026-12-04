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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The false-covered invariant, pinned. [OpStreamIdParityAudit] turns a whole bug class from "a screen that did
 * not change on a device" into "reported by the build": every id an op stream carries must be one the
 * registrar registered.
 *
 * These tests cover the two ways such a check goes wrong:
 *  - it misses a real divergence (the bug it exists to catch), and
 *  - it fabricates divergences, the more dangerous failure, because a check that cries wolf gets ignored and
 *    is then worth less than no check at all. The cross-module case below is the specific hazard that
 *    decided where this logic lives.
 */
class OpStreamIdParityAuditTest {

  // ── The core invariant ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun emittedSubsetOfRegisteredIsClean() {
    // The normal, overwhelmingly common state: most registered ids are never referenced by any stream.
    val r = OpStreamIdParityAudit.audit(emittedIds = listOf(10, 20), registeredIds = listOf(10, 20, 30, 40))
    assertTrue("a subset must be clean — a registered-but-unused id is not a defect", r.isClean)
    assertEquals(2, r.emitted)
    // The audit unions the runtime's self-primed universal setter and getter ids into the registered set
    // (no registrar sidecar lists them; without the union every op-43 stream would be a fabricated
    // divergence): 4 caller-supplied + the universals.
    assertEquals(
      4 + OpStreamWireTable.UNIVERSAL_SETTER_IDS.size + OpStreamWireTable.UNIVERSAL_GETTER_IDS.size,
      r.registered,
    )
    assertNull("a clean audit must produce no message at all", OpStreamIdParityAudit.messageFor(r))
  }

  @Test
  fun anEmittedIdNobodyRegisteredIsReported() {
    // The producer admitted a call the registrar never registers.
    val r = OpStreamIdParityAudit.audit(emittedIds = listOf(10, 999, 20), registeredIds = listOf(10, 20))
    assertFalse(r.isClean)
    assertEquals(listOf(999), r.unregistered)
    val msg = OpStreamIdParityAudit.messageFor(r)
    assertNotNull("a broken audit must produce a message", msg)
    assertTrue("the message must name the offending id", msg!!.contains("999"))
    assertTrue(
      "the message must state the user-visible consequence, not just the numbers — a reader who does not " +
        "know this subsystem has to learn that a green build can hide a stale edit",
      msg.contains("stale"),
    )
    assertTrue("the message must point at the two sidecars to compare", msg.contains("exit-registry-ids.json"))
  }

  @Test
  fun duplicatesCollapseToOneDivergence() {
    // A stream that references one bad id ten times is one shape to fix, not ten. Otherwise the count
    // reported to the user is a function of loop unrolling rather than of how much is broken.
    val r = OpStreamIdParityAudit.audit(List(10) { 999 } + listOf(10), registeredIds = listOf(10))
    assertEquals(listOf(999), r.unregistered)
    assertEquals("emitted is a DISTINCT count", 2, r.emitted)
  }

  @Test
  fun unregisteredIdsAreSortedSoBuildsAreComparable() {
    val r = OpStreamIdParityAudit.audit(listOf(5, -7, 300, 0), registeredIds = emptyList())
    assertEquals(listOf(-7, 0, 5, 300), r.unregistered)
  }

  /**
   * The hazard that decided where this lives. A stream may legitimately reference an id registered by a
   * dependency module's registrar. If the caller passes only the local module's registry, every cross-module
   * id is reported as a divergence (hundreds of false positives on a real multi-module app). The compiler is
   * handed no dependency registry data, which is why this is Gradle-side logic fed a complete union.
   */
  @Test
  fun crossModuleIdIsCleanOnlyWhenTheUNIONIsPassed() {
    val emitted = listOf(100, 200) // 100 registered locally, 200 by a dependency module
    val localOnly = listOf(100)
    val union = listOf(100, 200)

    val wrong = OpStreamIdParityAudit.audit(emitted, localOnly)
    assertEquals(
      "passing only the local registry MUST look broken — this test documents the false-positive mode so " +
        "nobody re-homes this check somewhere the union is unavailable",
      listOf(200),
      wrong.unregistered,
    )

    val right = OpStreamIdParityAudit.audit(emitted, union)
    assertTrue("with the full cross-module union it is clean", right.isClean)
  }

  @Test
  fun theMessageSaysHowManyIdsItDidNotShow() {
    // A silently truncated list reads as "that was all of them", which understates a systemic break.
    val bad = (1..40).toList()
    val r = OpStreamIdParityAudit.audit(bad, registeredIds = emptyList())
    val msg = OpStreamIdParityAudit.messageFor(r, truncateAt = 3)!!
    assertTrue("the exact total must still be stated", msg.contains("${bad.size} of"))
    assertTrue("the elision must be explicit", msg.contains("+${bad.size - 3} more"))
  }

  // ── The stream walk ──────────────────────────────────────────────────────────────────────────────────

  @Test
  fun idsAreExtractedFromIdBearingOpcodesOnly() {
    // [LOAD_CONST 0][INVOKE_COMPOSABLE_STACK id=777 recv=1][LOAD_PARAM 2][INVOKE_GETTER id=888]
    val ops = listOf(7, 0, 9, 777, 1, 8, 2, 11, 888)
    assertEquals(listOf(777, 888), OpStreamIdParityAudit.idsIn(ops))
  }

  @Test
  fun anArgCountOperandIsNotMistakenForAnId() {
    // `[OP_INVOKE_COMPOSABLE_VALUE, id, argCount]`: reading slot 2 as an id would report "1 is
    // unregistered" on essentially every stream in the codebase.
    val ops = listOf(14, 555, 1)
    assertEquals(listOf(555), OpStreamIdParityAudit.idsIn(ops))
  }

  @Test
  fun makeLambdaIdIsCollected() {
    // op-19 carries a fingerprint id plus a capture count; only the id is registered.
    val ops = listOf(19, 424242, 0)
    assertEquals(listOf(424242), OpStreamIdParityAudit.idsIn(ops))
  }

  @Test
  fun paramContentCarriesNoId() {
    // op-33 invokes a live lambda from the params array and is deliberately id-free, so it has no divergence
    // surface. If this ever returns an id, that property has been lost.
    assertEquals(emptyList<Int>(), OpStreamIdParityAudit.idsIn(listOf(33, 1)))
  }

  @Test
  fun anUnknownOpcodeDeclinesTheWholeStreamInsteadOfGuessing() {
    // Assuming zero width would desynchronise the walk and turn later operands into fabricated ids. A new
    // opcode must make the audit inert for that stream, never wrong about it.
    assertNull(
      "an undeclared opcode must return null (not audited), not a partial list",
      OpStreamIdParityAudit.idsIn(listOf(7, 0, 250, 1, 2, 11, 888)),
    )
  }

  @Test
  fun aTruncatedStreamIsDeclined() {
    // Operands running past the end means the stream is desynchronised; a partial parse would be reported as
    // fact. `[INVOKE_COMPOSABLE_STACK, id]` is missing its receiver-count operand.
    assertNull(OpStreamIdParityAudit.idsIn(listOf(9, 777)))
  }

  @Test
  fun anEmptyStreamIsCleanNotDeclined() {
    // Distinct from the null cases above: nothing to walk is a valid, complete walk.
    assertEquals(emptyList<Int>(), OpStreamIdParityAudit.idsIn(emptyList()))
  }

  // ── Guarding against a vacuous zero ──────────────────────────────────────────────────────────────────

  /**
   * `OP_INVOKE_COMPOSABLE` (4) is both variable width and the most common opcode in real streams. A wire
   * table that omitted it would decline every real stream, so the audit would inspect nothing and report no
   * divergences, which in a build log is indistinguishable from a clean bill of health.
   *
   * The shape below is a real stream: `[4, -261232262, 4, 0, 1, 2, 3]`, i.e. id `-261232262`, `argCount` 4,
   * then four const indices.
   */
  @Test
  fun theMostCommonOpcodeIsWalkable() {
    val realStream = listOf(4, -261232262, 4, 0, 1, 2, 3)
    val ids = OpStreamIdParityAudit.idsIn(realStream)
    assertNotNull("OP_INVOKE_COMPOSABLE must be walkable or the audit is vacuous on every real project", ids)
    assertEquals(
      "only the composableId is an id — argCount and the four arg const indices are not",
      listOf(-261232262),
      ids,
    )
  }

  @Test
  fun variableWidthIsDrivenByTheArgCountOperand() {
    // Two OP_INVOKE_COMPOSABLE in a row with different arg counts: a fixed width would desynchronise here and
    // start reading arg consts as opcodes.
    val ops = listOf(4, 111, 0) + listOf(4, 222, 2, 0, 1) + listOf(11, 333)
    assertEquals(listOf(111, 222, 333), OpStreamIdParityAudit.idsIn(ops))
  }

  @Test
  fun aNegativeArgCountDeclinesRatherThanWalkingBackwards() {
    assertNull(OpStreamIdParityAudit.idsIn(listOf(4, 111, -1)))
  }

  /**
   * The second half of the same trap. Many consts in a real app are `NESTED` sub-streams (`if` arms, `elvis`
   * tails, `forEach` bodies, inline callees). A top-level-only walk would parse cleanly and still miss most of
   * the ids in the program, producing a zero that looks earned.
   */
  @Test
  fun nestedStreamsAreRecursedInto() {
    val nested = OpStreamIdParityAudit.Stream(listOf(11, 999))
    // [OP_ELVIS, constIdx=0]: the else arm lives in a nested stream.
    val outer = OpStreamIdParityAudit.Stream(
      ops = listOf(26, 0),
      nestedAt = { idx -> if (idx == 0) nested else null },
    )
    assertEquals(
      "an id inside a nested sub-stream is just as capable of being unregistered",
      listOf(999),
      OpStreamIdParityAudit.idsIn(outer),
    )
  }

  @Test
  fun anIfWalksBothArmsAndNotItsGroupKeys() {
    // [29, thenKey, thenNested, elseKey, elseNested]: the two keys are Compose composite keys. Treating them
    // as ids would report two bogus divergences for every conditional in the codebase.
    val thenS = OpStreamIdParityAudit.Stream(listOf(11, 700))
    val elseS = OpStreamIdParityAudit.Stream(listOf(11, 800))
    val outer = OpStreamIdParityAudit.Stream(
      ops = listOf(29, 123456789, 0, 987654321, 1),
      nestedAt = { idx -> if (idx == 0) thenS else if (idx == 1) elseS else null },
    )
    assertEquals(listOf(700, 800), OpStreamIdParityAudit.idsIn(outer))
  }

  @Test
  fun anUnresolvableNestedConstDeclinesInsteadOfSkipping() {
    // Silently skipping an unresolvable nested const would under-report: the audit would pass a stream whose
    // sub-body it never read. Declining says so.
    val outer = OpStreamIdParityAudit.Stream(ops = listOf(26, 5), nestedAt = { null })
    assertNull(OpStreamIdParityAudit.idsIn(outer))
  }

  @Test
  fun aNestingCycleDeclinesInsteadOfHanging() {
    // A corrupt manifest whose nested const points back at itself must not hang the build.
    lateinit var self: OpStreamIdParityAudit.Stream
    self = OpStreamIdParityAudit.Stream(ops = listOf(26, 0), nestedAt = { self })
    assertNull(OpStreamIdParityAudit.idsIn(self))
  }

  @Test
  fun groupKeysAndLocalSlotsAreNeverTreatedAsIds() {
    // start/endReplaceGroup keys, movable group keys, local slots, param indices, const indices.
    val ops = listOf(27, 555555, 15, 3, 16, 3, 8, 0, 7, 1, 31, 444444, 32, 28)
    assertEquals(
      "none of these operands is a registered id; asserting them would break every stream",
      emptyList<Int>(),
      OpStreamIdParityAudit.idsIn(ops),
    )
  }
}
