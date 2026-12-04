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
@file:OptIn(ExperimentalAtomicApi::class, ExperimentalNativeApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.setUnhandledExceptionHook
import kotlin.time.TimeSource
import platform.Foundation.NSDate
import platform.Foundation.NSLog
import platform.Foundation.timeIntervalSince1970

/**
 * Kotlin/Native reload crash backstop, the counterpart of the JVM
 * [com.skydoves.compose.hotswan.interpreter.runtime.ReloadCrashBackstop].
 *
 * A reload recomposes the screen, which can restart or resume an active coroutine (a
 * `LaunchedEffect`, a flow collector, an animation) against momentarily inconsistent state. On
 * Kotlin/Native an uncaught exception from such a coroutine ends in `abort()`. These coroutines
 * belong to Compose's effect scope, so the backstop uses the process-level
 * [setUnhandledExceptionHook]: a hook that returns normally keeps the process alive.
 *
 * Containment is limited to [WINDOW_MS] after [markReloadApplied]; outside it the previous hook
 * runs and the exception is rethrown. Each containment is logged without claiming attribution
 * ([containmentNote]), and after [MAX_CONTAINS_PER_EPOCH] containments in one reload epoch the app
 * is allowed to abort.
 *
 * [installHook] is idempotent. Both the socket install path and the warm-restart restore open the
 * window.
 */
public object IosReloadCrashBackstop {

    private const val TAG = "HOTSWAN"

    /**
     * How long after a reload a coroutine crash is still contained. Reload-triggered restarts
     * surface within a few frames; a few seconds covers the settle, matching the JVM backstop.
     */
    private const val WINDOW_MS: Long = 6_000L

    /** Loop guard: containments allowed per reload epoch before the app may abort. */
    private const val MAX_CONTAINS_PER_EPOCH: Int = 32

    private val monotonic = TimeSource.Monotonic

    /** Start of the current post-reload window, or null before the first reload. */
    private val windowStart = AtomicReference<TimeSource.Monotonic.ValueTimeMark?>(null)

    /** Reload epoch, bumped by [markReloadApplied]; the loop-guard counter resets per epoch. */
    private val epoch = AtomicLong(0L)

    /** Contained-crash count for the current epoch (reset on every [markReloadApplied]). */
    private val containsThisEpoch = AtomicLong(0L)

    /** True once [installHook] has installed the hook. */
    private val hookInstalled = AtomicReference(false)

    /**
     * The hook installed before this one (usually null), chained to for crashes that are not
     * contained.
     */
    private val previousHook = AtomicReference<((Throwable) -> Unit)?>(null)

    /**
     * Installs the process unhandled-exception hook once; later calls are no-ops. Chains to any
     * prior hook.
     */
    public fun installHook() {
        if (!hookInstalled.compareAndSet(expectedValue = false, newValue = true)) return
        val prev = setUnhandledExceptionHook { throwable -> onUnhandledException(throwable) }
        previousHook.store(prev)
        NSLog("$TAG IosReloadCrashBackstop installed (reload-window coroutine-crash containment armed)")
    }

    /**
     * Opens (or refreshes) the post-reload window, bumps the epoch and resets the loop-guard
     * counter. Called for every applied reload: a socket install ([HotSwanBlocks.install]) and a
     * warm-restart root restore.
     */
    public fun markReloadApplied() {
        epoch.incrementAndFetch()
        containsThisEpoch.store(0L)
        windowStart.store(monotonic.markNow())
        // Health ledger for the `0x1D` reload-health frame; `reloadGeneration` tracks [epoch].
        IosReloadHealthRecorder.recordReloadApplied()
    }

    /** True while still inside the post-reload attribution window. */
    public fun inPostReloadWindow(): Boolean {
        val start = windowStart.load() ?: return false
        return start.elapsedNow().inWholeMilliseconds in 0..WINDOW_MS
    }

    /**
     * The hook body: suppresses an unhandled exception only inside the post-reload window and under
     * the loop guard, otherwise delegates to the prior hook and rethrows. Public only so the
     * cross-module test in `:interpreter-testbed` can drive it; apps never call it.
     */
    public fun onUnhandledException(throwable: Throwable) {
        if (inPostReloadWindow()) {
            val n = containsThisEpoch.incrementAndFetch()
            if (n <= MAX_CONTAINS_PER_EPOCH) {
                // A containment is a caught crash the host must be able to see
                // (`/api/reload-health`). Not recorded when the loop guard trips, since the app
                // then aborts.
                IosReloadHealthRecorder.recordContainment(
                    key = throwable::class.simpleName ?: "UnknownThrowable",
                    atUnixMs = (NSDate().timeIntervalSince1970 * 1000.0).toLong(),
                    // The pressure as well as the event: `n` decides whether the next throw is
                    // contained, and the budget travels with it so the host need not mirror the
                    // constant.
                    epochContains = n,
                    epochBudget = MAX_CONTAINS_PER_EPOCH.toLong(),
                )
                NSLog(
                    "$TAG " + containmentNote(
                        throwableName = throwable::class.simpleName ?: "UnknownThrowable",
                        message = throwable.message,
                        epoch = epoch.load(),
                        contained = n,
                        budget = MAX_CONTAINS_PER_EPOCH,
                        msSinceReload = msSinceReload(),
                    ),
                )
                return // returning makes processUnhandledException not abort
            }
            // Loop guard tripped: surviving cannot fix a persistently throwing state, so let it
            // abort.
            NSLog("$TAG " + loopGuardNote(epoch = epoch.load(), contained = n))
        }
        // Outside the window (or loop guard tripped): delegate to the prior hook and rethrow, so
        // the default terminate runs.
        terminateOutsideWindow(throwable)
    }

    /** Milliseconds since the current window opened; `-1` when no reload has opened one. */
    private fun msSinceReload(): Long = windowStart.load()?.elapsedNow()?.inWholeMilliseconds ?: -1L

    /**
     * The log line for a suppressed exception. The hook does not inspect the throwable, so an app
     * exception inside the window is suppressed too; the note says attribution is not established
     * and gives the time since the reload.
     *
     * Do not narrow the policy with a type allow-list: the exceptions this exists for come from the
     * app's own coroutines and are ordinary user types.
     */
    @Suppress("LongParameterList")
    public fun containmentNote(
        throwableName: String,
        message: String?,
        epoch: Long,
        contained: Long,
        budget: Int,
        msSinceReload: Long,
    ): String = "IosReloadCrashBackstop SUPPRESSED an unhandled exception ($throwableName: $message) that " +
        "arrived ${if (msSinceReload >= 0) "${msSinceReload}ms after" else "after"} reload epoch=$epoch " +
        "(#$contained/$budget) — the app was kept alive instead of aborting. ATTRIBUTION IS NOT ESTABLISHED: " +
        "this backstop suppresses EVERY unhandled exception inside its ${WINDOW_MS}ms window, so this may be " +
        "your own exception rather than the reload's — the sooner after the reload, the likelier it is the " +
        "reload's. If the screen looks wrong, re-navigate or reload; if it is your own bug, note that it " +
        "would have aborted the app here without HotSwan installed."

    /**
     * The loop guard's log line. Public only so the cross-module test in `:interpreter-testbed` can
     * pin the wording; apps never call it.
     */
    public fun loopGuardNote(epoch: Long, contained: Long): String =
        "IosReloadCrashBackstop loop-guard tripped (epoch=$epoch, $contained suppressed) — an unhandled " +
            "exception keeps recurring inside the post-reload window, which surviving cannot fix; letting " +
            "it abort. Revert the change or do a full rebuild + reinstall."

    /**
     * Delegates a crash that is not contained to the previously installed hook, if any, then
     * rethrows so the process aborts exactly as without the backstop. Never returns.
     */
    private fun terminateOutsideWindow(throwable: Throwable): Unit {
        runCatching { previousHook.load()?.invoke(throwable) }
        // Rethrowing from the hook makes Kotlin/Native terminate with this throwable, as usual.
        throw throwable
    }

    /**
     * Test-only reset of the window and epoch state. Public only for the cross-module
     * `:interpreter-testbed` test.
     */
    public fun resetForTest() {
        windowStart.store(null)
        epoch.store(0L)
        containsThisEpoch.store(0L)
        // The health ledger mirrors this object's state, so reset it too.
        IosReloadHealthRecorder.resetForTest()
    }
}
