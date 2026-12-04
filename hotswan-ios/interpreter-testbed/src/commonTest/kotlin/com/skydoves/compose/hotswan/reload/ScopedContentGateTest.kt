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
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Op-18 install-gate and registry tests. [validateOpStream] must hold the scope-as-params[0] contract
 * statically: the nested sub-stream of an [OP_INVOKE_COMPOSABLE_CONTENT_SCOPED] is validated with
 * `valueParamCount + 1` (the runtime prepends the scope), recursively (+1 per nesting level); malformed
 * operands, a non-stream const, or an unregistered scoped exit id (after startup) reject the stream
 * (baseline kept). Plus the [HotSwanExitRegistry] scoped-map behaviour: register/lookup/isRegistered/clear.
 */
class ScopedContentGateTest {

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
    }

    private val exitId = 777

    /** A balanced nested stream loading param [idx] into a stack EXIT (the minimal consuming shape). */
    private fun nestedLoading(idx: Int): OpStream =
        OpStream(intArrayOf(OP_LOAD_PARAM, idx, OP_INVOKE_COMPOSABLE_STACK, exitId, 1), arrayOf())

    private fun scopedStream(nested: OpStream): OpStream =
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0), arrayOf(nested))

    @Test
    fun nestedParamSpaceIsShiftedByOne() {
        // Outer arity 1, so the nested space is [scope, p0] = indices 0..1: index 1 is accepted...
        assertTrue(validateOpStream(scopedStream(nestedLoading(1)), valueParamCount = 1))
        // ...index 2 is out of the shifted space and rejected (an unshifted gate would wrongly accept it
        // under an outer arity of 3, or wrongly reject index 1 under an outer arity of 1; both pinned here).
        assertFalse(validateOpStream(scopedStream(nestedLoading(2)), valueParamCount = 1))
        // The scope itself (index 0) is loadable even for a zero-param outer block.
        assertTrue(validateOpStream(scopedStream(nestedLoading(0)), valueParamCount = 0))
        assertFalse(validateOpStream(scopedStream(nestedLoading(1)), valueParamCount = 0))
    }

    @Test
    fun nestingComposesTheShift() {
        // Op 18 inside an op-18 sub-stream: the inner space is [innerScope, outerScope, p0] = 0..2.
        val inner = nestedLoading(2)
        val mid = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0), arrayOf(inner))
        assertTrue(validateOpStream(scopedStream(mid), valueParamCount = 1))
        // One past the doubly shifted space: reject.
        val innerBad = nestedLoading(3)
        val midBad = OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0), arrayOf(innerBad))
        assertFalse(validateOpStream(scopedStream(midBad), valueParamCount = 1))
    }

    @Test
    fun malformedScopedOpsAreRejected() {
        // Truncated operands.
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED), arrayOf())))
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId), arrayOf())))
        // Const index out of bounds.
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 5), arrayOf())))
        // The nested const is not an OpStream.
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0), arrayOf("x"))),
        )
        // A malformed nested stream rejects the whole install (recursive validation).
        val badNested = OpStream(intArrayOf(OP_LOAD_PARAM), arrayOf())
        assertFalse(validateOpStream(scopedStream(badNested)))
    }

    @Test
    fun leadingArgsConsumeTheWholeStackLikeOp6() {
        // Pushes before the scoped content invoke are its leading args; depth resets to 0, so the stream is
        // balanced (rejecting an unconsumed push would break multi-arg scoped callees).
        val s = OpStream(
            intArrayOf(
                OP_PUSH_DEFAULT_OMITTED, OP_PUSH_DEFAULT_OMITTED,
                OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0,
            ),
            arrayOf(OpStream(intArrayOf(), arrayOf())),
        )
        assertTrue(validateOpStream(s, valueParamCount = 0))
    }

    @Test
    fun unregisteredScopedExitIdIsRejectedByThePredicate() {
        val s = scopedStream(OpStream(intArrayOf(), arrayOf()))
        // Bounds-only trust (no predicate) accepts...
        assertTrue(validateOpStream(s, valueParamCount = 1))
        // ...the registration predicate rejects an unregistered scoped id, and admits a registered one.
        assertFalse(validateOpStream(s, valueParamCount = 1, isRegistered = { false }))
        HotSwanExitRegistry.registerScopedContent(exitId) { _, _, _, _ -> }
        assertTrue(
            validateOpStream(s, valueParamCount = 1, isRegistered = { HotSwanExitRegistry.isRegistered(it) }),
        )
    }

    @Test
    fun scopedRegistryMapPins() {
        assertNull(HotSwanExitRegistry.lookupScopedContent(exitId))
        assertFalse(HotSwanExitRegistry.isRegistered(exitId))
        val invoker: HotSwanExitScopedContentInvoker = { _, _, _, _ -> }
        HotSwanExitRegistry.registerScopedContent(exitId, invoker)
        assertNotNull(HotSwanExitRegistry.lookupScopedContent(exitId))
        // isRegistered covers the scoped map (the validation predicate and the aggregator latch read it).
        assertTrue(HotSwanExitRegistry.isRegistered(exitId))
        // A scoped registration alone arms the startup latch (registration did happen: the entry-injected shape).
        HotSwanExitRegistry.runStartupAggregator()
        assertTrue(HotSwanExitRegistry.aggregatorHasRun)
        HotSwanExitRegistry.clear()
        assertNull(HotSwanExitRegistry.lookupScopedContent(exitId), "clear drops scoped registrations")
        assertFalse(HotSwanExitRegistry.aggregatorHasRun, "clear resets the latch")
    }
}
