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

import androidx.compose.runtime.compositionLocalOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The install-time gate for the two value ops, as [validateOpStream] accounts for them:
 *
 *  - [OP_CONSUME_COMPOSITION_LOCAL] (`[10, localId]`): operand present, pushes +1 on the static value
 *    stack, and, when the [HotSwanCompositionLocalRegistry] predicate is threaded, an unregistered
 *    `localId` rejects the stream (the runtime resolves it with `lookup(id)!!` and no fallback path, so
 *    installing it would be a guaranteed NPE at render; rejecting keeps the baseline).
 *  - [OP_INVOKE_GETTER] (`[11, getterId]`): operand present, requires depth ≥ 1 (a receiver must be on the
 *    stack, else the runtime pop would underflow), net depth 0, unregistered `getterId` rejected.
 *
 * Plus the install trust boundary: [HotSwanBlocks.install] threads the real registries' predicates
 * unconditionally (no `aggregatorHasRun` latch: unlike an exit id there is no bridge fallback that could
 * still serve the id), so an unregistered local/getter id keeps the baseline even before startup.
 */
class ValueOpsGateTest {

  private val localId = 0xD1A
  private val getterId = 0xD2B

  // `[consume local, getter, exit(1 arg)]`: the canonical theme-token chain (push, pop-push, consume 1).
  private fun chainStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_CONSUME_COMPOSITION_LOCAL, localId,
        OP_INVOKE_GETTER, getterId,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      emptyArray(),
    )

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
  }

  @Test
  fun validateAcceptsRegisteredIdsAndRejectsUnregisteredForOps10And11() {
    val s = chainStream()
    // Both ids known: accepted (depth: +1 consume, net-0 getter, −1 exit, so balanced).
    assertTrue(
      validateOpStream(s, 1, isLocalRegistered = { it == localId }, isGetterRegistered = { it == getterId }),
      "a registered local + getter chain passes the gate",
    )
    // An unregistered local id rejects the stream (it would be a `lookup(id)!!` NPE at render otherwise).
    assertFalse(
      validateOpStream(s, 1, isLocalRegistered = { false }, isGetterRegistered = { it == getterId }),
      "an unregistered CompositionLocal id must reject the stream",
    )
    // An unregistered getter id rejects the stream.
    assertFalse(
      validateOpStream(s, 1, isLocalRegistered = { it == localId }, isGetterRegistered = { false }),
      "an unregistered getter id must reject the stream",
    )
    // No predicates threaded (a direct caller): bounds-only trust boundary, consistent with the exit
    // predicate's null semantics.
    assertTrue(validateOpStream(s, 1), "null predicates keep the bounds-only trust boundary")
  }

  @Test
  fun validateDepthAccountingForConsumeAndGetter() {
    // OP_CONSUME_COMPOSITION_LOCAL pushes: an unconsumed push leaves depth 1 ≠ 0, unbalanced, so rejected.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_CONSUME_COMPOSITION_LOCAL, localId), emptyArray()), 1),
      "a consumed-local value left on the stack (never consumed by an invoke) is unbalanced",
    )
    // OP_INVOKE_GETTER on an empty stack underflows and is rejected (the crash this gate exists to prevent).
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_INVOKE_GETTER, getterId), emptyArray()), 1),
      "a getter with no receiver on the stack must be rejected (underflow)",
    )
    // Getter is pop-1/push-1 (net 0): consume → getter → getter → exit(1) stays balanced and is accepted.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(
            OP_CONSUME_COMPOSITION_LOCAL, localId,
            OP_INVOKE_GETTER, getterId,
            OP_INVOKE_GETTER, getterId,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
          ),
          emptyArray(),
        ),
        1,
      ),
      "a chained getter (pop 1, push 1) keeps the stack balanced",
    )
    // A getter's receiver can equally come from OP_LOAD_CONST/OP_LOAD_PARAM (any push).
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_GETTER, getterId, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
          arrayOf("receiver"),
        ),
        1,
      ),
      "a const-sourced receiver feeds the getter",
    )
    // Truncated operands are rejected for both ops.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_CONSUME_COMPOSITION_LOCAL), emptyArray()), 1),
      "OP_CONSUME_COMPOSITION_LOCAL with no localId operand is malformed",
    )
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_GETTER), arrayOf("r")), 1),
      "OP_INVOKE_GETTER with no getterId operand is malformed",
    )
  }

  @Test
  fun validateThreadsValueOpPredicatesIntoNestedContentStreams() {
    // A nested content sub-stream referencing an unregistered local id must reject the whole stream: the
    // nested runOps would hit the same `lookup(id)!!` at render.
    val nested = OpStream(
      intArrayOf(
        OP_CONSUME_COMPOSITION_LOCAL, localId,
        OP_INVOKE_GETTER, getterId,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      emptyArray(),
    )
    val outer = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0), arrayOf<Any?>(nested))
    assertTrue(
      validateOpStream(outer, 1, isLocalRegistered = { it == localId }, isGetterRegistered = { it == getterId }),
      "a nested chain with registered ids passes",
    )
    assertFalse(
      validateOpStream(outer, 1, isLocalRegistered = { false }, isGetterRegistered = { it == getterId }),
      "an unregistered local id INSIDE a nested content stream rejects the whole stream",
    )
    assertFalse(
      validateOpStream(outer, 1, isLocalRegistered = { it == localId }, isGetterRegistered = { false }),
      "an unregistered getter id INSIDE a nested content stream rejects the whole stream",
    )
  }

  @Test
  fun installRejectsUnregisteredLocalOrGetterUnconditionallyKeepingBaseline() {
    // No aggregator has run (the exit registration gate is dormant), yet the value-op registries are still
    // authoritative (no fallback path exists for them), so the unregistered chain is rejected outright.
    assertFalse(HotSwanExitRegistry.aggregatorHasRun, "no aggregator in this test")
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "an unregistered CompositionLocal/getter id is rejected even BEFORE startup (NPE-at-render otherwise)",
    )
    val baseline = Any()
    assertTrue(
      HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline) === baseline,
      "the compiled baseline is preserved on rejection",
    )

    // Register only the local: still rejected (the getter is missing).
    HotSwanCompositionLocalRegistry.register(localId, compositionLocalOf { "default" })
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "a registered local with an unregistered getter still rejects",
    )

    // Register the getter too: the chain now installs (exit ids stay bounds-only before the aggregator runs).
    HotSwanGetterRegistry.register(getterId) { r -> r }
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, chainStream(), valueParamCount = 1),
      "with both value-op ids registered the chain installs",
    )
  }
}
