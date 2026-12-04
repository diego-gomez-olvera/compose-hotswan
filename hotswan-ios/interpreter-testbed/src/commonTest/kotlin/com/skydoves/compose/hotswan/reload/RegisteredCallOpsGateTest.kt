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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The install-time gate for the registered-call and local-slot ops, as [validateOpStream] accounts for
 * them:
 *
 *  - [OP_INVOKE_REGISTERED] (`[13, fnId, argCount]`): operands present, `argCount ≥ 0`, depth ≥ argCount
 *    (no runtime pop underflow), net depth `1 - argCount`, and, when the [HotSwanFunctionRegistry]
 *    predicate is threaded, an unregistered `fnId` rejects the stream (the runtime resolves it with
 *    `lookup(id)!!` and no fallback path; rejecting keeps the baseline).
 *  - [OP_INVOKE_COMPOSABLE_VALUE] (`[14, id, argCount]`): identical accounting against the
 *    [HotSwanValueExitRegistry] predicate (the op must push a result, so there is no graceful no-op).
 *  - [OP_STORE_LOCAL] (`[15, slot]`): operand present, depth ≥ 1 (pop), slot within `0 ≤ slot < 65536`
 *    (the auto-size OOM guard), marks the slot written.
 *  - [OP_LOAD_LOCAL] (`[16, slot]`): operand present, pushes +1, and the slot must have been written by an
 *    earlier store in the same stream (linear ops, so the in-order written-set is exact). Scoping: a
 *    nested content sub-stream is validated with a fresh written-set, matching the runtime's fresh
 *    per-`runOps` locals, so a nested load of an outer slot is rejected.
 *
 * Plus the install trust boundary: [HotSwanBlocks.install] threads both registries' predicates
 * unconditionally (no `aggregatorHasRun` latch: there is no bridge fallback that could still serve the
 * id), so an unregistered function/value-exit id keeps the baseline even before startup. Same shape as
 * [ValueOpsGateTest].
 */
class RegisteredCallOpsGateTest {

  private val fnId = 0xF13
  private val valueId = 0xE14

