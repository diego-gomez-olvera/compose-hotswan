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
import kotlin.test.assertTrue

// ── Subjects: one per lambda shape the Compose compiler memoizes differently ─────────────────────────────

val MEMO_PARAM_CAPTURE_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoParamCapture",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)
val MEMO_LOCAL_CAPTURE_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoLocalCapture",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)
val MEMO_ZERO_CAPTURE_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoZeroCapture",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)
val MEMO_CONTENT_LAMBDA_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoContentLambda",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)
val MEMO_CONTENT_LAMBDA_RELOADED_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoContentLambdaReloaded",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

/** Captures a parameter of the enclosing composable: the `onClick = { onClick() }` shape. */
@Composable
fun MemoParamCapture(sink: Sink, label: String) {
    sink.text = "p"
    Clicker(label, onClick = { ClickSinkFixture.written = label })
}

/** Captures a local, which is not carried by the enclosing composable's `$dirty` bits. */
@Composable
fun MemoLocalCapture(sink: Sink, label: String) {
    val local = label + "!"
    sink.text = "l"
    Clicker(label, onClick = { ClickSinkFixture.written = local })
}

/** Zero captures: Compose hoists the lambda to a `ComposableSingletons` static, so it costs no slot. */
@Composable
fun MemoZeroCapture(sink: Sink, label: String) {
    sink.text = "z"
    Clicker(label, onClick = { ClickSinkFixture.written = "z" })
}

/** A `@Composable` content lambda argument: `Box { Text(…) }`'s shape. */
@Composable
fun MemoContentLambda(sink: Sink, label: String) {
    sink.text = "c"
    Container { Label(label) }
}

/** The op-6 twin of [MemoContentLambda]: signature-identical, empty body, driven by the stream. */
@Composable
fun MemoContentLambdaReloaded(sink: Sink, label: String) {
}

/**
 * What Compose's lambda memoization costs in slots, measured against the real lowering in a real
 * composition. This is the evidence for `CompositionShape.ownSlotsAlignWith`, and the reason the
 * install-time gate compares prefix alignment rather than equality.
 *
 * `ComposerLambdaMemoization` rewrites a non-composable lambda inside a `@Composable` body into
 * `remember(captures) { <lambda> }`, and a `@Composable` lambda argument into
 * `rememberComposableLambda(key, tracked) { … }`. Both write into the enclosing group (the group the
 * reloaded body shares with its compiled baseline), and the cost is not a constant. A golden op-stream
 * test cannot establish it, since it compares the producer's output to our own expectation; only the
 * real compiler emitting into a real slot table can (see also `RealComposeMemoizationWrapperTest`).
 * This uses `ParamContentRealCompositionTest`'s instrument.
 *
 * ### Slot cost (Compose bundled with this repo's Kotlin line)
 *
 * | lambda in argument position          | slots written into the enclosing group |
 * |--------------------------------------|----------------------------------------|
 * | zero captures                        | 0: hoisted to a `ComposableSingletons` static |
 * | captures only `$dirty`-tracked params| 1: the `cache` slot alone |
 * | captures a local                     | 2: a `Composer.changed(local)` slot, then the `cache` slot |
 * | `@Composable` content lambda         | 1: `rememberComposableLambda`'s `ComposableLambdaImpl` cache |
 *
 * ### Why the interpreter cannot reproduce them
 *
 * `OP_MAKE_LAMBDA` / `OP_PUSH_PLAIN_LAMBDA0` / `OP_PUSH_PLAIN_LAMBDA_N` rebuild the lambda from a
 * registered baseline factory and touch no composer, and `OP_INVOKE_COMPOSABLE_CONTENT` hands the callee
 * a raw `(Composer, Int) -> Unit`. The op-stream producer runs before Compose lowering, so it does not
 * see these slots, and the count depends on the enclosing composable's skippability and on each
 * capture's stability (`ComposableFunctionBodyTransformer`'s decisions), not on the source shape. So
 * the interpreted body is one to several slots short of its compiled baseline, at the tail of its
 * own-slot run, for every composable ending in `Foo(onClick = { … }) { … }`.
 *
 * Closing that gap would mean teaching the producer to model Compose's memoization decisions and giving
 * the lambda ops a slot-count operand. Until then the gate must not mistake it for corruption;
 * [MemoizedLambdaGateTest] covers that side.
 */
class ComposeMemoizationSlotCensusTest {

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

