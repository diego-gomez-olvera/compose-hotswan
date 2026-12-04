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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.Volatile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * Runs the warm-restart reset as one operation: both halves, one switch, one log line.
 *
 * `HotSwanBlocks.resetForWarmRestart()` and `Interpreter.resetForWarmRestart()` clear the two
 * halves of the per-image state a warm restart carries across the swap (see each declaration).
 * Running only one still leaves stale bodies or constants on screen, so they are combined here
 * where neither the switch nor the report can cover one half without the other.
 *
 * The second half arrives as a lambda (`Interpreter::resetForWarmRestart`) because `Interpreter`
 * lives in a module that depends on this one. The order is not significant: the halves touch
 * disjoint state and run synchronously on the main thread.
 */
object HotSwanWarmRestartReset {

    /**
     * Kill switch for the warm-restart reset; on by default.
     *
     * `HOTSWAN_WARM_RESTART_RESET=0` (or `false`/`no`/`off`) in the app's environment disables the
     * reset. Read once from the process-wide C environment, like `HOTSWAN_DIAG`, because the reset
     * is called from the base image while the state it clears may be shared with a reload image.
     * Writable for tests; production never assigns it.
     */
    @Volatile
    var enabled: Boolean =
        hotSwanWarmRestartResetEnabled(getenv(HOTSWAN_WARM_RESTART_RESET_ENV)?.toKString())

    /**
     * Runs both halves of the warm-restart reset and logs what they did. Returns `true` if the
     * reset ran, `false` if [enabled] is off.
     *
     * Call it after the outgoing root stops composing and before the incoming image composes
     * anything, because the incoming image's first composition reads both halves. The registry half
     * opens a `SlotWriter`, so it must not run inside a composition pass (its log line then reports
     * `bashed` below `dropped`).
     *
     * @param resetLiteralOverlay the literal-overlay half (`Interpreter::resetForWarmRestart`),
     *   returning the number of patched keys it dropped.
     */
    fun runAtSwap(resetLiteralOverlay: () -> Int): Boolean {
        if (!enabled) {
            // Log that the reset was switched off, so it cannot be mistaken for a reset that found
            // nothing; the line names the switch, the cost and the remedy.
            HotSwanReloadDiag.logUnconditional(
                "HOTSWAN warm-restart reset SKIPPED image=${HotSwanReloadDiag.imageToken} " +
                    "killed by $HOTSWAN_WARM_RESTART_RESET_ENV. If the reload framework shares a " +
                    "Kotlin world with this image, the swapped-in image will consult the OUTGOING " +
                    "world's block registry and literal overlay, and a reload reported as applied may " +
                    "be rendering the previous world's bodies or constants. Unset " +
                    "$HOTSWAN_WARM_RESTART_RESET_ENV to restore it.",
            )
            return false
        }
        val blocks = HotSwanBlocks.resetForWarmRestart()
        val literals = resetLiteralOverlay()
            // Both counts are logged even when zero, so "nothing was installed" and "this never
            // ran" can be told apart in the device log.
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN warm-restart reset RAN image=${HotSwanReloadDiag.imageToken} " +
                "blocks=$blocks literals=$literals. Both halves of the per-image state a shared world " +
                "carries across the swap are now clear; a zero on either side means that half had " +
                "nothing installed, not that it was skipped.",
        )
        return true
    }
}

/**
 * Whether [raw] (the `HOTSWAN_WARM_RESTART_RESET` value) leaves the reset on. Unset, empty and
 * whitespace are on; `0`, `false`, `no` and `off` (any case) are off; anything else is on. The
 * opposite default to [hotSwanDiagFlagEnabled], which treats unset as off.
 *
 * Public and pure so the default can be unit-tested without touching the process environment.
 */
fun hotSwanWarmRestartResetEnabled(raw: String?): Boolean {
    val value = raw?.trim() ?: return true
    if (value.isEmpty()) return true
    return hotSwanDiagFlagEnabled(value)
}

/**
 * Environment variable that disables [HotSwanWarmRestartReset.enabled]. Unset means on; `0`,
 * `false`, `no` and `off` mean off.
 */
const val HOTSWAN_WARM_RESTART_RESET_ENV: String = "HOTSWAN_WARM_RESTART_RESET"
