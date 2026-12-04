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

import com.skydoves.compose.hotswan.reload.HotSwanDeltaRefusal
import com.skydoves.compose.hotswan.reload.HotSwanImageIdentity
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.posix.rename

/** Unified log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Provenance and ack contract for a `Documents/<name>.hotswandelta` delivery.
 *
 * Unlike a `.framework` delivery (a second Kotlin world swapped in as a new root VC), a delta is one
 * Mach-O of the edited module, bound into the running world against a cache closure named by absolute
 * path in its load commands. It can install zero blocks, be taken back after installing, or, unrelocated,
 * kill the process, so it has its own contract rather than reusing [HotSwanDeliveryProvenance] and
 * [HotSwanDeliveryVerdict].
 *
 * Provenance is three checks, recomputed from bytes the artifact does not control:
 *  1. Identity ([HotSwanDeltaProvenance.ForeignBase]), recorded in the framework leg's sidecar
 *     ([hotSwanDeliveryBaseStampPath]) so the cold-launch purge covers deltas too.
 *  2. Ordering against the base ([HotSwanDeltaProvenance.BaseIsNewer]): a base image newer than the
 *     delivery means the developer rebuilt.
 *  3. Ordering against the closure ([HotSwanDeltaProvenance.ClosureMoved]). `preflight` only checks that
 *     the named cache dylibs are loaded, but a rebuild replaces a dylib in place, and two-level binding
 *     then resolves the delta's imports by name into changed code (a vanished symbol fails the `dlopen`, a
 *     changed one does not fail at all). Ordering rather than hashing keeps the one-second poll at one
 *     `stat` per dependency.
 *
 * `preflight` fails closed because its failure mode is a dead process. This gate fails open on missing
 * information because its failure mode is a refused reload: a reload runtime must never refuse pushes
 * because it could not read a diagnostic file.
 *
 * [HotSwanDeltaVerdict] is a separate token space in a separate file ([hotSwanDeltaAckPath]): the host's
 * framework reader (`HotReloadIosTask`) maps unknown tokens to unproven, so delta tokens in the framework
 * ack would turn a `consumed` framework delivery into unproven, and several delta outcomes have no
 * framework analogue. Every reader must treat an unknown token as unproven, never as a success. The line
 * format matches the framework ack (`<verdict> <imageToken> <epochMillis>`, three whitespace-free tokens,
 * no trailing newline) so one parser serves both files.
 *
 * The two legs are mutually exclusive topologies (a second Kotlin world vs one shared dynamic-cache
 * world); a container in the wrong one reports [HotSwanDeltaVerdict.SUPERSEDED].
 */
internal sealed interface HotSwanDeltaProvenance {

    /** Nothing contradicts this delta's provenance: preflight it and, if that passes, load it. */
    data object Adopt : HotSwanDeltaProvenance

    /**
     * The delta was adopted under base stamp [recorded], but this process is base stamp [current]: a
     * different build of the app, so the delta's compiled body is not this binary's source.
     */
    data class ForeignBase(val recorded: String, val current: String) : HotSwanDeltaProvenance

    /** The base image was linked after the delta was written: the developer rebuilt past it. */
    data class BaseIsNewer(val baseBuiltAt: Double, val deliveredAt: Double) : HotSwanDeltaProvenance

    /**
     * A cache dylib the delta binds to was linked after the delta was written, so the delta predates its
     * own closure. [dependency] names the first such image; [dependencyBuiltAt] and [deliveredAt] are
     * epoch seconds.
     */
    data class ClosureMoved(
        val dependency: String,
        val dependencyBuiltAt: Double,
        val deliveredAt: Double,
    ) : HotSwanDeltaProvenance
}

/**
 * One entry of a delta's declared cache closure: an absolute dependency path and when the image now at
 * that path was linked (epoch seconds; `0.0` means unknown and contributes no evidence).
 */
internal data class HotSwanDeltaClosureEntry(val path: String, val builtAtEpochSeconds: Double)

