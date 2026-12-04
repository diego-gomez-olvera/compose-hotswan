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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// ── The subject: the shape of a typical screen composable ────────────────────────────────────────────────

/** funKey for [MemoTailSubject]: `Sink` + `String` value params. */
val MEMO_TAIL_SUBJECT_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoTailSubject",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

/**
 * A typical screen-composable shape: state first, then a leaf call taking a capturing lambda, then a call
 * taking a `@Composable` content lambda, so the body ends in the two constructs the Compose compiler
 * memoizes into the enclosing group.
 *
 * Its own-slot run is therefore `[RecomposeScopeImpl, ComposableLambdaImpl, MutableState, <memoized
 * onClick>, <memoized content>]`: the state-carrying slot the reload must re-enter, followed by two
 * compiler-synthesized slots the interpreter neither writes nor needs.
 */
@Composable
fun MemoTailSubject(sink: Sink, label: String) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    Clicker(label, onClick = { ClickSinkFixture.written = label })
    Container { Label(label) }
    sink.text = "Hello ${counter.value}"
}

/** funKey for [MemoThenRememberSubject]. */
val MEMO_THEN_REMEMBER_SUBJECT_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.MemoThenRememberSubject",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

/**
 * The dangerous ordering: the memoized lambda comes first and a `remember` follows it. An interpreted body
 * that skips the memoization slot lands its `remember` on the memoized lambda's slot, a displaced read,
 * which is the corruption the gate exists for and which prefix alignment still refuses.
 */
@Composable
fun MemoThenRememberSubject(sink: Sink, label: String) {
    Clicker(label, onClick = { ClickSinkFixture.written = label })
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    sink.text = "Hello ${counter.value}"
}

/**
 * The install-time slot gate versus Compose's lambda-memoization slots.
 *
 * ### The problem
 *
 * A literal-only edit (for example `heightIn(min = X.dp)`, which cannot alter slot structure) to a
 * composable shaped like [MemoTailSubject] renders the interpreted body, and an equality-comparing gate
 * would then revert it with `cause=gate-slot-shape-mismatch`. Measured against the real Compose lowering
 * (see [ComposeMemoizationSlotCensusTest] for the isolated instrument), the divergence is entirely
 * compiler-synthesized: `ComposerLambdaMemoization` rewrites `onClick = { … }` into
 * `remember(captures) { … }` and a `@Composable` content lambda into
 * `rememberComposableLambda(key, tracked) { … }`, each of which writes a slot into the enclosing group.
 * The interpreter's `OP_MAKE_LAMBDA` / `OP_INVOKE_COMPOSABLE_CONTENT` reconstruct the same lambdas from
 * registered factories and are composer-neutral, and the op-stream producer runs before Compose lowering
 * so it cannot see those slots. They land at the tail of the body's own-slot run in the ubiquitous
 * `Foo(onClick = { … }) { … }` shape, so an equality comparison would revert every button, every
 * `Box { }`, every real screen composable.
 *
 * ### What each test holds
 *
 *  - [aReloadWhoseOnlyDivergenceIsComposesMemoizationTailIsAccepted]: drives the real two-phase gate on
 *    [MemoTailSubject] and asserts the reload survives with its live state. Under an equality comparison
 *    it fails: the screen goes back to the compiled body.
 *  - [aReloadThatShiftsALaterRememberOntoTheMemoizationSlotIsStillReverted]: the corruption the missing
 *    memoization slot really can cause, on the same construct in the other order.
 *  - [alignmentRefusesADisplacedOrRetypedSlot] / [alignmentAdmitsOnlyATailOmission]: the invariant itself,
 *    stated directly on `CompositionShape.ownSlotsAlignWith` so the rule is pinned independently of any
 *    fixture's incidental shape, including the growth case (an interpreted body may never invent a slot the
 *    compiled source does not have). The live growth cases are
 *    `InstallGateTest.misalignedReloadRevertedByGate`,
 *    `GateScopeTest.misalignedReloadIsStillCaughtUnderUnrelatedChurn`,
 *    `CompilerArmedGateTest.aCorruptingReloadOfAPlainComposableIsRevertedWithNoHandWiring` and
 *    `HotSwanReloadPipelineTest.socketPushOfMisShapedStreamIsRevertedByTheGate`, all on subjects whose
 *    compiled bodies carry no memoization tail, so the gate itself (not the runtime containment boundary)
 *    refuses them.
 *
 * ### Residual
 *
 * A shape comparison records what a body wrote, never what it read, and an interpreted `remember` that
 * lands on a foreign slot and adopts it writes nothing, so it is indistinguishable from a body that simply
 * stopped one slot earlier. Equality would reject that case incidentally (by the length difference);
 * alignment admits it. In practice every remember-family op but one still catches it:
 * `OP_REMEMBER_STATE`/`OP_REMEMBER_STATE_CONST` cast the adopted slot to `MutableState` and trip the
 * per-key runtime containment (which reverts through the same path; see
 * [aReloadThatShiftsALaterRememberOntoTheMemoizationSlotIsStillReverted]), and
 * `OP_REMEMBER_KEYED_VALUE_SLOT` rejects a non-`KeyedRememberHolder` and re-writes the slot, which the gate
 * then sees as a retype. Only `OP_REMEMBER_VALUE_SLOT`, whose contract is to adopt whatever untyped value
 * the compiled `remember` left, can take a memoized lambda silently, and only when the memoized lambda
 * precedes it in the same group. Closing that means teaching the producer Compose's memoization slot model
 * (the measured table is in [ComposeMemoizationSlotCensusTest]; [OP_MEMO_SLOTS] is the operand); the trade
 * is still better than a gate that reverts every real screen composable.
 */
