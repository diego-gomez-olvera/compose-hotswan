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

import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A gate revert must restore the compiled baseline, not merely restore its block.
 *
 * `SlotKeyDiffer` detects a reload that writes a differently typed value into a slot the compiled baseline
 * owns. The revert must also survive that detection: if `revertToBaseline` only dropped the block and
 * recomposed, the restored compiled body would re-enter the same group, read the slot the rejected body
 * rewrote, and die on the cast, outside every containment boundary, because the compiled baseline is the
 * fallback and has none. On Kotlin/Native that is a SIGABRT: the gate's own safety action would kill the
 * process.
 *
 * ## Why this matters for the native path
 *
 * `HotSwanBlocks.installNative` has no admission check: a compiled body references nothing by id, so
 * `validateOpStream` and the id registries have no analogue, and the only pre-render check is the
 * unchecked cast at invoke. The post-settle gate is the native path's admission, so a revert that damages
 * the composition would be a hole in the only check there is.
 *
 * ## The shape, and how ordinary it is
 *
 * A slot retype needs an unconditional write at the cursor, which `remember { … }` never performs (it
 * writes only into `Composer.Empty`). Two everyday things do:
 *  - `remember(key) { … }`, whose lowering is `cache(changed(key)) { … }`: `Composer.changed` writes the
 *    key into a slot unconditionally, so editing `remember { X }` into `remember(userId) { X }` retypes the
 *    slot the baseline held `X` in. The interpreter reproduces this in [OP_REMEMBER_KEYED_VALUE_SLOT], whose
 *    `existing as? KeyedRememberHolder` is null against a compiled baseline's slot and which therefore
 *    overwrites it.
 *  - the `$changed`/`$dirty` prologue of any compiled body whose parameter shape changed, which is what a
 *    natively pushed reload body carries.
 *
 * ## What "restored" has to mean
 *
 * Positional memoization gives the runtime no way to put the baseline's value back; it was overwritten in
 * place. The only sound restoration is to make Compose discard the group and re-insert it, so the compiled
 * body composes into a fresh slot run. That costs the composable's own in-body state, which the rejected
 * body already destroyed. State outside the reverted composable must still survive, and
 * [callerStateSurvivesAShapeMovedKeep] pins that.
 *
 * A revert that does not displace anything the baseline reads must not pay that price: see
 * [aTailOnlyDivergenceStillRevertsAndStillKeepsTheBaselinesState], the control that keeps the "extra slot
 * at the tail" revert (and `InstallGateTest.misalignedReloadRevertedByGate`'s preserved counter)
 * state-preserving.
 */
class GateRevertSlotRestoreTest {

    private var flagBefore: Boolean = false
    private val keyedFactoryId = 0xB61

    @BeforeTest
    fun setUp() {
        flagBefore = HotSwanNativeBlocks.enabled
        HotSwanBlocks.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest() // also resets the shared IosReloadHealthRecorder ledger
        IosReloadRejectionRecorder.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        HotSwanNativeBlocks.enabled = flagBefore
        HotSwanBlocks.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
    }

    // ── The reload bodies under test ────────────────────────────────────────────────────────────────────

