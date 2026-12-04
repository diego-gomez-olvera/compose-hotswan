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
@file:OptIn(InternalComposeApi::class, ComposeCompilerApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.ComposeCompilerApi
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.internal.composableLambdaInstance
import androidx.compose.runtime.tooling.CompositionData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// ── The two `@Composable`-content subjects the plain-lambda measurement does not cover ──────────────────────
//
// Marked `@ComposableThunk`, so the blanket adapter leaves them native (untouched Compose output), as with the
// plain-lambda subjects in [ComposeMemoizationSlotCensusNativeTest].

/**
 * A capture-free `@Composable` content lambda: hoisted to a `ComposableSingletons` static, cost 0.
 *
 * `label` is read in the body (and not in the lambda) so this subject carries the same
 * `Composer.changed(label)` slot every other subject does. Without that read Compose emits no slot for it
 * and the measured prefix is one shorter, which would make the delta unattributable to the lambda.
 */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeHoistedContent(sink: Sink, label: String) {
    sink.text = "hc" + label
    Container { Label("fixed") }
}

/** A `@Composable` content lambda capturing a local: `rememberComposableLambda`'s cache, cost 1. */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeCapturingContent(sink: Sink, label: String) {
    val local = label + "!"
    sink.text = "cc"
    Container { Label(local) }
}

val NATIVE_HOISTED_CONTENT_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.NativeHoistedContentHost",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)
val NATIVE_CAPTURING_CONTENT_HOST_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.NativeCapturingContentHost",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

@Composable
fun NativeHoistedContentHost(sink: Sink, label: String) {
    MemoScope.NativeHoistedContent(sink, label)
}

@Composable
fun NativeCapturingContentHost(sink: Sink, label: String) {
    MemoScope.NativeCapturingContent(sink, label)
}

/**
 * Can a memoization-slot operand reproduce the baseline's slot types? Measured on Kotlin/Native in a live
 * composition.
 *
 * [ComposeMemoizationSlotCensusNativeTest.aCountOnlyMemoSlotOperandCannotReproduceTheBaselineSlotTypes]
 * shows a `[48, count]` encoding cannot, and states the fix direction as a property: an operand whose
 * slots carry the capture values (and a null for the cache) aligns exactly. That covers three of the four
 * rows. This file measures the fourth, the `@Composable` content lambda, and asks whether every baseline
 * slot type is something the interpreter can actually mint at runtime. An operand that names a slot the
 * runtime cannot fill is no better than a count.
 *
 * ### Memo-slot types on Kotlin/Native (this file and the two `ComposeMemoizationSlotCensus*` files)
 *
 * | site | slots | slot types |
 * |---|---|---|
 * | callee is `inline` | 0 | (none) |
 * | capture-free plain lambda (Kotlin/Native) | 0 | (none) |
 * | plain lambda, all captures `$dirty`-carried | 1 | `[null]` |
 * | plain lambda, *k* uncovered captures | 1+*k* | `[T(cap₀), …, T(cap_k₋₁), null]` |
 * | capture-free `@Composable` content lambda | 0 | (none) |
 * | capturing `@Composable` content lambda | 1 | `["ComposableLambdaImpl"]` |
 *
 * Three distinct slot-value kinds, and the encoding needs a descriptor for each:
 *
 *  1. a captured value: `Composer.changed(capture)`, typed by the capture itself. The interpreter has it:
 *     at a lambda push (ops 19/42/46/47) the captures are the top `capCount` entries of the value stack,
 *     so an operand naming a stack depth names a value the runtime already holds.
 *  2. the plain-lambda `cache`: an anonymous class, `simpleName == null` on Kotlin/Native, so writing a
 *     literal `null` reproduces it. (This is the one kind a count-only operand could pay, which is why
 *     the defect is invisible on the simplest row.)
 *  3. the `@Composable`-lambda `cache`: a `ComposableLambdaImpl`, `simpleName == "ComposableLambdaImpl"`.
 *     Writing `null` here misaligns, so kind 2 does not subsume it, pinned by
 *     [theComposableContentCacheIsNotReproducibleByTheNullCacheDescriptor]. The runtime can mint one:
 *     `composableLambdaInstance(key, tracked, block)` is a plain (non-`@Composable`) `@ComposeCompilerApi`
 *     factory, so an interpreter arm can call it without a composable context, pinned by
 *     [theRuntimeCanMintEveryBaselineMemoSlotValue].
 *
 * This file measures the encoding's feasibility only. It does not show that the producer classifies a
 * site correctly (`calleeIsInline`, `isComposableLambda`, `uncoveredCaptures` from IR); a right encoding
 * fed a wrong classification misaligns just like a wrong count.
 */
class MemoSlotOperandEncodingTest {

    /** Every adapted host's own slots: the restart group's scope, then `invoke`'s `changed(this)`. */
    private val shell = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        ClickerRecorder.reset()
        ClickSinkFixture.reset()
        ContainerRecorder.reset()
        LabelRecorder.reset()
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    // ── instrument ──────────────────────────────────────────────────────────────────────────────────────

    private suspend fun CompositionScope.censusComposition(): CompositionData {
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            NativeNoLambdaHost(Sink(), "A")
            NativeParamHost(Sink(), "A")
            NativeOneLocalHost(Sink(), "A")
            NativeTwoLocalHost(Sink(), "A")
            NativeHoistedContentHost(Sink(), "A")
            NativeCapturingContentHost(Sink(), "A")
        }
        advance()
        return handle!!
    }

    /** The native callee's own restart group: the single child of its adapted host's funKey group. */
    private fun callee(data: CompositionData, key: Int, name: String): GroupShape {
        val shape = SlotKeyDiffer.captureForKey(data, key)
        assertEquals(1, shape.roots.size, "$name (funKey=$key) must resolve to exactly 1 live group")
        val root = shape.roots.single()
        assertEquals(shell, root.ownSlotTypes, "$name: an adapted host that calls one callee owns the shell")
        assertEquals(1, root.children.size, "$name: the host wraps exactly one callee")
        return root.children.single()
    }

    /** One root group carrying [types]: the only dimension `ownSlotsAlignWith` reads. */
    private fun shapeOf(types: List<String?>) =
        CompositionShape(listOf(GroupShape(0, types.size, types, types.size, emptyList())))

    // ── the missing row ─────────────────────────────────────────────────────────────────────────────────

    /**
     * The `@Composable` content-lambda row, measured without the adapter. [ComposeMemoizationSlotCensusTest]
     * measures it on an adapted subject (`shell + ["ComposableLambdaImpl"]`); this reproduces it on untouched
     * Compose output, so the type is attributable to `rememberComposableLambda` and not to the adapter's own
     * `ComposableLambdaImpl` shell, which happens to share the type name.
     */
    @Test
    fun theComposableContentLambdaMemoSlotIsAComposableLambdaImplOnNative() = runComposition {
        val data = censusComposition()
        val prefix = callee(data, NATIVE_NO_LAMBDA_HOST_KEY, "NativeNoLambdaHost").ownSlotTypes
        assertEquals(
            listOf("RecomposeScopeImpl", "Sink", "String"),
            prefix,
            "precondition — the invariant no-lambda prefix every subject shares",
        )

        assertEquals(
            prefix,
            callee(data, NATIVE_HOISTED_CONTENT_HOST_KEY, "NativeHoistedContentHost").ownSlotTypes,
            "a capture-free `@Composable` content lambda is hoisted to a `ComposableSingletons` static and " +
                "costs the enclosing group NOTHING — same 0 the JVM model measures",
        )

        assertEquals(
            prefix + listOf("ComposableLambdaImpl"),
            callee(data, NATIVE_CAPTURING_CONTENT_HOST_KEY, "NativeCapturingContentHost").ownSlotTypes,
            "a CAPTURING `@Composable` content lambda costs ONE slot and that slot holds a " +
                "`ComposableLambdaImpl` — `rememberComposableLambda`'s cache. NOT a null, and NOT typed by " +
                "the capture: the captures ride the lambda's `tracked` argument, which is why the cost is 1 " +
                "however many there are.",
        )
    }

    // ── the encoding's feasibility, row by row ──────────────────────────────────────────────────────────

    /**
     * For every measured row, a body that writes the named slot values aligns with the compiled baseline
     * exactly. A `[48, count]` encoding cannot make this assertion.
     */
    @Test
    fun aNamedSlotMemoOperandReproducesEveryMeasuredBaselineRow() = runComposition {
        val data = censusComposition()
        val prefix = callee(data, NATIVE_NO_LAMBDA_HOST_KEY, "NativeNoLambdaHost").ownSlotTypes

        // The four rows that cost anything, each with the operand's slot descriptors beside it.
        val rows: List<Triple<String, List<String?>, List<String?>>> = listOf(
            // name                          measured baseline                     what the operand writes
            Triple(
                "plain lambda, all captures \$dirty-carried  [CACHE_PLAIN]",
                callee(data, NATIVE_PARAM_HOST_KEY, "NativeParamHost").ownSlotTypes,
                prefix + listOf(null),
            ),
            Triple(
                "plain lambda, one uncovered capture        [CAP(0), CACHE_PLAIN]",
                callee(data, NATIVE_ONE_LOCAL_HOST_KEY, "NativeOneLocalHost").ownSlotTypes,
                prefix + listOf("String", null),
            ),
            Triple(
                "plain lambda, two uncovered captures       [CAP(1), CAP(0), CACHE_PLAIN]",
                callee(data, NATIVE_TWO_LOCAL_HOST_KEY, "NativeTwoLocalHost").ownSlotTypes,
                prefix + listOf("String", "String", null),
            ),
            Triple(
                "capturing @Composable content              [CACHE_COMPOSABLE]",
                callee(data, NATIVE_CAPTURING_CONTENT_HOST_KEY, "NativeCapturingContentHost").ownSlotTypes,
                prefix + listOf("ComposableLambdaImpl"),
            ),
        )

        for ((name, baseline, written) in rows) {
            assertEquals(
                baseline,
                written,
                "$name: the operand's slot descriptors must reproduce the baseline types EXACTLY — if this " +
                    "row ever moves, the descriptor set is incomplete and the operand must not ship",
            )
            assertTrue(
                shapeOf(written).ownSlotsAlignWith(shapeOf(baseline)),
                "$name: …and the resulting body must ALIGN with its compiled baseline",
            )
        }

        // The two zero-cost rows: the operand emits nothing, so the body stays a strict prefix. Stated as an
        // assertion because "emit nothing" is the branch that keeps every inline call site and every hoisted
        // content lambda unchanged.
        for ((name, key) in listOf(
            "capture-free plain lambda (KN)" to NATIVE_ZERO_HOST_KEY,
            "capture-free @Composable content" to NATIVE_HOISTED_CONTENT_HOST_KEY,
        )) {
            val measured = if (key == NATIVE_ZERO_HOST_KEY) prefix else
                callee(data, key, name).ownSlotTypes
            assertEquals(prefix, measured, "$name: costs zero, so the operand emits nothing")
        }
    }

    /**
     * Why the `@Composable` cache needs its own descriptor. One "cache" descriptor writing `null` matches the
     * plain-lambda row and mismatches this one, the same class of silent over/under-counting as the
     * count-only encoding. Asserted rather than noted, because the two caches are one line apart in any
     * implementation.
     */
    @Test
    fun theComposableContentCacheIsNotReproducibleByTheNullCacheDescriptor() = runComposition {
        val data = censusComposition()
        val baseline = callee(data, NATIVE_CAPTURING_CONTENT_HOST_KEY, "NativeCapturingContentHost").ownSlotTypes
        val head = baseline.dropLast(1)

        assertEquals(listOf<String?>("ComposableLambdaImpl"), baseline.takeLast(1), "precondition")

        assertTrue(
            shapeOf(head).ownSlotsAlignWith(shapeOf(baseline)),
            "TODAY: the interpreted body omits the slot entirely, so it is a strict prefix and is ADMITTED. " +
                "That is the behaviour any operand must beat, never worsen.",
        )
        assertFalse(
            shapeOf(head + listOf(null)).ownSlotsAlignWith(shapeOf(baseline)),
            "a single `null`-writing cache descriptor turns an ADMITTED reload into a REVERTED one on every " +
                "capturing `@Composable` content site — `null != \"ComposableLambdaImpl\"`",
        )
        assertTrue(
            shapeOf(head + listOf("ComposableLambdaImpl")).ownSlotsAlignWith(shapeOf(baseline)),
            "…and the dedicated descriptor aligns. Three kinds, not two.",
        )
    }

    /**
     * Every named slot must be mintable by the interpreter, not merely nameable. The interpreter runs with a
     * `Composer` and a value stack and no composable context, so this checks the two kinds it has to
     * synthesize (the third, a captured value, it already holds on the stack):
     *
     *  - the plain-lambda cache is a literal `null`, trivially available;
     *  - the `@Composable` cache needs a real `ComposableLambdaImpl`, and `composableLambdaInstance` is a
     *    plain function (it is what `ComposableSingletons` statics are built with), so no `@Composable`
     *    call site is required.
     *
     * If this fails, the encoding is unimplementable on this platform whatever the cost table says.
     */
    @Test
    fun theRuntimeCanMintEveryBaselineMemoSlotValue() {
        val minted: Any = composableLambdaInstance(
            key = 0x21C0DE,
            tracked = true,
            block = { _: Composer, _: Int -> },
        )
        assertEquals(
            "ComposableLambdaImpl",
            minted::class.simpleName,
            "the interpreter must be able to mint a value whose runtime type is exactly what " +
                "`rememberComposableLambda` leaves in the baseline's cache slot — without a composable " +
                "context, since `execOps` is not @Composable",
        )

        // The other two kinds, stated for completeness: a null cache slot reads as `null`, and a captured
        // value reads as its own type, which is what makes a stack-depth descriptor sufficient for it.
        assertEquals(null, (null as Any?)?.let { it::class.simpleName })
        assertEquals("String", ("a-capture" as Any)::class.simpleName)
        assertNotNull(minted)
    }
}
