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
@file:OptIn(ExperimentalNativeApi::class)

package com.skydoves.compose.hotswan.ios

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A release simulator build must bind no loopback port.
 *
 * Kotlin/Native has one build-type-agnostic `main` compilation per target, so the reload runtime rides a
 * Release link too; the Gradle gate (`registerReleaseIosInstrumentationGate`) can only warn, not strip.
 * Device (`iosArm64`) builds are unaffected (every iOS pass is gated on `iosSimulatorArm64`), but a Release
 * simulator build would otherwise open a listener nobody asked for and publish `Documents/hotswan_v2_port`.
 *
 * The runtime decides this with nothing for the user to set: `kotlin.native.Platform.isDebugBinary` is
 * decided by the linker (KGP's `NativeBuildType.DEBUG` links with debug info, `RELEASE` does not), so
 * building Release is the opt-out, with no property, env var or source flag to discover or forget.
 */
class HotSwanReleaseBuildGateTest {

    @BeforeTest
    fun setUp() {
        // `started` is a per-image latch; clear it so this test states its own precondition.
        HotSwanReloadServer.stop()
    }

    @AfterTest
    fun tearDown() {
        HotSwanReloadServer.stop()
    }

    @Test
    fun aReleaseBinaryBindsNothing() {
        HotSwanReloadServer.ensureStarted(isDebugBinary = false)
        assertFalse(
            HotSwanReloadServer.isServingForTest,
            "a RELEASE binary must not create a listener — no port, no port file, no push surface",
        )
    }

    /**
     * The gate covers the whole runtime, not only the socket. `ensureStarted` also turns on a background
     * worker that probes the main dispatch queue every 500ms, below the same early return; this pins it
     * there so a refactor cannot ship a Release binary that quietly runs a watchdog thread.
     */
    @Test
    fun aReleaseBinaryStartsNoStallWatchdogEither() {
        HotSwanReloadServer.ensureStarted(isDebugBinary = false)
        assertFalse(
            HotSwanReloadServer.isStallWatchdogRunningForTest,
            "a RELEASE binary must not start the main-thread stall watchdog — no worker, no probing",
        )
    }

    @Test
    fun aReleaseBinaryStaysRefusedAcrossRepeatedCalls() {
        // The root's start effect can run more than once per process; the refusal must be stable and
        // must not degrade into a bind on a later call.
        repeat(3) { HotSwanReloadServer.ensureStarted(isDebugBinary = false) }
        assertFalse(HotSwanReloadServer.isServingForTest)
    }

    @Test
    fun theGateIsExactlyTheBinaryBuildTypeAndNothingElse() {
        assertTrue(hotSwanShouldStartReloadServer(isDebugBinary = true), "a debug build serves")
        assertFalse(hotSwanShouldStartReloadServer(isDebugBinary = false), "a release build does not")
    }

    @Test
    fun theDetectorItselfReadsTheLINKMode() {
        // This test binary is produced by `linkDebugTest<Target>`, i.e. a debug link. If this ever reads
        // false, the detector is not measuring what the KDoc claims and the gate would silently disable hot
        // reload for every developer.
        assertTrue(
            Platform.isDebugBinary,
            "a debug-linked test binary must report isDebugBinary=true; the release gate depends on it",
        )
    }
}
