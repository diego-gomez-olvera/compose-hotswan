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
package com.skydoves.compose.hotswan.ios

import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSLog
import platform.UIKit.UIViewController
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv

/** Unified log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Process-wide latch: "a reload container is already hosting in this process". An environment variable
 * because Kotlin/Native globals are per image and a warm restart loads a second image into the process.
 *
 * Cross-image wire constant: the base image writes it and a reload image (possibly from another
 * hotswan-ios build) reads it. Renaming it nests a second container inside the first.
 */
internal const val HOTSWAN_CONTAINER_LATCH: String = "HOTSWAN_RELOAD_CONTAINER_INSTALLED"

/**
 * Hosts [entryViewController] in a [hotSwanReloadContainerViewController], so an app with only the Gradle
 * plugin applied gets warm-restart reloads without any Swift. The compiler pass (`ComposeEntryRootWrapper`)
 * injects this around the app's entry, so
 *
 * ```kotlin
 * fun MainViewController(): UIViewController = ComposeUIViewController { App() }
 * ```
 *
 * becomes, at IR level, `hotSwanHostInReloadContainer(hotSwanComposeUIViewController { App() }, "Main_iosKt")`.
 *
 * The container takes the already-built view controller as its baseline; resolving the entry itself would
 * re-enter the entry function this call sits in. This is pure UIKit containment and adds no Compose group,
 * so composable keys (and `rememberSaveable` slots) do not move.
 *
 * The entry is returned unwrapped when running inside a reload image (wrapping there would nest one
 * container per reload), when a container already hosts this process (e.g. a second Compose entry or a
 * Swift-rooted container), or when the VC is already placed in a hierarchy. Only simulator builds contain
 * this call.
 *
 * @param entryViewController the entry's real view controller, already wrapped in `HotSwanReloadableRoot`.
 * @param entryFacade the Kotlin/Native file-facade class of the entry's file (`main.ios.kt` → `Main_iosKt`),
 *   used to resolve the entry inside a reload image.
 */
@OptIn(ExperimentalForeignApi::class)
public fun hotSwanHostInReloadContainer(
    entryViewController: UIViewController,
    entryFacade: String,
): UIViewController = hotSwanHostInReloadContainer(entryViewController, entryFacade, entryFunction = "")

/**
 * [hotSwanHostInReloadContainer], also given the entry function's name. A reload calls a zero-argument ObjC
 * class method on the entry facade whose selector derives from that name; without it the container has to
 * guess, and entries such as `ComposeEntryPoint` match no guess.
 *
 * A separate overload rather than a default parameter: Kotlin/Native exports no default-argument
 * overloads, and binaries built by an older compiler pass call the two-argument form.
 *
 * @param entryFunction the Kotlin name of the function whose body builds this entry (e.g.
 *   `"ComposeEntryPoint"`), or `""` when unknown.
 */
@OptIn(ExperimentalForeignApi::class)
public fun hotSwanHostInReloadContainer(
    entryViewController: UIViewController,
    entryFacade: String,
    entryFunction: String,
): UIViewController {
    val ownImage = hotSwanOwnImagePath()
    val isReloadImage = hotSwanIsReloadImage(ownImage, hotSwanDocumentsDirectory())
    // HOTSWAN_DIAG: logs every entry evaluation, so a warm restart shows up as a second image's line.
    HotSwanReloadDiag.log(
        "container",
        "event=entry isReloadImage=$isReloadImage entryFacade=$entryFacade " +
            "entryFunction=${entryFunction.ifEmpty { "<unknown>" }} ownImage=${ownImage ?: "<unknown>"}",
    )
    if (isReloadImage) {
        // A warm restart re-runs the entry inside the reload image; wrapping there would nest containers.
        NSLog("$TAG auto-container: RELOAD image ($ownImage) — entry returned unwrapped")
        return entryViewController
    }
    // One container per process. Only peek here: the factory below claims the slot, and a Swift-rooted
    // container has already claimed it by the time its baseline re-enters this function. Checked before
    // the placement guard, whose NO_CONTAINER verdict would be false while a container is hosting.
    if (hotSwanContainerSlotTaken()) {
        NSLog(
            "$TAG auto-container: a reload container already hosts this process — entry returned " +
                "unwrapped (only the FIRST Compose entry is hosted; entryFacade=$entryFacade)",
        )
        return entryViewController
    }
    // Never wrap a VC that already holds a hierarchy position: `addChildViewController` would tear it out.
    // Checked before the factory claims the slot, so this refusal does not use it up.
    if (!hotSwanShouldWrapEntry(
            hasParentViewController = entryViewController.parentViewController != null,
            hasAttachedSuperview = entryViewController.viewIfLoaded?.superview != null,
        )
    ) {
        NSLog(
            "$TAG auto-container: entry VC is ALREADY placed in a hierarchy — returned unwrapped to " +
                "preserve its position (warm restart unavailable for this entry; entryFacade=$entryFacade)",
        )
        // Nothing in this process will consume a delivery, so say so now; this also overwrites a stale
        // `consumed` left by a previous session.
        hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.NO_CONTAINER)
        return entryViewController
    }
    NSLog(
        "$TAG auto-container: hosting the Compose entry (entryFacade=$entryFacade, " +
            "entryFunction=${entryFunction.ifEmpty { "<unknown>" }}, image=$ownImage)",
    )
    return hotSwanReloadContainerViewController(entryFacade, entryFunction) { entryViewController }
}

