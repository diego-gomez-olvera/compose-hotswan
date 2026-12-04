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

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSLog
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile

/** Unified log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Whether a delivered framework still belongs to this build of the app.
 *
 * Deliveries in `Documents/` outlive a rebuild, and the container's poll picks the newest unloaded one
 * regardless of which build it targeted, so a stale delivery could replace freshly compiled code. The
 * cold-launch purge ([hotSwanColdLaunchReset]) usually removes such files, but it is best-effort, runs at
 * most once per process, and says nothing about frameworks that arrive later; this gate is the check.
 *
 *  1. Identity ([HotSwanDeliveryProvenance.ForeignBase]): a delivery adopted under a different base stamp
 *     was compiled against a different build.
 *  2. Ordering ([HotSwanDeliveryProvenance.BaseIsNewer]): deliveries are written into a running app, so a
 *     base image newer than the delivery means the developer rebuilt. Needs no sidecar.
 *
 * Both fail open on missing information: a reload runtime must never refuse pushes because it could not
 * read a diagnostic file.
 */
internal sealed interface HotSwanDeliveryProvenance {

    /** Nothing contradicts this delivery's provenance: `dlopen` it. */
    data object Adopt : HotSwanDeliveryProvenance

    /** Adopted under base stamp [recorded], but this process is [current]: a different build. */
    data class ForeignBase(val recorded: String, val current: String) : HotSwanDeliveryProvenance

    /** The base image was built after the delivery was written. Times are epoch seconds. */
    data class BaseIsNewer(val baseBuiltAt: Double, val deliveredAt: Double) : HotSwanDeliveryProvenance
}

/**
 * The base app image a delivery's provenance is checked against.
 *
 * @param stamp a whitespace-free, per-build identity (see [hotSwanBaseImageStamp]).
 * @param builtAtEpochSeconds the base Mach-O's modification time, i.e. when it was linked/installed.
 */
internal data class HotSwanBaseImage(val stamp: String, val builtAtEpochSeconds: Double)

/** File-name suffix of a delivery's provenance sidecar: `<name>.framework.hotswan-base`. */
internal const val HOTSWAN_DELIVERY_BASE_SUFFIX: String = ".hotswan-base"

/**
 * The provenance sidecar's path for [frameworkName]: a sibling of the bundle, because the host replaces
 * the bundle directory wholesale on redelivery.
 */
internal fun hotSwanDeliveryBaseStampPath(documentsPath: String, frameworkName: String): String =
    "$documentsPath/$frameworkName$HOTSWAN_DELIVERY_BASE_SUFFIX"

/**
 * Whether [name] is a delivered reload payload, the only thing [hotSwanReclaimDelivery] may delete
 * recursively (`Documents/` also holds the saved state and port file). Excludes `.stg_` staging
 * directories, which the host is still writing.
 */
internal fun hotSwanIsReclaimableDelivery(name: String): Boolean =
    name.endsWith(".framework") && !name.startsWith(".stg_") && name != ".framework"

/**
 * Deletes a delivered framework and its sidecar, bounding `Documents/` growth during a session (every
 * full reload adds a uniquely named framework). Safe even for the live image: only the Mach-O is read,
 * via `dlopen`, and unlinking a mapped file keeps the mapping valid. Collision detection is unaffected,
 * since `loaded` is in memory.
 *
 * The sidecar is deleted second, so a failure never leaves a sidecar without its bundle. Best-effort;
 * returns `true` iff the payload is gone.
 */
internal fun hotSwanReclaimDelivery(documentsPath: String, frameworkName: String): Boolean {
    if (!hotSwanIsReclaimableDelivery(frameworkName)) {
        NSLog("$TAG delivery reclaim: refusing to delete `$frameworkName` — not a delivered framework")
        return false
    }
    val fm = NSFileManager.defaultManager
    val bundle = "$documentsPath/$frameworkName"
    val removed = try {
        !fm.fileExistsAtPath(bundle) || fm.removeItemAtPath(bundle, null)
    } catch (t: Throwable) {
        NSLog("$TAG delivery reclaim: could not delete $bundle: ${t.message}")
        false
    }
    if (removed) {
        try {
            val stamp = hotSwanDeliveryBaseStampPath(documentsPath, frameworkName)
            if (fm.fileExistsAtPath(stamp)) fm.removeItemAtPath(stamp, null)
        } catch (t: Throwable) {
            NSLog("$TAG delivery reclaim: could not delete the sidecar of $frameworkName: ${t.message}")
        }
    }
    NSLog("$TAG RECLAIMED $frameworkName (its image stays mapped; the bytes on disk do not) ok=$removed")
    return removed
}

/**
 * A per-build identity of the image at [imagePath]: file name, size and mtime. Not a content hash, since
 * the base image is large and this runs before the first frame; any relink moves the mtime. Whitespace is
 * collapsed because the stamp is read back as one token (`My App.debug.dylib` is a valid name).
 */
internal fun hotSwanBaseImageStamp(imagePath: String, sizeBytes: Long, modifiedAtEpochSeconds: Double): String =
    hotSwanSanitizeVerdictField(imagePath.substringAfterLast('/')) +
        ":$sizeBytes:${(modifiedAtEpochSeconds * 1000.0).toLong()}"

/**
 * This process's base image, or `null` when unknown (the gate then fails open). [hotSwanOwnImagePath]
 * names the Mach-O this Kotlin code was linked into, whether the executable, a framework or a
 * `<App>.debug.dylib`.
 */