/**
 * The delta verdict as a pure function, so the decision table is pinned by tests. Checks run strongest
 * evidence first: identity (a positive statement), then base ordering, then closure ordering, which comes
 * last because "your app was rebuilt" is more actionable than naming one cache dylib.
 *
 * @param deliveredAtEpochSeconds the delta file's modification time; `0.0` (unreadable) refuses against
 *   any readable counterpart, as [hotSwanFileModifiedAt] does for the framework leg.
 * @param base this process's base image, or `null` (identity and base ordering then abstain).
 * @param recordedBaseStamp the stamp in the delta's sidecar, or `null` when there is none.
 * @param closure the delta's declared cache closure; empty means the closure check abstains.
 */
internal fun hotSwanJudgeDelta(
    deliveredAtEpochSeconds: Double,
    base: HotSwanBaseImage?,
    recordedBaseStamp: String?,
    closure: List<HotSwanDeltaClosureEntry>,
): HotSwanDeltaProvenance {
    if (base != null) {
        val recorded = recordedBaseStamp?.trim()?.takeIf { it.isNotEmpty() }
        if (recorded != null && recorded != base.stamp) {
            return HotSwanDeltaProvenance.ForeignBase(recorded, base.stamp)
        }
        if (base.builtAtEpochSeconds > deliveredAtEpochSeconds) {
            return HotSwanDeltaProvenance.BaseIsNewer(base.builtAtEpochSeconds, deliveredAtEpochSeconds)
        }
    }
    // `0.0` means "could not stat" and abstains. Strict `>`: the same second is not evidence.
    closure.firstOrNull { it.builtAtEpochSeconds > 0.0 && it.builtAtEpochSeconds > deliveredAtEpochSeconds }
        ?.let {
            return HotSwanDeltaProvenance.ClosureMoved(it.path, it.builtAtEpochSeconds, deliveredAtEpochSeconds)
        }
    return HotSwanDeltaProvenance.Adopt
}

/** The refusal for the developer whose edit did not appear: what was refused, why, and what to do. */
internal fun hotSwanDescribeDeltaRefusal(
    deltaName: String,
    provenance: HotSwanDeltaProvenance,
): String = when (provenance) {
    is HotSwanDeltaProvenance.Adopt -> "$deltaName is current"
    is HotSwanDeltaProvenance.ForeignBase ->
        "$deltaName was compiled against a DIFFERENT build of this app " +
            "(delta built against base ${provenance.recorded}, this app is ${provenance.current}). " +
            "It is not your current code, so it was NOT loaded — save a file to reload this build."
    is HotSwanDeltaProvenance.BaseIsNewer ->
        "$deltaName is OLDER than the app you just built " +
            "(app linked at ${provenance.baseBuiltAt.toLong()}s, delta written at " +
            "${provenance.deliveredAt.toLong()}s). A reload delta from a previous session does not " +
            "survive a rebuild, so it was NOT loaded — you are running your own code. Save a file to " +
            "reload it."
    is HotSwanDeltaProvenance.ClosureMoved ->
        "$deltaName predates its own cache closure: it binds to ${provenance.dependency}, which was " +
            "linked at ${provenance.dependencyBuiltAt.toLong()}s while the delta was written at " +
            "${provenance.deliveredAt.toLong()}s. The library it was compiled against has been replaced " +
            "underneath it, so the delta was NOT loaded — rebuild the delta against the current closure."
}

/**
 * Ack vocabulary for a delta delivery (see [HotSwanDeltaProvenance] for why it is separate from
 * [HotSwanDeliveryVerdict]). Every token is prefixed `delta-` so the two ack files can never be confused.
 */
public enum class HotSwanDeltaVerdict(public val token: String) {

    /**
     * The entry installed at least one compiled body into the live registry, and it was still installed
     * after the body had run.
     *
     * Deliberately not spelled `consumed`: the framework leg's `consumed` asserts a new view controller is
     * on screen, while a delta asserts only that `blockFor` now returns its body for at least one key.
     * Written after the next settle pass (`HotSwanDeltaPoll.settleWatchedInstall`) because the slot gate
     * and runtime containment can silently take a body back; a retraction is written as [REVERTED] instead.
     */
    INSTALLED("delta-installed"),

