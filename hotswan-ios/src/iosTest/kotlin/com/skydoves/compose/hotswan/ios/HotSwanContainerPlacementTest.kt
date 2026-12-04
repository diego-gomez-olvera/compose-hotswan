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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIColor
import platform.UIKit.UINavigationController
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
// ObjC *category* methods (UIViewController containment) are KN top-level extensions -> import.
import platform.UIKit.addChildViewController

/**
 * The auto-container must not alter the hosted VC's place in the view-controller hierarchy, and must not
 * perform a full-screen takeover in embedded shapes.
 *
 * Pinned here:
 *  - the two placement decisions as pure functions (full truth tables);
 *  - the container's application of the decision (root = byte-identical opaque backdrop; embedded =
 *    transparent, latched once);
 *  - the wrap-refusal for a VC that already holds a hierarchy position (wrapping it would rip it out);
 *  - the real-UIKit reading of the two shapes (a window-rooted container, a nav-embedded container).
 *
 * Limit: whether nav/tab chrome visually survives around an embedded container, and whether the
 * back-gesture maps correctly (Compose MP hard-codes a zero top-left offset for the main scene), is real
 * UIKit/Compose rendering behaviour that only a simulator or device run can show (a vanished tab bar is the
 * signal).
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class HotSwanContainerPlacementTest {

    // ── decision 1: should the entry be wrapped at all? ────────────────────────────────────────────

    @Test
    fun onlyAFreeStandingEntryVcIsWrapped() {
        // (hasParentViewController, hasAttachedSuperview): full table. Anything already positioned
        // must be left alone: `addChildViewController` on it would tear it out of its live position.
        assertTrue(hotSwanShouldWrapEntry(hasParentViewController = false, hasAttachedSuperview = false))
        assertFalse(hotSwanShouldWrapEntry(hasParentViewController = true, hasAttachedSuperview = false))
        assertFalse(hotSwanShouldWrapEntry(hasParentViewController = false, hasAttachedSuperview = true))
        assertFalse(hotSwanShouldWrapEntry(hasParentViewController = true, hasAttachedSuperview = true))
    }

    @Test
    fun aPreParentedEntryIsReturnedUnwrappedByTheRealHostCall() {
        // Through the real public entry point. The slot is only peeked at in this function (it is claimed by
        // the container factories), so no refusal here can burn it, which is why this test may run in any
        // order, with the slot free or taken.
        val parent = UIViewController(nibName = null, bundle = null)
        val child = UIViewController(nibName = null, bundle = null)
        parent.addChildViewController(child)
        assertSame(
            child,
            hotSwanHostInReloadContainer(child, "PreParentedKt", "PreParented"),
            "a VC with a parent must come back unwrapped, in place",
        )
    }

    @Test
    fun anEntryWhoseViewIsAlreadyInASuperviewIsReturnedUnwrapped() {
        // The view-only interop shape (host did `addSubview` without `addChild`).
        val host = UIViewController(nibName = null, bundle = null)
        val entry = UIViewController(nibName = null, bundle = null)
        host.view.addSubview(entry.view)
        assertSame(entry, hotSwanHostInReloadContainer(entry, "PreAttachedKt", "PreAttached"))
    }

    // ── decision 2: root vs embedded, the full truth table ─────────────────────────────────────────

    @Test
    fun windowRootAlwaysWinsAndKeepsTheFullScreenPath() {
        // The one shape where full-screen root behaviour is exactly right must stay byte-identical, even if
        // UIKit also reports a transient parent/superview fact during attachment.
        for (parent in listOf(false, true)) {
            for (superview in listOf(false, true)) {
                assertEquals(
                    HotSwanContainerPlacement.FULL_SCREEN_ROOT,
                    hotSwanDecideContainerPlacement(
                        isWindowRoot = true,
                        hasParentViewController = parent,
                        hasNonWindowSuperview = superview,
                    ),
                    "isWindowRoot must win over (parent=$parent, superview=$superview)",
                )
            }
        }
    }

    @Test
    fun eitherEmbeddingSignalMeansEmbeddedInPlace() {
        assertEquals(
            HotSwanContainerPlacement.EMBEDDED_IN_PLACE,
            hotSwanDecideContainerPlacement(false, hasParentViewController = true, hasNonWindowSuperview = false),
            "a containment parent (nav/tab/hosting) is an embedded shape",
        )
        assertEquals(
            HotSwanContainerPlacement.EMBEDDED_IN_PLACE,
            hotSwanDecideContainerPlacement(false, hasParentViewController = false, hasNonWindowSuperview = true),
            "a plain-superview embed without addChild is an embedded shape too",
        )
        assertEquals(
            HotSwanContainerPlacement.EMBEDDED_IN_PLACE,
            hotSwanDecideContainerPlacement(false, hasParentViewController = true, hasNonWindowSuperview = true),
        )
    }

    @Test
    fun aDetachedContainerStaysUndecidedRatherThanGuessing() {
        assertEquals(
            HotSwanContainerPlacement.UNDECIDED,
            hotSwanDecideContainerPlacement(false, hasParentViewController = false, hasNonWindowSuperview = false),
            "no window, no parent, no superview — the answer is 'ask again on the next layout'",
        )
    }

    // ── the container's application of the decision ────────────────────────────────────────────────

    @Test
    fun embeddedPlacementClearsTheBackdropAndLatches() {
        val container = HotSwanReloadContainerViewController()
        container.view // viewDidLoad paints the (root-shape) opaque backdrop
        assertEquals(UIColor.blackColor, container.view.backgroundColor, "pre-decision default is the harness black")
        assertEquals(HotSwanContainerPlacement.UNDECIDED, container.placement)

        // `UNDECIDED` is a deferral, not a decision.
        container.applyPlacementIfDecided(HotSwanContainerPlacement.UNDECIDED)
        assertEquals(HotSwanContainerPlacement.UNDECIDED, container.placement)
        assertEquals(UIColor.blackColor, container.view.backgroundColor)

        // `EMBEDDED_IN_PLACE`: transparent, positionally inert, no full-screen takeover paint in host chrome.
        container.applyPlacementIfDecided(HotSwanContainerPlacement.EMBEDDED_IN_PLACE)
        assertEquals(HotSwanContainerPlacement.EMBEDDED_IN_PLACE, container.placement)
        assertEquals(UIColor.clearColor, container.view.backgroundColor)
        assertFalse(container.view.opaque)

        // Latched: a later (contradictory) reading must not flip the backdrop under the hosted UI.
        container.applyPlacementIfDecided(HotSwanContainerPlacement.FULL_SCREEN_ROOT)
        assertEquals(HotSwanContainerPlacement.EMBEDDED_IN_PLACE, container.placement)
        assertEquals(UIColor.clearColor, container.view.backgroundColor)
    }

    @Test
    fun fullScreenRootPlacementKeepsTheDefaultOpaqueBackdrop() {
        val container = HotSwanReloadContainerViewController()
        container.view
        container.applyPlacementIfDecided(HotSwanContainerPlacement.FULL_SCREEN_ROOT)
        assertEquals(HotSwanContainerPlacement.FULL_SCREEN_ROOT, container.placement)
        assertEquals(
            UIColor.blackColor, container.view.backgroundColor,
            "the window-root shape (the container owns the whole window) must keep its opaque backdrop",
        )
        assertTrue(container.view.opaque)
    }

    // ── the two shapes read back from real UIKit ───────────────────────────────────────────────────

    @Test
    fun aNavEmbeddedContainerIsDecidedEmbeddedFromRealUIKitFacts() {
        // A Compose VC inside a UINavigationController inside a UITabBarController, reduced to the
        // deterministic containment fact a headless test can build: the nav parents its root VC immediately.
        // The layout pass is the production decision seam.
        val container = HotSwanReloadContainerViewController()
        UINavigationController(rootViewController = container)
        container.view.layoutIfNeeded()
        assertEquals(
            HotSwanContainerPlacement.EMBEDDED_IN_PLACE, container.placement,
            "a nav-parented container must decide EMBEDDED on its first layout",
        )
        assertEquals(UIColor.clearColor, container.view.backgroundColor)
    }

    @Test
    fun aWindowRootContainerIsDecidedFullScreenFromRealUIKitFacts() {
        val container = HotSwanReloadContainerViewController()
        val window = UIWindow(frame = CGRectMake(0.0, 0.0, 390.0, 844.0))
        window.rootViewController = container
        // Attach the root view the way the window would on becoming key, without making a test window
        // key over the host app's.
        window.addSubview(container.view)
        container.view.layoutIfNeeded()
        assertEquals(
            HotSwanContainerPlacement.FULL_SCREEN_ROOT, container.placement,
            "the window-root container must decide FULL_SCREEN_ROOT on its first layout",
        )
        assertEquals(UIColor.blackColor, container.view.backgroundColor, "root behaviour byte-identical")
        window.rootViewController = null
        container.view.removeFromSuperview()
    }
}
