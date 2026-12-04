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

package com.skydoves.compose.hotswan.ios

import com.skydoves.compose.hotswan.reload.HOTSWAN_NATIVE_BLOCKS_ENV
import com.skydoves.compose.hotswan.reload.HotSwanBlocks
import com.skydoves.compose.hotswan.reload.HotSwanDeltaOutcome
import com.skydoves.compose.hotswan.reload.OpStreamRenderRecorder
import com.skydoves.compose.hotswan.reload.HotSwanNativeBlocks
import com.skydoves.compose.hotswan.reload.HotSwanNativeDelta
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo

/**
 * The container's delta pass: discovery, provenance, load, ack, and the revert watch.
 *
 * This is the executable form of the contract described on [HotSwanDeltaProvenance]. It is a plain class
 * rather than a method on [HotSwanReloadContainerViewController] because it touches no UIKit type, every
 * step of its decision sequence is worth pinning in a test, and the dynamic-cache harness can then link
 * this exact code instead of a re-implementation.
 *
 * ## Scheduling
 *
 * [tick] is called from [HotSwanReloadContainerViewController.poll], on the container's existing
 * [HOTSWAN_CONTAINER_POLL_SECONDS] `NSRunLoopCommonModes` timer. A second timer would double the wake-ups
 * on a launch-critical run loop and make the order of the two legs in a tick emergent rather than stated.
 *
 * The pass does not share the framework pass's selection:
 *  - one "newest wins" over both suffixes would let whichever artifact is newer hide the other, so which
 *    leg ran would depend on file mtimes rather than on what was delivered;
 *  - they cannot share one ack file: a delta verdict in the framework's ack turns a `consumed` framework
 *    delivery into an unknown token on a host that does not know the delta vocabulary, which is why
 *    [hotSwanDeltaAckPath] is a separate file;
 *  - they refuse on different evidence, so one shared `loaded` set would let one leg's refuse-once
 *    decision silence the other's.
 *
 * The framework pass runs first in a tick and this one second. A warm restart swaps the process onto a
 * second Kotlin world, and a delta loaded afterwards would install a body into a registry nothing renders;
 * running second lets this pass see that and refuse ([HotSwanDeltaVerdict.SUPERSEDED]).
 *
 * ## One delivery, one statement
 *
 * A refusal is written as soon as it is reached. An adopted delta's verdict is withheld until
 * [settleWatchedInstall] has seen the composition run it, so `delta-installed` means "installed, and still
 * installed after the composition ran it". Meanwhile the pass writes [hotSwanWriteDeltaPending]
 * (`delta-pending`), which is not a verdict: it only lets the host tell a slow settle apart from an app that
 * will never reply.
 *
 * ## The lethal constraint
 *
 * An unrelocated delta maps a second copy of the entire Kotlin world and kills the process at the first
 * call. The only path to an image is [loadDelta], whose production value is `HotSwanNativeDelta.load`, and
 * that function runs `preflightResult` (which fails closed) right after the flag and duplicate checks. This
 * class owns no `dlopen`, no `dlsym` and no other route into `HotSwanNativeDelta`, so there is no second
 * path to audit.
 *
 * ## Threading
 *
 * Single-threaded: [tick] runs on the main run loop, which is also the composition thread, so [loadDelta]
 * uses `HotSwanNativeDelta.load`'s default `runOnComposeThread` (a `dispatch_sync` to the main queue from the
 * main thread would deadlock) and nothing here needs to be atomic.
 *
 * @param directory where deltas are delivered: the app's `Documents`, or a test's scratch directory.
 * @param loadDelta the only path to an image; a seam for tests.
 * @param ack writes a verdict for the host. `false` means the write failed and [announce] logs it, because
 *   an absent ack makes the host blame the app for never replying.
 * @param pending writes the "taken, verdict withheld" notice ([hotSwanWriteDeltaPending]). It is not a
 *   verdict; `false` leaves the host on its blind ack budget.
 * @param baseImage this process's base image, for the provenance gate.
 * @param isSuperseded whether a warm restart has already swapped this process onto a `.framework` image.
 * @param stillInstalled whether a key still has a reloaded body; the revert watch's only input.
 */