    /**
     * The native-block path is not armed (`HOTSWAN_NATIVE_BLOCKS` unset), so nothing was opened. A positive
     * witness: the flag ships off, and this names the variable to set where an absent ack would say nothing.
     */
    OFF("delta-off"),

    /** The delta failed its provenance check and was never opened. See [HotSwanDeltaProvenance]. */
    STALE("delta-stale"),

    /**
     * The delta is not relocated against the images this process loaded: loading it would map a second
     * copy of the Kotlin world and crash at the first call. Refused before `dlopen` (or, for the
     * post-`dlopen` image-count check, before its entry ran). Remedy: relocate against the running closure.
     */
    UNRELOCATED("delta-unrelocated"),

    /** The file is not a delta-shaped Mach-O at all: truncated, wrong type, no dependencies. */
    MALFORMED("delta-malformed"),

    /**
     * The delta did not load, or loaded without a `hotswanInstallDeltaV1` export. One token because both
     * share a remedy; the device log (`[DLOPEN_FAILED]` vs `[ENTRY_MISSING]`) tells them apart.
     */
    ENTRY_MISSING("delta-entry-missing"),

    /** The entry existed, was invoked, and threw. Whatever it installed first is left to the slot gate. */
    ENTRY_THREW("delta-entry-threw"),

    /**
     * The entry ran and installed zero blocks: every `installNative` call in it was refused. A delivery
     * that changed nothing must not read as a success.
     */
    ZERO_INSTALL("delta-zero-install"),

    /**
     * The delta installed, but the post-settle slot gate (or runtime containment) has since dropped at
     * least one key it wrote, so the compiled baseline is back on screen there. Any dropped key is enough:
     * a partial retraction is closer to "your edit is not on screen" than to "installed".
     */
    REVERTED("delta-reverted"),

    /**
     * A warm restart has already swapped this process onto a `.framework` image, so a delta would install
     * into a registry nothing renders from. Refused and named instead.
     */
    SUPERSEDED("delta-superseded"),

    /**
     * This exact image path is already mapped. Unreachable from the container's poll; kept so the
     * [HotSwanDeltaRefusal] mapping stays total.
     */
    DUPLICATE("delta-duplicate"),
}

/** The ack token for one [HotSwanDeltaRefusal]. No `else`, so a new refusal cause fails to compile here. */
internal fun hotSwanDeltaVerdictOf(cause: HotSwanDeltaRefusal): HotSwanDeltaVerdict = when (cause) {
    HotSwanDeltaRefusal.FLAG_OFF -> HotSwanDeltaVerdict.OFF
    HotSwanDeltaRefusal.ALREADY_LOADED -> HotSwanDeltaVerdict.DUPLICATE
    HotSwanDeltaRefusal.MALFORMED -> HotSwanDeltaVerdict.MALFORMED
    HotSwanDeltaRefusal.UNRELOCATED -> HotSwanDeltaVerdict.UNRELOCATED
    HotSwanDeltaRefusal.DLOPEN_FAILED -> HotSwanDeltaVerdict.ENTRY_MISSING
    HotSwanDeltaRefusal.ENTRY_MISSING -> HotSwanDeltaVerdict.ENTRY_MISSING
    HotSwanDeltaRefusal.ENTRY_THREW -> HotSwanDeltaVerdict.ENTRY_THREW
    HotSwanDeltaRefusal.ZERO_INSTALL -> HotSwanDeltaVerdict.ZERO_INSTALL
}

/**
 * Path of the delta ack file: the presence marker's path plus `.delta.ack`, so the marker and both ack
 * files always share a directory and stem. Null only if Documents cannot be resolved.
 */
public fun hotSwanDeltaAckPath(): String? = hotSwanContainerMarkerPath()?.let { "$it.delta.ack" }

/**
 * Writes one delta verdict atomically, in the same format as [hotSwanWriteDeliveryVerdict].
 *
 * @return `true` iff the verdict is on disk at [path].
 */
