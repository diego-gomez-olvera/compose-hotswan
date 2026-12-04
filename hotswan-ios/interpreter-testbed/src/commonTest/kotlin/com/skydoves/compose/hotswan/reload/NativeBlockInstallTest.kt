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
import androidx.compose.runtime.ComposeCompilerApi
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.cache
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `HotSwanBlocks.installNative`: the second writer into the block registry.
 *
 * A `@Composable` whose body the op-stream producer refuses can still be reloaded, because
 * `HotSwanBlocks.blocks` is `Map<Int, Any>` and `blockFor` returns `Any`: a compiled body shipped in a
 * reload delta image is just another value in that map. What each test pins:
 *
 *  1. [theNativePathIsOffUnlessTheFlagIsSet]: it ships off, so an app keeps the default behaviour unless
 *     it opts in.
 *  2. [aNativelyCompiledBodyRendersThroughTheSameRegistryWithCallerStatePreserved]: the mechanism, plus
 *     the state claim: state outside the reloaded body survives.
 *  3. [aSecondPushAtTheSameKeyIsVisibleAfterOneSettle] and
 *     [theInvalidationNudgeForcesARecomposeOfExactlyThatFunKeyWithNothingElseChanging]: no silent-stale
 *     second push. The second isolates the nudge itself: no install, no state change, one funKey.
 *  4. [aThrowingNativeBodyIsContainedAndTheKeyRevertsToItsCompiledBaseline]: a pushed block has no
 *     `runContained` boundary of its own, so without a wrapper its throw kills the process (SIGABRT).
 *  5. [aNativeBodyAboveTheComposableLambdaCeilingIsRefused]: the one shape check that does apply.
 *  6. [theSlotShapeGateStillJudgesANativeBody]: the gate still applies: a compiled body can write a
 *     divergent own-slot sequence just as an interpreted one can, and must be reverted for it.
 */
class NativeBlockInstallTest {

    private var flagBefore: Boolean = false

    @BeforeTest
    fun setUp() {
        flagBefore = HotSwanNativeBlocks.enabled
        HotSwanBlocks.clear()
        IosReloadCrashBackstop.resetForTest() // also resets the shared IosReloadHealthRecorder ledger
        IosReloadRejectionRecorder.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        HotSwanNativeBlocks.enabled = flagBefore
        HotSwanBlocks.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
    }

    // ── The natively compiled bodies under test ─────────────────────────────────────────────────────────
    //
    // Each is an ordinary Kotlin `(Any?, Composer, Int) -> Any?`, the exact shape
    // `ComposableLambdaImpl.invoke` casts `_block` to for a one-value-param composable, and the exact shape
    // a reload delta hands over. Nothing here is an `OpStream`, and nothing references anything by id.

    /** Writes the sink and consumes no slot: a clean prefix of any baseline, so the gate accepts it. */
    private fun nativeTextBlock(text: String): (Any?, Composer, Int) -> Any? = { p1, _, _ ->
        (p1 as Sink).text = text
    }

    /** Throws at render; validation-blind by construction, since a compiled body is never validated. */
    private fun throwingNativeBlock(): (Any?, Composer, Int) -> Any? = { _, _, _ ->
        throw IllegalStateException("native boom")
    }

