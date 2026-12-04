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
import androidx.compose.runtime.currentComposer
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `HotSwanBlocks.resetForWarmRestart()`, the correctness core of the shared-world reload link.
 *
 * `hotswan.iosSharedWorldReload` links the reload framework against the delta tier's `deps/` caches, which
 * makes `HotSwanBlocks` one object across a warm restart instead of two. The registry then still holds the
 * outgoing world's installed interpreted bodies, and the swapped-in image's first composition consults it
 * before anything clears it. Left unreset it would render the old bodies over its own freshly compiled
 * ones and report a successful reload: silently stale, and indistinguishable from success.
 *
 * ## Two worlds, one registry, in a headless composition
 *
 * A warm restart keeps the PID and replaces the root: a composition is torn down and a different one
 * starts against the same process-global state. Two sequential [runComposition] blocks with the reset in
 * between reproduce that, and the registry really is the same object in both, which is the property under
 * test. This harness cannot reproduce the relink, so it says nothing about whether the shared-world link
 * itself produces a loadable image; that needs a device.
 *
 * ## Every assertion here has a named defect and a positive control
 *
 * Most of these claims are absences (the old body must not render, the escaped effect must not run, the
 * gate mark must not survive), and an absence assertion aimed at nothing passes. So each one is preceded
 * by the reading that must be present first: the old body rendering, the effect running, the gate
 * pending. If the harness were miswired those controls would go red instead of the absence going green.
 */
class WarmRestartRegistryResetTest {

    private var nativeFlagBefore: Boolean = false
    private val suspendExitId = 0x77A1
    private val effectBodyFnId = 0x77A2
    private val effectBodyRuns = ArrayList<String>()
    private var capturedEffect: (suspend (Any?) -> Unit)? = null

    @BeforeTest
    fun setUp() {
        nativeFlagBefore = HotSwanNativeBlocks.enabled
        HotSwanNativeBlocks.enabled = true
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
        effectBodyRuns.clear()
        capturedEffect = null
    }

    @AfterTest
    fun tearDown() {
        HotSwanNativeBlocks.enabled = nativeFlagBefore
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
    }

    // ── Bodies ──────────────────────────────────────────────────────────────────────────────────────────

    /**
     * A natively compiled reload body that writes a tag and nothing else. It writes none of its own slots,
     * so its run is a strict prefix of [IsoA]'s compiled baseline, which `ownSlotsAlignWith` accepts by
     * design: the gate keeps it and the test measures the reset rather than a gate verdict.
     *
     * It does not bump [Sink.recomposeCount], so that counter is a clean count of how many times the
     * compiled baseline ran, the only direct observation of the bash this harness has.
     */
    private fun taggedNativeBody(tag: String): (Any?, Composer, Int) -> Any? = { p1, _, _ ->
        (p1 as Sink).text = tag
    }

    // ── 1. the stale body itself ───────────────────────────────────────────────────────────────────────

    /**
     * World A installs a body; the swap resets; world B composes from scratch against the same registry
     * and must see its own compiled baseline.
     *
     * Induced defect: delete `blocks.store(emptyMap())` from `resetForWarmRestart`. World B then renders
     * `WORLD-A-BODY`, a stale body reported as a successful reload.
     */
    @Test
    fun theIncomingWorldComposesItsOwnCompiledBodyAndNotTheOutgoingWorldsInstalledOne() {
        val worldA = Sink()
        runComposition {
            setContent {
                HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
                IsoA(worldA)
            }
            advance()
            assertEquals("A 0", worldA.text, "control: world A starts on its compiled baseline")
            assertTrue(
                HotSwanBlocks.installNative(ISO_A_KEY, taggedNativeBody("WORLD-A-BODY")),
                "the outgoing world installs a reload body",
            )
            advance()
            advance()
            assertEquals(
                "WORLD-A-BODY",
                worldA.text,
                "positive control: the body really is installed and really renders, so the absence " +
                    "assertion below is aimed at something",
            )
        }

        assertEquals(
            1,
            HotSwanBlocks.resetForWarmRestart(),
            "the swap resets exactly the one key that had a block, and says so rather than being silent",
        )
        assertFalse(
            HotSwanBlocks.isInstalled(ISO_A_KEY),
            "…and the registry the incoming image is about to consult is empty",
        )

        val worldB = Sink()
        runComposition {
            setContent {
                HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
                IsoA(worldB)
            }
            advance()
        }
        assertEquals(
            "A 0",
            worldB.text,
            "the swapped-in image must compose its OWN compiled body: rendering WORLD-A-BODY here is " +
                "the silent stale the shared-world link would otherwise ship, reported as success",
        )
    }

    // ── 2. the bash, which is what [clear] refuses to do and what a production caller owes ─────────────