  // `[load const, fn(1), store 0, load 0, value-exit(1), exit(1 arg)]`: the canonical chain (push,
  // net-0 fn, pop-to-local, push-from-local, net-0 value exit, consume 1, so balanced).
  private fun chainStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0,
        OP_INVOKE_REGISTERED, fnId, 1,
        OP_STORE_LOCAL, 0,
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_COMPOSABLE_VALUE, valueId, 1,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      arrayOf("x"),
    )

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @Test
  fun validateAcceptsRegisteredIdsAndRejectsUnregisteredForOps13And14() {
    val s = chainStream()
    // Both ids known: accepted (balanced depth trace: +1, net 0, −1, +1, net 0, −1, so 0).
    assertTrue(
      validateOpStream(
        s, 1,
        isFunctionRegistered = { it == fnId },
        isValueExitRegistered = { it == valueId },
      ),
      "a registered fn + value-EXIT chain passes the gate",
    )
    // An unregistered function id rejects the stream (it would be a `lookup(id)!!` NPE at render otherwise).
    assertFalse(
      validateOpStream(
        s, 1,
        isFunctionRegistered = { false },
        isValueExitRegistered = { it == valueId },
      ),
      "an unregistered function id must reject the stream",
    )
    // An unregistered value-exit id rejects the stream.
    assertFalse(
      validateOpStream(
        s, 1,
        isFunctionRegistered = { it == fnId },
        isValueExitRegistered = { false },
      ),
      "an unregistered value-EXIT id must reject the stream",
    )
    // No predicates threaded (a direct caller): bounds-only trust boundary, consistent with the
    // exit/local/getter predicates' null semantics.
    assertTrue(validateOpStream(s, 1), "null predicates keep the bounds-only trust boundary")
  }

  @Test
  fun validateDepthAccountingForOps13And14() {
    // Underflow: argCount values must be statically on the stack (else the runtime pop would crash).
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_REGISTERED, fnId, 1), emptyArray()), 1),
      "op 13 popping from an empty stack must be rejected (underflow)",
    )
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_VALUE, valueId, 2), arrayOf("x")),
        1,
      ),
      "op 14 with argCount beyond the static depth must be rejected (underflow)",
    )
    // A negative argCount is malformed.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_REGISTERED, fnId, -1), emptyArray()), 1),
      "a negative argCount is malformed",
    )
    // The pushed result must be consumed downstream: a dangling result is unbalanced, so rejected.
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, fnId, 1), arrayOf("x")),
        1,
      ),
      "a dangling fn result (never consumed by an invoke) is unbalanced",
    )
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_VALUE, valueId, 0), emptyArray()), 1),
      "a dangling value-EXIT result is unbalanced",
    )
    // Zero-arg forms push net +1 and are balanced once consumed (net = 1 - argCount).
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_INVOKE_REGISTERED, fnId, 0,
            OP_INVOKE_COMPOSABLE_VALUE, valueId, 1,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
          ),
          emptyArray(),
        ),
        1,
      ),
      "zero-arg fn → 1-arg value-EXIT → EXIT chains stay balanced (net = 1 - argCount each)",
    )
    // Truncated operands are rejected for both ops.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_REGISTERED, fnId), emptyArray()), 1),
      "op 13 with no argCount operand is malformed",
    )
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_VALUE), emptyArray()), 1),
      "op 14 with no operands is malformed",
    )
  }

  @Test
  fun validateLocalSlotAccounting() {
    // Store pops: an empty stack underflows, so rejected.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_STORE_LOCAL, 0), emptyArray()), 1),
      "a store with nothing on the stack must be rejected (underflow)",
    )
    // A load of an unwritten slot is rejected (the runtime would read an unwritten or out-of-bounds slot).
    assertFalse(
      validateOpStream(
        OpStream(intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), emptyArray()),
        1,
      ),
      "a load of a never-written slot must be rejected",
    )
    // The written-set is in order (linear ops): a load before the store of the same slot is rejected.
    assertFalse(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
            OP_LOAD_CONST, 0,
            OP_STORE_LOCAL, 0,
          ),
          arrayOf("x"),
        ),
        1,
      ),
      "a load positioned BEFORE its slot's store is rejected (in-order accounting)",
    )
    // store → load round-trips balanced (store −1, load +1, exit −1 after the +1 const push).
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0, OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
          arrayOf("x"),
        ),
        1,
      ),
      "a store→load round-trip through a local slot stays balanced",
    )
    // A written slot may be loaded repeatedly (the point of binding a delegated local once).
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0,
            OP_STORE_LOCAL, 3,
            OP_LOAD_LOCAL, 3,
            OP_LOAD_LOCAL, 3,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 2,
          ),
          arrayOf("x"),
        ),
        1,
      ),
      "one store feeds many loads (slot numbering need not be dense)",
    )
    // A store-only stream is balanced (the binding is simply unused).
    assertTrue(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0), arrayOf("x")), 1),
      "a stored-but-never-loaded slot is balanced (depth returns to 0)",
    )
    // Slot bounds: negative and cap-exceeding slots are rejected (the runtime auto-size OOM guard).
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, -1), arrayOf("x")), 1),
      "a negative slot is malformed",
    )
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 1_000_000), arrayOf("x")), 1),
      "a slot beyond the 65536 sanity cap is rejected (a corrupt operand must not OOM the auto-size)",
    )
    // Truncated operands are rejected for both ops.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL), arrayOf("x")), 1),
      "OP_STORE_LOCAL with no slot operand is malformed",
    )
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_LOCAL), emptyArray()), 1),
      "OP_LOAD_LOCAL with no slot operand is malformed",
    )
  }

  @Test
  fun validateNestedContentScopingGetsFreshLocals() {
    // A nested content sub-stream loading a slot written only in the outer stream must reject the whole
    // stream: the runtime gives each nested runOps its own fresh locals, so the outer binding is invisible.
    val nestedLoadingOuterSlot = OpStream(
      intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      emptyArray(),
    )
    assertFalse(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1),
          arrayOf<Any?>("x", nestedLoadingOuterSlot),
        ),
        1,
      ),
      "a nested load of an OUTER slot must reject the whole stream (fresh locals per nested runOps)",
    )
    // A nested sub-stream with its own store → load passes (its fresh written-set covers its own slots).
    val nestedSelfContained = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0, OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      arrayOf("y"),
    )
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
          arrayOf<Any?>(nestedSelfContained),
        ),
        1,
      ),
      "a nested stream's own store→load validates against its own fresh written-set",
    )
    // Outer locals persist across an op 6 (op 6 clears the value stack, not the locals): a load after the
    // content invoke still sees the earlier store.
    val nestedEmpty = OpStream(intArrayOf(), arrayOf<Any?>())
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0,
            OP_STORE_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
          ),
          arrayOf<Any?>("x", nestedEmpty),
        ),
        1,
      ),
      "outer locals survive an op-6 in the SAME stream (only nested scopes are fresh)",
    )
    // The registry predicates thread into nested sub-streams like every other predicate.
    val nestedFnCall = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, fnId, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      arrayOf("z"),
    )
    val outerWithFnNested = OpStream(
      intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
      arrayOf<Any?>(nestedFnCall),
    )
    assertTrue(
      validateOpStream(outerWithFnNested, 1, isFunctionRegistered = { it == fnId }),
      "a registered fn id inside a nested content stream passes",
    )
    assertFalse(
      validateOpStream(outerWithFnNested, 1, isFunctionRegistered = { false }),
      "an unregistered fn id INSIDE a nested content stream rejects the whole stream",
    )
  }

  @Test
  fun installRejectsUnregisteredFnOrValueExitUnconditionallyKeepingBaseline() {
    // No aggregator has run (the exit registration gate is dormant), yet these registries are still
    // authoritative (no fallback path exists for them), so the unregistered chain is rejected outright.
    assertFalse(HotSwanExitRegistry.aggregatorHasRun, "no aggregator in this test")
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "an unregistered function/value-EXIT id is rejected even BEFORE startup (NPE-at-render otherwise)",
    )
    val baseline = Any()
    assertTrue(
      HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline) === baseline,
      "the compiled baseline is preserved on rejection",
    )

    // Register only the function: still rejected (the value exit is missing).
    HotSwanFunctionRegistry.register(fnId) { args -> args[0] }
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "a registered fn with an unregistered value-EXIT still rejects",
    )

    // Register the value exit too: the chain now installs (exit ids stay bounds-only before the aggregator runs).
    HotSwanValueExitRegistry.register(valueId) { args, _, _ -> args[0] }
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "with both registered-call ids registered the chain installs",
    )
  }

  /**
   * The value-position named-arg reordering block the producer emits for a reordered Modifier-chain link
   * (`Modifier.clickable(onClick = …, role = …)` / `.padding(vertical = …, horizontal = …)`). K2 hoists
   * the receiver and the reordered args into temporaries (`val tmp0 = <recv>; val tmp1 = <b>;
   * val tmp2 = <a>`), so the produced value-stack sequence stores each temporary (0, 1, 2) in evaluation
   * order, then loads them in parameter order (0, 2, 1) into the registered factory before the enclosing
   * exit. Such a stream (3 stores in a value position, out-of-order loads) must be install-valid
   * (depth-balanced, every load preceded by its store), or composables containing it would be reported
   * as covered and then refused on the device.
   */
  @Test
  fun validateAcceptsValuePositionReorderBlockShape() {
    val padId = 0xFAD
    // [recv fn(0) → store0][load p1 → store1][load p0 → store2][load0, load2, load1 → pad(3)][EXIT stack(1)]
    val stream = OpStream(
      intArrayOf(
        OP_INVOKE_REGISTERED, fnId, 0, OP_STORE_LOCAL, 0, // tmp0 = receiver (a 0-arg registered push)
        OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 1, // tmp1 = param 1 (bottom, source-order first)
        OP_LOAD_PARAM, 0, OP_STORE_LOCAL, 2, // tmp2 = param 0 (top)
        // pad(receiver = tmp0, top = tmp2, bottom = tmp1): loads in parameter order.
        OP_LOAD_LOCAL, 0, OP_LOAD_LOCAL, 2, OP_LOAD_LOCAL, 1, OP_INVOKE_REGISTERED, padId, 3,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      emptyArray(),
    )
    // Bounds-only (null predicates): the shape is structurally valid regardless of registration.
    assertTrue(
      validateOpStream(stream, valueParamCount = 2),
      "a value-position reorder block (3 stores, out-of-order loads) is depth-balanced + store-before-load",
    )
    // With both registered fn ids present it also passes the function-registry predicate.
    assertTrue(
      validateOpStream(
        stream, valueParamCount = 2,
        isFunctionRegistered = { it == fnId || it == padId },
      ),
      "the reorder-block chain validates with its registered factory ids",
    )
    // A load of a slot never stored (slot 3) must be rejected: the store-before-load guard.
    val badStream = OpStream(
      intArrayOf(OP_LOAD_LOCAL, 3, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      emptyArray(),
    )
    assertFalse(
      validateOpStream(badStream, valueParamCount = 2),
      "a load of an unwritten slot is rejected (no false-covered install)",
    )
  }
}
