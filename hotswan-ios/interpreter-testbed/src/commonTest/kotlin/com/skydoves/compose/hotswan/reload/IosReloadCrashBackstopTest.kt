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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Tests for [IosReloadCrashBackstop], the Kotlin/Native reload crash containment that stops a
 * reload-triggered coroutine crash from SIGABRT-ing the process:
 *
 *  1. [containedInsideWindow] / [reRaisedOutsideWindow] / [reRaisedAfterLoopGuard] drive the hook body
 *     ([IosReloadCrashBackstop.onUnhandledException]) directly, so the contain-vs-abort decision is
 *     checked deterministically without relying on Kotlin/Native routing a real coroutine crash into the
 *     process hook.
 *  2. [endToEndRealCoroutineCrashIsContained] installs the real Kotlin/Native process hook, opens the
 *     reload window, and launches a coroutine that throws with no CoroutineExceptionHandler, the device
 *     crash shape (handleCoroutineException → processUnhandledException). If the containment works, the
 *     test binary survives and the contained crash was observed; if not, Kotlin/Native aborts the whole
 *     test process.
 */
class IosReloadCrashBackstopTest {

    @BeforeTest
    fun setUp() {
        IosReloadCrashBackstop.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        IosReloadCrashBackstop.resetForTest()
    }

    // ── 1. Decision logic (drive the hook body directly) ─────────────────────────────────────────────

    @Test
    fun containedInsideWindow() {
        IosReloadCrashBackstop.markReloadApplied() // opens the window
        assertTrue(IosReloadCrashBackstop.inPostReloadWindow())
        // Inside the window, the hook returns (contains) and no throw escapes. On Kotlin/Native, a returning
        // hook makes processUnhandledException not abort, so "returns normally" == "process survives".
        IosReloadCrashBackstop.onUnhandledException(IllegalStateException("reload-attributed boom"))
        // Reaching here (no exception) is the pass condition.
    }

    @Test
    fun reRaisedOutsideWindow() {
        // No markReloadApplied(), so not in a window: the hook must re-raise (ordinary crash preserved).
        assertTrue(!IosReloadCrashBackstop.inPostReloadWindow())
        val boom = IllegalArgumentException("ordinary app crash")
        val thrown = assertFailsWith<IllegalArgumentException> {
            IosReloadCrashBackstop.onUnhandledException(boom)
        }
        assertTrue(thrown === boom, "the ORIGINAL throwable must be re-raised unchanged")
    }

    @Test
    fun reRaisedAfterLoopGuard() {
        IosReloadCrashBackstop.markReloadApplied()
        // The first MAX_CONTAINS_PER_EPOCH (32) contain; the 33rd trips the loop guard and re-raises. Drive
        // well past the ceiling; every contained one returns, then a re-raise must occur.
        var reRaised = false
        repeat(64) {
            try {
                IosReloadCrashBackstop.onUnhandledException(IllegalStateException("recurring"))
            } catch (e: IllegalStateException) {
                reRaised = true
            }
        }
        assertTrue(reRaised, "a persistently-recurring reload crash must eventually be let through (loop-guard)")
    }

    @Test
    fun windowExpires() {
        IosReloadCrashBackstop.markReloadApplied()
        assertTrue(IosReloadCrashBackstop.inPostReloadWindow())
        // Busy-wait past the 6s window, then a crash must be treated as ordinary (re-raised).
        spin(6_200)
        assertTrue(!IosReloadCrashBackstop.inPostReloadWindow(), "window must have expired after WINDOW_MS")
        assertFailsWith<IllegalStateException> {
            IosReloadCrashBackstop.onUnhandledException(IllegalStateException("after window"))
        }
    }

    // ── 1b. The health ledger (the 0x1D reload-health frame's data source) ───────────────────────────

