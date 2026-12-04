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
@file:OptIn(InternalComposeApi::class, ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * [HotSwanWarmRestartReset.runAtSwap]: the join, the gate and the report.
 *
 * `WarmRestartRegistryResetTest` pins what the registry half does. This file pins what that half cannot
 * pin about itself: that the swap runs both halves (the block registry and the literal overlay), under
 * one switch, and says so.
 *
 * The risk is an editing defect, not a runtime one. A call site holding a plain pair of statements is the
 * shape from which one is later deleted with nothing turning red, and the symptom of that deletion (a
 * freshly compiled body rendering the previous world's patched constant) is indistinguishable from a
 * successful reload. So every assertion here is about the pair.
 *
 * ## What this file cannot see
 *
 * The literal-overlay half is a lambda here, not `Interpreter.resetForWarmRestart`, because that object
 * lives in `interpreter-runtime-ios`, which this test project does not depend on (and could not: it is
 * UIKit-bound, and this suite is headless `macosArm64`). So these tests cover `runAtSwap`'s contract
 * with its lambda; that the container passes the real function, at the right moment, is pinned by
 * `HotSwanWarmRestartResetOrderingTest` in the `hotswan-ios` root project's `iosTest`.
 */
class WarmRestartResetWiringTest {

    private var nativeFlagBefore: Boolean = false
    private var resetFlagBefore: Boolean = true
    private val lines = ArrayList<String>()

    @BeforeTest
    fun setUp() {
        nativeFlagBefore = HotSwanNativeBlocks.enabled
        resetFlagBefore = HotSwanWarmRestartReset.enabled
        HotSwanNativeBlocks.enabled = true
        HotSwanWarmRestartReset.enabled = true
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
        lines.clear()
        HotSwanReloadDiag.sink = { lines += it }
    }

    @AfterTest
    fun tearDown() {
        HotSwanReloadDiag.sink = null
        HotSwanNativeBlocks.enabled = nativeFlagBefore
        HotSwanWarmRestartReset.enabled = resetFlagBefore
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanLambdaRegistry.clear()
        IosReloadCrashBackstop.resetForTest()
        IosReloadRejectionRecorder.resetForTest()
    }

    private fun taggedNativeBody(tag: String): (Any?, Composer, Int) -> Any? = { p1, _, _ ->
        (p1 as Sink).text = tag
    }

    /**
     * Install one reload body so the registry half has something to drop, and assert it really is
     * installed. Every "the registry was cleared" claim below is an absence claim, and this is its
     * positive control: if the harness were miswired this goes red instead of the absence going green.
     */
    private fun installOneBodyInTheOutgoingWorld() {
        val outgoing = Sink()
        runComposition {
            setContent {
                HotSwanBlocks.recordCompositionData(ISO_A_KEY, currentComposer.compositionData)
                IsoA(outgoing)
            }
            advance()
            assertEquals("A 0", outgoing.text, "control: the outgoing world starts on its compiled baseline")
            assertTrue(
                HotSwanBlocks.installNative(ISO_A_KEY, taggedNativeBody("OUTGOING-BODY")),
                "control: the outgoing world installs a reload body",
            )
            advance()
            advance()
            assertEquals(
                "OUTGOING-BODY",
                outgoing.text,
                "control: the body really renders, so 'the registry was cleared' is aimed at something",
            )
        }
        assertTrue(HotSwanBlocks.isInstalled(ISO_A_KEY), "control: the registry is non-empty at the swap")
    }

    // ── 1. the join ─────────────────────────────────────────────────────────────────────────────────

    /**
     * A swap that runs only one half.
     *
     * Induced defect: delete `val literals = resetLiteralOverlay()` from [HotSwanWarmRestartReset
     * .runAtSwap] (and quote `0` in the line). `overlayRuns` stays 0: the literal overlay survives the
     * swap into the incoming image, which is a patched constant rendering over a freshly compiled body.
     *
     * Induced defect, the mirror: delete `val blocks = HotSwanBlocks.resetForWarmRestart()`. The
     * registry assertion below goes red on `isInstalled` still being true.
     */
    @Test
    fun theSwapRunsBOTHHalvesAndNotJustTheRegistryOne() {
        installOneBodyInTheOutgoingWorld()
        var overlayRuns = 0
        val ran = HotSwanWarmRestartReset.runAtSwap {
            overlayRuns++
            // The registry half runs first, and this is where that is observable: by the time the overlay
            // half is asked, the registry must already be clear.
            assertFalse(
                HotSwanBlocks.isInstalled(ISO_A_KEY),
                "the registry half runs before the overlay half, so the registry is already clear here",
            )
            7
        }
        assertTrue(ran, "the reset ran")
        assertEquals(1, overlayRuns, "the literal-overlay half ran exactly once")
        assertFalse(HotSwanBlocks.isInstalled(ISO_A_KEY), "…and the registry half ran too")
    }

    /**
     * The report names both counts, and the overlay's is the one nothing else in the process logs.
     *
     * Induced defect: drop `literals=$literals` from the joining line. This goes red on the substring,
     * and the overlay half becomes invisible on a device, leaving the pixels as the only evidence that a
     * reload was stale.
     */
    @Test
    fun theReportCarriesBothCountsAndTheOverlaysIsReportedNowhereElse() {
        installOneBodyInTheOutgoingWorld()
        HotSwanWarmRestartReset.runAtSwap { 7 }
        val joined = lines.singleOrNull { it.contains("warm-restart reset RAN") }
        assertTrue(joined != null, "the swap emits exactly one joining line; got: $lines")
        assertTrue(joined.contains("blocks=1"), "the joining line carries the registry count: $joined")
        assertTrue(joined.contains("literals=7"), "the joining line carries the overlay count: $joined")
    }

    // ── 2. the gate ─────────────────────────────────────────────────────────────────────────────────

    /**
     * One switch, both halves. A gate that stops the registry half and lets the overlay half run (or the
     * reverse) is a half-reset shipped under a flag that claims it changed nothing.
     *
     * Induced defect: move the `if (!enabled)` check after `HotSwanBlocks.resetForWarmRestart()`.
     * The registry assertion goes red: the "disabled" path cleared the registry anyway.
     */
    @Test
    fun theKillSwitchStopsBOTHHalvesAndNotOne() {
        installOneBodyInTheOutgoingWorld()
        HotSwanWarmRestartReset.enabled = false
        var overlayRuns = 0
        val ran = HotSwanWarmRestartReset.runAtSwap { overlayRuns++; 7 }
        assertFalse(ran, "the kill switch reports that it killed the reset")
        assertEquals(0, overlayRuns, "the overlay half did not run")
        assertTrue(
            HotSwanBlocks.isInstalled(ISO_A_KEY),
            "the registry half did not run either: the switch restores the pre-wiring behaviour exactly",
        )
    }

    /**
     * `HOTSWAN_WARM_RESTART_RESET` is an escape hatch, so its default is on, and the polarity is the
     * assertion: [hotSwanDiagFlagEnabled] answers `false` to an unset variable, which is right for an
     * opt-in experiment and wrong for a shipped behaviour.
     *
     * The expectations are literal booleans, frozen here, not a re-derivation of the rule and not a call
     * into the function under test: one row per input, and the function has to be right in every row.
     * `null` and `""` are the rows the wiring rests on.
     *
     * Induced defect: make [hotSwanWarmRestartResetEnabled] delegate straight to [hotSwanDiagFlagEnabled]
     * (`fun … (raw: String?) = hotSwanDiagFlagEnabled(raw)`). The first three rows go red, and on a real
     * device the reset is dead in every process that has not set the variable: a wiring that ships
     * disabled and reports nothing, because the skip line would not be emitted either.
     */
    @Test
    fun theKillSwitchDefaultsONAndOnlyAnOffWordKillsIt() {
        val rows: List<Pair<String?, Boolean>> = listOf(
            null to true,
            "" to true,
            "   " to true,
            "0" to false,
            "false" to false,
            "FALSE" to false,
            "no" to false,
            " off " to false,
            "1" to true,
            "true" to true,
            "nonsense" to true,
        )
        for ((raw, expected) in rows) {
            assertEquals(
                expected,
                hotSwanWarmRestartResetEnabled(raw),
                "HOTSWAN_WARM_RESTART_RESET=${raw ?: "<unset>"}",
            )
        }
        // The row that separates the two polarities, asserted from the other side too: the opt-in
        // predicate must disagree on an unset variable.
        assertFalse(
            hotSwanDiagFlagEnabled(null),
            "the opt-in predicate still answers OFF to an unset variable, which is why this one exists",
        )
    }

    /**
     * ...and the shipped flag really is computed by that predicate, over this process's environment.
     *
     * The test above covers the rule; this covers the wiring, a separate claim and the one a copy-paste
     * defect would land on. `resetFlagBefore` is the value [setUp] captured before any test touched it,
     * so it is the process default.
     *
     * Induced defect: `var enabled = hotSwanDiagFlagEnabled(getenv(HOTSWAN_WARM_RESTART_RESET_ENV)…)`,
     * i.e. the [HotSwanNativeBlocks.enabled] shape copied one line too faithfully. The predicate above
     * stays green (it was not touched) and this goes red.
     */
    @Test
    fun theShippedFlagIsComputedByThatPredicateAndNotTheOptInOne() {
        val raw = getenv(HOTSWAN_WARM_RESTART_RESET_ENV)?.toKString()
        assertEquals(
            hotSwanWarmRestartResetEnabled(raw),
            resetFlagBefore,
            "HotSwanWarmRestartReset.enabled must be the warm-restart predicate applied to " +
                "$HOTSWAN_WARM_RESTART_RESET_ENV (raw=${raw ?: "<unset>"}), not the opt-in one",
        )
    }

    // ── 3. zero is a question, not a result ─────────────────────────────────────────────────────────

    /**
     * "It ran and found nothing" must not look like "it never ran", and neither may look like "it was
     * switched off". Three states, three distinguishable lines. On a warm restart the device log is the
     * only place any of them can be audited, and a reader who cannot tell them apart cannot tell a working
     * reset from a dead one.
     *
     * Induced defect: add `if (blocks == 0 && literals == 0) return true` before the joining line, the
     * cheap-looking noise reduction. The first assertion goes red, and on a device the reset becomes
     * unobservable in precisely the case where you most need to know whether it ran.
     */
    @Test
    fun aResetThatFoundNothingStillReportsAndIsNotTheSameLineAsOneThatWasSwitchedOff() {
        // Nothing installed, nothing patched: the "0 of 0" case.
        val ran = HotSwanWarmRestartReset.runAtSwap { 0 }
        assertTrue(ran, "it ran")
        val zeroLine = lines.singleOrNull { it.contains("warm-restart reset RAN") }
        assertTrue(zeroLine != null, "a reset that found nothing still reports; got: $lines")
        assertTrue(zeroLine.contains("blocks=0"), "…and says so as a number: $zeroLine")
        assertTrue(zeroLine.contains("literals=0"), "…on both halves: $zeroLine")

        lines.clear()
        HotSwanWarmRestartReset.enabled = false
        HotSwanWarmRestartReset.runAtSwap { 0 }
        val skipLine = lines.singleOrNull { it.contains("warm-restart reset") }
        assertTrue(skipLine != null, "the switched-off path reports too; got: $lines")
        assertTrue(skipLine.contains("SKIPPED"), "…and is a different verdict from RAN: $skipLine")
        assertFalse(skipLine.contains("RAN"), "the two states are not one line: $skipLine")
    }

    /**
     * The skip line names the switch that caused it and the action that restores it, because a user who
     * sees a stale screen needs to reach the cause from the log and not from this source file.
     *
     * Induced defect: delete the `HotSwanReloadDiag.logUnconditional(...)` call from the disabled branch
     * and just `return false`. This goes red on the line being absent, and the disabled state becomes
     * the one thing a device log cannot show, which is where "reset ran, dropped 0" and "reset never
     * ran" stop being distinguishable.
     */
    @Test
    fun theSkipNamesItsOwnSwitchAndWhatRestoresIt() {
        HotSwanWarmRestartReset.enabled = false
        HotSwanWarmRestartReset.runAtSwap { 0 }
        val skipLine = lines.singleOrNull { it.contains("warm-restart reset SKIPPED") }
        assertTrue(skipLine != null, "the skip is reported; got: $lines")
        assertTrue(
            skipLine.contains(HOTSWAN_WARM_RESTART_RESET_ENV),
            "the line names the switch that killed it: $skipLine",
        )
        assertTrue(
            skipLine.contains("Unset $HOTSWAN_WARM_RESTART_RESET_ENV"),
            "…and the exact remedy, not just the symptom: $skipLine",
        )
    }
}
