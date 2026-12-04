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

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A gate revert must be impossible to miss.
 *
 * [InstallGateTest] covers the state-safety gate detecting a silently corrupting reload and reverting
 * it. This covers the half a user experiences: when HotSwan throws away an edit they already watched
 * succeed, it says so. [HotSwanBlocks.install] returns `accepted=true` synchronously (the gate that judges
 * it does not exist yet), `OpStreamReloadHandler` writes `Ok(installedCount)` to the socket, and the
 * Gradle task builds its success line from that count, while the verdict arrives afterwards on a Compose
 * side effect ([HotSwanBlocks.recordComposition]). Without these channels a revert would be on no wire,
 * in no health payload and in no log unless `HOTSWAN_DIAG` was set: a green build over a reload that was
 * thrown away.
 *
 * The tests pin the three channels plus two adjacent guarantees:
 *  1. [aGateRevertIsAnnouncedOnTheLogTheHealthLedgerAndTheLatch]: log (unconditional), health ledger, latch.
 *  2. [anInstallBeforeTheFirstCompositionNeverPoisonsTheBaseline]: the gate's own ground truth.
 *  3. [aRevertedStreamsSuspendLambdaDeclinesToRun] / [anAcceptedStreamsSuspendLambdaStillRuns]: the
 *     interpreted work that already escaped the composition pass.
 */
class GateRevertObservabilityTest {

    /** Lines the runtime emitted, via [HotSwanReloadDiag.sink] (which also receives the unconditional ones). */
    private val captured = mutableListOf<String>()