    /**
     * `remember`s twice where the compiled baseline remembers once: the compiled-body analogue of
     * `InstallGateTest.misalignedExtraStateStream`. The extra slot lands at the tail of the group's own-slot
     * run, so the shape diverges (and the gate must revert) while the revert itself stays safe: the baseline
     * still finds a `MutableState` at the index it reads.
     *
     * A body that instead retypes an occupied slot (for example a `String` where the baseline holds the
     * `MutableState`) is detected by the gate just the same, and its revert must not let the restored
     * compiled body read the retyped slot; that half is pinned in `GateRevertSlotRestoreTest`. This body
     * is the tail-extra half: it must still be reverted, and its revert must still preserve the baseline's
     * state, because nothing the baseline reads moved.
     */
    private fun slotDivergentNativeBlock(): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        val counter = rememberIntStateSlot(c) // slot 1: the one the compiled baseline also owns
        rememberIntStateSlot(c) // slot 2: the extra slot the compiled source does not have
        (p1 as Sink).text = "divergent ${counter.value}"
    }

    /**
     * The self-memo shape: a value memoised on the composable's own parameter, as the adapter emits it.
     *
     * `ReloadableAdapterInjector.honestChangedFor` rewrites a memo predicate
     * `((<mask> and M) == differentBits(i))` into Compose's own `$composer.changed(p_i)` call, harvested out
     * of the `$dirty` prologue the splice drops, and leaves the memoised body inside `Composer.cache`'s
     * `block`. This is that pair, hand-written against the composer so the mechanism is exercised rather
     * than described: the same two own slots (the `changed` probe, then the `cache` value) in the same
     * order, with [marker] standing in for the body the developer edited.
     *
     * [marker] appears twice on purpose, once outside the memo and once inside it, so one assertion can
     * tell "the new body did not run" apart from "the new body ran and its memo did not re-initialise".
     */
    private fun selfMemoNativeBlock(marker: String): (Any?, Composer, Int) -> Any? = { p1, c, _ ->
        val memoised: () -> String = c.cache(c.changed(p1)) { { "$marker-memo" } }
        (p1 as Sink).text = "plain=$marker memo=${memoised()}"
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

    // ── 1: the flag ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * Ships off. With the flag clear, `installNative` refuses, the baseline stays on screen, and the
     * refusal is reported on the same two channels an op-stream rejection uses (the device console and the
     * reply recorder), so a user who pushes a native body into a build that has not enabled the path is
     * told why instead of watching a green build do nothing.
     */
    @Test
    fun theNativePathIsOffUnlessTheFlagIsSet() = runComposition {
        HotSwanNativeBlocks.enabled = false
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()
        assertEquals("A 0", sink.text, "compiled baseline renders")

        assertFalse(
            HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("NATIVE")),
            "with the flag off the native install must be REFUSED",
        )
        advance()
        assertEquals("A 0", sink.text, "the compiled baseline is still on screen after the refusal")
        val reason = IosReloadRejectionRecorder.consume(ISO_A_KEY)
        assertTrue(
            reason?.contains(HOTSWAN_NATIVE_BLOCKS_ENV) == true,
            "the refusal must name the environment variable that enables the path: $reason",
        )
    }

    // ── 2: the mechanism and the state claim ────────────────────────────────────────────────────────────

    /**
     * A compiled body the producer never saw renders through the registry, and a `remember` in the caller,
     * outside the reloaded body, keeps its value across the push (bumped to 3 before the push, it still
     * reads 3 right after), checked against a real `Recomposer`.
     */
    @Test
    fun aNativelyCompiledBodyRendersThroughTheSameRegistryWithCallerStatePreserved() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        val callerSink = Sink() // a channel IsoA never touches, so it reports the caller and nothing else
        var callerState: MutableState<Int>? = null
        setContent {
            val outer = remember { mutableStateOf(0) } // caller-level state, outside the reloaded body
            callerState = outer
            callerSink.text = "outer=${outer.value}"
            IsoA(sink)
        }
        advance()
        assertEquals("A 0", sink.text, "compiled baseline renders")
        Snapshot.withMutableSnapshot { callerState!!.value = 3 }
        advance()
        assertEquals("outer=3", callerSink.text, "the caller's state is live before the push")
        val stateBefore = callerState

        assertTrue(
            HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("NATIVE v1")),
            "the native install must be accepted with the flag on",
        )
        advance()

        assertEquals("NATIVE v1", sink.text, "the natively-compiled body took over the composable")
        assertSame(
            stateBefore,
            callerState,
            "the caller's `remember` must be the SAME MutableState instance — state OUTSIDE the reloaded " +
                "body is preserved across a native push",
        )
        assertEquals("outer=3", callerSink.text, "…and its value survived")
    }

    // ── 3: the invalidation nudge ───────────────────────────────────────────────────────────────────────

    /**
     * A same-key second push must be on screen after one settle, with nothing else in the composition
     * changing.
     */
    @Test
    fun aSecondPushAtTheSameKeyIsVisibleAfterOneSettle() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("v1")))
        advance()
        assertEquals("v1", sink.text)

        // No state change of any kind between the two pushes; only the block instance differs.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("v2")))
        advance()
        assertEquals(
            "v2",
            sink.text,
            "a same-key native push must be visible after ONE settle — the silent-stale symptom is a " +
                "push that only appears at the next state change",
        )
    }

    /**
     * The nudge in isolation. No install, no block, no generation bump, no state write: just
     * `invalidateGroupsWithKey(funKey)` on a live composition. `IsoB`'s baseline body bumps
     * `sink.recomposeCount` every time it runs, so a rise shows the nudge alone forced a recomposition of
     * that composable, and `IsoA`'s count staying put shows the nudge is targeted, which matters because
     * `invalidateGroupsWithKey` walks every running recomposer's compositions.
     *
     * The per-key generation bump only works for a composable that gets as far as re-reading `blockFor`;
     * this covers the case where Compose elects to skip it.
     */
    @Test
    fun theInvalidationNudgeForcesARecomposeOfExactlyThatFunKeyWithNothingElseChanging() = runComposition {
        val sinkA = Sink()
        val sinkB = Sink()
        setContent {
            IsoA(sinkA)
            IsoB(sinkB)
        }
        advance()
        val aBefore = sinkA.recomposeCount
        val bBefore = sinkB.recomposeCount
        assertTrue(aBefore > 0 && bBefore > 0, "both baselines composed")

        HotSwanNativeBlocks.nudgeRecomposition(ISO_B_KEY)
        advance()

        assertTrue(
            sinkB.recomposeCount > bBefore,
            "the nudge alone must force IsoB to recompose — nothing else changed (recomposeCount " +
                "$bBefore -> ${sinkB.recomposeCount})",
        )
        assertEquals(
            aBefore,
            sinkA.recomposeCount,
            "…and it must be SCOPED to that funKey: IsoA must not recompose",
        )
    }

    // ── 4: crash containment ────────────────────────────────────────────────────────────────────────────

    /**
     * A throwing native body is contained. An interpreted block runs inside `runContained`; a raw pushed
     * `FunctionN` has no boundary, and its throw would unwind the recomposition. With the wrapper the key
     * reverts to its compiled baseline, the sibling keeps its own installed body, the recomposer survives,
     * and the health ledger records the containment on the same channel the interpreted path uses.
     *
     * Without `HotSwanNativeBlocks.containedNativeBlock` this test does not merely fail: the `advance()`
     * below propagates `IllegalStateException` out of the composition.
     */
    @Test
    fun aThrowingNativeBodyIsContainedAndTheKeyRevertsToItsCompiledBaseline() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sinkA = Sink()
        val sinkB = Sink()
        setContent {
            IsoA(sinkA)
            IsoB(sinkB)
        }
        advance()
        assertEquals("A 0", sinkA.text)
        assertEquals("B 0", sinkB.text)

        assertTrue(HotSwanBlocks.installNative(ISO_B_KEY, nativeTextBlock("B-NATIVE")), "sibling installs")
        advance()
        assertEquals("B-NATIVE", sinkB.text, "the sibling's native body is live before the throw")

        assertTrue(
            HotSwanBlocks.installNative(ISO_A_KEY, throwingNativeBlock()),
            "the throwing body installs — a compiled body is never validated, so the throw is a pure " +
                "RUNTIME fact, which is exactly the class the boundary exists for",
        )
        advance()

        assertEquals("A 0", sinkA.text, "the thrown-in key reverted to its COMPILED baseline")
        assertEquals("B-NATIVE", sinkB.text, "the sibling is unaffected — containment is per-key")

        val snapshot = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, snapshot.containedCount, "exactly one containment is recorded")
        val ledgerKey = assertNotNull(snapshot.lastContainedKey, "the containment carries its key")
        assertTrue(ledgerKey.contains("funKey=$ISO_A_KEY"), "ledger names the contained composable: $ledgerKey")
        assertTrue(ledgerKey.contains("IllegalStateException"), "ledger names the throwable class: $ledgerKey")
        assertTrue(ledgerKey.contains("native boom"), "ledger carries the throwable message: $ledgerKey")

        // ...and the composable is back to a normal life: its baseline recomposes on a state change.
        Snapshot.withMutableSnapshot { sinkA.counter!!.value = 4 }
        advance()
        assertEquals("A 4", sinkA.text, "the baseline recomposes normally after containment")
    }

    // ── 5: the one shape check that does apply ──────────────────────────────────────────────────────────

    /** Above the `ComposableLambda.invoke` ceiling there is no overload to present, so the install is refused. */
    @Test
    fun aNativeBodyAboveTheComposableLambdaCeilingIsRefused() {
        HotSwanNativeBlocks.enabled = true
        assertFalse(
            HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("x"), valueParamCount = 19),
            "19 value params is past the native ComposableLambda ceiling — refuse, keep the baseline",
        )
        val reason = IosReloadRejectionRecorder.consume(ISO_A_KEY)
        assertTrue(
            reason?.contains("stops at 18") == true,
            "the refusal must name the ceiling: $reason",
        )
    }

    // ── 5b: what a delta may watch ──────────────────────────────────────────────────────────────────────

    /**
     * Which keys a delta touched cannot be computed as `installedKeys() after − before`, i.e. only the keys
     * it added. That set is empty for every save after the first (a delta ships only for declarations the
     * save moved, so the second save on a screen re-installs bodies for keys that are already installed),
     * and an empty set disarms the container's revert watch: a re-installed body that threw, was contained
     * and reverted would never be reported, because nothing was being watched.
     *
     * The identity diff used instead rests on the property asserted here: a re-install at a live key
     * produces a different block object, because `containedNativeBlock` allocates a wrapper that captures
     * the key and the body and can therefore never be a shared singleton. `blockFor` is the public window
     * onto the registry the dispatcher itself reads, so this is the same object the container's diff
     * compares.
     */
    @Test
    fun reinstallingOverALiveKeyReplacesTheBlockObjectEvenThoughItAddsNoKey() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val baseline = Any()
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("v1")))
        advance()
        val first = HotSwanBlocks.blockFor(ISO_A_KEY, baseline)
        assertTrue(HotSwanBlocks.isInstalled(ISO_A_KEY), "the key is live before the second push")

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("v2")))
        advance()
        val second = HotSwanBlocks.blockFor(ISO_A_KEY, baseline)

        // The key set did not move (which is why a key-set difference under-reports) while the block
        // behind it did.
        assertTrue(HotSwanBlocks.isInstalled(ISO_A_KEY), "no key was added by the second push")
        assertNotSame(
            first,
            second,
            "a re-install must replace the block OBJECT, or an identity diff cannot see the save that " +
                "re-installs over a key it installed last time — which is every save after the first",
        )
        assertEquals("v2", sink.text, "and the second body is the one on screen")
    }

    // ── 6: the gate still applies ───────────────────────────────────────────────────────────────────────

    /**
     * A compiled body can write a divergent own-slot sequence into its group exactly as an interpreted one
     * can (nothing about being linked prevents it), so the post-settle `SlotKeyDiffer` gate stays armed for
     * the native path and must revert this body. The revert is also surfaced on the health ledger and
     * latched for the next reply.
     */
    @Test
    fun theSlotShapeGateStillJudgesANativeBody() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
            nudge.value
            IsoA(sink)
        }
        advance()
        assertEquals("A 0", sink.text, "compiled baseline renders (and records the gate's handle)")

        // Control: a native body whose own-slot run is a clean prefix of the baseline's is kept. Without this
        // the revert below could hold for the trivial reason that the gate rejects every native body.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("kept")), "the faithful body installs")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("kept", sink.text, "a slot-faithful native body survives the gate")
        assertEquals(0L, IosReloadHealthRecorder.snapshot().revertedCount, "…with no revert recorded")

        // The same key, a body that writes own slots the compiled source does not have. The gate is
        // self-driving here (the compiler-injected `recordComposition` schedules the verdict as a side
        // effect of the reload's own recomposition), so the revert lands inside this `advance()`.
        assertTrue(
            HotSwanBlocks.installNative(ISO_A_KEY, slotDivergentNativeBlock()),
            "the slot-divergent native body installs — the divergence is only observable once settled",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            "A 0",
            sink.text,
            "the gate must REVERT a native body that writes a different own-slot sequence than the " +
                "compiled one — being compiled is not being slot-faithful",
        )
        val health = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, health.revertedCount, "the revert is on the health ledger")
        assertEquals(0L, health.containedCount, "…as a REVERT, not as a crash containment")
        assertTrue(
            HotSwanBlocks.finishReloadGate(ISO_A_KEY),
            "the pending mark was consumed by the self-driving verdict — a second call finds nothing to do",
        )
    }

    // ── 7: the self-memo limit of the runtime alone ─────────────────────────────────────────────────────

    /**
     * A native install re-runs the group; it does not re-initialise the group's memo slots. Without
     * help from the compiler, an edit inside a memoised lambda is not on screen and the install still
     * reports success. The two assertions separate the two halves of why:
     *
     *  - the plain part shows the installed body's marker: the new body really did run. `installNative` →
     *    `commitBlock` bumps `genFor(key).value`, the composable recomposes, `blockFor` returns the new
     *    block. Nothing here is stale for the ordinary statement.
     *  - the memo part still shows the compiled baseline's value: `Composer.cache` handed back what the
     *    occupied slot already held. The group is the same group (same funKey, so same slots, which is the
     *    property that preserves state across a delta), so `changed(p1)` reads the slot it wrote last pass,
     *    the parameter did not move, the predicate is `false`, and the occupied slot wins.
     *
     * The runtime cannot close this; the finest granularity reachable from outside a composition is one
     * whole group:
     *
     *  - `androidx.compose.runtime.invalidateGroupsWithKey(key)` (used here as
     *    [HotSwanNativeBlocks.nudgeRecomposition]) does not invalidate scopes, it bashes the matched group's
     *    key to `LIVE_EDIT_INVALID_KEY` (`-3`), so the composer cannot match it, inserts a fresh group and
     *    deletes the old one through `removeCurrentGroup`: every slot in the group's range goes,
     *    `RememberObserver`s get `onForgotten`, nodes get `onRelease`. That re-initialises the memo and
     *    destroys every `remember` in the body and its subtree, more state loss than the full reload it
     *    replaces (the full leg saves and restores state; a bashed group does not).
     *  - `Composer.deactivateToEndGroup` clears `cache` slots without removing the group, but it is
     *    whole-group too (a plain `remember` is a `cache` site) and must be a group's first call, which only
     *    the code generator can arrange.
     *  - `SlotWriter`/`SlotTableEditor` are `internal`, and on Kotlin/Native `internal` is module-mangled,
     *    so there is no reflective back door to a single slot.
     *
     * So the fix lives in the producer: `ReloadableAdapterInjector.memoReinitArmFor` ORs a one-shot arm into
     * each `Composer.cache` that memoises a lambda. The arm is `$composer.changed(<hash of the pre-remap
     * body>)`, so it needs no runtime half: a delta built from edited source carries a different salt and
     * re-initialises the memo exactly once, while an unchanged body carries the same salt and leaves it
     * alone. A runtime `memoReinitArmed(funKey)` must not be added: it would have to be armed and disarmed
     * across an install boundary that the salt gets for free.
     *
     * This test exercises the runtime in isolation, where no compiled arm exists, so it pins what the
     * runtime alone can and cannot do, the limit that justifies the producer owning the fix. The armed
     * behaviour is pinned on the real Compose runtime by `RealComposeMemoReinitArmTest`.
     *
     * The gate has nothing to say about this. No `recordCompositionData` handle is recorded here (as in
     * every other install test in this file), so `commitBlock` installs ungated. It would not matter if it
     * did: a frozen memo leaves the own-slot shape identical (same probe, same `cache`, same types), and
     * `SlotKeyDiffer` compares shape, not value.
     */
    @Test
    fun aMemoisedValueInsideTheBodyIsNotReinitialisedByANativeInstall() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        setContent { IsoMemo(sink) }
        advance()
        assertEquals(
            "plain=baseline memo=baseline-memo",
            sink.text,
            "the COMPILED baseline renders, and its memo slot is now occupied by ITS lambda",
        )

        // The edit, shipped as a delta would ship it. Nothing else in the composition changes, and the
        // parameter is the same Sink instance: a save that edits a body does not move the composable's
        // arguments, so `changed(p)` has nothing to report.
        assertTrue(HotSwanBlocks.installNative(ISO_MEMO_KEY, selfMemoNativeBlock("v1")))
        advance()
        assertEquals(
            "plain=v1 memo=baseline-memo",
            sink.text,
            "THE LIMIT: the installed body ran (plain=v1) and its memo did NOT re-initialise " +
                "(memo=baseline-memo, still the COMPILED body's). An edit made inside a memoised lambda is " +
                "invisible while the install reports success — see this test's KDoc for why no " +
                "runtime-side fix has slot granularity",
        )

        // ...and it is not a one-off first-install effect: a second install is frozen the same way, so the
        // developer cannot save their way out of it either.
        assertTrue(HotSwanBlocks.installNative(ISO_MEMO_KEY, selfMemoNativeBlock("v2")))
        advance()
        assertEquals(
            "plain=v2 memo=baseline-memo",
            sink.text,
            "a second install is frozen identically — the slot is occupied and the predicate stays false",
        )

        // The gate stays silent: the frozen body writes the same own-slot sequence (probe, then cache) as the
        // compiled one, and `SlotKeyDiffer` compares shape. Nothing on the device can see this.
        assertEquals(
            0L,
            IosReloadHealthRecorder.snapshot().revertedCount,
            "the post-settle slot gate has nothing to say about a frozen memo — the shape is identical",
        )
    }

    // ── 8: the host's uninstall ─────────────────────────────────────────────────────────────────────────

    /**
     * A revert to the installed build leaves nothing to push, so the host drops the block instead. After one
     * settle the compiled body is back on screen, the key is gone from [HotSwanBlocks.liveKeys], no failure
     * revert is recorded (the host would read one as "an accepted reload was thrown away"), and the reported
     * `discarded` flag tells the truth about the composable's own state.
     */
    @Test
    fun theHostUninstallPutsTheCompiledBodyBackAndRecordsNoRevert() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("A 5", sink.text, "compiled baseline renders its own state")

        // A block that writes IsoA's own slot run exactly. One that reads no slot would lose the counter at
        // install time (Compose drops the trailing slot it never visits), and the uninstall would be blamed.
        val slotFaithful: (Any?, Composer, Int) -> Any? = { p1, c, _ ->
            val counter = rememberIntStateSlot(c)
            (p1 as Sink).counter = counter
            p1.text = "NATIVE ${counter.value}"
        }
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, slotFaithful))
        advance()
        assertEquals("NATIVE 5", sink.text, "PREMISE: the block is on screen and the state survived the install")
        assertTrue(ISO_A_KEY in HotSwanBlocks.liveKeys())
        val revertedBefore = IosReloadHealthRecorder.snapshot().revertedCount

        val discarded = assertNotNull(HotSwanBlocks.uninstall(ISO_A_KEY), "a key with a block reports what happened")
        advance()
        assertEquals(if (discarded) "A 0" else "A 5", sink.text, "the compiled body is back, with the state the reply claims")
        assertFalse(ISO_A_KEY in HotSwanBlocks.liveKeys())
        assertEquals(revertedBefore, IosReloadHealthRecorder.snapshot().revertedCount, "an uninstall is not a failure revert")
        assertNull(HotSwanBlocks.uninstall(ISO_A_KEY), "a key with no block already runs its compiled body")
    }
}

