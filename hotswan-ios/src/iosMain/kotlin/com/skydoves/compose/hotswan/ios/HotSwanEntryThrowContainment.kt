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

import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.Foundation.NSLog
import platform.UIKit.UIViewController
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv

// Warm-restart entry-throw containment, reload-image side.
//
// A Kotlin exception escaping a non-`@Throws` ObjC-exported function aborts the process inside that
// image (`Kotlin_ObjCExport_trapOnUndeclaredException`), so a throw from a reload image's entry
// must be caught in a Kotlin frame inside the reload image. [hotSwanContainEntryThrow] wraps the
// HotSwan-owned `ComposeUIViewController` construction and [hotSwanContainEntryBodyThrow] handles
// the compiler-installed catch around the whole entry body. Either one records the reason for the
// container through the process environment and returns a throwaway view controller; the container
// then abandons the delivered framework and the previous UI keeps rendering.
//
// Not covered: throws on threads the entry started or in lazily initialised globals touched later.
// In the baseline image both catchers are inert, so a genuine startup crash still crashes.

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Cross-image entry-threw flag: the reload image sets it when it contains a throw, and the
 * container's base image reads and clears it after the entry invoke. Kept in the C environment
 * because Kotlin/Native globals are per image. The value is a short sanitized reason.
 *
 * Wire constant shared across hotswan-ios builds in a version-skew reload; never rename it.
 */
internal const val HOTSWAN_ENTRY_THREW_ENV: String = "HOTSWAN_RELOAD_ENTRY_THREW"

/** Longest reason placed in the environment or logs: enough to name a cause, never a dump. */
private const val MAX_ENTRY_THROW_REASON_LENGTH = 240

/**
 * A single-line, bounded `"<Type>: <message>"` reason with control characters flattened, safe to
 * put in the environment and in `NSLog`.
 */
internal fun hotSwanSanitizeEntryThrowReason(typeName: String?, message: String?): String {
    val type = typeName?.takeIf { it.isNotBlank() } ?: "UnknownThrowable"
    val msg = message?.takeIf { it.isNotBlank() }?.map { if (it.isISOControl()) ' ' else it }
        ?.joinToString("")
    val joined = if (msg == null) type else "$type: $msg"
    return if (joined.length <= MAX_ENTRY_THROW_REASON_LENGTH) {
        joined
    } else {
        joined.take(MAX_ENTRY_THROW_REASON_LENGTH - 1) + "…"
    }
}

/**
 * Reload-image side: sets the entry-threw flag for the container. The health ledger is written by
 * the container instead, because this image's ledger is not the one the socket server reads.
 */
internal fun hotSwanRecordEntryThrowForContainer(
    reason: String,
    envKey: String = HOTSWAN_ENTRY_THREW_ENV,
) {
    if (setenv(envKey, reason, 1) != 0) {
        // Without the flag the container embeds a blank placeholder, so log the failure.
        hotSwanLogLiteral("$TAG entry-throw containment could not set $envKey — the container will not abandon this framework")
    }
}

/**
 * Container side: reads and clears the entry-threw flag (consume-once), returning the reason or
 * null.
 */
internal fun hotSwanConsumeEntryThrowFlag(envKey: String = HOTSWAN_ENTRY_THREW_ENV): String? {
    val value = getenv(envKey)?.toKString() ?: return null
    unsetenv(envKey)
    return value
}

/**
 * Builds the app's entry view controller, containing a throw when running in a reload image.
 *
 * In the baseline image this is a pass-through and throws propagate. In a reload image a throw is
 * logged, recorded via [hotSwanRecordEntryThrowForContainer], and a throwaway `UIViewController` is
 * returned for the export bridge; the container then abandons the framework without showing it.
 * [isReloadImage] and [envKey] are parameters for tests.
 */
internal fun hotSwanContainEntryThrow(
    isReloadImage: Boolean = hotSwanIsReloadImage(hotSwanOwnImagePath(), hotSwanDocumentsDirectory()),
    envKey: String = HOTSWAN_ENTRY_THREW_ENV,
    build: () -> UIViewController,
): UIViewController {
    // Diagnostic (HOTSWAN_DIAG): which image constructs the entry view controller.
    HotSwanReloadDiag.log("entry", "event=build isReloadImage=$isReloadImage")
    if (!isReloadImage) return build()
    return try {
        build()
    } catch (t: Throwable) {
        hotSwanReportContainedEntryThrow(t, envKey)
    }
}

/**
 * Shared containment action: logs the throw, publishes the reason for the container and returns the
 * throwaway view controller. Callers must only call it in a reload image.
 */
private fun hotSwanReportContainedEntryThrow(t: Throwable, envKey: String): UIViewController {
    val reason = hotSwanSanitizeEntryThrowReason(t::class.simpleName, t.message)
    HotSwanReloadDiag.log("entry", "event=threw reason=$reason")
    hotSwanLogLiteral(
        "$TAG RELOAD ENTRY THREW inside the reload image — contained Kotlin-side (the process " +
            "would otherwise abort at the ObjC-export bridge): $reason",
    )
    hotSwanRecordEntryThrowForContainer(reason, envKey)
    // Never shown: the container abandons the framework first. A plain UIViewController involves no
    // Compose or cinterop-duplicated classes.
    return UIViewController(nibName = null, bundle = null)
}

/**
 * Handler for the `catch` that `ComposeEntryRootWrapper` installs around the app's entire entry
 * body, so a throw from the app's own statements (for example DI setup such as `startKoin { }`) is
 * caught inside the entry instead of reaching the ObjC-export bridge:
 *
 * ```kotlin
 * fun MainViewController(): UIViewController {
 *     try {
 *         startKoin { … }
 *         return hotSwanHostInReloadContainer(hotSwanComposeUIViewController { App() }, …)
 *     } catch (t: Throwable) {
 *         return hotSwanContainEntryBodyThrow(t)
 *     }
 * }
 * ```
 *
 * A `@Throws` entry is not an option: Kotlin/Native would export it only as
 * `+<sel>AndReturnError:`, breaking the Swift call site.
 *
 * In the baseline image [t] is rethrown; in a reload image it is contained like
 * [hotSwanContainEntryThrow]. Public because the compiler calls it from the consumer's module, and
 * it takes exactly one parameter because the pass fills every regular parameter it finds.
 */
public fun hotSwanContainEntryBodyThrow(t: Throwable): UIViewController =
    hotSwanContainEntryBodyThrow(
        t = t,
        isReloadImage = hotSwanIsReloadImage(hotSwanOwnImagePath(), hotSwanDocumentsDirectory()),
        envKey = HOTSWAN_ENTRY_THREW_ENV,
    )

/** [hotSwanContainEntryBodyThrow] with injectable image check and env key, for tests. */
internal fun hotSwanContainEntryBodyThrow(
    t: Throwable,
    isReloadImage: Boolean,
    envKey: String,
): UIViewController {
    HotSwanReloadDiag.log("entry", "event=bodyThrew isReloadImage=$isReloadImage")
    // Baseline: rethrow.
    if (!isReloadImage) throw t
    return hotSwanReportContainedEntryThrow(t, envKey)
}