class MemoizedLambdaGateTest {

    private val factoryId = 0xC3A

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanLambdaRegistry.clear()
        ClickerRecorder.reset()
        ClickSinkFixture.reset()
        ContainerRecorder.reset()
        LabelRecorder.reset()
        // The capturing `onClick`'s baseline factory: the compiler lambda-lifts `{ ClickSinkFixture.written =
        // label }` to `{ caps -> { ClickSinkFixture.written = caps[0] } }`.
        HotSwanLambdaRegistry.register(factoryId) { caps -> { ClickSinkFixture.written = caps[0] } }
        // The exit invokers, wired through the compiler-filled thunk bridge exactly as a generated registrar
        // would (the fixtures' targets live in this module's `main`).
        HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
        }
        HotSwanExitRegistry.register(CLICKER_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(CLICKER_ID, args, c, changed)
        }
        HotSwanExitRegistry.registerContent(CONTAINER_ID) { args, content, c, changed ->
            HotSwanComposableThunks.invokeComposableWithContent(CONTAINER_ID, args, content, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanLambdaRegistry.clear()
        ClickerRecorder.reset()
        ClickSinkFixture.reset()
        ContainerRecorder.reset()
        LabelRecorder.reset()
    }

    /**
     * [MemoTailSubject]'s body in op form, the stream the producer emits for it: the `remember` (which must
     * re-enter the same slot), the reconstructed capturing lambda fed to the leaf exit, the content exit,
     * and the sink write. Slot-wise it is `[remember]` and nothing else: ops 19 and 6 are composer-neutral.
     */
    private val faithfulStream: OpStream = OpStream(
        intArrayOf(
            OP_REMEMBER_STATE, 0,
            OP_LOAD_PARAM, 1,
            OP_LOAD_PARAM, 1,
            OP_MAKE_LAMBDA, 0xC3A, 1,
            OP_INVOKE_COMPOSABLE_STACK, CLICKER_ID, 2,
            OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1,
            OP_EMIT, 2,
        ),
        arrayOf(
            0, // unused const slot 0 (OP_REMEMBER_STATE takes its init from the operand, not the pool)
            OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf()),
            "World",
        ),
    )

    /**
     * The gate is not called by hand here. On a device nothing calls it either: the compiler-injected
     * `HotSwanBlocks.recordComposition` records the verdict as a Compose side effect of the reload's own
     * recomposition, so it has already run by the time the settle completes. A hand-driven
     * `finishReloadGate(...)` here would find the pending mark consumed and return a vacuous `true`. So the
     * verdict is read off the screen (the sink) and off the tracer line the gate itself emitted.
     */
    @Test
    fun aReloadWhoseOnlyDivergenceIsComposesMemoizationTailIsAccepted() = runComposition {
        val gateLines = mutableListOf<String>()
        HotSwanReloadDiag.sink = { gateLines += it }
        HotSwanReloadDiag.enabled = true
        try {
            val sink = Sink()
            val nudge = mutableStateOf(0)
            var handle: CompositionData? = null
            setContent {
                handle = currentComposer.compositionData
                nudge.value
                MemoTailSubject(sink, "A")
            }
            advance()
            assertEquals("Hello 0", sink.text, "the compiled baseline renders")

            Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
            advance()
            assertEquals("Hello 7", sink.text, "state advances through the compiled baseline")

            // The compiled baseline's own-slot run ends in the two compiler-synthesized memoization slots,
            // and the interpreted body reproduces everything before them.
            val baselineShape = SlotKeyDiffer.captureForKey(handle!!, MEMO_TAIL_SUBJECT_KEY)
            assertTrue(baselineShape.roots.isNotEmpty(), "the subject's own restart group must be findable")

            assertTrue(
                HotSwanBlocks.install(MEMO_TAIL_SUBJECT_KEY, faithfulStream, valueParamCount = 2),
                "the stream must install (a rejection would leave the gate with nothing to judge)",
            )
            Snapshot.withMutableSnapshot { nudge.value++ }
            advance()

            // (1) The reload stays on screen. With an equality gate this would read "Hello 7": the interpreted
            // body rendered for one frame and the self-driven verdict put the compiled body straight back.
            assertEquals(
                "World 7",
                sink.text,
                "the interpreted body must have taken over AND re-entered the compiled `remember`'s slot — " +
                    "\"Hello 7\" here is the defect itself: an accepted push, one frame, then a silent revert",
            )

            // (2) Non-vacuity: the gate really ran and really accepted, for the alignment reason, not because
            // it was never armed and not because its pending mark had already been consumed.
            val verdicts = gateLines.filter { it.startsWith("HOTSWAN DIAG gate ") }
            assertEquals(
                1,
                verdicts.size,
                "the compiler-armed gate must have produced exactly one verdict for this reload, in $gateLines",
            )
            assertTrue(
                verdicts.single().contains("verdict=accept") && verdicts.single().contains("reason=slot-aligned"),
                "the verdict must be an ACCEPT reached through the alignment comparison — any other reason " +
                    "(no-pending-mark / no-baseline-shape / inconclusive-*) would mean this test proves " +
                    "nothing: ${verdicts.single()}",
            )

            // (3) ...and the shapes were genuinely different, so alignment (not equality) admitted it, with
            //     the divergence confined to Compose's memoization tail. Stated as "a strict prefix, and the
            //     dropped tail is memoization" rather than as a fixed tail length: the length depends on how
            //     the adapter answers a memo predicate (an adapted body has no `$dirty`, so a memo capturing a
            //     parameter carries the capture's own `Composer.changed` slot, as Compose's local-capture shape
            //     does). What must never move is the prefix relationship, the only thing `ownSlotsAlignWith`
            //     admits.
            val reloadedShape = SlotKeyDiffer.captureForKey(handle!!, MEMO_TAIL_SUBJECT_KEY)
            val baselineSig = baselineShape.ownSlotSignature().single()
            val reloadedSig = reloadedShape.ownSlotSignature().single()
            assertTrue(
                reloadedSig.size < baselineSig.size,
                "the shapes must genuinely DIFFER, or this test proves alignment admitted nothing:\n" +
                    "baseline:\n${baselineShape.render()}\nreloaded:\n${reloadedShape.render()}",
            )
            assertEquals(
                baselineSig.take(reloadedSig.size),
                reloadedSig,
                "the interpreted run must be a strict PREFIX of the compiled one — a divergence INSIDE the " +
                    "common extent is a displaced read, which the gate rejects and which discards composed " +
                    "state:\nbaseline:\n${baselineShape.render()}\nreloaded:\n${reloadedShape.render()}",
            )
            assertEquals(
                listOf("String", null, "ComposableLambdaImpl"),
                baselineSig.drop(reloadedSig.size),
                "the dropped tail must be Compose's memoization tail and nothing else — the captured " +
                    "parameter's `Composer.changed` slot, the memoized `onClick`, and the memoized content " +
                    "lambda:\nbaseline:\n${baselineShape.render()}\nreloaded:\n${reloadedShape.render()}",
            )

            advance()
            assertEquals("World 7", sink.text, "no deferred revert — the reload stays, with its live state")
        } finally {
            HotSwanReloadDiag.enabled = false
            HotSwanReloadDiag.sink = null
        }
    }

    /**
     * The same missing memoization slot, in the ordering where it is corruption: `remember` after the
     * memoized lambda. The interpreted `OP_REMEMBER_STATE` lands on the memoized lambda's slot (the
     * displaced read the gate exists to catch), so the reload must be reverted and the corrupt body must not
     * stay on screen.
     *
     * (The interpreted body's cast of that foreign slot may also trip the per-key runtime containment
     * boundary, which reverts through the same `revertToBaseline` path. Either way the corrupt reload must
     * not stay on screen.)
     */
    @Test
    fun aReloadThatShiftsALaterRememberOntoTheMemoizationSlotIsStillReverted() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            MemoThenRememberSubject(sink, "A")
        }
        advance()
        assertEquals("Hello 0", sink.text, "the compiled baseline renders")
        Snapshot.withMutableSnapshot { sink.counter!!.value = 4 }
        advance()
        assertEquals("Hello 4", sink.text)

        // The producer's stream for this body: lambda first (0 slots), then the remember, which therefore
        // lands one slot earlier than the compiled body's, on the memoized lambda.
        val shiftedStream = OpStream(
            intArrayOf(
                OP_LOAD_PARAM, 1,
                OP_LOAD_PARAM, 1,
                OP_MAKE_LAMBDA, 0xC3A, 1,
                OP_INVOKE_COMPOSABLE_STACK, CLICKER_ID, 2,
                OP_REMEMBER_STATE, 0,
                OP_EMIT, 0,
            ),
            arrayOf("World"),
        )
        assertTrue(
            HotSwanBlocks.install(MEMO_THEN_REMEMBER_SUBJECT_KEY, shiftedStream, valueParamCount = 2),
            "the stream is well-formed so it installs — a runtime protection is what must catch it",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        advance() // let the self-driven verdict (or the containment) recompose back to the baseline

        // The displaced `remember` adopted the memoized lambda's slot and its `MutableState` cast tripped the
        // per-key runtime containment, which reverts through the same `revertToBaseline` path the gate uses.
        // Either way the corrupt body is not what the user is left looking at. (The counter does not survive
        // here: the corruption already happened, which is why this shape must never be allowed to stand.)
        assertTrue(
            sink.text!!.startsWith("Hello "),
            "a reload whose `remember` is displaced onto the memoization slot must NOT stay on screen — the " +
                "compiled baseline has to be what renders, not the corrupt interpreted body " +
                "(actual: ${sink.text})",
        )
    }

    /**
     * The same body, with the stream paying the memoization slots ([OP_MEMO_SLOTS]). The compiled
     * `onClick` writes `changed(label)` and its cache ahead of the `remember` (this compile has no re-init arm), so
     * `[48, 1, 0]` after the capture push and `[48, 1, 0]` after the lambda push (the lambda into the cache) put the
     * interpreted `remember` on the compiled one's slot: the reload stays, with the state the compiled body built. The
     * test above is the other arm of the A/B.
     */
    @Test
    fun aReloadThatPaysTheMemoizationSlotsKeepsTheLaterRememberAndItsState() = runComposition {
        val lines = mutableListOf<String>()
        HotSwanReloadDiag.sink = { lines += it }
        HotSwanReloadDiag.enabled = true
        try {
            val sink = Sink()
            val nudge = mutableStateOf(0)
            setContent {
                nudge.value
                MemoThenRememberSubject(sink, "A")
            }
            advance()
            Snapshot.withMutableSnapshot { sink.counter!!.value = 4 }
            advance()
            assertEquals("Hello 4", sink.text)

            val paidStream = OpStream(
                intArrayOf(
                    OP_LOAD_PARAM, 1,
                    OP_LOAD_PARAM, 1,
                    OP_MEMO_SLOTS, 1, 0,
                    OP_MAKE_LAMBDA, 0xC3A, 1,
                    OP_MEMO_SLOTS, 1, 0,
                    OP_INVOKE_COMPOSABLE_STACK, CLICKER_ID, 2,
                    OP_REMEMBER_STATE, 0,
                    OP_EMIT, 0,
                ),
                arrayOf("World"),
            )
            assertTrue(HotSwanBlocks.install(MEMO_THEN_REMEMBER_SUBJECT_KEY, paidStream, valueParamCount = 2))
            Snapshot.withMutableSnapshot { nudge.value++ }
            advance()
            advance()

            assertEquals("World 4", sink.text, "the interpreted body renders over the compiled body's state")
            assertTrue(
                lines.any { it.startsWith("HOTSWAN DIAG gate ") && "verdict=accept" in it },
                "the gate accepted it, in $lines",
            )
            assertTrue(
                lines.none { it.startsWith("HOTSWAN DIAG gate-shape") },
                "and found the two own-slot runs identical, so it logged no shape difference: $lines",
            )
            Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
            advance()
            assertEquals("World 5", sink.text, "the kept state stays live")
        } finally {
            HotSwanReloadDiag.enabled = false
            HotSwanReloadDiag.sink = null
        }
    }

    /**
     * The gate call site emits the evidence, not just the verdict. `HotSwanReloadDiag` can format a shape
     * diff, but that is worth nothing unless `finishReloadGate` hands it the two live signatures; otherwise
     * the device log says only `reason=slot-shape-mismatch`. Driven on the real subject, through the real
     * gate.
     */
    @Test
    fun theGateEmitsBothSignaturesWhenTheReloadedShapeIsNotIdentical() = runComposition {
        val captured = mutableListOf<String>()
        HotSwanReloadDiag.sink = { captured += it }
        HotSwanReloadDiag.enabled = true
        try {
            val sink = Sink()
            val nudge = mutableStateOf(0)
            setContent {
                nudge.value
                MemoTailSubject(sink, "A")
            }
            advance()
            assertTrue(HotSwanBlocks.install(MEMO_TAIL_SUBJECT_KEY, faithfulStream, valueParamCount = 2))
            Snapshot.withMutableSnapshot { nudge.value++ }
            advance()
            advance() // the self-driven verdict runs as a Compose side effect of that recomposition

            val shapeLines = captured.filter { it.startsWith("HOTSWAN DIAG gate-shape") }
            assertEquals(
                1,
                shapeLines.size,
                "one live instance ⇒ exactly one gate-shape line, in $captured",
            )
            val line = shapeLines.single()
            assertTrue(line.contains("verdict=accept"), "the admitted tail is reported as an ACCEPT: $line")
            assertTrue(line.contains("divergeAt=-1"), "a clean prefix has no divergent index: $line")
            assertTrue(
                line.contains("baseline=") && line.contains("reloaded="),
                "BOTH signatures must be on the line — the verdict alone is what made this defect opaque: $line",
            )
        } finally {
            HotSwanReloadDiag.enabled = false
            HotSwanReloadDiag.sink = null
        }
    }

    // ── The invariant itself, independent of any fixture's incidental shape ──────────────────────────────

    private fun shapeOf(vararg types: String?): CompositionShape =
        CompositionShape(listOf(GroupShape(1, types.size, types.toList(), types.size, emptyList())))

    @Test
    fun alignmentAdmitsOnlyATailOmission() {
        val baseline = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState", null)
        assertTrue(baseline.ownSlotsAlignWith(baseline), "an identical shape aligns")
        assertTrue(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState").ownSlotsAlignWith(baseline),
            "dropping the compiler-synthesized TAIL slot displaces nothing → aligned",
        )
        assertTrue(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl").ownSlotsAlignWith(baseline),
            "dropping a longer tail displaces nothing either",
        )
    }

    @Test
    fun alignmentRefusesADisplacedOrRetypedSlot() {
        val baseline = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState", null)
        assertFalse(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", null).ownSlotsAlignWith(baseline),
            "a DISPLACED read — the reloaded body's slot 2 is not what the baseline put there — is refused",
        )
        assertFalse(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "String", null).ownSlotsAlignWith(baseline),
            "a same-COUNT retype inside the reloaded body's own extent is refused (Priority-3 dimension)",
        )
        assertFalse(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState", null, "MutableState")
                .ownSlotsAlignWith(baseline),
            "a body that INVENTS a slot the compiled source does not have is refused",
        )
        assertFalse(
            CompositionShape(emptyList()).ownSlotsAlignWith(baseline),
            "a differing ROOT count is not an alignment question — the caller treats it as inconclusive, " +
                "and the predicate must never silently compare the pairs that happen to line up",
        )
    }
}