internal class HotSwanDeltaPoll(
    private val directory: () -> String?,
    internal var loadDelta: (String) -> HotSwanDeltaOutcome = { HotSwanNativeDelta.load(it) },
    internal var ack: (HotSwanDeltaVerdict) -> Boolean = { hotSwanWriteDeltaVerdict(it) },
    internal var pending: () -> Boolean = { hotSwanWriteDeltaPending() },
    internal var baseImage: () -> HotSwanBaseImage? = { hotSwanBaseImage() },
    internal var isSuperseded: () -> Boolean = { false },
    internal var stillInstalled: (Int) -> Boolean = { HotSwanBlocks.isInstalled(it) },
    internal var gatePending: (Int) -> Boolean = { HotSwanBlocks.isReloadGatePending(it) },
    internal var hasComposed: (Int) -> Boolean = { HotSwanBlocks.hasComposed(it) },
    internal var revertSibling: (Int) -> Unit = { HotSwanBlocks.revertSiblingOfRevertedDelta(it) },
    internal var nowMs: () -> Long = ::hotSwanMonotonicMs,
) {

    /**
     * Every delta file name this pass has already reached a verdict on.
     *
     * A name goes in before it is judged, so a refused delta is refused once rather than re-judged, re-logged
     * and re-acked on every tick. The next push has a different name.
     */
    private val judged = mutableSetOf<String>()

    /**
     * The keys the most recent adopted delta wrote, while its verdict is withheld.
     *
     * Emptied once the verdict is reached. A newer adopted delta replaces the watch rather than extending
     * it: the ack file holds one statement, about the newest delivery, so a verdict about an older push must
     * never land in a newer push's ack.
     */
    private var watched: Set<Int> = emptySet()

    /**
     * When [watched] was armed, on the [nowMs] clock. The settle window is a stated number of milliseconds,
     * independent of [HOTSWAN_CONTAINER_POLL_SECONDS], so discovery can get faster without the verdict
     * getting cheaper.
     */
    private var watchedSinceMs: Long = 0L

    /**
     * The watched keys that actually armed a reload gate, snapshotted at install.
     *
     * [HotSwanBlocks.isReloadGatePending] is armed only when the install captured a baseline, which needs a
     * live composition handle, so a key installed off screen never arms one, and `gatePending` answering
     * `false` for it would wrongly claim the composition had run. Snapshotting at install is sound because the
     * mark is set synchronously inside `load` and consumed on a Compose side effect, which cannot run until
     * this tick returns.
     */
    private var gateArmed: Set<Int> = emptySet()

    /** Names judged so far, exposed read-only so tests can check the refuse-once rule. */
    internal val judgedNames: Set<String> get() = judged

    /**
     * One tick. Settles the previous install's verdict first (a revert is asynchronous and lands on a later
     * tick than the install that armed it), then judges at most one new delta.
     */
    fun tick() {
        // One clock reading per tick, used both to judge the outstanding window and to stamp a new one.
        // Reading it again inside [judge] would stamp the install after the `dlopen`, making every later
        // `waited` short by the load duration and pushing the cap a whole tick later.
        val at = nowMs()
        settleWatchedInstall(at)
        // One delivery, one statement: [judge]'s Installed arm overwrites `watched`, so judging a second
        // delta while a verdict is owed would drop the first delivery's statement and leave its host to time
        // out. This cannot starve: [HOTSWAN_DELTA_SETTLE_MAX_MS] bounds every watch, and the waiting delta is
        // not yet `judged`, so a later tick picks it up.
        if (watched.isNotEmpty()) return
        val docs = directory() ?: return
        val name = newestUnjudged(docs) ?: return
        judged += name
        judge(docs, name, at)
    }

    /**
     * The revert watch, and the delivery's one statement.
     *
     * A delta's body is judged after it renders: [HotSwanBlocks.finishReloadGate] runs on a Compose side
     * effect of the recomposition the install triggered, and the per-key runtime containment fires as soon
     * as the body throws. Either drops the block and silently puts the compiled baseline back.
     *
     * The verdict is written here, not at install time, because the host's ack wait returns on the first
     * parseable verdict: an `INSTALLED` written at install would already have been read and reported as
     * "reloaded instantly (1 update(s))" by the time the runtime contained a throwing body milliseconds
     * later, and a follow-up `REVERTED` would reach nobody. So the delivery makes one statement, after the
     * composition has had its say, which is what [HotSwanDeltaVerdict.INSTALLED] promises.
     *
     * The window closes on evidence rather than a fixed tick (see the body), and the verdict lands on the
     * first timer tick after it closes. Shortening it is not the remedy for a slow ack: it would bring back an
     * instant reload reported before the body threw. [hotSwanWriteDeltaPending] extends the host's budget
     * instead.
     *
     * The watch covers only the keys this delta wrote, so another leg's revert cannot confuse it. Any
     * watched key losing its block reports [HotSwanDeltaVerdict.REVERTED]: with one token to say it in, a
     * partial retraction is closer to "your edit is not on screen" than to "installed".
     *
     * A revert that lands after this pass is not reported by this leg; the host's own installed-block record
     * catches it on the following save, as it does for a reverted socket push.
     */
    private fun settleWatchedInstall(at: Long) {
        if (watched.isEmpty()) return
        // Before the cap ([HOTSWAN_DELTA_SETTLE_MAX_MS]) the window closes only when both hold:
        //  1. at least [HOTSWAN_DELTA_SETTLE_MIN_MS] has passed, so at least one composition frame has been
        //     offered (a throwing body is contained, and a moved slot shape reverted, during it);
        //  2. no watched key is still owed evidence (see below).
        //
        // Known trade: a body that throws asynchronously after its gate ran (a `LaunchedEffect` coroutine on
        // a later main-loop turn) is caught here only if it throws within the window.
        val waited = at - watchedSinceMs
        if (waited < HOTSWAN_DELTA_SETTLE_MAX_MS) {
            if (waited < HOTSWAN_DELTA_SETTLE_MIN_MS) return
            // Per key, because "no gate is pending" means two opposite things. A key that armed one is
            // waited for until it is consumed. A key that armed none and has never composed cannot revert
            // or throw, so waiting buys nothing; one that has composed but armed no gate (its first install
            // landed off screen, so it stays ungated) is the dangerous case and gets the whole window.
            if (watched.any { key -> if (key in gateArmed) gatePending(key) else hasComposed(key) }) return
        }
        val settled = watched
        val dropped = settled.filterNot { stillInstalled(it) }
        watched = emptySet()
        gateArmed = emptySet()
        if (dropped.isEmpty()) {
            HotSwanReloadDiag.log("delta-poll", "settled kept=${settled.size} dropped=0")
            announce(HotSwanDeltaVerdict.INSTALLED)
            return
        }
        // All or nothing: the gate judges one block, but a delta is one edit, and keeping its siblings would
        // render the new half of a screen around the old half.
        val kept = settled.filter { it !in dropped }
        kept.forEach { revertSibling(it) }
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN native-delta REVERTED — the post-settle gate dropped ${dropped.size} of the block(s) " +
                "this delta installed (funKey ${dropped.joinToString(", ")}), so the other " +
                "${kept.size} were put back too; every composable this delta touched is on its COMPILED " +
                "body and the edit is NOT on screen.",
        )
        announce(HotSwanDeltaVerdict.REVERTED)
    }

    /**
     * The newest delta in [docs] this pass has not judged yet.
     *
     * Dot-prefixed names are skipped: a delivery is expected to arrive by atomic rename from a hidden
     * staging sibling. A half-written file would fail the Mach-O parse and be refused as
     * [HotSwanDeltaVerdict.MALFORMED], but there is no reason to burn a name on it.
     */
    private fun newestUnjudged(docs: String): String? {
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(docs, null)
            ?.filterIsInstance<String>() ?: return null
        return names
            .filter { it.endsWith(HotSwanNativeDelta.DELTA_SUFFIX) && !it.startsWith(".") && it !in judged }
            .maxByOrNull { hotSwanFileModifiedAt("$docs/$it") }
    }

    /**
     * Judges exactly one delta, all the way to a verdict.
     *
     * Every refusal is written immediately. An adopted delta withholds its statement until
     * [settleWatchedInstall], because that is the only outcome the composition can still overturn.
     */
    private fun judge(docs: String, name: String, at: Long) {
        val path = "$docs/$name"

        // 1. The flag. Checked before anything is parsed and reported explicitly: the path ships off, so
        //    this is what a first-time user most likely meets, and an absent ack would tell them nothing.
        //    `load` re-checks it.
        if (!HotSwanNativeBlocks.enabled) {
            hotSwanLogLiteral(
                "$HOTSWAN_TAG a reload delta ($name) was delivered but the native-block path is OFF — set " +
                    "$HOTSWAN_NATIVE_BLOCKS_ENV=1 in the app process environment to enable it. " +
                    "Nothing was opened.",
            )
            announce(HotSwanDeltaVerdict.OFF)
            return
        }

        // 2. The topology. After a warm restart a second Kotlin world is on screen; a delta binds into the
        //    shared dynamic-cache world, so it could only install into a registry nothing renders. The latch
        //    lasts for the rest of the process. Read `HotSwanReloadContainerViewController.warmRestarted`
        //    before narrowing it: lifting it needs a link change on the host's full leg.
        if (isSuperseded()) {
            hotSwanLogLiteral(
                "$HOTSWAN_TAG a reload delta ($name) was DISCARDED — this process has already warm-restarted " +
                    "onto a delivered framework, which is a different Kotlin world, so a delta can no " +
                    "longer reach the registry that is rendering. Restart the app to go back to the " +
                    "in-place reload path.",
            )
            announce(HotSwanDeltaVerdict.SUPERSEDED)
            return
        }

        // 3. Provenance. Checked before `dlopen`, because after `dlopen` an image can never be unloaded.
        val stampPath = hotSwanDeliveryBaseStampPath(docs, name)
        val base = baseImage()
        val provenance = hotSwanJudgeDelta(
            deliveredAtEpochSeconds = hotSwanFileModifiedAt(path),
            base = base,
            recordedBaseStamp = hotSwanReadDeliveryBaseStamp(stampPath),
            closure = closureOf(path),
        )
        if (provenance != HotSwanDeltaProvenance.Adopt) {
            hotSwanLogLiteral("$HOTSWAN_TAG DISCARDED ${hotSwanDescribeDeltaRefusal(name, provenance)}")
            announce(HotSwanDeltaVerdict.STALE)
            return
        }
        // Record WHICH base build adopted this delta, so a later launch of a different build can see it is
        // foreign even when the ordering halves cannot. Best-effort: a failed write degrades to "no
        // recorded identity", never to a refusal.
        base?.let { hotSwanRecordDeliveryBaseStamp(stampPath, it.stamp) }

        // 4. Load: the only path to an image, preflight included.
        //
        // The installs are bracketed in a render-recorder window: [OpStreamRenderRecorder] ignores installs
        // with no window open, and without a record the host's render confirm could not report what the
        // composition did with this delta. The gate consumption it waits on happens later, in
        // [settleWatchedInstall].
        OpStreamRenderRecorder.beginWindow()
        val loaded = try {
            loadDelta(path)
        } finally {
            // A window left open would make the next push's record inherit this one's keys.
            OpStreamRenderRecorder.endWindow()
        }
        when (val outcome = loaded) {
            is HotSwanDeltaOutcome.Installed -> {
                watched = outcome.keys
                watchedSinceMs = at
                gateArmed = outcome.keys.filterTo(mutableSetOf()) { gatePending(it) }
                HotSwanReloadDiag.log(
                    "delta-poll",
                    "installed name=$name blocks=${outcome.blocks} watching=${outcome.keys.size}",
                )
                // No verdict yet when there is something to watch: see [settleWatchedInstall]. An empty
                // watch is unreachable while `blocks > 0` (every successful `installNative` CASes in a fresh
                // wrapper), but it is answered rather than left to the host's timeout.
                //
                // The withheld verdict is announced. Without the notice the host cannot tell "taken, owes one
                // more tick" from "nothing will ever answer", so a late run-loop turn would route an accepted
                // delta to the full leg, whose warm restart then refuses every later delta for the life of
                // the process.
                if (watched.isEmpty()) announce(HotSwanDeltaVerdict.INSTALLED) else notePending()
            }

            is HotSwanDeltaOutcome.Refused -> announce(hotSwanDeltaVerdictOf(outcome.cause))
        }
    }

    /**
     * Tells the host the verdict is coming: the delivery's only non-verdict statement.
     *
     * A failed write is only diagnostic-logged, unlike [announce]: nothing was decided here, and the host
     * simply keeps its blind ack budget.
     */
    private fun notePending() {
        if (pending()) return
        HotSwanReloadDiag.log(
            "delta-poll",
            "pending notice not written — the host keeps its blind ack budget for this delivery",
        )
    }

    /**
     * Writes one verdict, and logs it unconditionally when the write fails.
     *
     * `hotSwanWriteDeltaVerdict` can fail (no `Documents`, a failed stage, a failed `rename`). An absent ack
     * makes the host report that the app "never reported what it did with it", which is false: the app
     * decided and could not write the decision down. The unconditional line keeps the verdict in the device
     * log; a developer should not need a diagnostic flag to learn that their reload was judged.
     */
    private fun announce(verdict: HotSwanDeltaVerdict) {
        if (ack(verdict)) return
        HotSwanReloadDiag.logUnconditional(
            "HOTSWAN reload delta verdict ${verdict.token} could NOT be written to the ack file — the app " +
                "DID judge this delta and the host will time out waiting for the answer, so it will report " +
                "that the app never replied and take the full reload. The verdict is this line.",
        )
    }

    /**
     * The delta's declared cache closure, paired with when the image now at each path was linked.
     *
     * Empty when the Mach-O cannot be parsed. That is deliberately not a provenance refusal: `preflight`
     * refuses the file a step later with a message about the actual defect, whereas a provenance refusal
     * would misreport a truncated copy as "stale".
     */
    private fun closureOf(path: String): List<HotSwanDeltaClosureEntry> =
        HotSwanNativeDelta.declaredClosure(path).orEmpty().map {
            HotSwanDeltaClosureEntry(it, hotSwanFileModifiedAt(it))
        }
}

