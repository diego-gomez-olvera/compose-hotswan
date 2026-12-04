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

import com.skydoves.compose.hotswan.reload.HotSwanImageIdentity
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.posix.rename

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * What became of a framework the host copied into `Documents`.
 *
 * The container presence marker only says a container exists; treating it as success would make the
 * host print `hotswan-ios: delivered` and promote the gate baseline for edits that never reached
 * the screen. The container therefore writes one verdict per delivery to a file in `Documents` (the
 * only channel the host and simulator share), on every terminal path, because the host treats a
 * missing verdict as unproven. A failed `dlopen` reports [ENTRY_MISSING]; the device log tells the
 * two apart.
 *
 * [NO_CONTAINER] is written at launch by [hotSwanHostInReloadContainer] when it declines to wrap an
 * entry that is already in a view hierarchy. Tokens are a wire contract with the host; never rename
 * them.
 */
public enum class HotSwanDeliveryVerdict(public val token: String) {

    /** The delivered framework was `dlopen`ed, its entry resolved, and the new VC is on screen. */
    CONSUMED("consumed"),

    /** No container is hosting this process, so a delivered framework will never be loaded. */
    NO_CONTAINER("no-container"),

    /** The framework did not load, or loaded and exposed no callable zero-argument reload entry. */
    ENTRY_MISSING("entry-missing"),

    /** The entry threw: the delivery was abandoned, the previous UI generation kept. */
    ENTRY_THREW("entry-threw"),

    /** The entry resolved, but embedding its view controller threw; the old VC was kept. */
    EMBED_FAILED("embed-failed"),

    /**
     * The delivery failed its provenance check (it belongs to another build) and was never opened.
     * See [HotSwanDeliveryProvenance]. A host that does not know this token reads it as not proven,
     * never as success.
     */
    STALE_DELIVERY("stale-delivery"),

    /**
     * A framework with this base name was already handled in this process, so the new delivery was
     * dropped unopened. iOS `dlclose` is a no-op and the exported ObjC class prefix derives from
     * the base name, so loading it would resolve to the old classes and show stale code. The host
     * must use a new base name (including a CLI user's `-PhotswanIosBaseName`).
     */
    NAME_COLLISION("name-collision"),
}

/** File name (not path) of the delivery-verdict file. See [hotSwanContainerAckPath]. */
public const val HOTSWAN_CONTAINER_ACK_NAME: String = "$HOTSWAN_CONTAINER_MARKER_NAME.ack"

/**
 * Path of the delivery-verdict file: the presence marker's path plus `.ack`, so both always live in
 * the same directory.
 */
public fun hotSwanContainerAckPath(): String? =
    hotSwanContainerMarkerPath()?.let { it + ".ack" }

/**
 * The verdict line: `<verdict> <imageToken> <epochMillis>`, exactly three whitespace-separated
 * tokens and no trailing newline. The image token embeds the Mach-O file name, which can contain
 * spaces (`My App.debug.dylib`), so it is sanitized to keep the field count at three.
 */
internal fun hotSwanDeliveryVerdictLine(
    verdict: HotSwanDeliveryVerdict,
    imageToken: String,
    atUnixMs: Long,
): String = "${verdict.token} ${hotSwanSanitizeVerdictField(imageToken)} $atUnixMs"

/** One whitespace-free field: whitespace runs collapse to `_`, and blank becomes a placeholder. */
internal fun hotSwanSanitizeVerdictField(raw: String): String {
    val collapsed = raw.trim().replace(Regex("\\s+"), "_")
    return collapsed.ifEmpty { "<unknown-image>" }
}

/**
 * Writes one delivery verdict atomically and without throwing: the line is staged in `<path>.tmp`
 * and moved with POSIX `rename(2)`, so the file is never half-written or momentarily absent.
 * Failures are logged, never thrown, because this runs on paths where the reload has already
 * failed.
 *
 * @return `true` if the verdict is on disk at [path].
 */
@OptIn(BetaInteropApi::class)
internal fun hotSwanWriteDeliveryVerdict(
    verdict: HotSwanDeliveryVerdict,
    path: String? = hotSwanContainerAckPath(),
    imageToken: String = HotSwanImageIdentity.token,
    atUnixMs: Long = hotSwanNowUnixMs(),
): Boolean {
    val target = path ?: return false
    return try {
        val line = hotSwanDeliveryVerdictLine(verdict, imageToken, atUnixMs)
        val tmp = "$target.tmp"
        val bytes = line.encodeToByteArray()
        val staged = bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.convert())
        }.writeToFile(tmp, atomically = false)
        if (!staged) {
            NSLog("$TAG delivery verdict: could not stage $tmp (verdict=${verdict.token})")
            return false
        }
        if (rename(tmp, target) != 0) {
            NSLog("$TAG delivery verdict: rename $tmp -> $target failed (verdict=${verdict.token})")
            NSFileManager.defaultManager.removeItemAtPath(tmp, null)
            return false
        }
        NSLog("$TAG delivery verdict $line -> $target")
        true
    } catch (t: Throwable) {
        NSLog("$TAG delivery verdict: write failed (verdict=${verdict.token}): ${t.message}")
        false
    }
}

/**
 * Deletes any verdict left at [path]. Called once per process by the container when it publishes
 * its presence marker; not part of [hotSwanColdLaunchReset], which can run after the entry and
 * would erase a fresh [HotSwanDeliveryVerdict.NO_CONTAINER] verdict.
 */
internal fun hotSwanClearDeliveryVerdict(path: String? = hotSwanContainerAckPath()) {
    val target = path ?: return
    try {
        val fm = NSFileManager.defaultManager
        if (fm.fileExistsAtPath(target)) fm.removeItemAtPath(target, null)
        // Also the staging file, in case a crash happened between stage and rename.
        val tmp = "$target.tmp"
        if (fm.fileExistsAtPath(tmp)) fm.removeItemAtPath(tmp, null)
    } catch (t: Throwable) {
        NSLog("$TAG delivery verdict: clear failed: ${t.message}")
    }
}

/** Wall-clock epoch millis, shared so every verdict and log line uses the same unit. */
internal fun hotSwanNowUnixMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()