internal fun hotSwanWriteDeltaVerdict(
    verdict: HotSwanDeltaVerdict,
    path: String? = hotSwanDeltaAckPath(),
    imageToken: String = HotSwanImageIdentity.token,
    atUnixMs: Long = hotSwanNowUnixMs(),
): Boolean = hotSwanWriteDeltaAckLine(
    line = hotSwanDeltaVerdictLine(verdict, imageToken, atUnixMs),
    path = path,
    what = verdict.token,
)

/**
 * Writes `delta-pending`: "this process has taken the delta and owes one more tick".
 *
 * The host waits a fixed budget for a verdict, and [HotSwanDeltaPoll.settleWatchedInstall] withholds it
 * until the installed body has run. Without this notice one slow run-loop turn could push an accepted
 * delta to the full leg, a warm restart after which every later delta is
 * [SUPERSEDED][HotSwanDeltaVerdict.SUPERSEDED]. It is not a [HotSwanDeltaVerdict], so no `when` over the
 * verdicts can map it to a success; the host treats it as "keep waiting", and an older host re-polls.
 *
 * @return `true` iff the notice is on disk at [path]; `false` just leaves the host on its fixed budget.
 */
internal fun hotSwanWriteDeltaPending(
    path: String? = hotSwanDeltaAckPath(),
    imageToken: String = HotSwanImageIdentity.token,
    atUnixMs: Long = hotSwanNowUnixMs(),
): Boolean = hotSwanWriteDeltaAckLine(
    line = "$HOTSWAN_DELTA_PENDING_TOKEN ${hotSwanSanitizeVerdictField(imageToken)} $atUnixMs",
    path = path,
    what = HOTSWAN_DELTA_PENDING_TOKEN,
)

/** Frozen wire token, mirrored by the host's `IOS_DELTA_PENDING_TOKEN` (a separate Gradle build). */
internal const val HOTSWAN_DELTA_PENDING_TOKEN: String = "delta-pending"

/**
 * Stages to `<path>.tmp`, then `rename(2)`s onto [path]. `rename` replaces atomically, so a reader never
 * sees a half-written line or a missing file (which the host reads as unproven). Failures are logged and
 * swallowed: a diagnostic write must never crash a working reload. [what] is for log lines only.
 */
@OptIn(BetaInteropApi::class)
private fun hotSwanWriteDeltaAckLine(line: String, path: String?, what: String): Boolean {
    val target = path ?: return false
    return try {
        val tmp = "$target.tmp"
        val bytes = line.encodeToByteArray()
        val staged = bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.convert())
        }.writeToFile(tmp, atomically = false)
        if (!staged) {
            NSLog("$TAG delta verdict: could not stage $tmp (verdict=$what)")
            return false
        }
        if (rename(tmp, target) != 0) {
            NSLog("$TAG delta verdict: rename $tmp -> $target failed (verdict=$what)")
            NSFileManager.defaultManager.removeItemAtPath(tmp, null)
            return false
        }
        NSLog("$TAG delta verdict $line -> $target")
        true
    } catch (t: Throwable) {
        NSLog("$TAG delta verdict: write failed (verdict=$what): ${t.message}")
        false
    }
}

/** `<verdict> <imageToken> <epochMillis>`; see [hotSwanDeliveryVerdictLine]. */
internal fun hotSwanDeltaVerdictLine(
    verdict: HotSwanDeltaVerdict,
    imageToken: String,
    atUnixMs: Long,
): String = "${verdict.token} ${hotSwanSanitizeVerdictField(imageToken)} $atUnixMs"

/**
 * Drops any delta verdict left in [path], like [hotSwanClearDeliveryVerdict]: a container that has just
 * started hosting has consumed nothing, so a leftover `delta-installed` would be a false success.
 */
internal fun hotSwanClearDeltaVerdict(path: String? = hotSwanDeltaAckPath()) {
    val target = path ?: return
    try {
        val fm = NSFileManager.defaultManager
        if (fm.fileExistsAtPath(target)) fm.removeItemAtPath(target, null)
        val tmp = "$target.tmp"
        if (fm.fileExistsAtPath(tmp)) fm.removeItemAtPath(tmp, null)
    } catch (t: Throwable) {
        NSLog("$TAG delta verdict: clear failed: ${t.message}")
    }
}
