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
import kotlin.test.assertTrue

/**
 * Op 33 ([OP_INVOKE_PARAM_CONTENT]) against the real Compose lowering, in a real composition.
 *
 * The opcode's KDoc says it must open no group, because `ComposableLambdaImpl.invoke` opens its own
 * `startRestartGroup(key)` and wrapping the invoke would insert one group more than the compiled
 * baseline. `ParamContentGateTest` pins the validator around that claim but cannot check the claim
 * itself, and a golden op-stream test cannot either: it compares the producer's output to our own
 * expectation, so both halves can agree with each other while disagreeing with Compose. Only the real
 * Compose compiler emitting a real `content()` call into a real slot table can answer it.
 *
 * Two signature-identical, blanket-adapted wrappers (`BlanketFixture.kt`) get the same content-lambda
 * instance in the same composition:
 *  - [CompiledContentWrapper]: body is `content()`, lowered by the real Compose plugin (ground truth).
 *  - [ReloadedContentWrapper]: body is empty, then reloaded with `[OP_INVOKE_PARAM_CONTENT, 1]`.
 *
 * Their slot shapes are captured with [SlotKeyDiffer.captureForKey], scoped to each composable's own
 * `ComposableLambda` restart group, and compared with the root group key normalised away (the two
 * wrappers necessarily carry different funKeys; everything below the root must match).
 *
 * Three guards keep it from passing vacuously:
 *  1. both captures are asserted non-empty (an unresolved funKey would compare empty to empty);
 *  2. [anEmptyBodyDoesNotAlreadyLookLikeACompiledContentCall] asserts the un-reloaded shapes differ, so
 *     the equality below is a real event rather than a property of the fixtures;
 *  3. [sharedContentInvocations] must count two invocations (one per wrapper), so the subject's
 *     interpreted body demonstrably ran the content lambda.
 *
 * Wrapping the op-33 dispatch in `startReplaceGroup`/`endReplaceGroup` in `Interpreter.runOps` makes
 * [op33ProducesTheSameSlotShapeAsACompiledContentCall] fail, with the diff naming the interposed group.
 * The compiled `content()` call site emits no caller-side group: the content lambda's own restart
 * group is a direct child of the wrapper's, and op 33 reproduces that placement and every own-slot
 * type exactly.
 */
class ParamContentRealCompositionTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        resetSharedContentInvocations()
    }

    /** `[OP_INVOKE_PARAM_CONTENT, 1]`: invoke value param 1 (`content`) of the 2-param wrapper. */
    private val invokeContentStream: OpStream =
        OpStream(intArrayOf(OP_INVOKE_PARAM_CONTENT, 1), arrayOf())

    /**
     * The control: with nothing installed, the empty-bodied wrapper's shape does not match the compiled
     * `content()` wrapper's. Without this, the equality asserted by
     * [op33ProducesTheSameSlotShapeAsACompiledContentCall] could hold for a trivial reason (for example
     * both shapes empty because the funKeys resolve to nothing).
     */
    @Test
    fun anEmptyBodyDoesNotAlreadyLookLikeACompiledContentCall() = runComposition {
        val (compiled, subject) = composeBothWrappersAndCapture()
        assertNotEquals(
            compiled.normalised(),
            subject.normalised(),
            "an EMPTY body must not already produce the compiled `content()` shape:\n" +
                "compiled:\n${compiled.render()}\nempty:\n${subject.render()}",
        )
    }

    @Test
    fun op33ProducesTheSameSlotShapeAsACompiledContentCall() = runComposition {
        // Install before the first composition, on purpose. `install` can only arm the slot-table gate
        // off a handle a previous composition recorded, so installing first leaves this reload ungated
        // (pinned by `GateScopeTest.installBeforeAnyCompositionDoesNotArmAHollowGate`). This test
        // measures op 33's raw slot footprint, and an armed gate would revert the reload under
        // measurement the moment it changed the group tree, comparing the baseline with itself.
        assertTrue(
            HotSwanBlocks.install(RELOADED_CONTENT_WRAPPER_KEY, invokeContentStream, valueParamCount = 2),
            "the op-33 stream must install (a rejection here would silently keep the baseline)",
        )
        val invocationsBefore = sharedContentInvocations
        val (compiled, op33) = composeBothWrappersAndCapture()

        // The interpreted body really ran the content lambda. Both wrappers invoke it once, so the
        // compiled one alone would give +1; op 33 having run gives +2.
        assertEquals(
            invocationsBefore + 2,
            sharedContentInvocations,
            "op-33 must actually invoke the content parameter — with only the compiled wrapper invoking it " +
                "the comparison below would be measuring an empty body",
        )

        // Op 33's group/slot footprint versus the real compiled `content()` call.
        assertEquals(
            compiled.normalised(),
            op33.normalised(),
            "op-33 must reproduce the group/slot structure the REAL Compose lowering emits for `content()` " +
                "— any extra or missing group here is silent slot-table corruption on device:\n" +
                "compiled:\n${compiled.render()}\nop-33:\n${op33.render()}",
        )
    }

    /**
     * Composes both wrappers side by side with the same content-lambda instance and returns
     * `(compiled shape, subject shape)`, each scoped to that wrapper's own restart group. Asserts both
     * are non-empty: a funKey that resolves to no live group would otherwise make every comparison in
     * this class a comparison of two empty shapes.
     */
    private suspend fun CompositionScope.composeBothWrappersAndCapture(): Pair<CompositionShape, CompositionShape> {
        val compiledSink = Sink()
        val subjectSink = Sink()
        var handle: CompositionData? = null
        setContent {
            // The gate's side channel is normally the compiler-injected `HotSwanBlocks.recordComposition`;
            // this test reads the handle directly because it captures shapes itself. `compositionData` is
            // the whole composition's slot table, so reading it at the root is equivalent.
            handle = currentComposer.compositionData
            CompiledContentWrapper(compiledSink, sharedContent)
            ReloadedContentWrapper(subjectSink, sharedContent)
        }
        advance()
        assertEquals("compiled", compiledSink.text, "the ground-truth wrapper composed")
        assertEquals("", subjectSink.text, "the subject wrapper never writes the sink")

        val data = handle!!
        val compiled = SlotKeyDiffer.captureForKey(data, COMPILED_CONTENT_WRAPPER_KEY)
        val subject = SlotKeyDiffer.captureForKey(data, RELOADED_CONTENT_WRAPPER_KEY)
        assertTrue(
            compiled.roots.isNotEmpty(),
            "the compiled wrapper's own ComposableLambda group must be findable by its funKey — otherwise " +
                "the blanket adapter did not run or the funKey derivation changed",
        )
        assertTrue(subject.roots.isNotEmpty(), "the subject wrapper's own group must be findable too")
        return compiled to subject
    }

    /**
     * The live slot-table gate accepts an op-33 reload of the composable whose compiled body is
     * `content()`. `InstallGateTest` covers the gate's accept path for a `remember`-shaped body; this
     * covers it for op 33, on a subject the real Compose plugin compiled.
     *
     * A slot-neutral tell shows the reload took over: the compiled body writes `sink.text = "compiled"`
     * on every composition and the op-33 stream writes nothing, so poisoning the sink and watching the
     * value survive the recompose distinguishes "the interpreted body ran" from "the baseline ran
     * again". A plain property assignment opens no group and consumes no slot, so the tell cannot
     * perturb the shape under measurement.
     */
    @Test
    fun theGateAcceptsAnOp33ReloadOfACompiledContentCall() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            HotSwanBlocks.recordCompositionData(
                COMPILED_CONTENT_WRAPPER_KEY,
                currentComposer.compositionData,
            )
            nudge.value
            CompiledContentWrapper(sink, sharedContent)
        }
        advance()
        assertEquals("compiled", sink.text, "the compiled baseline renders")

        assertTrue(
            HotSwanBlocks.install(COMPILED_CONTENT_WRAPPER_KEY, invokeContentStream, valueParamCount = 2),
            "the op-33 stream must install (a rejection would silently keep the baseline)",
        )
        sink.text = "poisoned" // only the compiled body rewrites this; the op-33 stream does not
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(
            "poisoned",
            sink.text,
            "the INTERPRETED body must have taken over — a rewritten sink would mean the baseline ran and " +
                "the gate verdict below would be measuring nothing",
        )

        assertTrue(
            HotSwanBlocks.finishReloadGate(COMPILED_CONTENT_WRAPPER_KEY),
            "op-33 reproduces the compiled `content()` slot structure, so the gate must ACCEPT the reload",
        )
        advance()
        assertEquals("poisoned", sink.text, "the gate kept the reload (no revert to the compiled baseline)")
    }
}

/**
 * This shape with every root group's key erased. Two different composables necessarily carry
 * different funKeys (`ComposableLambdaImpl.invoke` opens `startRestartGroup(key)` with the
 * composable's own key), so comparing them requires normalising exactly that one field. Child keys are
 * not touched: they come from the shared content lambda and must match for the comparison to mean
 * anything.
 */
private fun CompositionShape.normalised(): CompositionShape =
    CompositionShape(roots.map { it.copy(key = 0) })
