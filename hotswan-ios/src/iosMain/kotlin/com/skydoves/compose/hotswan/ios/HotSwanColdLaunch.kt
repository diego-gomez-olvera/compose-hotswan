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

import com.skydoves.compose.hotswan.reload.HotSwanNativeDelta
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.posix.getenv
import platform.posix.setenv

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Process-wide cold-launch latch: the environment variable recording that this process already did
 * its cold-launch reset.
 *
 * A warm restart `dlopen`s a second Kotlin/Native image into the same process, and Kotlin globals
 * are per image, so a Kotlin flag would read unset in the new image and its root would delete the
 * state file it is about to restore from. The C environment is shared by all images and rebuilt on
 * every launch. The warm-restart marker cannot serve here because it is consumed by the first root.
 *
 * Wire constant read across hotswan-ios builds; never rename it. Any value, even empty, counts as
 * latched, which errs toward skipping a wipe rather than destroying live state.
 */
internal const val HOTSWAN_COLD_LAUNCH_LATCH: String = "HOTSWAN_COLD_LAUNCH_RESET_DONE"

/**
 * Size above which the save file means the cold-launch reset stopped running: `performSave()`
 * re-emits never-consumed entries forever, so the file only grows within a process. A tripwire, not
 * a limit; nothing is evicted because an orphan cannot be told from a screen not yet visited.
 */
private const val STATE_FILE_TRIPWIRE_BYTES: Int = 256 * 1024

/**
 * `Documents/`, or null when it cannot be resolved. No temp-directory fallback, unlike the
 * single-file paths: [hotSwanColdLaunchReset] bulk-deletes from this directory.
 */
internal fun hotSwanDocumentsDirectory(): String? =
  NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
    .firstOrNull() as? String

/**
 * Runs [hotSwanColdLaunchReset] at most once per process, bounding `hotswan_state.bin` growth.
 * Returns `true` only for the call that performed the reset; later calls, including from a reload
 * image, are no-ops (see [HOTSWAN_COLD_LAUNCH_LATCH]).
 *
 * Called from both the reload container and [HotSwanReloadableRoot], so apps without a container
 * still get the reset. Both run on the main thread; the latch is set before any deletion, so a race
 * can only miss a wipe, never repeat one.
 */
internal fun hotSwanColdLaunchResetOnce(
  stateFilePath: String = defaultHotSwanStateFilePath(),
  warmRestartMarkerPath: String? = hotSwanWarmRestartMarkerPath(),
  documentsPath: String? = hotSwanDocumentsDirectory(),
  latchKey: String = HOTSWAN_COLD_LAUNCH_LATCH,
): Boolean {
  if (getenv(latchKey) != null) return false
  // Latch first so a re-entrant call sees "already handled". A failed `setenv` would let a reload
  // image wipe live state, so log it.
  if (setenv(latchKey, "1", 1) != 0) {
    NSLog("$TAG COLD-LAUNCH could not set the process latch $latchKey — a reload may re-wipe state")
  }
  hotSwanColdLaunchReset(stateFilePath, warmRestartMarkerPath, documentsPath)
  return true
}

/**
 * The [hotSwanColdLaunchResetOnce] call made by [HotSwanReloadableRoot], scoped to the directory of
 * its [stateFilePath] (identical to `Documents/` for the default path).
 */
internal fun hotSwanColdLaunchResetForRoot(stateFilePath: String): Boolean {
  val dir = stateFilePath.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
  // Derive the marker file name from [hotSwanWarmRestartMarkerPath] so it is defined once.
  val markerName = hotSwanWarmRestartMarkerPath()?.substringAfterLast('/')
  return hotSwanColdLaunchResetOnce(
    stateFilePath = stateFilePath,
    warmRestartMarkerPath = if (dir != null && markerName != null) "$dir/$markerName" else null,
    documentsPath = dir,
  )
}

/**
 * Makes a fresh launch start from the statically linked baseline state and code:
 *  - deletes [stateFilePath], so a prior session's Compose state is not restored;
 *  - deletes a stale [warmRestartMarkerPath], so the crash-backstop window does not open at startup
 *    and mask a real startup crash;
 *  - purges `*.framework` payloads and `.stg_*` staging directories left in [documentsPath], so
 *    last session's reloaded code is not applied over the new baseline.
 *
 * Unconditional; production callers go through [hotSwanColdLaunchResetOnce].
 */
internal fun hotSwanColdLaunchReset(
  stateFilePath: String,
  warmRestartMarkerPath: String?,
  documentsPath: String?,
) {
  val fm = NSFileManager.defaultManager

  if (fm.fileExistsAtPath(stateFilePath)) {
    val ok = fm.removeItemAtPath(stateFilePath, null)
    NSLog("$TAG COLD-LAUNCH cleared stale state $stateFilePath ok=$ok")
  } else {
    NSLog("$TAG COLD-LAUNCH no stale state at $stateFilePath (fresh start)")
  }

  warmRestartMarkerPath?.let { marker ->
    if (fm.fileExistsAtPath(marker)) fm.removeItemAtPath(marker, null)
  }

  val docs = documentsPath ?: return
  // Provenance sidecars and reload deltas go with the payloads: a re-delivered framework of the
  // same name must not inherit a previous session's base identity.
  val stale = (fm.contentsOfDirectoryAtPath(docs, null)?.filterIsInstance<String>() ?: emptyList())
    .filter {
      it.endsWith(".framework") || it.startsWith(".stg_") ||
        it.endsWith(HOTSWAN_DELIVERY_BASE_SUFFIX) || it.endsWith(HotSwanNativeDelta.DELTA_SUFFIX)
    }
  for (name in stale) {
    val ok = fm.removeItemAtPath("$docs/$name", null)
    NSLog("$TAG COLD-LAUNCH purged stale reload payload $name ok=$ok")
  }

  // Delete a previous session's container presence marker, so its presence always refers to this
  // process (see [hotSwanContainerMarkerPath]).
  val containerMarker = "$docs/$HOTSWAN_CONTAINER_MARKER_NAME"
  if (fm.fileExistsAtPath(containerMarker)) {
    val ok = fm.removeItemAtPath(containerMarker, null)
    NSLog("$TAG COLD-LAUNCH cleared stale container marker ok=$ok")
  }
}

/**
 * A one-line warning when the encoded state exceeds [STATE_FILE_TRIPWIRE_BYTES], else `null`. Pure;
 * the caller reports it once.
 */
internal fun describeOversizedStateFile(byteCount: Int, keyCount: Int): String? {
  if (byteCount < STATE_FILE_TRIPWIRE_BYTES) return null
  return "saved-state file is ${byteCount / 1024} KB across $keyCount key(s) — far past the " +
    "${STATE_FILE_TRIPWIRE_BYTES / 1024} KB tripwire. `performSave()` re-emits restored-but-never-" +
    "consumed keys forever, and the only bound on that is the cold-launch reset, so this almost " +
    "certainly means the reset is not running. Fully quit and relaunch the app; if it persists, " +
    "delete Documents/hotswan_state.bin and file a HotSwan issue."
}
