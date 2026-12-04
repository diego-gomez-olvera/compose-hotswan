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

import com.skydoves.compose.hotswan.reload.CrossImageContainments
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv

/**
 * C environment variable holding the process-wide containment ledger.
 *
 * After a warm restart the new image's server answers health polls, while the container keeps
 * running in the base image; a ledger in a Kotlin global (per image) would never be read. The C
 * environment is shared by all images, like [HOTSWAN_ENTRY_THREW_ENV].
 *
 * Wire constant read across hotswan-ios builds; never change its name or value shape
 * `<count>|<lastAtUnixMs>|<key>` (the free-form key last, so a `|` in it cannot break parsing). An
 * unparseable value reads as absent.
 */
internal const val HOTSWAN_CONTAINMENTS_ENV: String = "HOTSWAN_RELOAD_CONTAINMENTS"

/** Longest key kept in the environment value: enough to name any cause, never a dump. */
private const val MAX_CONTAINMENT_KEY_LENGTH = 160

/** Formats one ledger value, flattening the key to one bounded line. */
internal fun hotSwanEncodeContainmentLedger(count: Long, lastAtUnixMs: Long, key: String): String {
  val flattened = key.map { if (it.isISOControl()) ' ' else it }.joinToString("")
  val bounded = if (flattened.length <= MAX_CONTAINMENT_KEY_LENGTH) {
    flattened
  } else {
    flattened.take(MAX_CONTAINMENT_KEY_LENGTH - 1) + "…"
  }
  return "$count|$lastAtUnixMs|$bounded"
}

/**
 * Parses a ledger value, or returns null when absent, malformed or empty. Tolerant, because a value
 * from another hotswan-ios build must read as "no records", not as an error.
 */
internal fun hotSwanParseContainmentLedger(raw: String?): CrossImageContainments? {
  val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val firstBar = value.indexOf('|')
  if (firstBar <= 0) return null
  val secondBar = value.indexOf('|', firstBar + 1)
  if (secondBar < 0) return null
  val count = value.substring(0, firstBar).toLongOrNull() ?: return null
  val atUnixMs = value.substring(firstBar + 1, secondBar).toLongOrNull() ?: return null
  val key = value.substring(secondBar + 1)
  if (count <= 0L || key.isEmpty()) return null
  return CrossImageContainments(count = count, lastKey = key, lastAtUnixMs = atUnixMs)
}

/**
 * Records one containment for every image to read: increments the count and replaces the last
 * event. Not atomic; writers run on the main run loop and a lost update only undercounts a
 * diagnostic.
 */
internal fun hotSwanRecordCrossImageContainment(
  key: String,
  atUnixMs: Long,
  envKey: String = HOTSWAN_CONTAINMENTS_ENV,
) {
  val previous = hotSwanParseContainmentLedger(getenv(envKey)?.toKString())
  val value = hotSwanEncodeContainmentLedger(
    count = (previous?.count ?: 0L) + 1L,
    lastAtUnixMs = atUnixMs,
    key = key,
  )
  if (setenv(envKey, value, 1) != 0) {
    // Log so a missing ledger entry is attributable.
    hotSwanLogLiteral(
      "HOTSWAN could not record the cross-image containment in \$$envKey — " +
        "/api/reload-health will under-report by one ($key)",
    )
  }
}

/** Reads the process-wide ledger; installed as the reader in `IosReloadHealthRecorder`. */
internal fun hotSwanReadCrossImageContainments(
  envKey: String = HOTSWAN_CONTAINMENTS_ENV,
): CrossImageContainments? = hotSwanParseContainmentLedger(getenv(envKey)?.toKString())

/** Test-only: drop the process-wide ledger so one test's records cannot leak into the next. */
internal fun hotSwanClearCrossImageContainments(envKey: String = HOTSWAN_CONTAINMENTS_ENV) {
  unsetenv(envKey)
}
