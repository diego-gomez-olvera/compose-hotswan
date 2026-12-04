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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Which group does an interpreted content sub-stream run in?
 *
 * `OpStreamProducer.realizeLoopGroups` writes `LOOP_GROUP_NONE` for a loop that is last inside a content
 * lambda, on the premise that "a content sub-stream is its own group context". That premise is a claim
 * about the runtime: the compiler-side oracle measures what the Compose plugin emits for a compiled body,
 * while an interpreted body never runs that content inline; it goes through `HotSwanExitRegistry` with a
 * real lambda. The two can disagree, and the cost is silent (an extra or missing group re-identifies a
 * subtree and drops its `remember`s), so it is measured here against a real composer.
 *
 * ## The instrument
 *
 * Matched host pairs (`ContentGroupContextFixture.kt`) composed side by side: a `Compiled…Host` lowered by
 * the real Compose plugin, and a signature-identical `Reloaded…Host` with an empty body driven by the
 * op-stream under measurement. Both are captured with `SlotKeyDiffer.captureForKey`, which scopes each
 * capture to that host's own `ComposableLambda` restart group, so everything below the root was put there
 * by the body.
 *
 * ## What it establishes (see each test for the assertion that carries it)
 *
 *  1. [theInterpretedContentPathOpensOneGroupFEWERThanTheCompiledOne]: the compiled path routes the
 *     children through the content lambda's own `ComposableLambdaImpl` restart group; the bare interpreted
 *     path hands the callee a raw `(Composer, Int) -> Unit`, which opens nothing, so the children land one
 *     level higher, directly in the callee's own group. The premise is false at runtime for every callee,
 *     inline or not.
 *  2. [anOpForeachGroupRestoresTheGroupLevelTheCompiledContentLambdaProvides]: realizing the loop's group
 *     puts the level back, and the interpreted tree regains the compiled tree's depth.
 *  3. [anUngroupedLoopInAContentSubStreamDisplacesTheCalleesTrailingSiblingGroup] /
 *     [aRealizedLoopGroupProtectsTheCalleesTrailingSiblingGroup]: the functional consequence, on a callee
 *     that emits after `content()`. Split by axis, because the two axes behave differently: the callee's
 *     trailing own slot is safe either way (own slots are a contiguous run), while its trailing sibling
 *     group is displaced by an ungrouped loop and protected by a realized one. The compiled control
 *     ([theCompiledContentLambdaProtectsBothTrailingThings]) shows the compiled body has no such exposure,
 *     because the content lambda's restart group does the protecting.
 *  4. [changingTheLoopGroupOperandBetweenTwoReloadsResetsEveryRowsState]: the price of an unstable
 *     decision, with an operand-stable control so "state preserved" and "state lost" are told apart by
 *     evidence rather than by shape.
 *
 * The producer wraps every content its callee does not inline (op 54), and an inline callee's content
 * in a layout-keyed replace group on both bodies, so the bare path measured above is what the kill
 * switches take. The op-54 path is measured by [aWrappedContentOpensTheGroupLevelTheCompiledContentLambdaDoes]
 * and [aWrappedContentProtectsTheCalleesTrailingSiblingGroupWithNoLoopGroup].
 */
class ContentGroupContextRealCompositionTest {

    private val itemSlot = 0
    private val loopGroupKey = 0x5150

