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

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `OP_REMEMBER_STATE_CONST` (op 17): non-Int `remember { mutableStateOf(<literal>) }`.
 * Op 1 (`[1, initialInt]`) carries its seed as an inline int, so only `Int` state is expressible; op 17
 * (`[17, constIdx]`) seeds the remembered `MutableState<Any?>` from the const pool (String, Boolean,
 * hydrated value class, ...). Against a real headless composition:
 *  1. a fresh slot initializes from `consts[constIdx]` (a value op 1 cannot carry);
 *  2. a live-edited value survives a reload with a different seed (the slot is reused; the initializer
 *     does not re-run on an occupied slot). This is scoped: these tests drive [interpretBlock]
 *     directly, so no [HotSwanBlocks.install] runs and the install-time factory diff never arms
 *     anything. A real push of an edited seed goes through `install`, is armed, and does re-seed (see
 *     [RememberFactoryChangeReinitTest]). Pinned here is the unsignalled path: without evidence that
 *     the initializer moved, an occupied slot is always kept;
 *  3. the install gate accepts the well-formed op, rejects truncated/out-of-bounds forms, and op 1 is
 *     unchanged.
 */
class RememberStateConstTest {

    @AfterTest
    fun tearDown() {
        m1CurrentBlockN = m1BaselineBlockN
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    @Test
    fun freshSlotSeedsFromConstPoolAndSurvivesReloadWithADifferentSeed() = runComposition {
        val sink = Sink()
        // The interpreted body is live from the first composition: the fresh slot must be seeded from the
        // const pool with a String, a shape op 1's inline-Int operand cannot encode.
        m1CurrentBlockN =
            interpretBlock(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("seed")))
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals("seed", sink.stateConst?.value, "fresh slot must initialize from consts[0]")

        // Live-edit the remembered state (what a user interaction does between reloads)...
        Snapshot.withMutableSnapshot { sink.stateConst!!.value = 42 }
        advance()

        // ...then reload the same-shape stream with a different seed const: the slot must be reused (the
        // initializer never re-runs on an occupied slot), so the live 42 survives and "other" is never
        // observed.
        m1CurrentBlockN =
            interpretBlock(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("other")))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals(42, sink.stateConst?.value, "reload must preserve the remembered slot, not re-seed it")
    }

    @Test
    fun boolAndValueClassStyleConstsSeedTheSlot() = runComposition {
        // A Boolean seed, the second literal family the producer emits through the const pool. (On a
        // device a Color seed arrives the same way: the reload server hydrates the value-class const
        // before install, so the interpreter only sees a ready boxed value in the pool.)
        val sink = Sink()
        m1CurrentBlockN =
            interpretBlock(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf(true)))
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals(true, sink.stateConst?.value, "Boolean const must seed the remembered state")
    }

    @Test
    fun floatLongDoubleConstsSeedTheSlot() = runComposition {
        // Float/Long/Double ride their own wire tags (FloatConst/LongConst/DoubleConst) and the
        // Kotlin/Native codec decodes them to real Kotlin values, so op 17 seeds them with no interpreter
        // change (`mutableStateOf<Any?>(consts[idx])` is type-agnostic). This is the runtime half of
        // `remember { mutableStateOf(1.0f / 0L / 0.0) }`.
        val sink = Sink()
        // A Float seeds the fresh slot (a value op 1's inline-Int operand cannot encode).
        m1CurrentBlockN =
            interpretBlock(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf(1.5f)))
        setContent { ReloadableGreetingV2(sink) }
        advance()
        assertEquals(1.5f, sink.stateConst?.value, "Float const must seed the remembered state")

        // Live-edit the slot to a Long value (what a user interaction does), then reload with a Double
        // seed: the slot is reused, so the live Long survives and the Double seed is never observed. All
        // three primitive types flow through the const pool untouched (no narrowing or boxing surprise).
        Snapshot.withMutableSnapshot { sink.stateConst!!.value = 7L }
        advance()
        m1CurrentBlockN =
            interpretBlock(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf(2.25)))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals(7L, sink.stateConst?.value, "reload must preserve the live Long slot, not re-seed to Double")
    }

    @Test
    fun validateGateAcceptsWellFormedAndRejectsMalformedForms() {
        // Well-formed: operand present, const index in bounds; any const type is a legal seed.
        assertTrue(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("x"))))
        assertTrue(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 1), arrayOf(1, false))))
        // Truncated (missing const-index operand): reject, baseline kept.
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST), arrayOf("x"))))
        // Const index out of bounds (both sides): reject, baseline kept.
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 1), arrayOf("x"))))
        assertFalse(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, -1), arrayOf("x"))))
        // Op 1: the inline-Int form validates with no consts required.
        assertTrue(validateOpStream(OpStream(intArrayOf(OP_REMEMBER_STATE, 7), arrayOf())))
    }
}
