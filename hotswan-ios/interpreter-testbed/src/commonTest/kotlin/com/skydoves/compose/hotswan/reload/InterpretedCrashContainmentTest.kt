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

import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Per-key runtime crash containment at the interpreter execution boundary (`runContained` in
 * `OpStreamInterpreter`, engaged by `HotSwanBlocks.install` threading the funKey into every
 * `interpretBlockN`). The Android counterpart is `InterpreterDispatcher.dispatch`'s typed per-dispatch
 * degrade: a stream that passes `validateOpStream` but throws at render (wrong values, device-state
 * divergence, a throwing registered call) must revert only its own key to the compiled baseline; siblings
 * keep their interpreted bodies, the recomposer and process stay alive, and the ledger
 * ([IosReloadHealthRecorder]) reports the containment on the `/api/reload-health` iOS leg.
 *
 * All tests drive a real composition through the [runComposition] harness (a `validateOpStream`-only test
 * says nothing about composition). The throwing op is [OP_INVOKE_REGISTERED] with a test-registered
 * function: registered, so the install-time gate legitimately admits the stream, and the throw is purely
 * a runtime fact, the class this net exists for.
 */
class InterpretedCrashContainmentTest {

    private companion object {
        /** Registered plain function that throws [IllegalStateException] at runtime (validation-blind). */
        const val THROW_FN_ID: Int = -0x51DE01

        /** Registered plain function that throws [CancellationException] (the must-rethrow pin). */
        const val CANCEL_FN_ID: Int = -0x51DE02

        /** A value-composable funKey for the `consultValue` containment shape (no fixture needed). */
        const val VALUE_KEY: Int = 0x51DE03
    }

    /** Passes install validation ([THROW_FN_ID] is registered), throws at the first executed op. */
    private val throwingStream: OpStream =
        OpStream(intArrayOf(OP_INVOKE_REGISTERED, THROW_FN_ID, 0, OP_POP), arrayOf())

    /**
     * Same runtime throw but with a replace group open at the throw point: statically balanced (installs),
     * runtime-unbalanced at the throw. Exercises the `endToMarker` composer repair: without it the contained
     * pass would end the restart group with an unclosed child group and the composition would blow up.
     */
    private val throwingInsideGroupStream: OpStream =
        OpStream(
            intArrayOf(
                OP_START_REPLACE_GROUP, 0x51DE04,
                OP_INVOKE_REGISTERED, THROW_FN_ID, 0,
                OP_POP,
                OP_END_REPLACE_GROUP,
            ),
            arrayOf(),
        )

    /** Throws [CancellationException] mid-stream; containment must rethrow it, never eat it. */
    private val cancellingStream: OpStream =
        OpStream(intArrayOf(OP_INVOKE_REGISTERED, CANCEL_FN_ID, 0, OP_POP), arrayOf())