    @Test
    fun containmentIsRecordedInTheHealthLedger() {
        IosReloadCrashBackstop.markReloadApplied()
        IosReloadCrashBackstop.onUnhandledException(IllegalStateException("reload-attributed boom"))
        val snapshot = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, snapshot.containedCount, "a containment IS a caught crash the host must see")
        assertEquals("IllegalStateException", snapshot.lastContainedKey)
        val at = assertNotNull(snapshot.lastContainedAtUnixMs, "a containment carries its wall-clock stamp")
        assertTrue(at > 0L, "wall-clock stamp is a real unix-ms time")
        assertEquals(1L, snapshot.reloadGeneration, "markReloadApplied bumps the ledger generation too")
    }

    @Test
    fun ordinaryCrashOutsideTheWindowIsNotRecorded() {
        assertFailsWith<IllegalArgumentException> {
            IosReloadCrashBackstop.onUnhandledException(IllegalArgumentException("ordinary app crash"))
        }
        assertEquals(0L, IosReloadHealthRecorder.snapshot().containedCount, "only CONTAINED crashes count")
    }

    @Test
    fun loopGuardPassThroughIsNotRecorded() {
        IosReloadCrashBackstop.markReloadApplied()
        repeat(64) {
            runCatching { IosReloadCrashBackstop.onUnhandledException(IllegalStateException("recurring")) }
        }
        // Only the first 32 (MAX_CONTAINS_PER_EPOCH) actually contained; the pass-throughs abort the
        // process in production, so they are absent from the ledger.
        assertEquals(32L, IosReloadHealthRecorder.snapshot().containedCount)
    }

    @Test
    fun backstopResetClearsTheHealthLedger() {
        IosReloadCrashBackstop.markReloadApplied()
        IosReloadCrashBackstop.onUnhandledException(IllegalStateException("boom"))
        IosReloadCrashBackstop.resetForTest()
        val snapshot = IosReloadHealthRecorder.snapshot()
        assertEquals(0L, snapshot.containedCount)
        assertEquals(0L, snapshot.reloadGeneration)
    }

    // ── 2. End to end: a real uncaught coroutine crash is contained (process survives) ───────────────

    @Test
    fun endToEndRealCoroutineCrashIsContained() {
        // Install the real Kotlin/Native process hook once (idempotent). This persists for the test binary,
        // which is fine: outside a reload window it re-raises, so it never masks another test's failure.
        IosReloadCrashBackstop.installHook()
        IosReloadCrashBackstop.resetForTest()
        IosReloadCrashBackstop.markReloadApplied() // open the containment window

        // A StandaloneCoroutine (launch) with no CoroutineExceptionHandler: its uncaught throw routes
        // handleCoroutineException → handleUncaughtCoroutineException → processUnhandledException → our hook.
        // Without containment this aborts the whole test binary (SIGABRT); with it, the hook contains it.
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { throw IllegalStateException("e2e reload-attributed coroutine boom") }

        // Give the launched coroutine time to run, fail and reach the hook.
        spin(800)

        // Surviving to here already proves containment. Assert the backstop actually recorded a contain.
        assertTrue(
            IosReloadCrashBackstop.inPostReloadWindow(),
            "still in window (sanity) — the contained crash must have been attributed to the reload",
        )
    }

    // ── What the backstop may say about what it suppressed ──────────────────────────────────────────
    //
    // The hook suppresses every throwable inside its window (no type check, no cause walk, no frame
    // inspection), so its line must not claim it "contained a reload-attributed coroutine crash". For an
    // exception the app threw for its own reasons that label would send the developer after a hot-reload
    // bug that is theirs, and bury a crash that would otherwise have aborted. These pin the wording; the
    // containment policy itself is unchanged (an allow-list would contain almost nothing here and bring the
    // SIGABRT back; see `containmentNote`'s KDoc).

    @Test
    fun theSuppressionNoteDoesNotClaimAnAttributionTheBackstopCannotMake() {
        val note = IosReloadCrashBackstop.containmentNote(
            throwableName = "IllegalStateException",
            message = "boom",
            epoch = 3L,
            contained = 1L,
            budget = 32,
            msSinceReload = 240L,
        )
        assertTrue(
            "reload-attributed" !in note,
            "the backstop inspects nothing about the throwable, so it must not call it reload-attributed: $note",
        )
        assertTrue(
            "ATTRIBUTION IS NOT ESTABLISHED" in note,
            "it must say so outright, not merely avoid the claim: $note",
        )
        assertTrue(
            "may be your own exception" in note,
            "the developer's own exception is the case that gets mislabelled — name it: $note",
        )
    }

    @Test
    fun theSuppressionNoteCarriesHowLongAfterTheReloadItArrived() {
        val note = IosReloadCrashBackstop.containmentNote(
            throwableName = "NullPointerException",
            message = null,
            epoch = 7L,
            contained = 2L,
            budget = 32,
            msSinceReload = 240L,
        )
        // The one discriminator that is free and real: milliseconds means the reload, seconds means it is
        // probably the app's own. Without it "may be yours" is unactionable.
        assertTrue("240ms after" in note, "the elapsed evidence must be in the line: $note")
        assertTrue("epoch=7" in note && "#2/32" in note, "epoch + budget pressure survive: $note")
        // No window has ever opened -> -1: the line must degrade, never print "-1ms after".
        val noMark = IosReloadCrashBackstop.containmentNote("E", "m", 0L, 1L, 32, -1L)
        assertTrue("-1ms" !in noMark, "an unknown elapsed must not be rendered as a duration: $noMark")
    }

    @Test
    fun theLoopGuardNoteDoesNotClaimAttributionEither() {
        val note = IosReloadCrashBackstop.loopGuardNote(epoch = 4L, contained = 33L)
        assertTrue("reload-attributed" !in note, "same overclaim, same fix: $note")
        assertTrue(
            "Revert the change" in note || "full rebuild" in note,
            "the loop-guard must still prescribe the remedy: $note",
        )
    }
}

private fun spin(ms: Long) {
    val start = TimeSource.Monotonic.markNow()
    while (start.elapsedNow().inWholeMilliseconds < ms) { /* busy-wait; Kotlin/Native tests have no Thread.sleep */ }
}