    /**
     * The `$dirty`-prologue shape: read the slot at the cursor and overwrite it, which is what
     * `Composer.changed(param)` emits into a compiled body. Against [IsoA]'s baseline the cursor is on the
     * `remember { mutableStateOf(0) }` slot, so the `MutableState` becomes a `String`.
     */
    private fun retypingNativeBlock(): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        c.rememberedValue()
        c.updateRememberedValue("retyped-by-the-reload")
        (p1 as Sink).text = "RETYPED"
    }

    /**
     * `remember(key) { … }` as the producer emits it (factory, then the key), landing on the slot [IsoA]'s
     * compiled `remember { mutableStateOf(0) }` owns. `OP_REMEMBER_KEYED_VALUE_SLOT` reads it as
     * `as? KeyedRememberHolder`, gets null, and rewrites the slot with its own holder: the identical retype,
     * reached from the interpreted writer with a stream that passes every admission check there is.
     */
    private fun keyedRememberStream(): OpStream = OpStream(
        intArrayOf(
            OP_MAKE_LAMBDA, keyedFactoryId, 0,
            OP_LOAD_CONST, 0,
            OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0,
        ),
        arrayOf("the-key"),
    )

    /**
     * Slot-displacing and broken at once. It retypes the occupied slot exactly like [retypingNativeBlock],
     * so it reaches the same `displaces = true` branch, and then throws. A body that throws before writing
     * any slot is caught by the runtime containment and never reaches the gate; this fixture covers the
     * distinction the keep decision turns on.
     */
    private fun retypingThenThrowingNativeBlock(): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        c.rememberedValue()
        c.updateRememberedValue("retyped-by-the-reload")
        (p1 as Sink).text = "RETYPED-THEN-THREW"
        error("hotswan-test-broken-body")
    }

    /**
     * The same displacing write as [retypingNativeBlock], plus one `remember` of its own, so a second
     * install of this shape can be told apart from a bash. The `remember` lands in the value-prologue
     * adapter's child group (see [rememberIntStateSlot]'s KDoc), so it does not change the own-slot run:
     * both installs read `RecomposeScopeImpl, ComposableLambdaImpl, String`.
     */
    private fun keptShapeNativeBlock(tag: String): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        c.rememberedValue()
        c.updateRememberedValue("retyped-by-the-reload")
        val own = rememberIntStateSlot(c)
        (p1 as Sink).counter = own
        p1.text = "$tag ${own.value}"
    }

    /**
     * [retypingNativeBlock] plus a run counter. A bash is a group dispose and re-insert followed by the
     * generation bump's recompose, so the body runs twice; with no bash it runs exactly once, because the
     * settling composition already put it on screen. That count is the only direct observation of the
     * bash this harness has, since `"RETYPED"` appears either way.
     */
    private fun countingRetypingNativeBlock(runs: IntArray): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        runs[0]++
        c.rememberedValue()
        c.updateRememberedValue("retyped-by-the-reload")
        (p1 as Sink).text = "RETYPED"
    }

    /** Throws before writing anything: the runtime containment's own subject, used here to force a revert. */
    private fun throwingNativeBlock(): (Any?, Composer, Int) -> Any? = { _, _, _ ->
        error("hotswan-test-later-unrelated-failure")
    }

    /**
     * The control body: `remember`s one time too many, so the reloaded run is longer than the baseline's and
     * the gate still reverts, but every index the baseline reads is untouched, so the revert must stay
     * state-preserving. Identical in shape to `NativeBlockInstallTest.slotDivergentNativeBlock`.
     */
    private fun tailExtraNativeBlock(): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        val counter = rememberIntStateSlot(c) // the slot the compiled baseline also owns, left as it is
        rememberIntStateSlot(c) // the extra slot, past the baseline's extent
        (p1 as Sink).text = "tail-extra ${counter.value}"
    }

    /**
     * The low-level `remember { mutableStateOf(0) }` shape, written straight against the composer, as a
     * `val` holding a lambda rather than a `fun`, which matters.
     *
     * A `private fun rememberIntStateSlot(c: Composer): MutableState<Int>` is indistinguishable, to the
     * blanket `ReloadableAdapterInjector` this test compilation runs, from a Compose-lowered value
     * composable: that pass's transform gate tests `origin == DEFINED` + a `Composer` parameter + a
     * non-Unit return, and never the `@Composable` annotation. It would therefore take the value-prologue
     * adapter, which wraps the body in its own `startReplaceGroup(funKey)`, so the `MutableState` would land
     * in that child group instead of the subject's own slot run, the "extra" body would write zero own
     * slots, and it would degenerate into a clean prefix of the baseline, which `ownSlotsAlignWith` accepts
     * by design (lambda memoization makes an interpreted body a strict prefix of the compiled one). The
     * measurement this fixture exists for would then silently read as "no divergence".
     *
     * A lambda is a subject of no HotSwan pass: its `IrSimpleFunction` has
     * `origin == LOCAL_FUNCTION_FOR_LAMBDA`, which every injector filters out first. So this shape measures
     * what the fixture means to measure regardless of what the adapter admits. Call sites read
     * `rememberIntStateSlot(c)`, which resolves to `invoke`.
     */
    @Suppress("UNCHECKED_CAST")
    private val rememberIntStateSlot: (Composer) -> MutableState<Int> = { c ->
        val existing = c.rememberedValue()
        if (existing === Composer.Empty) {
            mutableStateOf(0).also { c.updateRememberedValue(it) }
        } else {
            existing as MutableState<Int>
        }
    }

    // ── 1: the native writer ────────────────────────────────────────────────────────────────────────────

    /**
     * Without the gate, the `settle` marked below would propagate a `ClassCastException` out of the
     * recomposer; on a device, the SIGABRT the gate exists to prevent.
     *
     * The bash is what makes it survivable. Once the group is disposed and re-inserted, its slot run is
     * empty, so nothing reads a foreign value, and which body composes into that empty run is a free
     * choice. Reverting spends the bash on the compiled body and throws the edit away; keeping spends the
     * same bash on the new body and the edit lands. Same bash, same in-body state loss.
     *
     * So this asserts that the gate's safety action must not kill the process, through keep-and-bash. The
     * retyping body is a valid body whose shape moved; `"RETYPED"` is what it renders.
     */
    @Test
    fun aNativeBodyThatRetypesAnOccupiedSlotIsKeptWithItsGroupBashed() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        assertEquals("A 0", probe.sink.text, "compiled baseline renders (and records the gate's handle)")

        assertTrue(
            HotSwanBlocks.installNative(ISO_A_KEY, retypingNativeBlock()),
            "a compiled body is never validated, so the retype is admitted — the gate is the only check",
        )
        probe.settle(this) // without the bash this would kill the process

        assertEquals(
            "RETYPED",
            probe.sink.text,
            "the shape MOVED and Compose caught nothing, so the reload is KEPT — the re-inserted group " +
                "composes the NEW body, which is the edit landing",
        )
        val health = IosReloadHealthRecorder.snapshot()
        assertEquals(0L, health.revertedCount, "nothing was reverted, so nothing is on the revert ledger")
        assertEquals(0L, health.containedCount, "…and nothing threw, so nothing was contained either")
    }

    // ── 2: the interpreted writer reaches the identical shape ───────────────────────────────────────────

    /**
     * The same shape through `install`, i.e. through every admission check the interpreted path has:
     * `validateOpStream` passes this stream, the lambda id is registered, and the retype is still not
     * visible until the body has run. That is why the handling belongs to the revert and not to either writer.
     */
    @Test
    fun anInterpretedKeyedRememberThatRetypesAnOccupiedSlotIsKeptTheSameWay() =
        runComposition {
            var factoryRuns = 0
            HotSwanLambdaRegistry.register(keyedFactoryId) { _ -> { factoryRuns++ } }
            val probe = GateProbe()
            probe.compose(this)
            assertEquals("A 0", probe.sink.text, "compiled baseline renders")

            assertTrue(
                HotSwanBlocks.install(ISO_A_KEY, keyedRememberStream(), valueParamCount = 1),
                "the keyed-remember stream passes validation — nothing before render can see the retype",
            )
            probe.settle(this) // the same hazard, reached from the interpreted writer

            assertTrue(factoryRuns > 0, "the interpreted body really ran (and really rewrote the slot)")
            assertEquals(
                0L,
                IosReloadHealthRecorder.snapshot().revertedCount,
                "the interpreted writer reaches the identical shape, so it must reach the identical " +
                    "verdict — keep-and-bash, not revert",
            )
            assertEquals(
                0L,
                IosReloadHealthRecorder.snapshot().containedCount,
                "…and it got there without throwing, which is what makes keeping defensible",
            )
        }

    // ── 3: what the revert costs, and what it must not cost ─────────────────────────────────────────────

    /**
     * The price is bounded: the reverted composable's own in-body state is gone (it was overwritten by the
     * rejected body), while state in the caller is untouched. Without the second half, resetting the whole
     * composition would look just as green as a correct revert.
     */
    @Test
    fun callerStateSurvivesAShapeMovedKeep() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        Snapshot.withMutableSnapshot { probe.sink.counter!!.value = 5 }
        probe.settle(this)
        assertEquals("A 5", probe.sink.text, "the composable's own state is live before the push")
        val stateBefore = probe.sink.counter
        val callerStateBefore = probe.callerState
        Snapshot.withMutableSnapshot { probe.callerState!!.value = 3 }
        probe.settle(this)
        assertEquals("caller=3", probe.callerSink.text)

        // `keptShapeNativeBlock`, not `retypingNativeBlock`: it keeps a `remember` of its own, so "the
        // group was bashed" is observable. `retypingNativeBlock` writes "RETYPED" whether or not anything
        // was disposed, which would make the assertion below true for the wrong reason.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, keptShapeNativeBlock("kept")))
        probe.settle(this)

        assertEquals(
            "kept 0",
            probe.sink.text,
            "the kept body's own `remember` is fresh — but only because it is a DIFFERENT remember at a " +
                "slot the compiled body did not own, not because anything was thrown away",
        )
        assertNotSame(
            stateBefore,
            probe.sink.counter,
            "…so the sink now points at the new body's state, not the compiled body's",
        )
        assertSame(
            callerStateBefore,
            probe.callerState,
            "the CALLER's remember must be the SAME instance — the bash discards ONE composable's group",
        )
        assertEquals("caller=3", probe.callerSink.text, "…and its value survived")
    }

    /**
     * The control that keeps the fix minimal. A reload whose own-slot run is longer than the baseline's but
     * identical everywhere the baseline reads is still rejected, and its revert must still be
     * state-preserving. This is the shape `InstallGateTest.misalignedReloadRevertedByGate` asserts a
     * preserved counter for, so discarding state unconditionally fails here rather than silently turning
     * every gate revert into state loss.
     */
    @Test
    fun aTailOnlyDivergenceStillRevertsAndStillKeepsTheBaselinesState() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        Snapshot.withMutableSnapshot { probe.sink.counter!!.value = 6 }
        probe.settle(this)
        assertEquals("A 6", probe.sink.text)
        val stateBefore = probe.sink.counter

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, tailExtraNativeBlock()))
        probe.settle(this)

        assertEquals(1L, IosReloadHealthRecorder.snapshot().revertedCount, "the tail-extra body is rejected")
        assertEquals(
            "A 6",
            probe.sink.text,
            "a divergence PAST the baseline's extent displaces nothing it reads, so the revert must stay " +
                "state-preserving — the fix must be driven by the evidence, not applied to every revert",
        )
        assertSame(stateBefore, probe.sink.counter, "…the very same MutableState instance")
    }

    // ── 3b: the two things that keep "keep" narrow ──────────────────────────────────────────────────────

    /**
     * A displacing body that is actually broken is still not left on screen. The shape divergence is
     * identical to the kept case, and the only difference is that this body throws. The runtime
     * containment catches it and reverts, so the gate never gets to keep it.
     *
     * Read off the health ledger and the sink rather than off an exception escaping `settle`: once
     * anything in this process has bashed a group, `invalidateGroupsWithKey` has armed Compose's global
     * hot-reload flag, and from then on the recomposer captures composition throws instead of propagating
     * them (`HotSwanBlocks.discardComposedGroupState`'s KDoc). A test that waited for a throw would be
     * order-dependent on which test ran first.
     */
    @Test
    fun aDisplacingBodyThatThrowsIsStillContainedAndNotKept() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        assertEquals("A 0", probe.sink.text, "compiled baseline renders")

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, retypingThenThrowingNativeBlock()))
        probe.settle(this)

        assertEquals(
            1L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "a body that throws is CONTAINED — the keep decision never sees it",
        )
        assertEquals(
            "A 0",
            probe.sink.text,
            "…and the compiled baseline is what is on screen, which is the whole point of the boundary",
        )
    }

    /**
     * A revert that lands on a kept key must not put the compiled body over the kept body's slot run.
     * After a keep the live group's own slots are the new body's, and restoring the compiled body over them
     * is the in-place-overwrite hazard `displacesBaselineSlots` names, with no containment boundary under
     * the compiled baseline to catch the cast (a process abort).
     *
     * This reaches `revertToBaseline` through `containInterpretedFailure`, which asks for
     * `discardComposedState = true` on its own, so the `restorableKeys` term never decides here; this test
     * guards the containment half. The term itself is guarded by
     * [aSiblingRevertOfAKeptKeyDisposesTheGroupEvenThoughItAsksNotTo] and
     * [anUNGATEDInstallIsNeverAssumedRestorable], and the delta leg's loop that reaches it is guarded by
     * `HotSwanDeltaDeliveryTest.aMixedDeltaPutsBackTheSIBLINGSOfTheBlockTheGateDropped`.
     */
    @Test
    fun aRevertLandingOnAKeptKeyDoesNotPutTheCompiledBodyOverItsRun() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, retypingNativeBlock()))
        probe.settle(this)
        assertEquals("RETYPED", probe.sink.text, "the shape-moved body was kept")

        // Force a revert of that same key by a route that knows nothing about the keep: install a body
        // that throws. The runtime containment catches it and calls `revertToBaseline`.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, throwingNativeBlock()))
        probe.settle(this)

        assertEquals(
            "A 0",
            probe.sink.text,
            "the compiled body is composing again — which is only survivable because the revert bashed " +
                "the group the kept body had reshaped",
        )
    }

    /**
     * The second reload of a kept body must cost nothing. A keep re-anchors the stored baseline to the
     * shape that is now live. Otherwise the baseline would stay the compiled shape while the group holds the
     * kept body's, `install`'s store-once capture could never re-open (its guard is `blocks[key] == null`,
     * and a keep is the case where the block stays), and every later reload of this composable would
     * re-measure `displaces = true` and bash again, resetting its state on every save.
     *
     * Observed through a `remember` the body keeps in its adapter's child group: a bash disposes that group
     * and the value is a new instance; an aligned accept leaves it alone.
     */
    @Test
    fun aSecondReloadOfAKeptBodyIsAlignedAndCostsNoBash() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, keptShapeNativeBlock("first")))
        probe.settle(this)
        assertEquals("first 0", probe.sink.text, "the shape moved and the body was kept")
        val stateAfterKeep = assertNotNull(probe.sink.counter, "the kept body remembered something")
        Snapshot.withMutableSnapshot { stateAfterKeep.value = 7 }
        probe.settle(this)
        assertEquals("first 7", probe.sink.text)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, keptShapeNativeBlock("second")))
        probe.settle(this)

        assertEquals("second 7", probe.sink.text, "the second body is live…")
        assertSame(
            stateAfterKeep,
            probe.sink.counter,
            "…and its state was NOT re-initialised: the second install has the SAME own-slot shape as the " +
                "first, so with the baseline re-anchored it is a plain aligned accept and nothing is bashed",
        )
        assertEquals(0L, IosReloadHealthRecorder.snapshot().revertedCount, "and nothing reverted")
    }

    /**
     * The `shapeMovedKeys` force-upgrade, exercised by the one caller that asks for `false`.
     *
     * `HotSwanBlocks.revertSiblingOfRevertedDelta` is the delta leg's all-or-nothing rule: when one block of
     * a delta is dropped, every block that survived is put back too. It asks for
     * `discardComposedState = false` on purpose: an untouched sibling's slots are as the compiled body left
     * them, so throwing its state away would be gratuitous.
     *
     * That reasoning fails when the sibling is a kept, shape-moved body: its group holds a run the compiled
     * body did not write, and restoring the compiled body over it hands `remember`'s unchecked cast a
     * foreign value with no containment boundary under it (a process abort on Kotlin/Native). So
     * `revertToBaseline` overrides the `false` for any key in `shapeMovedKeys`. Deleting the
     * `|| key in shapeMovedKeys.load()` term takes the whole test binary down rather than failing an
     * assertion.
     *
     * (`aRevertLandingOnAKeptKeyDoesNotPutTheCompiledBodyOverItsRun` reaches the same protection through the
     * containment path, which asks for `true` on its own, so it guards the containment path, not this term.)
     */
    @Test
    fun aSiblingRevertOfAKeptKeyDisposesTheGroupEvenThoughItAsksNotTo() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, retypingNativeBlock()))
        probe.settle(this)
        assertEquals("RETYPED", probe.sink.text, "arrange: the shape moved and the body was kept")

        // The delta leg's all-or-nothing revert; it asks for `discardComposedState = false`.
        HotSwanBlocks.revertSiblingOfRevertedDelta(ISO_A_KEY)
        probe.settle(this)

        assertEquals(
            "A 0",
            probe.sink.text,
            "the compiled body is composing again, and it survived doing so — which is only true because " +
                "the revert was forced to bash the run the kept body had reshaped",
        )
        Snapshot.withMutableSnapshot { probe.sink.counter!!.value = 3 }
        probe.settle(this)
        assertEquals("A 3", probe.sink.text, "…and the restored composition is alive, not merely not-crashed")
    }

    /**
     * A sibling revert of an ordinary key must still preserve its state: the reason the force-upgrade is
     * keyed on membership rather than applied to every revert. Nothing about this key's slots moved, so
     * putting the compiled body back is a complete restoration and there is nothing to bash.
     */
    @Test
    fun aSiblingRevertOfAnUntouchedKeyStillPreservesItsState() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        Snapshot.withMutableSnapshot { probe.sink.counter!!.value = 8 }
        probe.settle(this)
        val stateBefore = probe.sink.counter

        HotSwanBlocks.revertSiblingOfRevertedDelta(ISO_A_KEY)
        probe.settle(this)

        assertEquals("A 8", probe.sink.text, "the value survived the sibling revert")
        assertSame(stateBefore, probe.sink.counter, "…in the very same MutableState instance — no bash")
    }

    /**
     * An ungated install is never compared to anything (the gate exits at `no-pending-mark` before it reads
     * a shape), yet the body still writes the group's own slots. Recording only the keys the gate kept would
     * leave this one unmarked, and a later sibling revert would restore the compiled body over a retyped
     * slot with no containment boundary under it: a process abort on Kotlin/Native, reached without the gate
     * ever having a say.
     *
     * So the bookkeeping records only what the gate proved restorable and treats everything else as unsafe;
     * an ungated install proves nothing and so never earns the proof.
     *
     * The same argument covers `no-baseline-shape`, `no-composition-handle` and `inconclusive-root-count`,
     * the other exits that accept without comparing. `inconclusive-root-count` is reachable in a real app:
     * one row of `LazyColumn` scroll between the install and the settle changes how many instances are live.
     */
    @Test
    fun anUNGATEDInstallIsNeverAssumedRestorable() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)

        // gated = false: nothing is compared, so nothing can be proven.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, retypingNativeBlock(), gated = false))
        probe.settle(this)
        assertEquals("RETYPED", probe.sink.text, "arrange: the ungated body is live and retyped the slot")

        HotSwanBlocks.revertSiblingOfRevertedDelta(ISO_A_KEY)
        probe.settle(this)

        assertEquals(
            "A 0",
            probe.sink.text,
            "the compiled body is composing again AND survived doing so — only true because an unproven " +
                "key is disposed rather than swapped back",
        )
        Snapshot.withMutableSnapshot { probe.sink.counter!!.value = 2 }
        probe.settle(this)
        assertEquals("A 2", probe.sink.text, "…and the restored composition is alive")
    }

    // ── 3c: the bash is the exception, not the rule ─────────────────────────────────────────────────────

    private fun shapeOf(vararg types: String?): CompositionShape =
        CompositionShape(listOf(GroupShape(1, types.size, types.toList(), types.size, emptyList())))

    /**
     * The predicate that decides whether a keep needs a bash, independent of any fixture's incidental
     * shape. A slot the reloaded body wrote is safe: Compose already forgot what was there. A slot at or
     * after the divergence whose type matches may never have been written at all, and the body's `remember`
     * would then silently be holding the old body's value.
     */
    @Test
    fun onlyAReConvergingSlotCanHaveBeenAdopted() {
        val baseline = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState", "Sink")
        assertTrue(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "String").writesEverySlotItDiverges(baseline),
            "diverges at 2 and the overlap ends there — the one diverged slot was written, nothing to adopt",
        )
        assertTrue(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "String", "Int")
                .writesEverySlotItDiverges(baseline),
            "diverges at 2 and stays different through the overlap — every risk-band slot was written",
        )
        assertFalse(
            shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "String", "Sink")
                .writesEverySlotItDiverges(baseline),
            "RE-CONVERGES at 3: that slot may never have been written, so the new body may have ADOPTED it",
        )
        assertTrue(
            baseline.writesEverySlotItDiverges(baseline),
            "a shape that never diverges has no risk band at all",
        )
        assertFalse(
            CompositionShape(emptyList()).writesEverySlotItDiverges(baseline),
            "a root-count mismatch is inconclusive, and safety is never claimed on inconclusive evidence",
        )
    }

    /**
     * A keep whose divergence band was fully written runs the body once. The settling composition already
     * put the edit on screen, Compose already forgot every displaced value and trimmed the tail, so there is
     * nothing left for a bash to fix, and a bash would cost this composable's state and its subtree's for
     * nothing.
     *
     * Mutation check: force `needsBash = true` in `keepShapeMovedBody` and the count becomes 2.
     */
    @Test
    fun aKeepThatCannotHaveAdoptedAnythingDoesNotRecomposeAgain() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        val runs = intArrayOf(0)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, countingRetypingNativeBlock(runs)))
        probe.settle(this)

        assertEquals("RETYPED", probe.sink.text, "arrange: the shape moved and the body was kept")
        assertEquals(0L, IosReloadHealthRecorder.snapshot().revertedCount, "…as a keep, not a revert")
        assertEquals(
            1,
            runs[0],
            "the kept body ran exactly ONCE — the settling composition. A bash would dispose the group, " +
                "re-insert it and the generation bump would compose the body a second time",
        )
    }

    // ── The keep-with-bash case, on a real composition ──────────────────────────────────────────────────

    /**
     * A keep whose slots re-converge, through a live composition. The bash arm needs a slot after the
     * divergence, so [BashProbe] keeps two `remember`s; the re-converging shape
     * `[…, MutableState, Sink]` → `[…, String, Sink]`, pinned as `needsBash` by
     * [onlyAReConvergingSlotCanHaveBeenAdopted] against a hand-built shape, is reachable here.
     *
     * The assertion is the ledger, not just the screen: the channel must report the loss, so the host does
     * not print a plain success over a save that reset the user's state.
     */
    @Test
    fun aKeepWhoseSlotsReConvergeBashesTheGroupAndSaysSoOnTheLedger() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        setContent {
            HotSwanBlocks.recordCompositionData(BASH_PROBE_KEY, currentComposer.compositionData)
            BashProbe(sink)
        }
        advance()
        advance()
        assertEquals("probe 0", sink.text, "arrange: the compiled body composed and holds both own slots")

        // A body that retypes the first remembered slot and leaves a `Sink` in the second: the shape moves at
        // slot 1 and re-converges at slot 2, which is the only shape that can have adopted a value.
        val reConvergingBlock: (Any?, Composer, Int) -> Any? = { p1, c, _ ->
            c.rememberedValue()
            c.updateRememberedValue("retyped-by-the-reload")
            c.rememberedValue()
            c.updateRememberedValue(Sink())
            (p1 as Sink).text = "BASHED"
        }
        assertTrue(HotSwanBlocks.installNative(BASH_PROBE_KEY, reConvergingBlock))
        advance()
        advance()

        val ledger = IosReloadHealthRecorder.snapshot()
        assertEquals(0L, ledger.revertedCount, "this is a KEEP — the edit lands, it is not discarded")
        assertEquals(
            1L,
            ledger.stateResetCount,
            "the bash arm fired and the HOST can see it. It resets the composable's own `remember`s and " +
                "every `remember` in what it composes; without this count only the device log would say so " +
                "while the terminal printed a plain success",
        )
        assertTrue(
            ledger.lastStateResetKey?.contains("funKey=$BASH_PROBE_KEY") == true,
            "and it names WHICH composable paid: ${ledger.lastStateResetKey}",
        )
    }

    // ── 4: the evidence the revert keys off, read off the real slot table ───────────────────────────────

    /**
     * A retype lands inside the baseline's extent. Measured with the gate disarmed (`gated = false`) so the
     * shape can be read without the revert running first, and so the composable's compiled body never
     * re-enters the corrupted group inside this test.
     */
    @Test
    fun aRetypeDisplacesASlotTheCompiledBaselineReads() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        val baseline = SlotKeyDiffer.captureForKey(probe.handle!!, ISO_A_KEY)
        assertTrue(baseline.roots.isNotEmpty(), "the composable's own group is findable by its funKey")

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, retypingNativeBlock(), gated = false))
        probe.settle(this)
        val retyped = SlotKeyDiffer.captureForKey(probe.handle!!, ISO_A_KEY)
        println("GATE-REVERT baseline:\n${baseline.render()}GATE-REVERT retyped:\n${retyped.render()}")

        assertNotEquals(
            baseline.ownSlotSignature(),
            retyped.ownSlotSignature(),
            "the retype really changed the group's own-slot types",
        )
        assertFalse(retyped.ownSlotsAlignWith(baseline), "…so the gate rejects it")
        assertTrue(
            retyped.displacesBaselineSlots(baseline),
            "a retype displaces a slot the baseline READS: ${retyped.renderOwnSlotDiff(baseline)}",
        )
    }

    /** A tail extra lands past the baseline's extent: rejected, but nothing the baseline reads moved. */
    @Test
    fun aTailExtraDivergesWithoutDisplacingAnythingTheBaselineReads() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val probe = GateProbe()
        probe.compose(this)
        val baseline = SlotKeyDiffer.captureForKey(probe.handle!!, ISO_A_KEY)

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, tailExtraNativeBlock(), gated = false))
        probe.settle(this)
        val tailExtra = SlotKeyDiffer.captureForKey(probe.handle!!, ISO_A_KEY)
        println("GATE-REVERT tail-extra:\n${tailExtra.render()}")

        assertFalse(
            tailExtra.ownSlotsAlignWith(baseline),
            "the tail-extra body is still a REJECTION: ${tailExtra.renderOwnSlotDiff(baseline)}",
        )
        assertFalse(
            tailExtra.displacesBaselineSlots(baseline),
            "…but it displaces NOTHING the baseline reads: ${tailExtra.renderOwnSlotDiff(baseline)}",
        )
    }

    // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────

    /**
     * One [IsoA] under a caller that owns its own `remember`, plus the composition handle the gate reads.
     * The `nudge` state lets a test force a settle that is not itself a state change to [IsoA]: the gate's
     * verdict is self-driving off `recordComposition`, and a nudge at the root makes the reload's own
     * recomposition happen at a point the test controls.
     */
    private class GateProbe {
        val sink = Sink()
        val callerSink = Sink()
        var callerState: MutableState<Int>? = null
        var handle: CompositionData? = null
        private val nudge = mutableStateOf(0)

        suspend fun compose(scope: CompositionScope) {
            scope.setContent {
                handle = currentComposer.compositionData
                HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
                nudge.value
                val outer = remember { mutableStateOf(0) } // caller-level state, outside the reloaded body
                callerState = outer
                callerSink.text = "caller=${outer.value}"
                IsoA(sink)
            }
            settle(scope)
        }

        /** Settle, then settle again: a revert schedules its own recompose, which must also complete. */
        suspend fun settle(scope: CompositionScope) {
            scope.advance()
            scope.advance()
        }
    }
}