    /** A value stream (op-45 tail, vpc=0) whose runtime throw exercises the `consultValue` containment. */
    private val throwingValueStream: OpStream =
        OpStream(intArrayOf(OP_INVOKE_REGISTERED, THROW_FN_ID, 0, OP_RETURN_VALUE), arrayOf())

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanFunctionRegistry.clear()
        IosReloadCrashBackstop.resetForTest() // also resets the shared IosReloadHealthRecorder ledger
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanFunctionRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
    }

    // ── 1. The containment core: revert-this-key-only, sibling isolation, ledger, no endless re-throw ──

    @Test
    fun runtimeThrowRevertsOnlyThatKeySiblingStaysInterpreted() = runComposition {
        HotSwanFunctionRegistry.register(THROW_FN_ID) { throw IllegalStateException("interpreted boom") }
        val sinkA = Sink()
        val sinkB = Sink()
        setContent {
            IsoA(sinkA)
            IsoB(sinkB)
        }
        advance()
        assertEquals("A 0", sinkA.text, "IsoA compiled baseline renders")
        assertEquals("B 0", sinkB.text, "IsoB compiled baseline renders")

        // A good interpreted sibling at IsoB; it must stay interpreted across IsoA's containment.
        assertTrue(HotSwanBlocks.install(ISO_B_KEY, worldViaThunkOpStream), "good sibling stream installs")
        advance()
        assertEquals("World#0", sinkB.text, "sibling IsoB reloaded to its interpreted body")
        val siblingRecomposesBeforeContainment = sinkB.recomposeCount

        // The subject: a stream the install gate legitimately admits (fn id registered, depths balanced)
        // that throws at runtime. Without containment this unwinds the whole recomposition.
        assertTrue(
            HotSwanBlocks.install(ISO_A_KEY, throwingStream),
            "the runtime-throwing stream PASSES install-time validation (the gate is blind to runtime throws)",
        )
        advance() // the throwing pass and the revert recompose settle with no throw escaping the harness

        // (a) This key reverted to its compiled baseline.
        assertEquals("A 0", sinkA.text, "IsoA reverted to its compiled baseline after the runtime throw")
        // (b) The sibling is untouched: still interpreted, and never recomposed by A's containment.
        assertEquals("World#0", sinkB.text, "sibling IsoB still renders its interpreted body")
        assertEquals(
            siblingRecomposesBeforeContainment,
            sinkB.recomposeCount,
            "IsoA's containment must not recompose IsoB (per-key isolation)",
        )

        // (c) The health ledger recorded exactly one containment, naming the key and throwable.
        val snapshot = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, snapshot.containedCount, "exactly one containment is recorded")
        val ledgerKey = assertNotNull(snapshot.lastContainedKey, "the containment carries its key")
        assertTrue(ledgerKey.contains("funKey=$ISO_A_KEY"), "ledger names the contained composable key: $ledgerKey")
        assertTrue(ledgerKey.contains("IllegalStateException"), "ledger names the throwable class: $ledgerKey")
        assertTrue(ledgerKey.contains("interpreted boom"), "ledger carries the throwable message: $ledgerKey")
        assertTrue(
            assertNotNull(snapshot.lastContainedAtUnixMs) > 0L,
            "the containment carries a real wall-clock stamp",
        )

        // (d) A second composition pass renders the baseline without re-throwing: the revert dropped the
        // block, so the failed body cannot run again (no new containment, no endless re-throw).
        Snapshot.withMutableSnapshot { sinkA.counter!!.value = 3 }
        advance()
        assertEquals("A 3", sinkA.text, "the baseline recomposes normally after containment")
        assertEquals(
            1L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "no second containment: the reverted key renders baseline, the failed body never re-runs",
        )

        // (e) The key is baseline only until the next reload generation: a new (good) install reloads it.
        assertTrue(
            HotSwanBlocks.install(ISO_A_KEY, worldViaThunkOpStream),
            "a NEW reload generation re-enables interpretation for the contained key",
        )
        advance()
        assertEquals("World#3", sinkA.text, "the next generation's stream runs (remember slot preserved)")
    }

    // ── 2. Composer repair: a throw with an open group must not corrupt or kill the composition ───────

    @Test
    fun throwInsideOpenReplaceGroupIsRepairedAndBaselineRestored() = runComposition {
        HotSwanFunctionRegistry.register(THROW_FN_ID) { throw IllegalStateException("boom inside group") }
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()
        assertEquals("A 0", sink.text, "compiled baseline renders")

        assertTrue(
            HotSwanBlocks.install(ISO_A_KEY, throwingInsideGroupStream),
            "the statically-balanced group stream installs",
        )
        // The throw happens between startReplaceGroup and endReplaceGroup. Containment must close the open
        // group with endToMarker; an unrepaired composer would fail this advance (start/end imbalance).
        advance()
        assertEquals("A 0", sink.text, "reverted to the compiled baseline")
        assertEquals(1L, IosReloadHealthRecorder.snapshot().containedCount, "one containment recorded")

        // The composition is healthy after the repair: ordinary state-driven recomposition still works.
        Snapshot.withMutableSnapshot { sink.counter!!.value = 9 }
        advance()
        assertEquals("A 9", sink.text, "post-repair composition recomposes normally")
    }

    // ── 3. Cancellation: CancellationException crosses the boundary unchanged, never contained ────────

    @Test
    fun cancellationIsRethrownNeverContained() = runComposition {
        val cancelBoom = CancellationException("effect cancelled")
        HotSwanFunctionRegistry.register(CANCEL_FN_ID) { throw cancelBoom }
        assertTrue(HotSwanBlocks.install(ISO_A_KEY, cancellingStream), "the cancelling stream installs")

        // Drive the installed (containment-guarded) block directly so the rethrow is observable without
        // failing the recomposer; mirror the compiler's early-return marker discipline around the call so
        // the test's own catch cannot corrupt the composition it continues.
        val dummyBaseline = Any()
        var caught: Throwable? = null
        setContent {
            val block = HotSwanBlocks.blockFor(ISO_A_KEY, dummyBaseline)
            // Hoist the composer out of the try: `currentComposer` is itself a composable read, and the
            // Compose compiler rejects try/catch around composable invocations. The guarded block invoke
            // below is a plain FunctionN call taking the composer as a value, which is allowed.
            val c = currentComposer
            if (block !== dummyBaseline) {
                val marker = c.currentMarker
                try {
                    @Suppress("UNCHECKED_CAST")
                    (block as (Any?, Composer, Int) -> Any?)(Sink(), c, 0)
                } catch (t: Throwable) {
                    c.endToMarker(marker)
                    caught = t
                }
            }
        }
        advance()

        assertSame(cancelBoom, caught, "CancellationException must be rethrown UNCHANGED (never eaten)")
        assertEquals(
            0L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "cancellation is NOT a containment — nothing lands in the health ledger",
        )
        assertNotSame(
            dummyBaseline,
            HotSwanBlocks.blockFor(ISO_A_KEY, dummyBaseline),
            "no revert on cancellation: the installed block must still be present",
        )
    }

    // ── 4. Value-composable shape: consultValue containment falls back to the original body ───────────

    @Test
    fun valueConsultContainmentFallsBackToOriginalBodyInTheSamePass() = runComposition {
        HotSwanFunctionRegistry.register(THROW_FN_ID) { throw IllegalStateException("value boom") }
        assertTrue(
            HotSwanBlocks.install(VALUE_KEY, throwingValueStream, valueParamCount = 0),
            "the op-45 value stream installs at vpc=0",
        )
        var consulted: Array<Any?>? = arrayOf("not-null-sentinel")
        var originalBodyRan = false
        setContent {
            consulted = HotSwanBlocks.consultValue(VALUE_KEY, arrayOf(), currentComposer)
            if (consulted == null) {
                // The injected value prologue's contract: null means fall through to the untouched original body.
                originalBodyRan = true
            }
        }
        advance()

        assertNull(
            consulted,
            "a contained VALUE failure must surface as ABSENT (null) — never a fabricated result array — " +
                "so the caller's untouched original body runs in the same pass",
        )
        assertTrue(originalBodyRan, "the original-body fallback branch ran")
        // Reverted on the first throw; the generation-bump recompose consults the absent path (no run, no re-throw).
        assertEquals(
            1L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "exactly one containment across both passes (the reverted key never re-runs the failed body)",
        )
    }

    // ── 5. Loop guard: the process backstop's abort budget is untouched by per-key containment ────────

    @Test
    fun perKeyContainmentDoesNotConsumeTheBackstopLoopGuardBudget() = runComposition {
        HotSwanFunctionRegistry.register(THROW_FN_ID) { throw IllegalStateException("boom") }
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()

        // install() opens the backstop window and resets its per-epoch loop-guard budget; the throwing pass
        // then produces one per-key containment (which must not route through the process hook).
        assertTrue(HotSwanBlocks.install(ISO_A_KEY, throwingStream))
        advance()
        assertEquals(1L, IosReloadHealthRecorder.snapshot().containedCount, "the per-key containment landed")

        // The backstop must still have its full per-epoch budget (MAX_CONTAINS_PER_EPOCH = 32) before its
        // loop guard lets a persistent crash abort: the per-key containment consumed none of it, and the
        // loop guard's re-raise (abort path) is preserved.
        var containedByHook = 0
        var reRaised = false
        repeat(40) {
            try {
                IosReloadCrashBackstop.onUnhandledException(IllegalStateException("recurring coroutine boom"))
                containedByHook++
            } catch (e: IllegalStateException) {
                reRaised = true
            }
        }
        assertEquals(
            32,
            containedByHook,
            "the backstop's full per-epoch budget is intact — per-key containment consumed none of it",
        )
        assertTrue(reRaised, "the loop-guard abort path (re-raise past the budget) is preserved unchanged")
    }

    // ── 6. Boundary: an un-keyed (direct/test) drive keeps propagating the throw ──────────────────────

    @Test
    fun directUnkeyedBlockStillPropagatesUnchanged() = runComposition {
        val directBoom = IllegalStateException("direct boom")
        HotSwanFunctionRegistry.register(THROW_FN_ID) { throw directBoom }
        var caught: Throwable? = null
        setContent {
            // interpretBlock without a key = the direct/test drive: no containment net, no ledger noise.
            val block = interpretBlock(throwingStream)
            // Composer hoisted out of the try (a composable read is illegal inside try/catch; see test 3).
            val c = currentComposer
            val marker = c.currentMarker
            try {
                block(Sink(), c, 0)
            } catch (t: Throwable) {
                c.endToMarker(marker)
                caught = t
            }
        }
        advance()
        assertSame(directBoom, caught, "an un-keyed block propagates the ORIGINAL throwable unchanged")
        assertEquals(
            0L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "no key ⇒ no containment ⇒ nothing recorded in the ledger",
        )
    }
}