    @BeforeTest
    fun setUp() {
        // Deterministic dispatch: an empty registry sends every exit through the bridge fallback
        // `runComposition` wires, and keeps `aggregatorHasRun` false so no install is strict-rejected.
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        LabelRecorder.reset()
        TrailingContainerRecorder.reset()
        // Shared with other classes in this one Kotlin/Native test process, and the `$changed`-word tests
        // read its `invocations` delta as their anti-vacuity guard, so it has to start from a known zero.
        ContainerRecorder.reset()
        HotSwanCompositionLocalRegistry.register(CONTENT_GROUP_LABEL_LOCAL_ID, contentGroupLabelLocal)
        HotSwanCompositionLocalRegistry.register(CONTENT_GROUP_ITEMS_LOCAL_ID, contentGroupItemsLocal)
        HotSwanCompositionLocalRegistry.register(CONTENT_GROUP_EPOCH_LOCAL_ID, contentGroupEpochLocal)
    }

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        LabelRecorder.reset()
        TrailingContainerRecorder.reset()
        ContainerRecorder.reset()
    }

    // ── The interpreted streams under measurement ────────────────────────────────────────────────────────

    /**
     * `Container { Label(labelLocal) }`: op 6 into a non-inline callee with a single leaf inside, wrapped
     * by [wrapKey].
     */
    private fun containerLabelStream(wrapKey: Int? = null): OpStream =
        OpStream(
            wrapOps(wrapKey) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_LABEL_LOCAL_ID,
                        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
                    ),
                    emptyArray(),
                ),
            ),
        )

    /**
     * `<callee> { items.forEach { LoopRow(it, epoch) } }`: the loop is the only statement of the content
     * sub-stream, the shape `realizeLoopGroups` marks [OP_FOREACH_NO_GROUP]. [groupKey] selects between the
     * two candidate producer decisions.
     */
    private fun loopInContentStream(calleeId: Int, groupKey: Int, wrapKey: Int? = null): OpStream =
        OpStream(
            wrapOps(wrapKey) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, calleeId, 0),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_ITEMS_LOCAL_ID,
                        OP_FOREACH, groupKey, 0, itemSlot, -1,
                    ),
                    arrayOf(
                        OpStream(
                            intArrayOf(
                                OP_LOAD_LOCAL, itemSlot,
                                OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_EPOCH_LOCAL_ID,
                                OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                            ),
                            emptyArray(),
                        ),
                    ),
                ),
            ),
        )

    /** The [OP_CONTENT_LAMBDA_KEY] the producer puts before a content its callee does not inline, or none (bare). */
    private fun wrapOps(wrapKey: Int?): IntArray =
        if (wrapKey == null) IntArray(0) else intArrayOf(OP_CONTENT_LAMBDA_KEY, wrapKey, 0)

    // ── Measurement 1: does the interpreted content path open a group? ───────────────────────────────────

    /**
     * Same source shape (`Container { Label(text) }`) rendered twice in one composition: once compiled,
     * once through `OP_INVOKE_COMPOSABLE_CONTENT`.
     *
     * The compiled body's content is a `@Composable` lambda argument, so `ComposerLambdaMemoization` gives
     * it a `ComposableLambdaImpl` and `invoke` opens `startRestartGroup(<lambda key>)`. The interpreter
     * instead builds `content: (Composer, Int) -> Unit = { c2, _ -> runOps(nested, params, c2, ownerKey) }`,
     * an ordinary Kotlin lambda, and the compiler-generated exit invoker threads it straight into the
     * callee's content param. Nothing on that path calls `startRestartGroup`.
     *
     * So the assertion is a depth difference of exactly one: the premise `realizeLoopGroups` is built on
     * ("a content sub-stream is its own group context") is false on the bare interpreted path, where the
     * sub-stream's ops are direct children of the callee's group.
     */
    @Test
    fun theInterpretedContentPathOpensOneGroupFEWERThanTheCompiledOne() = runComposition {
        assertTrue(
            HotSwanBlocks.install(RELOADED_CONTAINER_HOST_KEY, containerLabelStream(), valueParamCount = 1),
            "the op-6 stream must install — a rejection would silently leave the empty baseline in place",
        )
        val (compiled, interpreted) = composeHostsAndCapture(
            COMPILED_CONTAINER_HOST_KEY,
            RELOADED_CONTAINER_HOST_KEY,
        ) { compiledSink, subjectSink ->
            CompiledContainerHost(compiledSink)
            ReloadedContainerHost(subjectSink)
        }

        // Guard: the interpreted body really reached the real compiled Label through the callee.
        assertTrue(LabelRecorder.invocations >= 2, "both hosts must have rendered a Label (compiled + op-6)")

        println("CONTENT-PATH GROUP TREE — compiled:\n${compiled.render()}")
        println("CONTENT-PATH GROUP TREE — op-6:\n${interpreted.render()}")

        val compiledDepth = compiled.roots.single().depth()
        val interpretedDepth = interpreted.roots.single().depth()
        assertEquals(
            compiledDepth - 1,
            interpretedDepth,
            "the interpreted content path must open exactly ONE group FEWER than the compiled one — the " +
                "compiled content lambda is a ComposableLambdaImpl whose invoke opens startRestartGroup, " +
                "while the interpreter hands the callee a raw (Composer, Int) -> Unit that opens nothing, " +
                "so the sub-stream's ops are direct children of the CALLEE's group:\n" +
                "compiled:\n${compiled.render()}\nop-6:\n${interpreted.render()}",
        )
    }

    /**
     * The wrapped path: with [OP_CONTENT_LAMBDA_KEY] the interpreter hands the callee a
     * `ComposableLambdaImpl`, whose invoke opens the restart group the compiled content lambda opens, so the two trees
     * reach the same depth.
     */
    @Test
    fun aWrappedContentOpensTheGroupLevelTheCompiledContentLambdaDoes() = runComposition {
        assertTrue(
            HotSwanBlocks.install(RELOADED_CONTAINER_HOST_KEY, containerLabelStream(wrapKey = 0x5A5A), valueParamCount = 1),
            "the wrapped op-6 stream must install",
        )
        val (compiled, interpreted) = composeHostsAndCapture(
            COMPILED_CONTAINER_HOST_KEY,
            RELOADED_CONTAINER_HOST_KEY,
        ) { compiledSink, subjectSink ->
            CompiledContainerHost(compiledSink)
            ReloadedContainerHost(subjectSink)
        }
        assertTrue(LabelRecorder.invocations >= 2, "both hosts must have rendered a Label (compiled + wrapped op-6)")
        assertEquals(
            compiled.roots.single().depth(),
            interpreted.roots.single().depth(),
            "a wrapped content opens the compiled content lambda's group level:\n" +
                "compiled:\n${compiled.render()}\nwrapped op-6:\n${interpreted.render()}",
        )
    }

    /**
     * The same measurement on op 18, the opcode a real layout's content takes, since `Column`/`Row`/`Box`
     * all declare `@Composable <Scope>.() -> Unit`. The interpreter builds that content as
     * `(Any?, Composer, Int) -> Unit`, still an ordinary lambda, so the result must be identical: one group
     * fewer than the compiled body. Without this, the scoped case would be covered only by assumption.
     */
    @Test
    fun theScopedContentPathAlsoOpensOneGroupFEWERThanTheCompiledOne() = runComposition {
        val scopedStream = OpStream(
            intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_FRAME_ID, 0),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_LABEL_LOCAL_ID,
                        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
                    ),
                    emptyArray(),
                ),
            ),
        )
        // Op 18 is registry-only (no bridge fallback exists for scoped content), so the compiler-filled
        // registrar is the only path to the invoker (the `ScopedContentTest` pattern).
        HotSwanExitRegistrar.registerAll()
        assertNotNull(
            HotSwanExitRegistry.lookupScopedContent(SCOPED_FRAME_ID),
            "the compiler-filled registrar must register ScopedFrame's scoped-content invoker",
        )
        assertTrue(
            HotSwanBlocks.install(RELOADED_SCOPED_HOST_KEY, scopedStream, valueParamCount = 1),
            "the op-18 stream must install",
        )
        val (compiled, interpreted) = composeHostsAndCapture(
            COMPILED_SCOPED_HOST_KEY,
            RELOADED_SCOPED_HOST_KEY,
        ) { compiledSink, subjectSink ->
            CompiledScopedHost(compiledSink)
            ReloadedScopedHost(subjectSink)
        }
        assertTrue(ScopedFrameRecorder.invocations >= 2, "both hosts reached ScopedFrame")
        println("SCOPED-CONTENT GROUP TREE — compiled:\n${compiled.render()}")
        println("SCOPED-CONTENT GROUP TREE — op-18:\n${interpreted.render()}")
        assertEquals(
            compiled.roots.single().depth() - 1,
            interpreted.roots.single().depth(),
            "op-18 must lose the same group level op-6 does — the scoped content lambda is also an " +
                "ordinary lambda on the interpreted path:\ncompiled:\n${compiled.render()}\n" +
                "op-18:\n${interpreted.render()}",
        )
    }

    // ── Measurement 2: where a realized loop group lands ─────────────────────────────────────────────────

    /**
     * The compiled `Container { items.forEach { … } }` reproduces the JVM oracle's non-inline result on
     * Kotlin/Native: the loop is the only statement of the content lambda, so Compose emits no loop group
     * and the rows are direct children of the lambda's restart group. The interpreted twin with
     * [OP_FOREACH_NO_GROUP] is one level shallower (measurement 1); the twin with a realized group is
     * exactly as deep as the compiled body, because the loop group stands in for the lambda group the
     * interpreted path never gets.
     */
    @Test
    fun anOpForeachGroupRestoresTheGroupLevelTheCompiledContentLambdaProvides() = runComposition {
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_LOOP_CONTENT_HOST_KEY,
                loopInContentStream(CONTAINER_ID, OP_FOREACH_NO_GROUP),
                valueParamCount = 1,
            ),
            "the ungrouped op-6/op-30 stream must install",
        )
        val (compiled, ungrouped) = composeHostsAndCapture(
            COMPILED_LOOP_CONTENT_HOST_KEY,
            RELOADED_LOOP_CONTENT_HOST_KEY,
            items = listOf("a", "b"),
        ) { compiledSink, subjectSink ->
            CompiledLoopContentHost(compiledSink)
            ReloadedLoopContentHost(subjectSink)
        }
        println("LOOP-IN-CONTENT GROUP TREE — compiled:\n${compiled.render()}")
        println("LOOP-IN-CONTENT GROUP TREE — op-30 NO_GROUP:\n${ungrouped.render()}")

        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_LOOP_CONTENT_HOST_KEY,
                loopInContentStream(CONTAINER_ID, loopGroupKey),
                valueParamCount = 1,
            ),
            "the GROUPED op-6/op-30 stream must install",
        )
        val (compiledAgain, grouped) = composeHostsAndCapture(
            COMPILED_LOOP_CONTENT_HOST_KEY,
            RELOADED_LOOP_CONTENT_HOST_KEY,
            items = listOf("a", "b"),
        ) { compiledSink, subjectSink ->
            CompiledLoopContentHost(compiledSink)
            ReloadedLoopContentHost(subjectSink)
        }
        println("LOOP-IN-CONTENT GROUP TREE — op-30 GROUPED:\n${grouped.render()}")

        val compiledDepth = compiledAgain.roots.single().depth()
        assertEquals(
            compiledDepth,
            compiled.roots.single().depth(),
            "the compiled control must measure the same depth in both passes",
        )
        assertEquals(
            compiledDepth - 1,
            ungrouped.roots.single().depth(),
            "OP_FOREACH_NO_GROUP leaves the interpreted rows one level shallower than the compiled body:\n" +
                "compiled:\n${compiled.render()}\nNO_GROUP:\n${ungrouped.render()}",
        )
        assertEquals(
            compiledDepth,
            grouped.roots.single().depth(),
            "a REALIZED loop group restores the level the compiled content lambda provides:\n" +
                "compiled:\n${compiledAgain.render()}\nGROUPED:\n${grouped.render()}",
        )
    }

    // ── Measurement 3: the functional consequence, on a callee that writes behind `content()` ────────────

    /**
     * The compiled control. `TrailingContainer { items.forEach { … } }` grows its loop by one row and both
     * of the callee's trailing things (its own `remember` slot and the sibling [TrailingLeaf] group) keep
     * their identity. Compose emits no loop group for this shape (the loop is last in the lambda), and the
     * content lambda's own restart group absorbs the length change.
     */
    @Test
    fun theCompiledContentLambdaProtectsBothTrailingThings() = runComposition {
        val items = mutableStateOf(listOf("a", "b"))
        val epoch = mutableStateOf(0)
        setContent {
            CompositionLocalProvider(
                contentGroupItemsLocal provides items.value,
                contentGroupEpochLocal provides epoch.value,
            ) {
                TrailingContainer {
                    val e = contentGroupEpochLocal.current
                    contentGroupItemsLocal.current.forEach { LoopRow(it, e) }
                }
            }
        }
        advance()
        val slotBefore = TrailingContainerRecorder.token
        val leafBefore = TrailingContainerRecorder.leafToken
        assertTrue(slotBefore != null && leafBefore != null, "the compiled callee's trailing code ran")

        Snapshot.withMutableSnapshot {
            items.value = listOf("a", "b", "c")
            epoch.value++
        }
        advance()
        assertEquals(3, LoopRowRecorder.rows.count { it.endsWith("#1") }, "the loop really grew to three rows")
        assertSame(slotBefore, TrailingContainerRecorder.token, "COMPILED CONTROL: trailing SLOT survives")
        assertSame(leafBefore, TrailingContainerRecorder.leafToken, "COMPILED CONTROL: trailing GROUP survives")
    }

    /**
     * What `LOOP_GROUP_NONE` costs on the bare interpreted path, split by axis.
     *
     * Growing an ungrouped interpreted loop from two rows to three:
     *  - the callee's trailing own slot survives: a group's own slots are a contiguous run that child
     *    groups are not interleaved into, so a changing child count cannot move them;
     *  - the callee's trailing sibling group does not: it is matched positionally among the parent's
     *    children, the extra row shifted it, and its `remember` came back a fresh instance.
     *
     * So a content sub-stream is not its own group context at runtime, and the price is state loss in the
     * callee, not in the loop.
     */
    @Test
    fun anUngroupedLoopInAContentSubStreamDisplacesTheCalleesTrailingSiblingGroup() = runComposition {
        val (slot, leaf) = renderGrowingInterpretedLoop(OP_FOREACH_NO_GROUP)
        assertSame(
            slot.first,
            slot.second,
            "the callee's trailing own SLOT is NOT displaced — own slots are a contiguous run, so this " +
                "axis is safe with or without the loop group",
        )
        assertNotSame(
            leaf.first,
            leaf.second,
            "OP_FOREACH_NO_GROUP: the callee's trailing sibling GROUP IS displaced when the interpreted " +
                "loop grows — its `remember` is re-initialised. The interpreted content sub-stream shares " +
                "the CALLEE's group with everything the callee emits after `content()`, so a loop last in " +
                "the sub-stream is NOT last in its group",
        )
    }

    /**
     * The wrapped path: the content is wrapped, so its loop, last in the content's own group, opens none
     * (as the producer decides) and the callee's trailing sibling group still keeps its identity. The lambda's group
     * gives the variable-length run the fixed footprint a realized loop group gives the bare path.
     */
    @Test
    fun aWrappedContentProtectsTheCalleesTrailingSiblingGroupWithNoLoopGroup() = runComposition {
        val (slot, leaf) = renderGrowingInterpretedLoop(OP_FOREACH_NO_GROUP, wrapKey = 0x5A5B)
        assertSame(slot.first, slot.second, "a wrapped content leaves the callee's trailing SLOT alone")
        assertSame(leaf.first, leaf.second, "a wrapped content's rows cannot displace the callee's trailing sibling GROUP")
    }

    /** The same growth with a realized loop group: the trailing sibling group keeps its identity. */
    @Test
    fun aRealizedLoopGroupProtectsTheCalleesTrailingSiblingGroup() = runComposition {
        val (slot, leaf) = renderGrowingInterpretedLoop(loopGroupKey)
        assertSame(slot.first, slot.second, "a realized loop group also leaves the callee's trailing SLOT alone")
        assertSame(
            leaf.first,
            leaf.second,
            "a REALIZED loop group gives the variable-length run a fixed ONE-group footprint, so the " +
                "callee's trailing sibling group is no longer displaced — what the growing loop above " +
                "requires",
        )
    }

    /**
     * The cost of an unstable decision. A single composable is reloaded twice at the same key with two
     * streams that differ only in the loop-group operand. The first stream's rows are born under one
     * shape; the second re-composes them under the other, and every row's `remember` is thrown away
     * because the loop's subtree was re-identified. The producer decision must therefore be made once per
     * site and never differ between the baseline and the reload.
     */
    @Test
    fun changingTheLoopGroupOperandBetweenTwoReloadsResetsEveryRowsState() = runComposition {
        val items = mutableStateOf(listOf("a", "b"))
        val epoch = mutableStateOf(0)
        val sink = Sink()
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_TRAILING_LOOP_HOST_KEY,
                loopInContentStream(TRAILING_CONTAINER_ID, OP_FOREACH_NO_GROUP),
                valueParamCount = 1,
            ),
            "the first (ungrouped) stream must install",
        )
        setContent {
            CompositionLocalProvider(
                contentGroupItemsLocal provides items.value,
                contentGroupEpochLocal provides epoch.value,
            ) {
                ReloadedTrailingLoopHost(sink)
            }
        }
        advance()
        assertEquals(
            listOf("a:a#0", "b:b#0"),
            LoopRowRecorder.rows.filter { it.endsWith("#0") },
            "the rows were born under the ungrouped shape",
        )

        // Control: reload with the same operand and new texts. Each row's slot is reused positionally, so
        // every row still reports the text it was born with. This is what "state preserved" reads like, and
        // without it the next step's `x:x` could not be told from a shape that never preserved anything.
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_TRAILING_LOOP_HOST_KEY,
                loopInContentStream(TRAILING_CONTAINER_ID, OP_FOREACH_NO_GROUP),
                valueParamCount = 1,
            ),
            "the second (still ungrouped) stream must install",
        )
        Snapshot.withMutableSnapshot {
            items.value = listOf("x", "y")
            epoch.value++
        }
        advance()
        assertEquals(
            listOf("x:a#1", "y:b#1"),
            LoopRowRecorder.rows.filter { it.endsWith("#1") },
            "CONTROL: an operand-stable reload keeps every row's slot — the rows report the texts they " +
                "were BORN with",
        )

        // The cost: same body, same key, only the loop-group operand flipped.
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_TRAILING_LOOP_HOST_KEY,
                loopInContentStream(TRAILING_CONTAINER_ID, loopGroupKey),
                valueParamCount = 1,
            ),
            "the third (grouped) stream must install",
        )
        Snapshot.withMutableSnapshot {
            items.value = listOf("p", "q")
            epoch.value++
        }
        advance()
        assertEquals(
            listOf("p:p#2", "q:q#2"),
            LoopRowRecorder.rows.filter { it.endsWith("#2") },
            "COST: flipping the loop-group operand re-identifies the loop's whole subtree, so " +
                "every row's `remember` is re-initialised — each row now reports itself as born with its " +
                "CURRENT text. This is why the decision has to be settled once per site and be identical " +
                "on the baseline and on every reload of it.",
        )
    }

    // ── Measurement 4: the callee's own slots, and the `$changed` word that decides them ─────────────────
    //
    // `ComposableThunkInjector.buildComposableCall` bakes `ParamState.Different` at every threaded content
    // slot. The tests below hold:
    //
    //  1. The op-6/op-18 path leaves the callee's group slot-for-slot identical to a compiled call. The
    //     callee's `$dirty` prologue takes the `$changed and <slot mask> != 0` branch, so
    //     `%composer.changedInstance(content)` never runs and never writes its answer into the callee's
    //     group. The failure signature is named, not merely counted: an interpreter-built content lambda
    //     among the callee's own slots, a `Function2` (op 6) or `Function3` (op 18) at index 1, before the
    //     callee's own `remember`, which is what displaces it.
    //  2. A leaf exit costs its callee nothing. For an ordinary argument 0 is faithful (a compiled caller
    //     passing a non-static expression also passes 0 and its callee pays the same slot); only the
    //     parameter the Compose compiler memoized, the `@Composable` lambda, gets bits. A leaf callee
    //     growing or shrinking a slot here means the word was widened past the content slots.
    //  3. The word is baked by the invoker and the runtime's own `changed` argument is dead, so the
    //     correctness of every interpreted content call rests on that one emission in the compiler pass;
    //     nothing the runtime does can compensate for a wrong literal.
    //  4. The callee's own `remember` survives the first compiled-to-interpreted reload, with the same
    //     interpreted-to-interpreted control beside it.
    //
    // Setting the emitted `ParamState.Different` back to `0b000` in the compiler turns every point above
    // except 2 red (four of the five tests); the leaf test stays green because its emission is untouched.

    /**
     * An interpreted content call must leave the callee's own slots indistinguishable from a compiled
     * one's.
     *
     * The compiled `Container { Label(…) }` is ground truth. The interpreted twin is compared at the same
     * callee group key, read off the compiled tree and looked up in the interpreted one, so "the same
     * callee" is evidence, not construction.
     *
     * Exactly one thing in a lowered `@Composable` writes its own parameter into its own group: the
     * `$dirty` prologue's `%composer.changed(p)` / `changedInstance(p)`, emitted behind
     * `if (%changed and <p's bits> == 0)`. A caller that supplies those bits skips the call and pays no
     * slot; a caller that passes 0 makes the callee compute, and store, the answer. The compiler-generated
     * exit invoker bakes [CONTENT_PARAM_DIFFERENT_BITS] for the content parameter, which puts the
     * interpreted caller in the first camp, alongside a compiled caller of a memoized `@Composable` lambda.
     *
     * Breaking it is not a cosmetic slot-count drift. The stored lambda lands at index 1, before the
     * callee's own `remember`, so every own slot behind it shifts and the callee's state is re-initialised
     * on the first compiled-to-interpreted reload of the call site
     * ([theCalleesOwnRememberSurvivesTheFirstCompiledToInterpretedReload]). The sibling-shape gate cannot
     * catch that: it compares the edited composable's own slots, and this is one level below them.
     */
    @Test
    fun theInterpretedContentCallCostsTheCalleeNoExtraOwnSlotAndStoresNoContentLambda() = runComposition {
        assertTrue(
            HotSwanBlocks.install(RELOADED_CONTAINER_HOST_KEY, containerLabelStream(), valueParamCount = 1),
            "the op-6 stream must install",
        )
        val data = composeHostsAndCaptureData { compiledSink, subjectSink ->
            CompiledContainerHost(compiledSink)
            ReloadedContainerHost(subjectSink)
        }
        val (compiledSlots, reloadedSlots) =
            calleeSlots(data, COMPILED_CONTAINER_HOST_KEY, RELOADED_CONTAINER_HOST_KEY, "op-6")

        assertEquals(
            compiledSlots.size,
            reloadedSlots.size,
            "INVARIANT: an interpreted content call must cost the callee NO own slot a compiled call " +
                "does not pay. One extra means the invoker's baked `\$changed` word lost the content " +
                "parameter's ParamState.Different bits and the callee ran `changedInstance(content)`: " +
                "compiled=${types(compiledSlots)} op-6=${types(reloadedSlots)}",
        )
        assertEquals(
            types(compiledSlots),
            types(reloadedSlots),
            "…down to the slot TYPES, in order — the shapes are not merely the same length",
        )
        assertTrue(
            compiledSlots.none { it is Function2<*, *, *> },
            "CONTROL: the COMPILED callee stores no content lambda of its own — its caller supplied the " +
                "bits, so `changedInstance(content)` never ran: ${types(compiledSlots)}",
        )
        assertTrue(
            reloadedSlots.none { it is Function2<*, *, *> },
            "FAILURE SIGNATURE: neither does the interpreted one. An interpreter-built content lambda " +
                "appearing among the callee's OWN slots (at index 1, before its `remember`) means the content " +
                "parameter's bits were lost — it is the answer to `%composer.changedInstance(content)`, which only " +
                "runs when the caller's `\$changed` word left that parameter's bits clear: " +
                "${types(reloadedSlots)}",
        )
    }

    /**
     * The op-18 twin: the opcode a real layout's content takes (`@Composable Scope.() -> Unit`), so it
     * carries most of the real-world weight of the invariant above. Its content lambda lowers to a
     * `Function3` rather than a `Function2`, and it reaches the callee through a different generated shape
     * (the scoped-content invoker), so a fix applied to only one of the two emission paths shows up here
     * and nowhere else.
     */
    @Test
    fun theScopedContentCallAlsoCostsTheCalleeNoExtraOwnSlot() = runComposition {
        val scopedStream = OpStream(
            intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_FRAME_ID, 0),
            arrayOf(
                OpStream(
                    intArrayOf(
                        OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_LABEL_LOCAL_ID,
                        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
                    ),
                    emptyArray(),
                ),
            ),
        )
        HotSwanExitRegistrar.registerAll()
        assertTrue(
            HotSwanBlocks.install(RELOADED_SCOPED_HOST_KEY, scopedStream, valueParamCount = 1),
            "the op-18 stream must install",
        )
        val data = composeHostsAndCaptureData { compiledSink, subjectSink ->
            CompiledScopedHost(compiledSink)
            ReloadedScopedHost(subjectSink)
        }
        val (compiledSlots, reloadedSlots) =
            calleeSlots(data, COMPILED_SCOPED_HOST_KEY, RELOADED_SCOPED_HOST_KEY, "op-18")
        assertEquals(
            types(compiledSlots),
            types(reloadedSlots),
            "op-18 must pay no extra slot either — the scoped content lambda is memoized by the compiler " +
                "exactly as the unscoped one is, so the scoped invoker has to bake the same " +
                "ParamState.Different bits: compiled=${types(compiledSlots)} op-18=${types(reloadedSlots)}",
        )
        assertTrue(
            reloadedSlots.none { it is Function3<*, *, *, *> },
            "FAILURE SIGNATURE for the scoped path: the interpreter's SCOPED content lambda stored among " +
                "the callee's own slots is `changedInstance(content)` having run: ${types(reloadedSlots)}",
        )
    }

    /**
     * The control that keeps the content-slot bits targeted. `changed = 0` is not by itself a divergence:
     * for an ordinary value argument that is not a compile-time constant, the Compose compiler also passes
     * 0 and lets the callee compare, so both the compiled and the interpreted caller leave `Label`'s group
     * the same length. Only the parameter the compiler memoized (the `@Composable` lambda) needs bits, and
     * every value slot of the baked `$changed` word stays 0.
     *
     * This goes red if the word is ever widened past the content slots: bits on a value slot would tell
     * `Label` "this argument definitely changed" without the caller having compared anything, dropping its
     * `changed(text)` slot and misleading a callee that is entitled to skip on the answer.
     */
    @Test
    fun anInterpretedLeafCallCostsItsCalleeNoExtraOwnSlot() = runComposition {
        val leafStream = OpStream(
            intArrayOf(
                OP_CONSUME_COMPOSITION_LOCAL, CONTENT_GROUP_LABEL_LOCAL_ID,
                OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
            ),
            emptyArray(),
        )
        assertTrue(HotSwanBlocks.install(RELOADED_LEAF_HOST_KEY, leafStream, valueParamCount = 1))
        val data = composeHostsAndCaptureData { compiledSink, subjectSink ->
            CompiledLeafHost(compiledSink)
            ReloadedLeafHost(subjectSink)
        }
        val (compiledSlots, reloadedSlots) =
            calleeSlots(data, COMPILED_LEAF_HOST_KEY, RELOADED_LEAF_HOST_KEY, "leaf")
        assertEquals(
            compiledSlots.size,
            reloadedSlots.size,
            "an interpreted LEAF call must not cost its callee anything — both callers pass 0 for a " +
                "non-static argument: compiled=${types(compiledSlots)} leaf=${types(reloadedSlots)}",
        )
        assertEquals(
            types(compiledSlots),
            types(reloadedSlots),
            "…down to the slot TYPES: the leaf path is already faithful",
        )
    }

    /**
     * Where the `$changed` word is decided. `ChangedWordProbeHost` calls the compiler-generated `Container`
     * exit invoker twice in one composition, changing only the `$changed` word it passes (`0`, then
     * [CONTENT_PARAM_DIFFERENT_BITS]). The two callee groups come out identical, and both equal the
     * compiled control:
     *  - identical to each other: the invoker's own `changed` parameter is dead.
     *    `ComposableThunkInjector.buildComposableCall` bakes a literal into the lowered call it emits, so no
     *    value `OpStreamInterpreter` passes can reach a callee, and the runtime cannot compensate for a
     *    wrong word (not even by accounting for an extra slot, since the callee writes that slot into its
     *    own group after our call has returned);
     *  - equal to the compiled control: the baked literal is the faithful one.
     *
     * If the first assertion fails, the invoker started forwarding its `changed` parameter and the
     * interpreter becomes responsible for a word it has never computed; if the second fails, the baked
     * literal is wrong. Neither is visible elsewhere: every other test here goes through the runtime,
     * which cannot tell the two apart.
     */
    @Test
    fun theGeneratedInvokerBakesTheFaithfulChangedWordAndIgnoresTheOneItIsPassed() = runComposition {
        HotSwanExitRegistrar.registerAll()
        assertNotNull(
            HotSwanExitRegistry.lookupContent(CONTAINER_ID),
            "the compiler-filled registrar must register Container's content invoker",
        )
        val data = composeHostsAndCaptureData { compiledSink, subjectSink ->
            CompiledContainerHost(compiledSink)
            ChangedWordProbeHost(subjectSink)
        }
        val compiledHost = assertNotNull(findGroup(data.compositionGroups, COMPILED_CONTAINER_HOST_KEY))
        val probeHost = assertNotNull(findGroup(data.compositionGroups, CHANGED_WORD_PROBE_HOST_KEY))
        val calleeKey = compiledHost.compositionGroups.first().key
        val compiledSlots = compiledHost.compositionGroups.first { it.key == calleeKey }.data.toList()
        val probeCallees = probeHost.compositionGroups.filter { it.key == calleeKey }.map { it.data.toList() }
        assertEquals(2, probeCallees.size, "the probe must have produced two sibling Container groups")
        println(
            "CHANGED-WORD PROBE key=$calleeKey\n" +
                "  compiled            = ${types(compiledSlots)}\n" +
                "  invoker(changed=0)  = ${types(probeCallees[0])}\n" +
                "  invoker(Different)  = ${types(probeCallees[1])}",
        )
        assertEquals(
            types(probeCallees[0]),
            types(probeCallees[1]),
            "INVARIANT: supplying `\$changed` from the caller changes NOTHING — the generated invoker bakes " +
                "the word into its lowered call and never reads its own `changed` parameter. These two " +
                "DIFFERING would mean the invoker had started forwarding it, which moves responsibility for " +
                "a word the interpreter does not compute onto the runtime",
        )
        assertEquals(
            types(compiledSlots),
            types(probeCallees[1]),
            "…and the baked literal is the FAITHFUL one: the callee comes out with the compiled control's " +
                "own slots. A baked word that lost the content bits makes BOTH probe calls one slot longer than this",
        )
    }

    /**
     * The callee's own state survives the first compiled-to-interpreted reload. `Container`'s own
     * `remember` sits at own-slot 1; an extra `changedInstance(content)` slot ahead of it would push it to
     * own-slot 2, and the first compiled-to-interpreted reload of a call site would re-initialise the
     * callee's state, so state would disappear from a composable the user did not edit. The install gate
     * cannot catch it (it compares the edited composable's own slots, and this is one level below them),
     * which is why it is pinned here.
     *
     * An unchanged token is the passing outcome, so a callee that never re-executed would also read as a
     * pass. Each step therefore first asserts that `ContainerRecorder.invocations` grew.
     */
    @Test
    fun theCalleesOwnRememberSurvivesTheFirstCompiledToInterpretedReload() = runComposition {
        val sink = Sink()
        setContent {
            CompositionLocalProvider(contentGroupLabelLocal provides "measured") {
                CompiledContainerHost(sink)
            }
        }
        advance()
        val compiledToken = assertNotNull(ContainerRecorder.rememberToken, "the compiled callee composed")
        val compiledRuns = ContainerRecorder.invocations

        // The first compiled -> interpreted reload of this call site, same shape, same callee.
        assertTrue(
            HotSwanBlocks.install(COMPILED_CONTAINER_HOST_KEY, containerLabelStream(), valueParamCount = 1),
            "the op-6 stream must install onto the compiled host's own funKey",
        )
        advance()
        // Anti-vacuity: an unchanged token is the passing outcome, so "the callee never re-executed" would
        // read as a pass. The reloaded host must have re-entered `Container` through the interpreted path
        // before its `remember` is worth comparing.
        assertTrue(
            ContainerRecorder.invocations > compiledRuns,
            "the reload must have re-executed the callee (runs ${ContainerRecorder.invocations} vs " +
                "$compiledRuns) — without that, an unchanged `remember` token would prove nothing",
        )
        val firstReloadToken = assertNotNull(ContainerRecorder.rememberToken)
        assertSame(
            compiledToken,
            firstReloadToken,
            "INVARIANT: the callee's own `remember` SURVIVES the first compiled -> interpreted reload — " +
                "the interpreted call leaves the callee's own slots exactly where the compiled body had " +
                "written them. A fresh instance here means an extra `changedInstance(content)` slot pushed " +
                "the `remember` off its slot, i.e. the invoker's baked `\$changed` word lost the content " +
                "parameter's ParamState.Different bits — silent state loss in a composable the user never " +
                "edited, one level below anything the install gate compares",
        )

        // Control: a second reload of the same shape also keeps the callee's state, so the invariant holds
        // for every reload of the site, not only the first (the one compared to the compiled shape).
        val firstReloadRuns = ContainerRecorder.invocations
        assertTrue(
            HotSwanBlocks.install(COMPILED_CONTAINER_HOST_KEY, containerLabelStream(), valueParamCount = 1),
            "the second (identical) stream must install",
        )
        advance()
        assertTrue(
            ContainerRecorder.invocations > firstReloadRuns,
            "…and the second reload must have re-executed the callee too, for the same reason",
        )
        assertSame(
            firstReloadToken,
            ContainerRecorder.rememberToken,
            "CONTROL: an interpreted -> interpreted reload preserves the callee's `remember`",
        )
    }

    // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────

    /** The first group anywhere under [groups] whose key is [key] (the raw-slot analogue of `captureForKey`). */
    private fun findGroup(groups: Iterable<CompositionGroup>, key: Int): CompositionGroup? {
        for (group in groups) {
            if (group.key == key) return group
            findGroup(group.compositionGroups, key)?.let { return it }
        }
        return null
    }

    /** Slot values rendered as their type names: what a failure message has to carry to be actionable. */
    private fun types(slots: List<Any?>): List<String?> = slots.map { it?.let { v -> v::class.simpleName } }

    /**
     * `(compiled callee's own slots, interpreted callee's own slots)` for a matched host pair. The callee is
     * identified from the compiled tree and then looked up by that same key in the interpreted one, so the
     * two runs are the same callee and not merely the same position. Prints both, always: these numbers
     * are the measurement, not a debugging aid.
     */
    private fun calleeSlots(
        data: CompositionData,
        compiledHostKey: Int,
        reloadedHostKey: Int,
        label: String,
    ): Pair<List<Any?>, List<Any?>> {
        val compiledHost = assertNotNull(
            findGroup(data.compositionGroups, compiledHostKey),
            "the compiled host's own group must be findable by its funKey",
        )
        val reloadedHost = assertNotNull(
            findGroup(data.compositionGroups, reloadedHostKey),
            "the reloaded host's own group must be findable by its funKey",
        )
        val calleeKey = compiledHost.compositionGroups.first().key
        val compiledSlots = compiledHost.compositionGroups.first { it.key == calleeKey }.data.toList()
        val reloadedCallee = assertNotNull(
            reloadedHost.compositionGroups.firstOrNull { it.key == calleeKey },
            "the interpreted path must reach the SAME callee group key ($calleeKey)",
        )
        val reloadedSlots = reloadedCallee.data.toList()
        println(
            "CALLEE OWN SLOTS key=$calleeKey\n" +
                "  compiled = ${types(compiledSlots)}\n" +
                "  $label = ${types(reloadedSlots)}",
        )
        return compiledSlots to reloadedSlots
    }

    /**
     * [composeHostsAndCapture]'s raw-slot twin: same composition, but it hands back the live
     * [CompositionData] so a test can read a group's actual slot values (which [SlotKeyDiffer]
     * deliberately reduces to type names).
     */
    private suspend fun CompositionScope.composeHostsAndCaptureData(
        items: List<String> = emptyList(),
        content: @Composable (Sink, Sink) -> Unit,
    ): CompositionData {
        val compiledSink = Sink()
        val subjectSink = Sink()
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            CompositionLocalProvider(
                contentGroupLabelLocal provides "measured",
                contentGroupItemsLocal provides items,
                contentGroupEpochLocal provides 0,
            ) {
                content(compiledSink, subjectSink)
            }
        }
        advance()
        assertEquals("compiled", compiledSink.text, "the ground-truth host composed")
        return handle!!
    }

    /**
     * Drives [ReloadedTrailingLoopHost] into [TrailingContainer] with a loop of the given [groupKey], grows
     * the list from two rows to three, and returns `(trailing slot before/after, trailing leaf before/after)`.
     * Asserts the growth actually happened, so a "same token" result can never mean "nothing re-composed".
     */
    private suspend fun CompositionScope.renderGrowingInterpretedLoop(
        groupKey: Int,
        wrapKey: Int? = null,
    ): Pair<Pair<Any?, Any?>, Pair<Any?, Any?>> {
        assertTrue(
            HotSwanBlocks.install(
                RELOADED_TRAILING_LOOP_HOST_KEY,
                loopInContentStream(TRAILING_CONTAINER_ID, groupKey, wrapKey),
                valueParamCount = 1,
            ),
            "the op-6 stream into TrailingContainer must install",
        )
        val items = mutableStateOf(listOf("a", "b"))
        val epoch = mutableStateOf(0)
        val sink = Sink()
        setContent {
            CompositionLocalProvider(
                contentGroupItemsLocal provides items.value,
                contentGroupEpochLocal provides epoch.value,
            ) {
                ReloadedTrailingLoopHost(sink)
            }
        }
        advance()
        val slotBefore = TrailingContainerRecorder.token
        val leafBefore = TrailingContainerRecorder.leafToken
        assertTrue(slotBefore != null, "the interpreted body reached TrailingContainer (its trailing remember ran)")
        assertTrue(leafBefore != null, "…and its trailing sibling composable")
        assertEquals(2, LoopRowRecorder.rows.count { it.endsWith("#0") }, "the interpreted loop rendered two rows")

        Snapshot.withMutableSnapshot {
            items.value = listOf("a", "b", "c")
            epoch.value++
        }
        advance()
        assertEquals(3, LoopRowRecorder.rows.count { it.endsWith("#1") }, "the interpreted loop grew to three rows")
        return (slotBefore to TrailingContainerRecorder.token) to (leafBefore to TrailingContainerRecorder.leafToken)
    }

    /**
     * Composes the two hosts side by side under the fixture's composition locals and returns
     * `(compiled shape, interpreted shape)`, each scoped to its own funKey and asserted non-empty (an
     * unresolved funKey would otherwise make every comparison a comparison of two empty shapes).
     */
    private suspend fun CompositionScope.composeHostsAndCapture(
        compiledKey: Int,
        subjectKey: Int,
        items: List<String> = emptyList(),
        content: @Composable (Sink, Sink) -> Unit,
    ): Pair<CompositionShape, CompositionShape> {
        val compiledSink = Sink()
        val subjectSink = Sink()
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            CompositionLocalProvider(
                contentGroupLabelLocal provides "measured",
                contentGroupItemsLocal provides items,
                contentGroupEpochLocal provides 0,
            ) {
                content(compiledSink, subjectSink)
            }
        }
        advance()
        assertEquals("compiled", compiledSink.text, "the ground-truth host composed")
        assertEquals("", subjectSink.text, "the subject host's compiled body is empty (it never writes the sink)")
        val data = handle!!
        val compiled = SlotKeyDiffer.captureForKey(data, compiledKey)
        val subject = SlotKeyDiffer.captureForKey(data, subjectKey)
        assertTrue(compiled.roots.isNotEmpty(), "the compiled host's own group must be findable by its funKey")
        assertTrue(subject.roots.isNotEmpty(), "the subject host's own group must be findable by its funKey")
        return compiled to subject
    }
}

/** Group-tree depth (this group counts as 1): the dimension the content-lambda question turns on. */
private fun GroupShape.depth(): Int = 1 + (children.maxOfOrNull { it.depth() } ?: 0)
