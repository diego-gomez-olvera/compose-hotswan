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
@file:OptIn(InternalComposeApi::class, ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.invalidateGroupsWithKey
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * Support for natively compiled blocks: a second writer ([HotSwanBlocks.installNative]) into the
 * same block registry the interpreter uses.
 *
 * `HotSwanBlocks.blocks` already maps keys to `Any`, so a compiled body (an ordinary `FunctionN`
 * from a reload delta image) flows through the same dispatch as an interpreted op-stream. A
 * compiled body references nothing by id, so `install`'s id validation has nothing to check; its
 * tail (baseline capture, gate arming, generation bump) is shared.
 *
 * A compiled body additionally needs:
 *  1. **Crash containment** ([containedNativeBlock]): an interpreted block runs inside
 *     `runContained`, but a raw `FunctionN` has no boundary, and an escaping throw would abort the
 *     process outside the [IosReloadCrashBackstop] window.
 *  2. **An optional invalidation nudge** ([nudgeRecomposition]), off by default (see
 *     [nudgeOnInstall]).
 */
object HotSwanNativeBlocks {

    /**
     * Feature flag for native blocks, off by default (`HOTSWAN_NATIVE_BLOCKS`).
     *
     * Read once from the process-wide C environment, like `HOTSWAN_DIAG`, so the base image and a
     * delta image agree. Writable for tests; production never assigns it.
     */
    @Volatile
    var enabled: Boolean = hotSwanDiagFlagEnabled(getenv(HOTSWAN_NATIVE_BLOCKS_ENV)?.toKString())

    /**
     * Arms [nudgeRecomposition] inside [HotSwanBlocks.installNative]; off by default
     * (`HOTSWAN_NATIVE_NUDGE`).
     *
     * The per-key generation bump already makes a second push at the same key visible after one
     * settle (`NativeBlockInstallTest.aSecondPushAtTheSameKeyIsVisibleAfterOneSettle`). Arming the
     * nudge is harmful: `invalidateGroupsWithKey` forces the next pass, and if a contained native
     * body then throws, the adapter's `endRestartGroup` finds an unbalanced group stack, the
     * composer repair fails with `ArrayIndexOutOfBoundsException`, and the composable's baseline
     * stops responding to state changes. Keep it off unless a same-key push is shown to stay stale.
     */
    @Volatile
    var nudgeOnInstall: Boolean = hotSwanDiagFlagEnabled(getenv(HOTSWAN_NATIVE_NUDGE_ENV)?.toKString())

    /**
     * Forces a recompose of every group keyed [key], so a same-key push renders even if Compose
     * would otherwise skip the composable.
     *
     * Keeping the same group key is what lets `remember` state inside the reloaded body survive,
     * but it also means nothing observable changed, so a skippable composable may skip. The
     * generation bump covers composables that re-read `blockFor`; this covers ones Compose skips
     * entirely.
     *
     * `invalidateGroupsWithKey` is public in the Compose runtime and available on Kotlin/Native. A
     * reloadable composable's funKey is its restart group key, so the invalidation is targeted, but
     * the `forciblyRecompose` it arms is not (see [nudgeOnInstall]).
     *
     * Failures are logged, not thrown: the block is already installed, so the worst case is that
     * the edit appears on the next recomposition.
     */
    fun nudgeRecomposition(key: Int) {
        try {
            invalidateGroupsWithKey(key)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            HotSwanReloadDiag.logUnconditional(
                "HOTSWAN reload nudge failed for funKey=$key (${t::class.simpleName}) — the block IS " +
                    "installed and will render on the next recomposition; only the immediate re-render " +
                    "was skipped.",
            )
        }
    }

    /**
     * Wraps a compiled body in crash containment, with the function type
     * `ComposableLambdaImpl.invoke` casts `_block` to for [valueParamCount] value params:
     * `(Any?×N, Composer, Int) -> Any?` for N ≤ 9, and `(Any?×N, Composer, Int, Int) -> Any?` for N
     * in 10..18. Above 18 there is no overload, so this returns `null` and the install is refused.
     *
     * The `$changed` words are forwarded unchanged: unlike an op-stream, a compiled body was
     * lowered against those bits and skips incorrectly without them. The cast of [block] is
     * unchecked; see [HotSwanBlocks.installNative].
     */
    @Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod", "LongMethod")
    internal fun containedNativeBlock(key: Int, block: Any, valueParamCount: Int): Any? = when (valueParamCount) {
        0 -> { c: Composer, ch: Int ->
            contain(key, c) { (block as (Composer, Int) -> Any?)(c, ch) }
        }
        1 -> { p1: Any?, c: Composer, ch: Int ->
            contain(key, c) { (block as (Any?, Composer, Int) -> Any?)(p1, c, ch) }
        }
        2 -> { p1: Any?, p2: Any?, c: Composer, ch: Int ->
            contain(key, c) { (block as (Any?, Any?, Composer, Int) -> Any?)(p1, p2, c, ch) }
        }
        3 -> { p1: Any?, p2: Any?, p3: Any?, c: Composer, ch: Int ->
            contain(key, c) { (block as (Any?, Any?, Any?, Composer, Int) -> Any?)(p1, p2, p3, c, ch) }
        }
        4 -> { p1: Any?, p2: Any?, p3: Any?, p4: Any?, c: Composer, ch: Int ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(p1, p2, p3, p4, c, ch)
            }
        }
        5 -> { p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, c: Composer, ch: Int ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(p1, p2, p3, p4, p5, c, ch)
            }
        }
        6 -> { p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, c: Composer, ch: Int ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(
                    p1, p2, p3, p4, p5, p6, c, ch,
                )
            }
        }
        7 -> { p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, c: Composer, ch: Int ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(
                    p1, p2, p3, p4, p5, p6, p7, c, ch,
                )
            }
        }
        8 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?,
                c: Composer, ch: Int,
            ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(
                    p1, p2, p3, p4, p5, p6, p7, p8, c, ch,
                )
            }
        }
        9 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                c: Composer, ch: Int,
            ->
            contain(key, c) {
                (block as (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any?)(
                    p1, p2, p3, p4, p5, p6, p7, p8, p9, c, ch,
                )
            }
        }
        10 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, c, ch, ch1)
            }
        }
        11 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, c, ch, ch1)
            }
        }
        12 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, c, ch, ch1)
            }
        }
        13 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, c, ch, ch1)
            }
        }
        14 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, p14: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, c, ch, ch1)
            }
        }
        15 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, p14: Any?, p15: Any?,
                c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Any?, Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, c, ch, ch1)
            }
        }
        16 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, p14: Any?, p15: Any?, p16: Any?,
                c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Any?, Any?, Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, c, ch, ch1)
            }
        }
        17 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, p14: Any?, p15: Any?, p16: Any?, p17: Any?,
                c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Any?, Any?, Any?, Composer, Int, Int,
                    ) -> Any?
                    )(p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, c, ch, ch1)
            }
        }
        18 -> {
                p1: Any?, p2: Any?, p3: Any?, p4: Any?, p5: Any?, p6: Any?, p7: Any?, p8: Any?, p9: Any?,
                p10: Any?, p11: Any?, p12: Any?, p13: Any?, p14: Any?, p15: Any?, p16: Any?, p17: Any?,
                p18: Any?, c: Composer, ch: Int, ch1: Int,
            ->
            contain(key, c) {
                (
                    block as (
                        Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
                        Any?, Any?, Any?, Any?, Composer, Int, Int,
                    ) -> Any?
                    )(
                    p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15, p16, p17, p18,
                    c, ch, ch1,
                )
            }
        }
        else -> null // no ComposableLambda overload beyond 18; the caller keeps the baseline
    }

    /**
     * The containment boundary: rethrows cancellation, unwinds the composer to the marker captured
     * at entry so the slot table stays balanced, then reverts the key to its compiled baseline,
     * records it in the health ledger and logs once.
     *
     * The composer repair is best-effort: during a forced recomposition (as [nudgeRecomposition]
     * arms), `GapComposer.endToMarker` can throw even when nothing needs repairing. A failed repair
     * is logged and the containment still runs, rather than letting the original throw escape.
     */
    private inline fun contain(key: Int, c: Composer, body: () -> Any?): Any? {
        val marker = c.currentMarker
        return try {
            body()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            try {
                c.endToMarker(marker)
            } catch (repair: Throwable) {
                if (repair is CancellationException) throw repair
                HotSwanReloadDiag.logUnconditional(
                    "HOTSWAN composer repair after a contained native failure for funKey=$key could not " +
                        "run (${repair::class.simpleName}) — the containment below still applies and this " +
                        "composable reverts to its compiled body.",
                )
            }
            // The composer is still open, so the group reset is deferred to the apply phase; see
            // [HotSwanBlocks.revertToBaseline].
            HotSwanBlocks.containInterpretedFailure(key, t, bodyKind = "natively-compiled", bashVia = c)
            ContainedFailure
        }
    }
}

/**
 * Environment variable that arms [HotSwanNativeBlocks]. Read from the process-wide C environment so
 * the base image (the writer) and a delta image (the block) agree.
 */
const val HOTSWAN_NATIVE_BLOCKS_ENV: String = "HOTSWAN_NATIVE_BLOCKS"

/**
 * Environment variable that arms [HotSwanNativeBlocks.nudgeOnInstall]. Off by default because
 * arming it breaks the containment boundary's composer repair; see that property.
 */
const val HOTSWAN_NATIVE_NUDGE_ENV: String = "HOTSWAN_NATIVE_NUDGE"