/** funKey for [IsoMemo]. */
val ISO_MEMO_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.IsoMemo", "com.skydoves.compose.hotswan.reload.Sink")

/**
 * A reloadable composable whose body memoises on its own parameter: the fixture
 * [NativeBlockInstallTest.aMemoisedValueInsideTheBodyIsNotReinitialisedByANativeInstall] needs and the one
 * `IsoA` cannot be.
 *
 * `remember(sink) { … }` and a lambda that captures `sink` lower to the same primitive,
 * `Composer.cache($composer.changed(sink)) { … }`, which is the shape
 * `ReloadableAdapterInjector.honestChangedFor` rewrites a parameter-capturing memo into. The explicit
 * `remember(key)` form is used because the Compose compiler emits it unconditionally, so the fixture
 * cannot silently stop memoising if the compiler's stability inference changes; the runtime mechanism
 * under test (an occupied `cache` slot plus a predicate that is `false` because the parameter did not
 * move) is identical either way.
 *
 * It must be a separate composable from [IsoA]: a native block that consumes a `changed` slot plus a
 * `cache` slot over `IsoA`'s single `remember` slot is slot-divergent, and the post-settle gate correctly
 * reverts it (`divergingSlot=2 displacesBaseline=true`,
 * `baseline=RecomposeScopeImpl,ComposableLambdaImpl,SnapshotMutableStateImpl`). That revert would mask the
 * freeze behind an unrelated refusal.
 */
@Reloadable
@Composable
fun IsoMemo(sink: Sink) {
    sink.recomposeCount++
    val memoised: () -> String = remember(sink) { { "baseline-memo" } }
    sink.text = "plain=baseline memo=${memoised()}"
}
