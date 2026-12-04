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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// ── Non-adapted subjects ───────────────────────────────────────────────────────────────────────────────────
//
// `:interpreter-testbed`'s test compilation runs the hotswan `interpreter-compiler` with
// `reloadAdapterBlanket=true` (build.gradle.kts), so every eligible top-level `@Composable` in commonTest,
// including every subject of [ComposeMemoizationSlotCensusTest], is adapter-split. There is no include /
// exclude filter for the adapter, so these subjects carry `@ComposableThunk`, which the blanket adapter
// declines as `EXIT_THUNK_TARGET` before it looks at the body ("owned by the thunk injector, not a reload
// subject; left native").
//
// Being declined before the body is touched is what makes this the right exclusion. Turning the subjects
// into members of a class makes Compose emit one more own slot for some of them and not others, the
// asymmetry [MemoSlotOperandEncodingTest]'s `NativeHoistedContent` KDoc warns makes a delta
// unattributable, so the subjects keep their extension receivers.

/** A trivial scope that gives the subjects their extension receiver. */
class MemoNativeScope

/** One stable receiver instance, so the receiver contributes nothing that varies between the subjects. */
val MemoScope: MemoNativeScope = MemoNativeScope()

/**
 * A top-level `val` handed to `Clicker` by reference. There is no lambda expression at the call site, so
 * `ComposerLambdaMemoization` has nothing to rewrite: this is the zero-memoization control the other four
 * shapes are measured against as a delta.
 */
val NoOpClick: () -> Unit = {}

/** Baseline shape: the `Clicker(...)` call with no lambda expression in argument position. */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeNoLambda(sink: Sink, label: String) {
    sink.text = "n"
    Clicker(label, onClick = NoOpClick)
}

/** A capture-free plain (non-`@Composable`) lambda, in a subject the adapter never touched. */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeZeroCapture(sink: Sink, label: String) {
    sink.text = "z"
    Clicker(label, onClick = { ClickSinkFixture.written = "z" })
}

/** Captures only a parameter of the enclosing composable (`MemoParamCapture`'s shape, with a receiver). */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeParamCapture(sink: Sink, label: String) {
    sink.text = "p"
    Clicker(label, onClick = { ClickSinkFixture.written = label })
}

/** Captures one local (`MemoLocalCapture`'s shape, with a receiver). */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeOneLocalCapture(sink: Sink, label: String) {
    val local = label + "!"
    sink.text = "l"
    Clicker(label, onClick = { ClickSinkFixture.written = local })
}

/** Captures two locals: the row that makes the cost a function of the captures rather than a per-shape constant. */
@ComposableThunk
@Composable
fun MemoNativeScope.NativeTwoLocalCapture(sink: Sink, label: String) {
    val first = label + "!"
    val second = label + "?"
    sink.text = "l2"
    Clicker(label, onClick = { ClickSinkFixture.written = first + second })
}

// ── Adapted hosts: a known funKey each, wrapping exactly one callee ────────────────────────────────────────
//
// A native subject has no `hotswanFunKey` group, so `SlotKeyDiffer.captureForKey` cannot find it directly.
// Each host below is adapted (top-level, `Regular` params only), so its funKey group is findable, and the
// callee's own restart group is the host group's single child. [theHostLocatorReachesAnAdaptedCallee] is the
// positive control that validates this locator.

private const val SINK_FQN = "com.skydoves.compose.hotswan.reload.Sink"
private const val STRING_FQN = "kotlin.String"

val NATIVE_NO_LAMBDA_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.NativeNoLambdaHost", SINK_FQN, STRING_FQN)
val NATIVE_ZERO_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.NativeZeroHost", SINK_FQN, STRING_FQN)
val NATIVE_PARAM_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.NativeParamHost", SINK_FQN, STRING_FQN)
val NATIVE_ONE_LOCAL_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.NativeOneLocalHost", SINK_FQN, STRING_FQN)
val NATIVE_TWO_LOCAL_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.NativeTwoLocalHost", SINK_FQN, STRING_FQN)
val ADAPTED_ZERO_HOST_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.AdaptedZeroHost", SINK_FQN, STRING_FQN)

