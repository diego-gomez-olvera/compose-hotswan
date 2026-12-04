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
import kotlin.test.assertTrue

/**
 * Install-gate tests for op 33 ([OP_INVOKE_PARAM_CONTENT]). The op invokes `params[paramIndex]`
 * directly, with no registry lookup and no fallback path, so [validateOpStream] is the only thing
 * standing between a malformed operand and an index-out-of-bounds at render, inside a live composition.
 *
 * Three properties are pinned, each a distinct failure mode:
 *  1. the param-index bound, identical to [OP_LOAD_PARAM]'s, including inside nested sub-streams where
 *     the correct bound differs per nesting kind (op 6 keeps `valueParamCount`, op 18 shifts to `+1`);
 *  2. stack neutrality: the op must contribute nothing to the validator's depth accounting, since the
 *     lambda comes from `params`, not the value stack. Modelled as a push, a stream ending with it
 *     would fail the terminal `depth == requiredEndDepth` check and every wrapper composable would be
 *     rejected at install;
 *  3. version skew: an older runtime must reject rather than mis-execute (covered by the unknown-opcode
 *     test in `RobustnessTest`; asserted here from the other side, that 33 is known).
 */
class ParamContentGateTest {

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
    }

    private fun stream(idx: Int): OpStream =
        OpStream(intArrayOf(OP_INVOKE_PARAM_CONTENT, idx), arrayOf())

    @Test
    fun paramIndexIsBoundedByTheBlockArity() {
        assertTrue(validateOpStream(stream(0), valueParamCount = 1), "index 0 of a 1-param block")
        assertFalse(validateOpStream(stream(1), valueParamCount = 1), "index 1 is out of a 1-param block")
        assertFalse(validateOpStream(stream(-1), valueParamCount = 1), "a negative index")
        assertFalse(validateOpStream(stream(0), valueParamCount = 0), "any index of a 0-param block")
    }

    @Test
    fun aMissingOperandRejects() {
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_INVOKE_PARAM_CONTENT), arrayOf()), valueParamCount = 1),
            "a truncated `[33]` must reject, not read past the end",
        )
    }

    @Test
    fun theOpIsStackNeutral() {
        // A stream that is only this op must validate: the terminal invariant is `depth == 0`, so any
        // non-zero depth contribution would reject the commonest wrapper body (`{ content() }`).
        assertTrue(validateOpStream(stream(0), valueParamCount = 1))
        // It must also not consume a pending push: a load followed by the op leaves depth 1, not 0.
        assertFalse(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_PARAM_CONTENT, 0), arrayOf()),
                valueParamCount = 1,
            ),
            "the op must not pop — a leftover stacked value is still a depth error",
        )
    }

    @Test
    fun nestedSubStreamsInheritTheCorrectBound() {
        val exitId = 4242
        HotSwanExitRegistry.registerContent(exitId) { _, content, c, _ -> content(c, 0) }
        HotSwanExitRegistry.registerScopedContent(exitId) { _, content, c, _ -> content(Unit, c, 0) }

        // Op 6 threads the same params array, so the nested bound is the outer valueParamCount.
        val inContent = { idx: Int ->
            OpStream(
                intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, exitId, 0),
                arrayOf(OpStream(intArrayOf(OP_INVOKE_PARAM_CONTENT, idx), arrayOf())),
            )
        }
        assertTrue(validateOpStream(inContent(0), valueParamCount = 1), "outer param 0 is addressable from arity-0 content")
        assertFalse(validateOpStream(inContent(1), valueParamCount = 1), "…but index 1 is not, for a 1-param block")

        // Op 18 prepends the scope, so the nested bound is valueParamCount + 1, and the outer param
        // therefore sits at index 1.
        val inScoped = { idx: Int ->
            OpStream(
                intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, exitId, 0),
                arrayOf(OpStream(intArrayOf(OP_INVOKE_PARAM_CONTENT, idx), arrayOf())),
            )
        }
        assertTrue(validateOpStream(inScoped(1), valueParamCount = 1), "the outer param shifts to 1 inside scoped content")
        assertFalse(validateOpStream(inScoped(2), valueParamCount = 1), "…and index 2 is out of the shifted space")
    }
}
