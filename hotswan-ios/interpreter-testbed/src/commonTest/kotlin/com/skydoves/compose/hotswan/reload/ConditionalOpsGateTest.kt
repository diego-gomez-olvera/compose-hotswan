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

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The install-time gate ([validateOpStream]) for the conditional ops. The static accounting must stay
 * sound (a malformed or version-skewed conditional stream is rejected, baseline kept, never a crash at
 * render):
 *  - value ops: [OP_NOT] (depth ≥ 1, net 0), [OP_CMP_EQ]/[OP_CMP_NE] (depth ≥ 2, net −1), [OP_PUSH_NULL] (+1),
 *    [OP_IF_VALUE] (depth ≥ 1, both branches net-+1 value substreams, net 0), [OP_ELVIS] (depth ≥ 1, else
 *    branch net-+1, net 0).
 *  - composable ops: [OP_START_REPLACE_GROUP]/[OP_END_REPLACE_GROUP] (balanced group nesting, must return to
 *    0), [OP_IF] (depth ≥ 1, both branches balanced statement substreams, net −1).
 * The branch recursion reuses the one accounting engine ([validateBranch]/`requiredEndDepth`), so a nested
 * branch that is itself unbalanced, references an unregistered id or reads an out-of-arity param is rejected.
 */
class ConditionalOpsGateTest {

  private val getterId = 0x9E77