    /** `Container { Label(label) }` in op form: the interpreted twin of [MemoContentLambda]. */
    private val contentStream: OpStream = OpStream(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
        arrayOf(OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf())),
    )

    @Test
    fun composeMemoizationSlotCost() = runComposition {
        // Installed before the first composition on purpose, so the op-6 twin's reload is ungated (no
        // handle yet, so no baseline and no gate) and this measures the op's raw slot footprint rather than
        // a gate verdict. Same rationale as ParamContentRealCompositionTest.
        assertTrue(
            HotSwanBlocks.install(MEMO_CONTENT_LAMBDA_RELOADED_KEY, contentStream, valueParamCount = 2),
            "the op-6 stream must install",
        )
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            MemoParamCapture(Sink(), "A")
            MemoLocalCapture(Sink(), "A")
            MemoZeroCapture(Sink(), "A")
            MemoContentLambda(Sink(), "A")
            MemoContentLambdaReloaded(Sink(), "A")
        }
        advance()
        val data = handle!!
        fun sig(key: Int): List<String?> {
            val shape = SlotKeyDiffer.captureForKey(data, key)
            assertTrue(shape.roots.isNotEmpty(), "funKey $key resolved to no live group — nothing measured")
            return shape.ownSlotSignature().single()
        }

        // The first two slots are the adapter shell's own, identical for every subject: the restart group's
        // `RecomposeScopeImpl`, then `ComposableLambdaImpl.invoke`'s `changed(this)`.
        val shell = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")

        assertEquals(shell, sig(MEMO_ZERO_CAPTURE_KEY), "a capture-free lambda is a static — it costs NO slot")
        assertEquals(
            shell + listOf("String", null),
            sig(MEMO_PARAM_CAPTURE_KEY),
            "IN AN ADAPTED BODY a lambda capturing a PARAMETER costs TWO, not one. Compose would have charged " +
                "one — the `cache` alone — because its predicate reads `\$dirty`, which the callee's own " +
                "prologue had already computed. The adapter DELETES that prologue (its statements would put " +
                "change-tracking slots in the OUTER restart group, which `ComposeMemoizationSlotCensusNative" +
                "Test.theHostLocatorReachesAnAdaptedCallee` pins empty), so the predicate is re-answered here " +
                "instead, by the capture's own `Composer.changed` slot. Reading `\$dirty` with no prologue to " +
                "fill it is what froze every such memo: `((0 and 14) == 4)` folds to a compile-time `false`",
        )
        assertEquals(
            shell + listOf("String", null),
            sig(MEMO_LOCAL_CAPTURE_KEY),
            "a lambda capturing a LOCAL costs TWO — a `Composer.changed(local)` slot (typed by the capture) " +
                "and then the `cache`",
        )
        assertEquals(
            sig(MEMO_LOCAL_CAPTURE_KEY),
            sig(MEMO_PARAM_CAPTURE_KEY),
            "…and the two are now the SAME shape, which is the point rather than a coincidence: an adapted " +
                "body has no `\$dirty`, so a captured PARAMETER is tracked exactly the way Compose itself " +
                "tracks a captured LOCAL. Stated as an equality so this row cannot drift into a new magic " +
                "number without the local row moving with it",
        )
        assertEquals(
            shell + listOf("ComposableLambdaImpl"),
            sig(MEMO_CONTENT_LAMBDA_KEY),
            "a `@Composable` content lambda costs ONE slot — `rememberComposableLambda`'s cache",
        )

        // The interpreted twin of the content-lambda subject reproduces the shell and nothing else. Its
        // own-slot run is a strict prefix of the compiled one, which is the relationship
        // `CompositionShape.ownSlotsAlignWith` admits, and why it must.
        val op6 = sig(MEMO_CONTENT_LAMBDA_RELOADED_KEY)
        assertEquals(
            shell,
            op6,
            "op-6 writes no caller-side slot, so it is one short of the compiled `Container { … }` call site",
        )
        assertTrue(
            SlotKeyDiffer.captureForKey(data, MEMO_CONTENT_LAMBDA_RELOADED_KEY)
                .ownSlotsAlignWith(SlotKeyDiffer.captureForKey(data, MEMO_CONTENT_LAMBDA_KEY)),
            "the interpreted shape must ALIGN with the compiled one (prefix) — if it ever stops doing so, " +
                "every reload of a content-taking composable silently reverts on device",
        )
    }
}