/**
 * Whether [ownImagePath] (from `dladdr`) lies under [deliveryDirectory], i.e. is a `dlopen`ed reload image.
 * Exact, since the container opens reload images from that directory and every other image lives in the
 * app bundle. Unknown inputs count as the base image; the process latch still prevents nesting.
 */
internal fun hotSwanIsReloadImage(ownImagePath: String?, deliveryDirectory: String?): Boolean {
    if (ownImagePath.isNullOrEmpty() || deliveryDirectory.isNullOrEmpty()) return false
    // Trailing separator required: `…/Documents2/x` must not count as inside `…/Documents`.
    return ownImagePath.startsWith(deliveryDirectory.trimEnd('/') + "/")
}

/**
 * Claims the process container slot; `true` only for the first claimant. The winner is the one container
 * with global effect: the poll timer, the `loaded` map, `dlopen`s, the presence marker and the `.ack`
 * writer (a second writer could erase a published verdict). A loser still renders its baseline but
 * installs no timer ([HotSwanReloadContainerViewController.hosting]).
 *
 * Called by the container factories ([hotSwanReloadContainerViewController]), the one path every
 * container takes. A failed `setenv` still counts as a claim: refusing would silently disable warm restart.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun hotSwanClaimContainerSlot(latchKey: String = HOTSWAN_CONTAINER_LATCH): Boolean {
    if (hotSwanContainerSlotTaken(latchKey)) return false
    if (setenv(latchKey, "1", 1) != 0) {
        NSLog("$TAG auto-container: could not set the process latch $latchKey — hosting anyway")
    }
    return true
}

/** Whether the process container slot is already claimed, without claiming it. */
@OptIn(ExperimentalForeignApi::class)
internal fun hotSwanContainerSlotTaken(latchKey: String = HOTSWAN_CONTAINER_LATCH): Boolean =
    getenv(latchKey) != null

/** Test-only: releases the process container slot. Never call at runtime. */
@OptIn(ExperimentalForeignApi::class)
internal fun hotSwanReleaseContainerSlotForTest(latchKey: String = HOTSWAN_CONTAINER_LATCH) {
    unsetenv(latchKey)
}

// Placement decisions that keep the container from moving the hosted VC, as pure functions for testing.

/**
 * Whether to wrap this entry VC: only when it is free-standing (no parent, view in no superview), so the
 * container can take the slot the host has not assigned yet.
 */
internal fun hotSwanShouldWrapEntry(
    hasParentViewController: Boolean,
    hasAttachedSuperview: Boolean,
): Boolean = !hasParentViewController && !hasAttachedSuperview

/** Where a live container sits, known only after the host has placed it. */
internal enum class HotSwanContainerPlacement {
    /** Not yet knowable (detached: no window, no parent VC, no superview). Ask again on a later layout. */
    UNDECIDED,

    /** The container is the window's root view controller: opaque black backdrop, bounds-filling child. */
    FULL_SCREEN_ROOT,

    /**
     * The container sits inside host chrome (a nav/tab/hosting controller or a plain superview). It must be
     * transparent and positionally inert: keep the host-assigned slot and paint no backdrop.
     */
    EMBEDDED_IN_PLACE,
}

/**
 * Window root wins outright (even with a transient parent or superview); a parent VC or a non-window
 * superview means embedded; otherwise the container is not attached yet and the caller asks again later.
 */
internal fun hotSwanDecideContainerPlacement(
    isWindowRoot: Boolean,
    hasParentViewController: Boolean,
    hasNonWindowSuperview: Boolean,
): HotSwanContainerPlacement = when {
    isWindowRoot -> HotSwanContainerPlacement.FULL_SCREEN_ROOT
    hasParentViewController || hasNonWindowSuperview -> HotSwanContainerPlacement.EMBEDDED_IN_PLACE
    else -> HotSwanContainerPlacement.UNDECIDED
}