    /**
     * `clear()`'s own comment states the rule: a production caller has to bash these keys first.
     *
     * Dropping a kept body's block without bashing leaves the compiled baseline reading a slot run the
     * interpreted body wrote, which is an unchecked cast with no containment under it and a process abort
     * on Kotlin/Native. The bash is what makes the drop survivable if the outgoing composition is still
     * alive when the reset lands, and a still-alive outgoing composition is the ordinary case at a swap.
     *
     * The observation: `invalidateGroupsWithKey` is the only invalidation this reset performs (the per-key
     * generation is not bumped), so without the bash nothing schedules a recomposition at all and the stale
     * text simply stays.
     *
     * Induced defect: delete the `for (key in installed) { if (discardComposedGroupState(key)) bashed++ }`
     * loop. [Sink.recomposeCount] then does not move and the text stays `WORLD-A-BODY`.
     */
    @Test
    fun everyInstalledKeysGroupIsBashedSoTheOutgoingCompositionCannotReadARunItDidNotWrite() =
        runComposition {
            val sink = Sink()
            setContent {
                HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
                IsoA(sink)
            }
            advance()
            assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, taggedNativeBody("WORLD-A-BODY")))
            advance()
            advance()
            assertEquals("WORLD-A-BODY", sink.text, "positive control: the installed body is on screen")
            val baselineRunsBefore = sink.recomposeCount

            HotSwanBlocks.resetForWarmRestart()
            advance()

            assertTrue(
                sink.recomposeCount > baselineRunsBefore,
                "the group must have been discarded and re-inserted: with no bash, this reset schedules " +
                    "NO invalidation at all (it deliberately does not bump the generation) and the " +
                    "outgoing composition never re-runs. Baseline runs were $baselineRunsBefore and " +
                    "are ${sink.recomposeCount}",
            )
            assertEquals(
                "A 0",
                sink.text,
                "…and what it re-composed is the COMPILED body, into the emptied run, which is the " +
                    "state the abort hazard is discharged in",
            )
        }

    // ── 3. work that already escaped the outgoing composition ──────────────────────────────────────────

    /**
     * A `LaunchedEffect` body built by world A must not run in world B.
     *
     * `OP_PUSH_SUSPEND_LAMBDA` hands a suspend literal to a compiled exit, whose `onRemembered` launches it
     * during apply on the main dispatcher, so the body is only queued and runs on a later main-loop turn.
     * Dropping the block reaches nothing already queued. The revert epoch is the only thing that does: the
     * lambda stamps it when built and re-reads it when invoked.
     *
     * A shared registry is what makes this reachable across the swap. With two registries the escaped
     * lambda would consult a `HotSwanBlocks` nothing else uses; with one it finds its owner key alive on the
     * other side and would run every write, registered call and setter in it inside a world that never
     * installed it.
     *
     * Induced defect: delete `for (key in installed) bumpRevertEpoch(key)`. The captured lambda then runs
     * after the reset and `effectBodyRuns` is `[after-the-swap]` instead of empty.
     */
    @Test
    fun escapedSuspendWorkFromTheOutgoingWorldDeclinesToRunAfterTheReset() = runComposition {
        HotSwanFunctionRegistry.register(effectBodyFnId) { args -> effectBodyRuns.add("${args[0]}") }
        // The LaunchedEffect stand-in: capture the suspend lambda instead of starting it, so the test
        // controls the main-loop turn it runs on; the failure mode is a body that runs on a turn after
        // the swap.
        HotSwanExitRegistry.register(suspendExitId) { args, _, _ ->
            @Suppress("UNCHECKED_CAST")
            val effect = args[1] as suspend (Any?) -> Unit
            capturedEffect = effect
        }
        val nested = OpStream(
            intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_REGISTERED, effectBodyFnId, 1, OP_POP),
            arrayOf(),
        )
        val stream = OpStream(
            intArrayOf(
                OP_LOAD_CONST, 0, // the plain effect key arg
                OP_PUSH_SUSPEND_LAMBDA, 1, 1, 0, // nested stream, arity 1, no captures
                OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 2,
            ),
            arrayOf("effect-key", nested),
        )

        val sink = Sink()
        setContent {
            HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
            IsoA(sink)
        }
        advance()
        assertTrue(
            HotSwanBlocks.install(ISO_A_KEY, stream, valueParamCount = 1),
            "the stream passes every admission check the interpreted path has",
        )
        advance()
        advance()
        val escaped = assertNotNull(capturedEffect, "the interpreted body really handed its effect out")

        escaped.startCoroutine("before-the-swap", Continuation(EmptyCoroutineContext) {})
        assertEquals(
            listOf("before-the-swap"),
            effectBodyRuns,
            "positive control: while its stream is installed the escaped body DOES run, so the absence " +
                "below is a decline and not a dead fixture",
        )

        effectBodyRuns.clear()
        HotSwanBlocks.resetForWarmRestart()
        escaped.startCoroutine("after-the-swap", Continuation(EmptyCoroutineContext) {})

        assertEquals(
            emptyList(),
            effectBodyRuns,
            "a body that escaped the OUTGOING world's composition must decline once the swap threw its " +
                "stream away, or it performs every side effect it carries inside a world that " +
                "never installed it",
        )
    }

    // ── 4. what the reset must not drop ────────────────────────────────────────────────────────────────

    /**
     * [generations] is kept, and dropping it would orphan every live subscription.
     *
     * The per-key `MutableState` is the subscription. A composable that consulted its key before the reset
     * holds that exact object; replacing it means a later install bumps a state nobody reads, and the
     * composable never recomposes. That is a stale screen reached from the opposite direction, and a
     * registry-wide reset is where it would be introduced.
     *
     * The subject is a key with no block, because a key that had one is bashed by the reset and the bash's
     * own invalidation would mask the question. `IsoB` carries the block so the reset has something to do;
     * `IsoA` carries only a subscription.
     *
     * Induced defect: add `generations.store(emptyMap())` to `resetForWarmRestart`. `IsoA` then never
     * recomposes after its install and stays on `A 0`.
     */
    @Test
    fun aSubscriptionTakenBeforeTheResetStillRecomposesOnAnInstallAfterIt() = runComposition {
        val sinkA = Sink()
        val sinkB = Sink()
        setContent {
            HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
            HotSwanBlocks.recordCompositionData(ISO_B_KEY, currentComposer.compositionData)
            IsoA(sinkA)
            IsoB(sinkB)
        }
        advance()
        assertEquals("A 0", sinkA.text, "control: IsoA subscribed to its key's generation while composing")
        assertTrue(HotSwanBlocks.installNative(ISO_B_KEY, taggedNativeBody("B-WORLD-A")))
        advance()
        advance()
        assertEquals("B-WORLD-A", sinkB.text, "positive control: only IsoB has a block, and it renders")

        HotSwanBlocks.resetForWarmRestart()
        advance() // drain the bash of IsoB's group, so the assertion below can only be about the install

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, taggedNativeBody("A-AFTER-THE-SWAP")))
        advance()
        advance()

        assertEquals(
            "A-AFTER-THE-SWAP",
            sinkA.text,
            "the install must reach the MutableState IsoA subscribed to before the reset. Resetting " +
                "[generations] hands the install a fresh state nobody reads, and this composable then " +
                "never learns it has a new body",
        )
    }

    // ── 5. the outgoing composition's gate state ───────────────────────────────────────────────────────

    /**
     * A gate armed in the outgoing world must not survive into the incoming one.
     *
     * Both halves are absence claims and both are read through public accessors, so both get their
     * positive control first. An un-consumed [HotSwanBlocks.isReloadGatePending] mark makes the delta
     * leg's settle wait its whole window for a verdict that is not coming, because the side effect that
     * would run it died with the composition. A surviving [HotSwanBlocks.hasComposed] handle is worse: it
     * is the outgoing composition's slot table, and the incoming world's gate would capture its baseline
     * from it and compare every reload against a table nothing composes into any more.
     *
     * Induced defects, one each: delete `pendingGates.store(emptySet())`, and delete
     * `compositionHandles.store(emptyMap())`.
     */
    @Test
    fun theOutgoingCompositionsGateMarkAndSlotTableHandleBothGoWithIt() = runComposition {
        val sink = Sink()
        setContent {
            HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
            IsoA(sink)
        }
        advance()
        assertTrue(
            HotSwanBlocks.hasComposed(ISO_A_KEY),
            "positive control: the composable recorded a live handle, so the gate can arm at all",
        )
        // Installed but not settled: `recordComposition` schedules the verdict as a side effect of the
        // reload's own recomposition, so not advancing leaves the mark where a swap would find it.
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, taggedNativeBody("WORLD-A-BODY")))
        assertTrue(
            HotSwanBlocks.isReloadGatePending(ISO_A_KEY),
            "positive control: a gate really is armed and un-consumed at the moment of the swap",
        )

        HotSwanBlocks.resetForWarmRestart()

        assertFalse(
            HotSwanBlocks.isReloadGatePending(ISO_A_KEY),
            "the verdict is never coming: the side effect that would run it died with the composition, " +
                "and a mark left behind makes the delta leg's settle wait its whole window for it",
        )
        assertFalse(
            HotSwanBlocks.hasComposed(ISO_A_KEY),
            "the handle is the OUTGOING composition's slot table: kept, the incoming world's gate " +
                "captures its baseline off a table nothing composes into any more",
        )
    }
}