    /**
     * The canonical silent corruption: two `remember`s where the compiled baseline ([baselineGreetingV3])
     * has one. It renders without throwing and lands an extra own slot in the restart group, so the gate
     * reverts it (see [InstallGateTest.misalignedReloadRevertedByGate]).
     */
    private val misalignedExtraStateStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        IosReloadHealthRecorder.resetForTest()
        captured.clear()
        // `enabled = false` is the shipped state and matters for test 1: the revert has to reach the device
        // log of a process nobody launched with HOTSWAN_DIAG.
        HotSwanReloadDiag.enabled = false
        HotSwanReloadDiag.sink = { captured += it }
    }

    @AfterTest
    fun tearDown() {
        HotSwanReloadDiag.enabled = false
        HotSwanReloadDiag.sink = null
        IosReloadHealthRecorder.resetForTest()
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    // ── 1. The three channels ───────────────────────────────────────────────────────────────────────

    @Test
    fun aGateRevertIsAnnouncedOnTheLogTheHealthLedgerAndTheLatch() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "precondition: the compiled baseline renders")

        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, misalignedExtraStateStream),
            "precondition: the stream is well-formed, so it is ACCEPTED — this is exactly the push the " +
                "socket replies Ok to and the host reports as a success",
        )
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 0", sink.text, "the corrupt reload rendered — the gate has not run yet")

        captured.clear()
        assertFalse(HotSwanBlocks.finishReloadGate(GREETINGV3_KEY), "precondition: the gate reverts it")
        advance()
        assertEquals("Hello 0", sink.text, "precondition: the compiled body is back on screen")

        // ── channel 1: the device log, with the tracer flag off ──────────────────────────────────────
        assertFalse(HotSwanReloadDiag.enabled, "the whole point: no flag was set")
        val line = assertNotNull(
            captured.firstOrNull { it.startsWith("HOTSWAN reload REVERTED") },
            "a revert must log unconditionally — captured=$captured",
        )
        assertContains(line, "funKey=$GREETINGV3_KEY")
        assertContains(line, "cause=gate-slot-shape-mismatch")
        assertContains(line, "image=${HotSwanReloadDiag.imageToken}") // which image reverted (two-image case)
        // The diverging slot is the diagnosis, so it is on the unconditional line, not only under the flag.
        val divergingSlot = line.substringAfter("divergingSlot=").substringBefore(' ')
        assertTrue(
            divergingSlot.toIntOrNull()?.let { it >= 0 } == true,
            "the line must name the exact own-slot index that diverged, was `$divergingSlot` in: $line",
        )
        assertContains(line, "baseline=") // ...and the full shape diff behind it
        assertContains(line, "reloaded=")

        // ── channel 2: the health ledger (`/api/reload-health`, the 0x1D frame) ──────────────────────
        val snapshot = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, snapshot.revertedCount, "the revert must be reportable off-device")
        assertEquals("funKey=$GREETINGV3_KEY gate-slot-shape-mismatch", snapshot.lastRevertedKey)
        assertNotNull(snapshot.lastRevertedAtUnixMs)
        assertEquals(0L, snapshot.containedCount, "a revert is not a crash containment")
        assertContains(
            IosReloadHealthHandler.buildHealthJson(snapshot),
            "\"revertedCount\":1",
            message = "…and it must survive the trip through the 0x1E payload the host parses",
        )

        // ── channel 3: the latch, carried by the next reload reply (as on Android) ───────────────────
        val latched = assertNotNull(
            IosReloadHealthRecorder.consumeLatchedRevertReason(),
            "the revert must latch a reason for the next reply — it had no reply of its own to ride on",
        )
        assertContains(latched, "funKey=$GREETINGV3_KEY")
        assertContains(latched, "own-slot #$divergingSlot")
        assertContains(latched, "did NOT take effect") // the sentence a user can act on
        assertNull(
            IosReloadHealthRecorder.consumeLatchedRevertReason(),
            "consumed EXACTLY once — a second read would bounce an innocent later push to a full reload",
        )
    }

    // ── 2. The gate's ground truth ──────────────────────────────────────────────────────────────────

    /**
     * The baseline is the compiled shape or it is nothing. `install` captures it store-once, and "a
     * composition handle exists" is not the same as "the composition is running the compiled body": the two
     * diverge whenever a composable is edited while it is off screen. Push 1 finds no handle and installs
     * ungated; the user then navigates to that screen, which composes and records its handle while
     * rendering push 1's interpreted body; a store-once capture on push 2 would then record that and call
     * it the compiled baseline.
     *
     * The consequence would be a wrong revert. An interpreted shape omits the compiler's lambda-memoization
     * tail slots ([CompositionShape.ownSlotsAlignWith] admits that), so it is shorter than the truth; a
     * later, faithful reload that legitimately adds one `remember` would measure longer than the fake
     * baseline, not be a prefix of it, and be discarded with the user's edit inside.
     *
     * So the capture also requires `blocks[key]` to be empty, and this test pins it from the outside: after
     * an off-screen install and a composition, a further install must leave the gate unarmed
     * (`reason=no-pending-mark`, nothing to verify) rather than armed against a fabricated baseline.
     *
     * Such a key stays ungated until something drops its block, since its compiled shape is no longer
     * observable (the compiled body will not run again until a revert). `revertToBaseline`/`clear` both
     * restore capturability, so it re-arms by itself.
     */
    @Test
    fun anInstallBeforeTheFirstCompositionNeverPoisonsTheBaseline() = runComposition {
        HotSwanReloadDiag.enabled = true // read the gate's own verdict line

        // (1) The composable has never composed, so there is no handle and this installs ungated.
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, worldViaThunkOpStream))

        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("World#0", sink.text, "the off-screen install is what the FIRST composition renders")

        // (2) The live composition is now running the interpreted body; a capture here must not treat it
        // as the baseline.
        captured.clear()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, misalignedExtraStateStream))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        assertTrue(
            HotSwanBlocks.finishReloadGate(GREETINGV3_KEY),
            "with no compiled baseline there is nothing to verify, so the gate accepts",
        )
        val gate = assertNotNull(
            captured.firstOrNull { it.startsWith("HOTSWAN DIAG gate ") },
            "captured=$captured",
        )
        assertContains(
            gate,
            "reason=no-pending-mark",
            message = "the gate must NOT have been armed: a `slot-aligned`/`slot-shape-mismatch` verdict here would " +
                "mean a baseline was captured off the interpreted composition",
        )
        assertEquals(
            0L,
            IosReloadHealthRecorder.snapshot().revertedCount,
            "and nothing was reverted — under the poisoned baseline this is precisely where a faithful " +
                "reload got discarded",
        )
        assertEquals("World 0", sink.text, "the second install is still the one on screen")
    }

    // ── 3. Interpreted work that escaped the composition pass ───────────────────────────────────────

    /**
     * A revert must also reach the work the reload already handed to somebody else. `revertToBaseline`
     * drops the block and bumps the per-key generation; neither reaches a coroutine. The escape hatch is
     * [OP_PUSH_SUSPEND_LAMBDA]: the interpreted body hands a `suspend` literal to a compiled exit
     * (`LaunchedEffect(Unit) { … }` is what the producer emits it for), whose `LaunchedEffectImpl
     * .onRemembered` launches it during the apply phase, before the side effect that runs
     * [HotSwanBlocks.finishReloadGate], and on the main dispatcher, so the body is queued and runs on a
     * later main-loop turn. The revert completes first, and without a guard the discarded stream's effect
     * body would still run, with every write in it, outside [runContained]'s reach.
     *
     * This test reproduces that ordering with the exit capturing the lambda instead of starting it, and
     * pins the guard: a lambda whose stream was thrown away declines to execute.
     */
    @Test
    fun aRevertedStreamsSuspendLambdaDeclinesToRun() = runComposition {
        val exitId = 0x9E17
        val received = arrayOfNulls<Any?>(1)
        HotSwanExitRegistry.register(exitId) { args, _, _ -> received[0] = args[1] }
        val live = mutableStateOf(false)

        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, effectStream(exitId, live, extraRemember = true)))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        val block = assertNotNull(received[0], "the EXIT must have been handed the suspend lambda")
        assertFalse(live.value, "precondition: nothing has started the effect yet")

        assertFalse(HotSwanBlocks.finishReloadGate(GREETINGV3_KEY), "precondition: the gate reverts this stream")
        advance()

        startEffect(block)
        assertFalse(
            live.value,
            "the effect body of a REVERTED stream must not run: the revert claims the compiled body is " +
                "back, and this write is the discarded reload still changing the app's state behind it",
        )
    }

    /**
     * The other half of the guard: an accepted reload's effect must still run. Only a revert bumps the
     * epoch the guard compares (never an ordinary install), so nothing here is suppressed.
     */
    @Test
    fun anAcceptedStreamsSuspendLambdaStillRuns() = runComposition {
        val exitId = 0x9E18
        val received = arrayOfNulls<Any?>(1)
        HotSwanExitRegistry.register(exitId) { args, _, _ -> received[0] = args[1] }
        val live = mutableStateOf(false)

        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, effectStream(exitId, live, extraRemember = false)))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        val block = assertNotNull(received[0], "the EXIT must have been handed the suspend lambda")
        assertTrue(HotSwanBlocks.finishReloadGate(GREETINGV3_KEY), "precondition: this stream is slot-faithful")
        advance()

        startEffect(block)
        assertTrue(live.value, "an accepted reload's effect body must run exactly as it always did")
    }

    /**
     * A stream that renders and hands a suspend lambda writing `live = true` to [exitId]. With
     * [extraRemember] it also lands the extra own slot that makes the gate revert it; without, it is
     * slot-faithful to [baselineGreetingV3] and the gate accepts.
     */
    private fun effectStream(exitId: Int, live: Any, extraRemember: Boolean): OpStream {
        // The nested plain body: `flag = true` through the captured live MutableState (op 43's self-primed
        // universal setter id). params' = [scope] + caps, so the capture is param 1.
        val body = OpStream(
            intArrayOf(
                OP_LOAD_PARAM, 1,
                OP_LOAD_CONST, 0,
                OP_INVOKE_SETTER, HotSwanSetterRegistry.MUTABLE_STATE_VALUE_SET,
            ),
            arrayOf(true),
        )
        val prefix = if (extraRemember) intArrayOf(OP_REMEMBER_STATE, 0) else intArrayOf()
        return OpStream(
            prefix + intArrayOf(
                OP_REMEMBER_STATE, 0,
                OP_EMIT, 0,
                OP_LOAD_CONST, 1, // the plain arg (the effect key)
                OP_LOAD_CONST, 2, // the capture: the live MutableState
                OP_PUSH_SUSPEND_LAMBDA, 3, 1, 1,
                OP_INVOKE_COMPOSABLE_STACK, exitId, 2,
            ),
            arrayOf("World", "k", live, body),
        )
    }

    /** Start the captured `suspend (scope) -> Unit` inline (the shim's bodies never suspend, so it completes). */
    private fun startEffect(block: Any) {
        @Suppress("UNCHECKED_CAST")
        (block as suspend (Any?) -> Unit).startCoroutine("SCOPE", Continuation(EmptyCoroutineContext) {})
    }

    // ── The keep arm's second evidence piece can be vacuous, and must say so ─────────────────────────
    //
    // `RecomposerInfo.errorState` only holds anything while Compose's hot-reload flag is set, and the only
    // thing that sets it is `invalidateGroupsWithKey`, which HotSwan calls from one place, its own
    // revert/bash. So before HotSwan's first discard, "Compose was holding no caught error" is not a clean
    // reading, it is no reading, and the first displacing reload of a fresh process is kept on evidence
    // that could not have existed. The decision is unchanged; the line states the vacuity.

    @Test
    fun aKeepBeforeErrorCaptureIsArmedSaysItsQuietEvidenceIsAbsentNotClean() {
        val caveat = HotSwanBlocks.composeQuietEvidenceCaveat(armed = false)
        assertTrue(caveat.isNotEmpty(), "an unarmed reading must not pass silently as a clean one")
        assertTrue(
            "ABSENT reading" in caveat,
            "it must name WHAT is wrong with the reading, not merely hedge: $caveat",
        )
        assertTrue(
            "slot-shape evidence alone" in caveat,
            "and what the keep is actually resting on instead: $caveat",
        )
    }

    @Test
    fun aKeepAfterErrorCaptureIsArmedAddsNothing() {
        // The caveat is appended to a line every keep prints, so a false positive would put an alarming
        // note on every later reload in the session.
        assertEquals("", HotSwanBlocks.composeQuietEvidenceCaveat(armed = true))
    }
}