@Composable
fun NativeNoLambdaHost(sink: Sink, label: String) {
    MemoScope.NativeNoLambda(sink, label)
}

@Composable
fun NativeZeroHost(sink: Sink, label: String) {
    MemoScope.NativeZeroCapture(sink, label)
}

@Composable
fun NativeParamHost(sink: Sink, label: String) {
    MemoScope.NativeParamCapture(sink, label)
}

@Composable
fun NativeOneLocalHost(sink: Sink, label: String) {
    MemoScope.NativeOneLocalCapture(sink, label)
}

@Composable
fun NativeTwoLocalHost(sink: Sink, label: String) {
    MemoScope.NativeTwoLocalCapture(sink, label)
}

/** Positive-control host: wraps the adapted [MemoZeroCapture], whose own-slot signature is already pinned. */
@Composable
fun AdaptedZeroHost(sink: Sink, label: String) {
    MemoZeroCapture(sink, label)
}

/**
 * Compose's lambda-memoization slot cost on Kotlin/Native, measured in subjects the HotSwan adapter
 * never touched.
 *
 * [ComposeMemoizationSlotCensusTest] measures the cost on Kotlin/Native in adapted subjects;
 * `ComposeMemoizationSlotModelTest` measures it on the JVM from bytecode. They agree on every row but
 * one:
 *
 * | lambda in argument position                | JVM | Kotlin/Native (adapted) |
 * |--------------------------------------------|-----|-------------------------|
 * | capture-free plain lambda                  |  1  |  0                      |
 * | captures only `$dirty`-tracked params      |  1  |  1                      |
 * | captures one local                         |  2  |  2                      |
 * | captures two locals                        |  3  |  3                      |
 * | capture-free `@Composable` content lambda  |  0  |  0                      |
 *
 * The adapted subjects are adapter-split (`ReloadableAdapterInjector` replaces each restart-group
 * interior with `composableLambda(composer, FUN_KEY, tracked = true, blockFor(FUN_KEY, baseline))(…)`),
 * while the JVM measures untouched Compose output. The five subjects above are left native, each is
 * wrapped in an adapted host so its group is locatable, and each is measured as a delta against
 * [NativeNoLambda], whose `Clicker(...)` call passes a top-level `val` by reference (nothing for
 * `ComposerLambdaMemoization` to rewrite):
 *
 * | native (non-adapted) subject | own slots | own-slot types                                          | Δ vs baseline |
 * |------------------------------|-----------|---------------------------------------------------------|---------------|
 * | no lambda expression         | 3         | `RecomposeScopeImpl, Sink, String`                      | (baseline)    |
 * | capture-free plain lambda    | 3         | `RecomposeScopeImpl, Sink, String`                      | 0             |
 * | captures one param           | 4         | `RecomposeScopeImpl, Sink, String, null`                | +1            |
 * | captures one local           | 5         | `RecomposeScopeImpl, Sink, String, String, null`        | +2            |
 * | captures two locals          | 6         | `RecomposeScopeImpl, Sink, String, String, String, null`| +3            |
 *
 * (`Sink`/`String` after the scope are the enclosing function's own `Composer.changed(param)` slots,
 * constant across all five, so the delta is the lambda's cost. `null` is the memoized lambda's `cache`
 * slot, an anonymous class whose `simpleName` is null on Kotlin/Native.)
 *
 * A capture-free plain lambda costs zero extra slots on Kotlin/Native without the adapter too, so the
 * difference from the JVM is a Kotlin/Native lowering difference, not an adapter artefact. Every other
 * row matches the JVM (+1 / +2 / +3): "1 + one slot per capture the enclosing `$dirty` does not carry"
 * holds on Kotlin/Native, with the capture-free plain lambda as its one exception.
 *
 * [theCaptureFreePlainLambdaIsHandedOnAsAStaticOnNative] pins the callee side: `Clicker`'s own restart
 * group is identical between the capture-free-lambda subject and the by-reference `NoOpClick` subject
 * (`RecomposeScopeImpl, Any`, no `changed(onClick)` slot), while every capturing subject makes `Clicker`
 * grow a `changed(onClick)` slot. On Kotlin/Native the capture-free lambda reaches `Clicker` as a hoisted
 * static, like a top-level `val`; on the JVM it reaches the callee as a memoized value and costs one
 * `cache` slot.
 *
 * Because the count is platform-dependent on this row, `ownSlotsAlignWith`'s prefix rule stays the only
 * safe comparison, and the op stream carries no slot-count operand.
 */
