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

import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
import com.skydoves.compose.hotswan.reload.HOTSWAN_WARM_RESTART_RESET_ENV
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import com.skydoves.compose.hotswan.reload.HotSwanWarmRestartReset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.UIKit.UIViewController
import platform.UIKit.childViewControllers

/**
 * The warm-restart reset happens at the swap, before the incoming image can compose.
 *
 * `WarmRestartResetWiringTest` (`:interpreter-testbed`, headless) pins what `HotSwanWarmRestartReset.runAtSwap`
 * does with its two halves. It cannot pin the two claims that are the container's alone:
 *
 *  1. the moment: the reset runs before [HotSwanReloadContainerViewController.embedResolved], which is what
 *     makes the incoming image's first composition read cleared state. A reset placed later still passes
 *     every test of the reset itself and changes nothing a user can see;
 *  2. the real second half: the container passes `Interpreter::resetForWarmRestart`, not some other
 *     function of the right shape. The testbed's lambda is necessarily a stand-in.
 *
 * Ordering is observed through [HotSwanReloadDiag.sink]: the reset writes its lines through it, and the
 * embed seam appends a marker of its own, so the captured sequence is the order the two ran in.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class HotSwanWarmRestartResetOrderingTest {

    private val lines = ArrayList<String>()
    private var resetFlagBefore: Boolean = true

    @BeforeTest
    fun arm() {
        resetFlagBefore = HotSwanWarmRestartReset.enabled
        HotSwanWarmRestartReset.enabled = true
        Interpreter.resetForWarmRestart()
        lines.clear()
        HotSwanReloadDiag.sink = { lines += it }
    }

    @AfterTest
    fun disarm() {
        HotSwanReloadDiag.sink = null
        HotSwanWarmRestartReset.enabled = resetFlagBefore
        Interpreter.resetForWarmRestart()
        hotSwanWarmRestartMarkerPath()?.let { NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    /** The index of the first captured line containing [needle], or -1. */
    private fun indexOf(needle: String): Int = lines.indexOfFirst { it.contains(needle) }

    /**
     * Reset first, embed second.
     *
     * Induced defect: move `HotSwanWarmRestartReset.runAtSwap(...)` in
     * [HotSwanReloadContainerViewController.applyEntryResolution] to after `embedResolved(resolution.vc)`,
     * a placement that reads well and is wrong, because by then the swapped-in image has already consulted
     * both maps. The order assertion goes red.
     *
     * Induced defect, the deletion: remove the `runAtSwap` call entirely. `resetIndex` is -1.
     */
    @Test
    fun theResetRunsAtTheSwapBeforeTheIncomingImageIsEmbedded() {
        val container = HotSwanReloadContainerViewController()
        container.view // viewDidLoad: hosts the placeholder baseline (no facade in a test binary)
        val embedded = UIViewController(nibName = null, bundle = null)
        // The embed seam, kept faithful (it really embeds) and made observable on the same channel.
        val realEmbed = container.embedResolved
        container.embedResolved = { vc ->
            HotSwanReloadDiag.sink?.invoke("TEST-MARKER embedResolved")
            realEmbed(vc)
        }

        container.applyEntryResolution("r1", "FixtureKt", HotSwanEntryResolution.Resolved(embedded))

        val resetIndex = indexOf("warm-restart reset RAN")
        val embedIndex = indexOf("TEST-MARKER embedResolved")
        assertTrue(resetIndex >= 0, "the swap runs the warm-restart reset; captured: $lines")
        assertTrue(embedIndex >= 0, "control: the embed seam really ran; captured: $lines")
        assertTrue(
            resetIndex < embedIndex,
            "the reset must precede the embed: the incoming image composes during the embed, so a " +
                "reset after it is a reset the first composition never sees. reset=$resetIndex " +
                "embed=$embedIndex",
        )
        assertTrue(
            container.childViewControllers.contains(embedded),
            "control: the swap really completed, so the ordering above is the ordering of a real swap",
        )
    }

    /**
     * The second half is the real literal overlay, not a stand-in of the right shape.
     *
     * Induced defect: pass `{ 0 }` instead of `Interpreter::resetForWarmRestart`. The patched keys survive
     * the swap and this goes red on `literals=2`, which on a device is a constant from the previous world
     * rendering over a freshly compiled body, reported as a successful reload.
     */
    @Test
    fun theSwapResetsTheREALLiteralOverlayAndReportsHowMuchItDropped() {
        Interpreter.applyLiteralPatch(mapOf("Fixture.kt:11" to 7, "Fixture.kt:22" to "seven"))
        val container = HotSwanReloadContainerViewController()
        container.view
        container.applyEntryResolution(
            "r1",
            "FixtureKt",
            HotSwanEntryResolution.Resolved(UIViewController(nibName = null, bundle = null)),
        )

        val ran = assertNotNull(
            lines.singleOrNull { it.contains("warm-restart reset RAN") },
            "the swap reports the reset exactly once; captured: $lines",
        )
        assertTrue(ran.contains("literals=2"), "the REAL overlay was reset, and the count is on the wire: $ran")
        // …and it really is empty now, not merely reported as such: a second reset finds nothing.
        assertEquals(0, Interpreter.resetForWarmRestart(), "the overlay is empty after the swap")
    }

    /**
     * The kill switch reaches the container, and the skipped state stays visible.
     *
     * Induced defect: read the flag anywhere other than inside `runAtSwap` (say, latch it into a `val` at
     * container construction). This still passes, which is why the assertion is on the line and not only on
     * the state: the auditable fact is that a swap under a killed switch says so.
     */
    @Test
    fun theKillSwitchReachesTheSwapAndTheSkipIsStillReported() {
        HotSwanWarmRestartReset.enabled = false
        Interpreter.applyLiteralPatch(mapOf("Fixture.kt:11" to 7))
        val container = HotSwanReloadContainerViewController()
        container.view
        container.applyEntryResolution(
            "r1",
            "FixtureKt",
            HotSwanEntryResolution.Resolved(UIViewController(nibName = null, bundle = null)),
        )

        val skipped = assertNotNull(
            lines.singleOrNull { it.contains("warm-restart reset SKIPPED") },
            "a swap under a killed switch still says so; captured: $lines",
        )
        assertTrue(skipped.contains(HOTSWAN_WARM_RESTART_RESET_ENV), "…and names the switch: $skipped")
        assertEquals(
            1,
            Interpreter.resetForWarmRestart(),
            "the overlay really was left alone: the switch restores the pre-wiring behaviour exactly",
        )
    }
}
