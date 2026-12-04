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

import com.skydoves.compose.hotswan.reload.IosReloadHealthRecorder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.UIKit.UIViewController
// UIViewController containment is an ObjC *category* -> a KN top-level extension needing an import.
import platform.UIKit.childViewControllers

/**
 * The container half of entry-throw containment
 * ([HotSwanReloadContainerViewController.applyEntryResolution]), driven directly so no real `dlopen` is
 * needed:
 *
 *  - a delivery whose entry threw is abandoned: nothing embeds, the previous UI generation stays, the
 *    warm-restart marker is not dropped, and the containment lands in the same health ledger the crash
 *    backstop writes;
 *  - the failure does not wedge anything: a later delivery with a good entry still embeds;
 *  - the no-throw path stays byte-identical: resolve → marker → embed → swap.
 *
 * (That a real reload image's throw arrives as [HotSwanEntryResolution.EntryThrew] is covered by the
 * containment and error-bridge tests; the true cross-image abort needs a simulator or device run.)
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class HotSwanWarmRestartContainmentTest {

    /**
     * Both halves of the containment channel start clean, and the process-wide one is wired exactly as
     * `HotSwanReloadServer.ensureStarted` wires it in production: that reader is what lets whichever image
     * owns the port file report a containment recorded by the container's (base) image.
     */
    @BeforeTest
    fun armTheContainmentChannel() {
        hotSwanClearCrossImageContainments()
        IosReloadHealthRecorder.resetForTest()
        IosReloadHealthRecorder.installCrossImageContainmentReader(::hotSwanReadCrossImageContainments)
    }

    @AfterTest
    fun disarmTheContainmentChannel() {
        hotSwanClearCrossImageContainments()
        IosReloadHealthRecorder.resetForTest()
    }

    private fun deleteWarmRestartMarker() {
        hotSwanWarmRestartMarkerPath()?.let { NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    private fun warmRestartMarkerExists(): Boolean =
        hotSwanWarmRestartMarkerPath()?.let { NSFileManager.defaultManager.fileExistsAtPath(it) } ?: false

    @Test
    fun anEntryThrowAbandonsTheDeliveryKeepsThePreviousGenerationAndTheNextDeliveryStillLoads() {
        val container = HotSwanReloadContainerViewController()
        container.view // viewDidLoad: hosts the placeholder baseline (no facade in a test binary)

        // Generation 1: a good delivery embeds (and drops the warm-restart marker for the new image).
        deleteWarmRestartMarker()
        val generation1 = UIViewController(nibName = null, bundle = null)
        container.applyEntryResolution("r1", "FixtureKt", HotSwanEntryResolution.Resolved(generation1))
        assertTrue(container.childViewControllers.contains(generation1), "the good delivery must embed")
        assertEquals(1, container.childViewControllers.size)
        assertTrue(warmRestartMarkerExists(), "a REAL swap must drop the warm-restart marker")
        deleteWarmRestartMarker()

        // Generation 2's delivery threw: the abandon path.
        val ledgerBefore = IosReloadHealthRecorder.snapshot()
        container.applyEntryResolution(
            "r2", "FixtureKt",
            HotSwanEntryResolution.EntryThrew("+entry threw in the reload image: TypeCastException: 50% bad"),
        )
        assertTrue(
            container.childViewControllers.contains(generation1),
            "the previous UI generation must keep rendering after an abandoned delivery",
        )
        assertEquals(1, container.childViewControllers.size, "nothing new may be embedded")
        assertFalse(
            warmRestartMarkerExists(),
            "an abandoned delivery must NOT drop the warm-restart marker (no new image will consume it)",
        )
        val ledgerAfter = IosReloadHealthRecorder.snapshot()
        assertEquals(
            ledgerBefore.containedCount + 1, ledgerAfter.containedCount,
            "the containment must land in the SAME health ledger the crash backstop uses",
        )
        assertEquals("WarmRestartEntryThrew", assertNotNull(ledgerAfter.lastContainedKey))
        // ── and it must survive the image boundary ─────────────────────────────────────────────────
        // The container runs in the base image, but after the first successful warm restart the port file
        // (and therefore every `0x1D` health poll) belongs to a swapped-in image whose Kotlin globals are a
        // different object graph. `resetForTest()` models that: a fresh image's empty ledger. A record
        // written only into this image's ledger would vanish here, and `/api/reload-health` would answer
        // `containedCount:0` for a containment that happened, in exactly the case it exists for.
        IosReloadHealthRecorder.resetForTest()
        IosReloadHealthRecorder.installCrossImageContainmentReader(::hotSwanReadCrossImageContainments)
        val fromAnotherImage = IosReloadHealthRecorder.snapshot()
        assertEquals(1L, fromAnotherImage.containedCount, "a LATER image must still report the containment")
        assertEquals("WarmRestartEntryThrew", assertNotNull(fromAnotherImage.lastContainedKey))

        // A second throwing delivery in a row must also be survivable (nothing latches shut)...
        container.applyEntryResolution(
            "r3", "FixtureKt", HotSwanEntryResolution.EntryThrew("still broken"),
        )
        assertTrue(container.childViewControllers.contains(generation1))

        // ...and generation 3 with a good entry still loads: the poll/swap pipeline is not wedged.
        val generation3 = UIViewController(nibName = null, bundle = null)
        container.applyEntryResolution("r4", "FixtureKt", HotSwanEntryResolution.Resolved(generation3))
        assertTrue(
            container.childViewControllers.contains(generation3),
            "a later good delivery must still swap in after an abandoned one",
        )
        assertFalse(container.childViewControllers.contains(generation1), "the old generation swaps out")
        assertEquals(1, container.childViewControllers.size)
        deleteWarmRestartMarker()
    }

    @Test
    fun aNotFoundResolutionKeepsThePreviousGenerationAndWritesNoMarker() {
        // The unresolved failure shape: no embed, no marker, and (unlike EntryThrew) no containment record,
        // because nothing was invoked.
        val container = HotSwanReloadContainerViewController()
        container.view
        val shown = UIViewController(nibName = null, bundle = null)
        container.applyEntryResolution("r1", "FixtureKt", HotSwanEntryResolution.Resolved(shown))
        deleteWarmRestartMarker()

        val ledgerBefore = IosReloadHealthRecorder.snapshot()
        container.applyEntryResolution("r2", "NSDate", HotSwanEntryResolution.NotFound)
        assertTrue(container.childViewControllers.contains(shown))
        assertFalse(warmRestartMarkerExists())
        assertEquals(
            ledgerBefore.containedCount, IosReloadHealthRecorder.snapshot().containedCount,
            "not-found is a lookup failure, not a containment — the ledger must not move",
        )
    }
}