class ComposeMemoizationSlotCensusNativeTest {

    /** Every adapted host's own slots: `startRestartGroup(FUN_KEY)`'s scope, then `invoke`'s `changed(this)`. */
    private val shell = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        ClickerRecorder.reset()
        ClickSinkFixture.reset()
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    // ── the locator ────────────────────────────────────────────────────────────────────────────────────────

    /** The adapted host's own funKey group, asserted to be the bare adapter shell so nothing else hides in it. */
    private fun host(data: CompositionData, key: Int, name: String): GroupShape {
        val shape = SlotKeyDiffer.captureForKey(data, key)
        assertEquals(
            1,
            shape.roots.size,
            "$name (funKey=$key) resolved to ${shape.roots.size} live group(s), expected exactly 1 — if it is 0 " +
                "the host was NOT adapter-wrapped (check the blanket pass / the RECEIVER guard) and every number " +
                "measured through it is meaningless",
        )
        val root = shape.roots.single()
        assertEquals(
            shell,
            root.ownSlotTypes,
            "$name: an adapted host that only calls one callee must own exactly the adapter shell",
        )
        return root
    }

    /** The callee's own restart group: the single child of its adapted host's funKey group. */
    private fun callee(data: CompositionData, key: Int, name: String): GroupShape {
        val children = host(data, key, name).children
        assertEquals(
            1,
            children.size,
            "$name: the host wraps exactly one callee, so its funKey group must have exactly one child group; " +
                "got ${children.size}",
        )
        return children.single()
    }

    private fun GroupShape.descendantsWithKey(wanted: Any): List<GroupShape> =
        (if (key == wanted) listOf(this) else emptyList()) + children.flatMap { it.descendantsWithKey(wanted) }

