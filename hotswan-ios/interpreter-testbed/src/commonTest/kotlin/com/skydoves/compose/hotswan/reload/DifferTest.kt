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
@file:OptIn(InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The slot-key differ: the silent-corruption gate for Kotlin/Native Compose hot reload.
 *
 * The inbound @Composable content-lambda ABI is the riskiest seam: a one-slot-off interpreted reload does
 * not throw, it silently corrupts the composition, so it cannot fail safe to `RestartRequired`.
 * [SlotKeyDiffer] captures the real Compose group/slot structure (via `Composer.compositionData`,
 * reachable on Kotlin/Native commonMain) and asserts an interpreted reload reproduces the compiled
 * baseline's structure. This test checks the gate both ways:
 *  1. [faithfulReloadPreservesSlotKeyStructureAndState]: a faithful reload (`worldViaThunkOpStream`,
 *     1 remember = the baseline's slot shape) leaves the group/slot structure identical (and state preserved);
 *  2. [differCatchesMisalignedInterpretedBodyAndPassesFaithful]: an interpreted body with an extra
 *     remember slot ([misalignedExtraStateStream]) produces a different structure and the differ flags it
 *     (`assertNotEquals`), while the faithful body still matches (`assertEquals`), so the gate is decisive,
 *     not merely "always different".
 *
 * The reload subject is [GreetingV3] (the registry-driven reloadable @Composable), driven as
 * [IntegrationTest] does: `HotSwanBlocks.install(GREETINGV3_KEY, stream)` + `interpreterGeneration` nudge +
 * `advance()`.
 */
class DifferTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /**
     * A deliberately misaligned op-stream: it remembers twice where the baseline remembers once. It still
     * runs without error (the second `OP_REMEMBER_STATE` creates a second `mutableStateOf` on a fresh slot,
     * then `OP_EMIT` reads it), but it lands an extra slot in the `ComposableLambda` restart group, so its
     * slot structure diverges from the compiled baseline. This is the silent corruption the gate must
     * catch: the reload "succeeds" and paints text, yet the composition's slot shape is wrong (and
     * `sink.counter` ends up pointing at the extra fresh state, not the preserved one).
     */
    private val misalignedExtraStateStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

    /**
     * A deliberately retyped op-stream: it remembers a raw `String` ([OP_REMEMBER_VALUE]) where the
     * baseline remembers a `MutableState` ([OP_REMEMBER_STATE]). It runs without error and lands the same
     * slot count (one remember), so a count-only differ is blind to it, but the slot's value type differs
     * (`String` vs the `MutableState` impl).
     */
    private val retypedSlotStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_VALUE, 0), arrayOf("World"))

    @Test
    fun faithfulReloadPreservesSlotKeyStructureAndState() = runComposition {
        val sink = Sink()
        var compData: CompositionData? = null
        setContent {
            compData = currentComposer.compositionData // capture the live slot-table handle
            GreetingV3(sink)
        }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline renders")
        val baselineShape = SlotKeyDiffer.capture(compData!!)

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Faithful interpreted reload: worldViaThunkOpStream remembers once (same slot shape as baseline)
        // and dispatches into compiled `formatText` (exit), the IntegrationTest reload path.
        HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World#5", sink.text, "faithful interpreted reload preserves the remember state")
        val reloadedShape = SlotKeyDiffer.capture(compData)

        // Faithful side: the interpreted reload reproduces the baseline's group/slot structure exactly. If
        // a change makes the interpreted body land one slot off, this assertion fails instead of silently
        // corrupting the composition.
        assertEquals(
            baselineShape,
            reloadedShape,
            "faithful reload must preserve the slot-key structure\n" +
                "baseline:\n${baselineShape.render()}\nreloaded:\n${reloadedShape.render()}",
        )
    }

    /**
     * The shipped shape. [faithfulReloadPreservesSlotKeyStructureAndState] validates [GreetingV3], which
     * uses `rememberComposableLambda`. The compiler (`ReloadableAdapterInjector`) emits `composableLambda`
     * instead, which opens an extra movable group (`key.rol(1)`) around the block, a different slot shape.
     * This test captures [GreetingV4] (the compiler-generated adapter, `@Reloadable`, auto-rewritten) and
     * asserts an interpreted reload at its funKey is slot-faithful to its own compiled baseline, so the
     * `composableLambda` shape the compiler ships is itself slot-preserving. Driven like
     * [GeneratedAdapterTest]: GreetingV4's generated adapter has no internal nudge, so the root scope reads
     * a `nudge` state and bumping it re-invokes the (non-skippable) GreetingV4 to swap `_block`.
     */
    @Test
    fun compilerShippedGreetingV4ReloadIsSlotFaithfulToBaseline() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        var compData: CompositionData? = null
        setContent {
            nudge.value // root reads nudge; bumping it re-invokes non-skippable GreetingV4 (reload trigger)
            compData = currentComposer.compositionData // capture the live slot-table handle
            GreetingV4(sink)
        }
        advance()
        assertEquals("Hello 0", sink.text, "compiler-generated GreetingV4 baseline renders")
        val baselineShape = SlotKeyDiffer.capture(compData!!)

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Faithful interpreted reload at GreetingV4's funKey: worldViaThunkOpStream remembers once (same slot
        // shape as the baseline) and dispatches into compiled `formatText` (exit). Nudge the root scope (the
        // compiler-generated adapter's recompose trigger) to swap `_block` to the interpreted block.
        HotSwanBlocks.install(GREETINGV4_KEY, worldViaThunkOpStream)
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("World#5", sink.text, "faithful interpreted reload preserves the remember state")
        val reloadedShape = SlotKeyDiffer.capture(compData)

        // Shipped `composableLambda` shape: the compiler-generated GreetingV4 reload reproduces its compiled
        // baseline's group/slot structure exactly, the same assertion as the GreetingV3
        // (rememberComposableLambda) faithful test, on the shape the compiler emits.
        assertEquals(
            baselineShape,
            reloadedShape,
            "compiler-shipped GreetingV4 faithful reload must preserve the slot-key structure\n" +
                "baseline:\n${baselineShape.render()}\nreloaded:\n${reloadedShape.render()}",
        )
    }

    @Test
    fun differCatchesMisalignedInterpretedBodyAndPassesFaithful() {
        // Three fresh compositions of the same subject (GreetingV3), varying only the installed body:
        val compiled = captureFreshShape(install = null) // compiled baseline (1 remember)
        val faithful = captureFreshShape(install = worldViaThunkOpStream) // interpreted, 1 remember
        val misaligned = captureFreshShape(install = misalignedExtraStateStream) // interpreted, 2 remembers

        // Positive control (the differ is not "always different"): a faithful interpreted body reproduces
        // the compiled baseline's slot-key structure exactly.
        assertEquals(
            compiled,
            faithful,
            "faithful interpreted body must match the compiled baseline structure\n" +
                "compiled:\n${compiled.render()}\nfaithful:\n${faithful.render()}",
        )

        // The differ flags the misaligned interpreted body (extra remember slot): the silent corruption
        // that would otherwise render fine yet corrupt the composition.
        assertNotEquals(
            compiled,
            misaligned,
            "differ must FLAG the misaligned interpreted body (extra remember slot = silent corruption)\n" +
                "compiled:\n${compiled.render()}\nmisaligned:\n${misaligned.render()}",
        )
    }

    /**
     * Same-count retype detection. [retypedSlotStream] remembers a raw `String` where the baseline
     * remembers a `MutableState`: the same slot count, a different slot type. A count-only projection
     * ([CompositionShape.countsOnly]) is blind to it, shown by `assertEquals` on the count-only
     * fingerprints, while the full differ (which captures each own slot's value type) flags it
     * (`assertNotEquals` on the full shapes). A same-count, same-type reorder remains a structural blind
     * spot (see [SlotKeyDiffer]).
     */
    @Test
    fun differCatchesSameCountSlotRetype() {
        val compiled = captureFreshShape(install = null) // compiled baseline: a MutableState slot
        val retyped = captureFreshShape(install = retypedSlotStream) // interpreted: a String slot, same count

        // Count-only control: the slot counts are identical, so a count-only differ would miss the retype.
        assertEquals(
            compiled.countsOnly(),
            retyped.countsOnly(),
            "the retype has the same slot COUNTS as the baseline (count-only differ is blind to it)\n" +
                "compiled:\n${compiled.render()}\nretyped:\n${retyped.render()}",
        )

        // The slot-type differ flags the same-count retype.
        assertNotEquals(
            compiled,
            retyped,
            "strengthened differ must FLAG the same-count RETYPE (String slot vs MutableState slot)\n" +
                "compiled:\n${compiled.render()}\nretyped:\n${retyped.render()}",
        )
    }

    /**
     * Renders a fresh composition of [GreetingV3] with [install] (if non-null) installed at
     * [GREETINGV3_KEY] before first composition, so the interpreted body inserts its slots cleanly, then
     * captures the settled slot-key structure.
     */
    private fun captureFreshShape(install: OpStream?): CompositionShape {
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
        if (install != null) HotSwanBlocks.install(GREETINGV3_KEY, install)
        var shape: CompositionShape? = null
        runComposition {
            val sink = Sink()
            var compData: CompositionData? = null
            setContent {
                compData = currentComposer.compositionData
                GreetingV3(sink)
            }
            advance()
            shape = SlotKeyDiffer.capture(compData!!)
        }
        HotSwanBlocks.clear()
        return shape!!
    }
}