/** Unified log tag; the validation harness greps device logs for this string. */
private const val HOTSWAN_TAG = "HOTSWAN"

/**
 * The floor on a delta's settle window: wall clock that must pass between the install and the verdict,
 * whatever the timer rate.
 *
 * It guarantees the composition has been offered a frame. `HotSwanBlocks.install` bumps a snapshot
 * generation, Compose recomposes on the next frame, and both ways an installed body is taken back (runtime
 * containment of a throw, and `finishReloadGate`'s slot-shape revert) happen inside that recomposition.
 * 250 ms is about 15 frames at 60 Hz and still at least 2 frames on a simulator turning at 10 Hz.
 *
 * Keys that armed a gate are additionally waited for through `HotSwanBlocks.isReloadGatePending`.
 */
internal const val HOTSWAN_DELTA_SETTLE_MIN_MS: Long = 250L

/**
 * The ceiling on a delta's settle window.
 *
 * A watched key whose gate never runs (an install that captured no baseline, a screen that is not on the
 * display) settles here. Without a ceiling the `gatePending` condition could wait forever, while the host's
 * ack budget ran out on a delivery the device had actually taken.
 */
internal const val HOTSWAN_DELTA_SETTLE_MAX_MS: Long = 1_000L

/**
 * A monotonic millisecond clock for the settle window, deliberately not the wall clock verdict lines are
 * stamped with.
 *
 * The window is a duration since an install. With `NSDate`, a clock adjustment between install and settle
 * could make the elapsed time negative, so the settle would never reach its floor, and the host would time
 * out, warm-restart and latch `delta-superseded` for the rest of the process.
 *
 * `systemUptime` does not advance while the device is asleep, which is correct here: nothing composes
 * while asleep, so a wall-clock window could pass without a single frame being offered.
 */
internal fun hotSwanMonotonicMs(): Long = (NSProcessInfo.processInfo.systemUptime * 1000.0).toLong()