internal fun hotSwanBaseImage(imagePath: String? = hotSwanOwnImagePath()): HotSwanBaseImage? {
    val path = imagePath ?: return null
    val attrs = try {
        NSFileManager.defaultManager.attributesOfItemAtPath(path, null) as? Map<*, *>
    } catch (t: Throwable) {
        NSLog("$TAG delivery provenance: could not stat the base image $path: ${t.message}")
        null
    } ?: return null
    val modifiedAt = (attrs[NSFileModificationDate] as? NSDate)?.timeIntervalSince1970 ?: return null
    // Kotlin/Native bridges an `NSNumber` to whichever Kotlin type it was boxed as, so accept them all.
    val size = when (val raw = attrs[NSFileSize]) {
        is Long -> raw
        is Int -> raw.toLong()
        is ULong -> raw.toLong()
        is Double -> raw.toLong()
        else -> null
    } ?: return null
    return HotSwanBaseImage(hotSwanBaseImageStamp(path, size, modifiedAt), modifiedAt)
}

/**
 * The verdict as a pure function, so the decision table is unit-tested.
 *
 * @param deliveredAtEpochSeconds the delivered Mach-O's modification time (not the directory's, which
 *   moves whenever an entry in it is written).
 * @param base this process's base image, or `null` when unknown.
 * @param recordedBaseStamp the stamp in the delivery's sidecar, or `null` when there is none.
 */
internal fun hotSwanJudgeDelivery(
    deliveredAtEpochSeconds: Double,
    base: HotSwanBaseImage?,
    recordedBaseStamp: String?,
): HotSwanDeliveryProvenance {
    // Unknown base: fail open.
    val current = base ?: return HotSwanDeliveryProvenance.Adopt
    // Identity first: positive evidence, while ordering infers from two clocks.
    val recorded = recordedBaseStamp?.trim()?.takeIf { it.isNotEmpty() }
    if (recorded != null && recorded != current.stamp) {
        return HotSwanDeliveryProvenance.ForeignBase(recorded, current.stamp)
    }
    // Strict and without tolerance: the same second is not evidence, and a real rebuild moves by minutes.
    if (current.builtAtEpochSeconds > deliveredAtEpochSeconds) {
        return HotSwanDeliveryProvenance.BaseIsNewer(current.builtAtEpochSeconds, deliveredAtEpochSeconds)
    }
    return HotSwanDeliveryProvenance.Adopt
}

/** The refusal for the developer: what was refused, the evidence, and what to do. */
internal fun hotSwanDescribeProvenanceRefusal(
    frameworkName: String,
    provenance: HotSwanDeliveryProvenance,
): String = when (provenance) {
    is HotSwanDeliveryProvenance.Adopt -> "$frameworkName is current"
    is HotSwanDeliveryProvenance.ForeignBase ->
        "$frameworkName was hot-reloaded into a DIFFERENT build of this app " +
            "(delivered against base ${provenance.recorded}, this app is ${provenance.current}). " +
            "It is not your current code, so it was NOT applied — save a file to reload this build."
    is HotSwanDeliveryProvenance.BaseIsNewer ->
        "$frameworkName is OLDER than the app you just built " +
            "(app linked at ${provenance.baseBuiltAt.toLong()}s, reload delivered at " +
            "${provenance.deliveredAt.toLong()}s). A hot reload from a previous session does not survive " +
            "a rebuild, so it was NOT applied — you are running your own code. Save a file to reload it."
}

/**
 * The name-collision refusal for the device log (see [HotSwanDeliveryVerdict.NAME_COLLISION]), with the
 * remedy for both IDE and CLI users.
 */
internal fun hotSwanDescribeNameCollision(frameworkName: String): String =
    "$frameworkName was ALREADY loaded by this app process, and a DIFFERENT framework has since been " +
        "delivered under that same name. iOS cannot unload an image and Kotlin/Native bakes the exported " +
        "ObjC class prefix from the base name, so opening it would resolve the FIRST image's classes and " +
        "render stale code. It was NOT applied. Every reload needs a base name this process has never " +
        "seen: the IDE mints one per reload, and on the CLI pass " +
        "-PhotswanIosBaseName=hotswanreload\$(date +%s). Relaunching the app clears the used-name set."

/** The stamp recorded beside a delivery, or `null` when there is none or it cannot be read. Total. */
internal fun hotSwanReadDeliveryBaseStamp(path: String): String? = try {
    NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
} catch (t: Throwable) {
    NSLog("$TAG delivery provenance: could not read $path: ${t.message}")
    null
}

/**
 * Records the base image [stamp] beside a delivery for later launches. Best-effort and never throws: a
 * failed write only leaves the ordering check.
 */
@OptIn(BetaInteropApi::class)
internal fun hotSwanRecordDeliveryBaseStamp(path: String, stamp: String): Boolean = try {
    val bytes = stamp.encodeToByteArray()
    val ok = bytes.usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = bytes.size.convert())
    }.writeToFile(path, atomically = true)
    if (!ok) NSLog("$TAG delivery provenance: could not record the base stamp at $path")
    ok
} catch (t: Throwable) {
    NSLog("$TAG delivery provenance: recording the base stamp at $path failed: ${t.message}")
    false
}

/**
 * Modification time of [path] in epoch seconds, or `0.0` when unreadable (matching
 * [HotSwanReloadContainerViewController.mtime]). Against a base image with a readable time the gate then
 * refuses: an undated delivery cannot be shown to be current.
 */
internal fun hotSwanFileModifiedAt(path: String): Double {
    val attrs = try {
        NSFileManager.defaultManager.attributesOfItemAtPath(path, null) as? Map<*, *>
    } catch (_: Throwable) {
        null
    }
    return (attrs?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970 ?: 0.0
}