    private suspend fun CompositionScope.censusComposition(): CompositionData {
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            NativeNoLambdaHost(Sink(), "A")
            NativeZeroHost(Sink(), "A")
            NativeParamHost(Sink(), "A")
            NativeOneLocalHost(Sink(), "A")
            NativeTwoLocalHost(Sink(), "A")
            AdaptedZeroHost(Sink(), "A")
        }
        advance()
        return handle!!
    }

    // ── the positive control ───────────────────────────────────────────────────────────────────────────────

    /**
     * Validates the host-wrapping locator against a callee whose shape is already known. [AdaptedZeroHost]
     * wraps the adapted [MemoZeroCapture]; its funKey group must be reachable from the host's group and must
     * carry exactly the adapter shell. If this fails, the locator is wrong and every number in
     * [nativeMemoizationSlotCostTable] is meaningless.
     *
     * It also pins the one structural difference between an adapted and a native callee: the adapter keeps
     * the callee's native `startRestartGroup(<source key>)` and splices the `composableLambda(...)` call
     * inside it, so an adapted callee sits one group deeper (host, native restart group, funKey group) than
     * a native one (host, restart group).
     */
    @Test
    fun theHostLocatorReachesAnAdaptedCallee() = runComposition {
        val data = censusComposition()
        val adapted = callee(data, ADAPTED_ZERO_HOST_KEY, "AdaptedZeroHost")

        // The callee's own (native, Compose-emitted) restart group: the adapter kept it and put the shell inside.
        assertEquals(
            listOf("RecomposeScopeImpl"),
            adapted.ownSlotTypes,
            "an adapted callee's outer restart group holds only its recompose scope — the adapter moved the body " +
                "(and its param change-tracking) into the funKey group below it",
        )

        val funKeyGroups = adapted.descendantsWithKey(MEMO_ZERO_CAPTURE_KEY)
        assertEquals(
            1,
            funKeyGroups.size,
            "exactly one MemoZeroCapture funKey group must live under the host; got ${funKeyGroups.size}\n" +
                SlotKeyDiffer.captureForKey(data, ADAPTED_ZERO_HOST_KEY).render(),
        )
        assertEquals(
            shell,
            funKeyGroups.single().ownSlotTypes,
            "POSITIVE CONTROL: the host-wrapped ADAPTED MemoZeroCapture must show the SAME own-slot signature " +
                "ComposeMemoizationSlotCensusTest measures for it directly. If it does not, the locator is wrong.",
        )

        // Cross-check against [ComposeMemoizationSlotCensusTest]'s direct capture, in this very composition.
        assertEquals(
            listOf(shell),
            SlotKeyDiffer.captureForKey(data, MEMO_ZERO_CAPTURE_KEY).ownSlotSignature(),
            "the direct funKey capture and the host-wrapped capture must agree — they are the same group",
        )
    }

    // ── the measurement ────────────────────────────────────────────────────────────────────────────────────

    /**
     * Five lambda shapes, all non-adapted (declined via `@ComposableThunk`), each measured as a delta
     * against the no-lambda-expression baseline.
     */
    @Test
    fun nativeMemoizationSlotCostTable() = runComposition {
        val data = censusComposition()

        val noLambda = callee(data, NATIVE_NO_LAMBDA_HOST_KEY, "NativeNoLambdaHost")
        val zero = callee(data, NATIVE_ZERO_HOST_KEY, "NativeZeroHost")
        val param = callee(data, NATIVE_PARAM_HOST_KEY, "NativeParamHost")
        val oneLocal = callee(data, NATIVE_ONE_LOCAL_HOST_KEY, "NativeOneLocalHost")
        val twoLocal = callee(data, NATIVE_TWO_LOCAL_HOST_KEY, "NativeTwoLocalHost")

        // The prefix every subject shares: the restart scope + `Composer.changed(sink)` +
        // `Composer.changed(label)`. Constant across all five, which makes the tail a clean delta.
        val prefix = listOf("RecomposeScopeImpl", "Sink", "String")

        assertEquals(
            prefix,
            noLambda.ownSlotTypes,
            "BASELINE: a `Clicker(label, onClick = NoOpClick)` call site passes a top-level `val` by reference, " +
                "so `ComposerLambdaMemoization` rewrites nothing and the body owns only its change-tracking slots",
        )

        // ── the capture-free plain lambda, measured without the adapter ──────────────────────────────────
        assertEquals(
            prefix,
            zero.ownSlotTypes,
            "THE SETTLED ROW: a capture-free PLAIN lambda costs ZERO extra slots on Kotlin/Native even in a " +
                "subject the HotSwan adapter never touched — identical to passing a top-level `val` by " +
                "reference. The JVM↔KN disagreement (JVM measures 1) is therefore NOT an artefact of the " +
                "adapter split; it is a genuine Kotlin/Native lowering difference.",
        )
        assertEquals(
            noLambda.ownSlots,
            zero.ownSlots,
            "…stated as the delta the verdict rests on: capture-free plain lambda − no-lambda baseline == 0",
        )

        assertEquals(
            prefix + listOf(null),
            param.ownSlotTypes,
            "a lambda capturing only `\$dirty`-tracked params costs ONE — the `cache` holding the memoized " +
                "lambda (an anonymous class, hence a null simpleName). Matches JVM.",
        )
        assertEquals(noLambda.ownSlots + 1, param.ownSlots, "…delta = +1")

        assertEquals(
            prefix + listOf("String", null),
            oneLocal.ownSlotTypes,
            "a lambda capturing ONE local costs TWO — a `Composer.changed(local)` slot (typed by the capture) " +
                "then the `cache`. Matches JVM.",
        )
        assertEquals(noLambda.ownSlots + 2, oneLocal.ownSlots, "…delta = +2")

        assertEquals(
            prefix + listOf("String", "String", null),
            twoLocal.ownSlotTypes,
            "a lambda capturing TWO locals costs THREE — one `Composer.changed(local)` EACH, then the `cache`. " +
                "Matches JVM, and is what makes the cost a FUNCTION of the captures rather than a per-shape " +
                "constant.",
        )
        assertEquals(noLambda.ownSlots + 3, twoLocal.ownSlots, "…delta = +3")
    }

    /**
     * The mechanism behind the zero, measured on the callee side. A `@Composable` callee skips its own
     * `Composer.changed(arg)` only when the caller encodes "statically known, cannot change" into
     * `$changed`. `Clicker`'s group is identical between the capture-free-lambda subject and the
     * by-reference `NoOpClick` subject, and grows exactly one slot for every capturing subject: on
     * Kotlin/Native the capture-free lambda is handed on as a hoisted static, so it costs the caller nothing.
     */
    @Test
    fun theCaptureFreePlainLambdaIsHandedOnAsAStaticOnNative() = runComposition {
        val data = censusComposition()

        fun clickerUnder(hostKey: Int, name: String): GroupShape {
            val body = callee(data, hostKey, name)
            assertEquals(1, body.children.size, "$name: the subject's only child group is `Clicker`'s")
            return body.children.single()
        }

        val underNoLambda = clickerUnder(NATIVE_NO_LAMBDA_HOST_KEY, "NativeNoLambdaHost")
        val underZero = clickerUnder(NATIVE_ZERO_HOST_KEY, "NativeZeroHost")

        assertEquals(
            listOf("RecomposeScopeImpl", "Any"),
            underNoLambda.ownSlotTypes,
            "with a by-reference `val` argument, `Clicker` change-tracks NEITHER arg (both are statically known " +
                "to the caller) and owns only its scope plus its own `remember { Any() }` token",
        )
        assertEquals(
            underNoLambda.ownSlotTypes,
            underZero.ownSlotTypes,
            "MECHANISM: a capture-free plain lambda reaches `Clicker` exactly as a top-level `val` does — no " +
                "`changed(onClick)` slot — so Kotlin/Native hoisted it to a static. That is why it costs the " +
                "CALLER zero slots, and it is the same shape JVM does NOT produce.",
        )

        for ((hostKey, name) in listOf(
            NATIVE_PARAM_HOST_KEY to "NativeParamHost",
            NATIVE_ONE_LOCAL_HOST_KEY to "NativeOneLocalHost",
            NATIVE_TWO_LOCAL_HOST_KEY to "NativeTwoLocalHost",
        )) {
            assertEquals(
                listOf("RecomposeScopeImpl", null, "Any"),
                clickerUnder(hostKey, name).ownSlotTypes,
                "$name: a CAPTURING lambda is a live value, so `Clicker` must change-track it — the `null`-typed " +
                    "`changed(onClick)` slot. Its presence here is the contrast that makes the capture-free " +
                    "subject's ABSENCE of it evidence of static hoisting rather than of a measurement gap.",
            )
        }

        assertTrue(
            ClickerRecorder.invocations >= 6,
            "sanity: every subject actually composed its `Clicker` call (got ${ClickerRecorder.invocations})",
        )
    }

    /**
     * A slot-count operand is not enough: the gate compares slot types, and a count cannot carry them.
     *
     * The memoization-slot operand (`OP_MEMO_SLOTS`, reserved as opcode 48 in `OpStreamProducer`) is
     * designed as `[48, count]`, with the runtime contract *"write exactly `count` own-slots… their values
     * are never read"*. The interpreter never reads them, but the gate does:
     * [CompositionShape.ownSlotSignature] is `ownSlotTypes` (`slotValue?.let { it::class.simpleName }` per
     * slot), and [CompositionShape.ownSlotsAlignWith] compares it element-wise over the reloaded body's
     * whole extent. Once the interpreted body occupies those indices, their types are compared against
     * what the baseline put there:
     *
     * ```
     * NativeParamHost     prefix + [null]                    the cache alone (an anonymous class, so null)
     * NativeOneLocalHost  prefix + ["String", null]          `changed(local)` is typed by the capture
     * NativeTwoLocalHost  prefix + ["String", "String", null]
     * ```
     *
     * A count-only operand can produce the `null` cache slot but not `"String"`, because only the captured
     * value itself types that slot, and `[48, count]` does not name it. Today the interpreted body omits
     * the tail, so its signature is a strict prefix and the reload is admitted
     * (`aReloadWhoseOnlyDivergenceIsComposesMemoizationTailIsAccepted`). A count-only operand would make
     * the body occupy those indices with the wrong types and fail alignment at the first of them, so every
     * reload with a lambda capturing a local would be reverted. That is a property of the operand's
     * encoding, not of the cost table: the counts in `ComposeMemoizationSlotModelTest` are right.
     *
     * The last case states the fix direction: an operand whose slots carry the capture values (and a null
     * for the cache) aligns exactly, which needs an encoding that names the stack entries to store.
     */
    @Test
    fun aCountOnlyMemoSlotOperandCannotReproduceTheBaselineSlotTypes() = runComposition {
        val data = censusComposition()
        val oneLocal = callee(data, NATIVE_ONE_LOCAL_HOST_KEY, "NativeOneLocalHost").ownSlotTypes
        val param = callee(data, NATIVE_PARAM_HOST_KEY, "NativeParamHost").ownSlotTypes

        // Guard: this test is only meaningful while the measured tail really is ["String", null].
        assertEquals(
            listOf("String", null),
            oneLocal.takeLast(2),
            "precondition — the one-local subject's memoization tail is a capture-typed `changed` slot then " +
                "the untyped cache; if this moved, re-derive the argument below before trusting it",
        )

        /** One root group carrying [types]: the only dimension `ownSlotsAlignWith` reads. */
        fun shapeOf(types: List<String?>) =
            CompositionShape(listOf(GroupShape(0, types.size, types, types.size, emptyList())))

        val baseline = shapeOf(oneLocal)
        val head = oneLocal.dropLast(2)

        assertTrue(
            shapeOf(head).ownSlotsAlignWith(baseline),
            "TODAY: the interpreted body writes NO memoization slots, so its signature is a strict prefix of " +
                "the baseline's and the reload is admitted. This is the behaviour a count-only operand would " +
                "replace, and it is the thing that must not get worse.",
        )
        assertFalse(
            shapeOf(head + listOf("Unit", "Unit")).ownSlotsAlignWith(baseline),
            "…but `repeat(count) { c.cache(false) { } }` — the runtime contract the operand was specified " +
                "with — stores `Unit` in each slot, and `\"Unit\" != \"String\"` at the first of them. The " +
                "reload flips from ADMITTED to REVERTED.",
        )
        assertFalse(
            shapeOf(head + listOf(null, null)).ownSlotsAlignWith(baseline),
            "…and the other obvious realization (write a null per slot) fails the same way: it matches the " +
                "cache slot and misses the capture-typed one. No VALUE choice fixes this, because the right " +
                "value is the capture and the operand does not carry it.",
        )
        assertTrue(
            shapeOf(head + listOf("String", null)).ownSlotsAlignWith(baseline),
            "THE FIX DIRECTION, stated as a property: slots carrying the CAPTURE VALUES (then a null for the " +
                "cache) align exactly. So the blocker is the `[48, count]` ENCODING — an operand that names " +
                "which stack entries to store — and not the measured cost table.",
        )

        // The one row a count-only operand could pay, which makes the defect easy to miss: with only
        // `$dirty`-carried captures the whole tail is the untyped cache, and a null-writing arm matches it.
        assertTrue(
            shapeOf(param.dropLast(1) + listOf(null)).ownSlotsAlignWith(shapeOf(param)),
            "the all-covered-captures row (cost 1, an untyped cache) IS reproducible by a count-only operand " +
                "— which is exactly why this has to be asserted: the defect is invisible on the simplest row " +
                "and appears on every lambda that captures a local.",
        )
    }
}