  // ─── Value ops ────────────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun notRequiresABooleanAndIsNetZero() {
    // [LOAD_CONST b, OP_NOT] leaves depth 1 → must be consumed → unbalanced alone.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_NOT), arrayOf(true)), 1),
      "OP_NOT is net 0 — a lone negated value left on the stack is unbalanced",
    )
    // OP_NOT with nothing to negate underflows.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_NOT), emptyArray()), 1),
      "OP_NOT with an empty stack underflows → rejected",
    )
    // Consumed by an exit: balanced.
    assertTrue(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_NOT, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1), arrayOf(true)),
        1,
      ),
      "a negated Boolean consumed by an EXIT is balanced",
    )
  }

  @Test
  fun cmpEqNeRequireTwoOperandsAndAreNetMinusOne() {
    // Two loads + CMP = one Boolean; consumed by an exit: balanced.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_CMP_EQ, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1),
          arrayOf(1, 2),
        ),
        1,
      ),
      "OP_CMP_EQ pops 2 pushes 1 → balanced when the result is consumed",
    )
    // Only one operand on the stack: underflow.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_CMP_NE), arrayOf(1)), 1),
      "OP_CMP_NE with only one operand underflows → rejected",
    )
    // A null-check shape: [LOAD x, PUSH_NULL, CMP_NE] → Boolean, consumed → balanced.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_NULL, OP_CMP_NE, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1),
          arrayOf("x"),
        ),
        1,
      ),
      "the `x != null` shape (push, push-null, cmp) is balanced when consumed",
    )
  }

  @Test
  fun ifValueRequiresBooleanAndNetPlusOneBranches() {
    val thenB = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(40))
    val elseB = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(36))
    // [LOAD cond, IF_VALUE then else] nets +1 (the selected value); consumed by an exit: balanced.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1),
          arrayOf(true, thenB, elseB),
        ),
        1,
      ),
      "OP_IF_VALUE with net-+1 branches, consumed by an EXIT, is balanced",
    )
    // OP_IF_VALUE with no Boolean on the stack → underflow.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_IF_VALUE, 0, 1), arrayOf(thenB, elseB)), 1),
      "OP_IF_VALUE with no condition on the stack underflows → rejected",
    )
    // A branch that pushes nothing (net 0, not +1) is rejected: it would leave the stack short at render.
    val emptyBranch = OpStream(intArrayOf(), emptyArray())
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2), arrayOf(true, emptyBranch, elseB)),
        1,
      ),
      "a value-if branch that pushes no value (net 0) is rejected (must be net +1)",
    )
    // A branch that pushes two values (net +2) is rejected.
    val twoBranch = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1), arrayOf(1, 2))
    assertFalse(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1),
          arrayOf(true, twoBranch, elseB),
        ),
        1,
      ),
      "a value-if branch that pushes two values (net +2) is rejected",
    )
    // A non-OpStream branch const is rejected.
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2), arrayOf(true, "not-a-stream", elseB)),
        1,
      ),
      "a branch const that is not an OpStream is rejected",
    )
  }

  @Test
  fun ifValueBranchesInheritArityAndRegistryPredicates() {
    // A branch OP_LOAD_PARAM index beyond the block arity is rejected (branch inherits valueParamCount).
    val outOfArityBranch = OpStream(intArrayOf(OP_LOAD_PARAM, 5), emptyArray())
    val okBranch = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(36))
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2), arrayOf(true, outOfArityBranch, okBranch)),
        valueParamCount = 1,
      ),
      "a branch reading params[5] under arity 1 is rejected (branch inherits the enclosing arity)",
    )
    // A branch referencing an unregistered getter id is rejected when the predicate is threaded.
    val getterBranch = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_GETTER, getterId), arrayOf("r"))
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2), arrayOf(true, getterBranch, okBranch)),
        1,
        isGetterRegistered = { false },
      ),
      "an unregistered getter INSIDE a value-if branch rejects the whole stream",
    )
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_IF_VALUE, 1, 2, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 1),
          arrayOf(true, getterBranch, okBranch),
        ),
        1,
        isGetterRegistered = { it == getterId },
      ),
      "a registered getter inside a value-if branch passes",
    )
  }

  @Test
  fun elvisKeepsTheStackBalanced() {
    val elseB = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf("fallback"))
    // [LOAD a, ELVIS else] is net 0 (a kept, or replaced by the else value); consumed by an exit: balanced.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_ELVIS, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
          arrayOf("a", elseB),
        ),
        1,
      ),
      "OP_ELVIS is net 0 (keep `a` or take the else value) — balanced when consumed",
    )
    // OP_ELVIS with nothing on the stack (no `a`) underflows.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_ELVIS, 0), arrayOf(elseB)), 1),
      "OP_ELVIS with no `a` value on the stack underflows → rejected",
    )
    // An else branch that is net 0 (not +1) is rejected.
    val badElse = OpStream(intArrayOf(), emptyArray())
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_ELVIS, 1), arrayOf("a", badElse)),
        1,
      ),
      "an elvis else branch that pushes no value is rejected",
    )
  }

  // ─── Composable ops ───────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun replaceGroupsMustBalance() {
    // A lone start with no end is unbalanced.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_START_REPLACE_GROUP, 0x1), emptyArray()), 1),
      "an opened replace-group with no matching end is unbalanced → rejected",
    )
    // A lone end with no start is unbalanced (negative group depth).
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_END_REPLACE_GROUP), emptyArray()), 1),
      "a replace-group end with no matching start is unbalanced → rejected",
    )
    // A balanced start...end pair (empty body) is accepted.
    assertTrue(
      validateOpStream(
        OpStream(intArrayOf(OP_START_REPLACE_GROUP, 0x1, OP_END_REPLACE_GROUP), emptyArray()),
        1,
      ),
      "a balanced start/end replace-group pair is accepted",
    )
  }

  @Test
  fun composableIfRequiresBooleanAndBalancedBranches() {
    val thenB = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf("A"))
    val elseB = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf("B"))
    // [LOAD cond, IF thenKey thenNested elseKey elseNested]: net −1 (pops the Boolean), branches balanced.
    assertTrue(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, thenB, elseB)),
        1,
      ),
      "OP_IF pops the Boolean and runs balanced branch substreams → accepted",
    )
    // An empty else branch (one-armed if) is balanced (net 0), so accepted.
    val emptyElse = OpStream(intArrayOf(), emptyArray())
    assertTrue(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, thenB, emptyElse)),
        1,
      ),
      "a one-armed OP_IF (empty else) is accepted (empty branch is balanced)",
    )
    // OP_IF with no Boolean on the stack underflows.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_IF, 0x10, 0, 0x20, 1), arrayOf(thenB, elseB)), 1),
      "OP_IF with no condition on the stack underflows → rejected",
    )
    // A branch that leaves a value on the stack (net +1, not balanced) is rejected.
    val unbalancedBranch = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(1))
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, unbalancedBranch, elseB)),
        1,
      ),
      "an OP_IF branch that leaves a value on the stack (unbalanced) is rejected",
    )
    // A branch referencing an unregistered exit id is rejected when the predicate is threaded.
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, thenB, elseB)),
        1,
        isRegistered = { false },
      ),
      "an unregistered EXIT id inside an OP_IF branch rejects the whole stream",
    )
  }

  /**
   * A branch reads an outer local. [execOps] runs a branch in the enclosing frame (the same `locals`
   * list), so `val t = …; if (c) Sink(t) else Sink("no")` is a shape the runtime executes correctly, and
   * the gate must accept it. Validating a branch against an empty written-set would reject it, which the
   * producer (which emits exactly this) cannot observe: the host would report a successful reload while
   * the install was refused and the baseline kept (silently stale). A slot nobody wrote is still rejected.
   */
  @Test
  fun aBranchMayReadALocalTheEnclosingStreamWrote() {
    val thenB = OpStream(intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), emptyArray())
    val elseB = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf("B"))
    // [LOAD_CONST "t", STORE_LOCAL 0, LOAD_CONST cond, IF …]: slot 0 is written before the conditional.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0, OP_LOAD_CONST, 1, OP_IF, 0x10, 2, 0x20, 3),
          arrayOf("t", true, thenB, elseB),
        ),
        1,
      ),
      "an OP_IF branch may read a local the ENCLOSING stream stored — the branch shares that frame's locals",
    )
    // The same branch without the enclosing store: nobody ever wrote slot 0, so still rejected.
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, thenB, elseB)),
        1,
      ),
      "a branch load of a slot NO stream ever wrote is still rejected",
    )
    // Same rule for a value branch (op 22), which shares the frame identically.
    val vThen = OpStream(intArrayOf(OP_LOAD_LOCAL, 0), emptyArray())
    val vElse = OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf("x"))
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0,
            OP_LOAD_CONST, 1, OP_IF_VALUE, 2, 3,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
          ),
          arrayOf("t", true, vThen, vElse),
        ),
        1,
      ),
      "an OP_IF_VALUE branch may likewise read an enclosing local",
    )
    // A content sub-stream is not a branch: it gets a fresh runOps frame, so an outer-slot read stays rejected.
    val contentBody = OpStream(intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), emptyArray())
    assertFalse(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1,
          ),
          arrayOf("t", contentBody),
        ),
        1,
      ),
      "a CONTENT sub-stream runs in a FRESH frame — an outer-slot read there is still rejected",
    )
  }

  @Test
  fun composableIfNestsInsideAContentStream() {
    // An OP_IF inside a nested content sub-stream is validated with the same arity/predicates.
    val thenB = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf("A"))
    val elseB = OpStream(intArrayOf(), emptyArray())
    val contentBody = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_IF, 0x10, 1, 0x20, 2), arrayOf(true, thenB, elseB))
    val outer = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0), arrayOf<Any?>(contentBody))
    assertTrue(
      validateOpStream(outer, 1),
      "an OP_IF inside a content sub-stream validates (balanced branches, shared arity)",
    )
  }
}
