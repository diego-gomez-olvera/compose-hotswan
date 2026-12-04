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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIViewController

/**
 * Warm-restart entry-throw containment: the reload-image half ([hotSwanContainEntryThrow]) and its
 * cross-image signal ([hotSwanConsumeEntryThrowFlag]).
 *
 * The real failure (a Kotlin throw escaping the reload image's non-`@Throws` ObjC-export bridge `abort()`s
 * the process) cannot be tested in-process because it aborts. What is pinned here:
 *  - the no-throw path is a byte-identical identity pass-through (both image kinds);
 *  - a baseline throw still propagates (a genuine startup crash must keep aborting);
 *  - a reload-image throw is caught Kotlin-side, comes back as some view controller for the bridge, and
 *    leaves a consume-once reason the container abandons the framework on.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class HotSwanEntryThrowContainmentTest {

    // ── the no-throw path: byte-identical pass-through ─────────────────────────────────────────────

    @Test
    fun noThrowPathIsAnIdentityPassThroughInBothImageKinds() {
        // Not "an equal VC" but the same instance, no flag, no placeholder: the containment costs a working
        // entry nothing.
        val key = "HOTSWAN_TEST_ENTRY_THREW_IDENTITY"
        val marker = UIViewController(nibName = null, bundle = null)
        assertSame(marker, hotSwanContainEntryThrow(isReloadImage = false, envKey = key) { marker })
        assertSame(marker, hotSwanContainEntryThrow(isReloadImage = true, envKey = key) { marker })
        assertNull(hotSwanConsumeEntryThrowFlag(key), "a successful entry must never set the flag")
    }

    @Test
    fun defaultGateTreatsTheTestBinaryAsBaseline() {
        // The production default: `dladdr` on this image yields a bundle path, never one under the
        // Documents delivery dir, so the default-parameter call is the baseline pass-through.
        val marker = UIViewController(nibName = null, bundle = null)
        assertSame(marker, hotSwanContainEntryThrow { marker })
    }

    // ── baseline throws keep aborting; reload-image throws are contained ───────────────────────────

    @Test
    fun baselineThrowStillPropagates() {
        // Masking a cold-launch entry throw behind a blank VC would hide the developer's real defect, so the
        // catch must be inert outside a reload image.
        val key = "HOTSWAN_TEST_ENTRY_THREW_BASELINE"
        assertFailsWith<IllegalStateException> {
            hotSwanContainEntryThrow(isReloadImage = false, envKey = key) { error("startup defect") }
        }
        assertNull(hotSwanConsumeEntryThrowFlag(key), "a propagated throw must not set the flag")
    }

    @Test
    fun reloadImageThrowIsContainedAndRecordedForTheContainer() {
        val key = "HOTSWAN_TEST_ENTRY_THREW_CONTAINED"
        val out = hotSwanContainEntryThrow(isReloadImage = true, envKey = key) {
            // The `%` is deliberate: the reason travels through single-arg NSLog, where an unescaped
            // format directive reads nonexistent varargs (see [hotSwanEscapeNSLogFormat]).
            throw IllegalStateException("cast failed at 50% of SceneGeometryObserver init")
        }
        // The bridge got a value: the process is never asked to propagate a Kotlin exception across the ObjC
        // export. The value itself is a throwaway; the container abandons before embedding.
        assertNotNull(out)
        val reason = assertNotNull(
            hotSwanConsumeEntryThrowFlag(key),
            "a contained throw must leave the cross-image reason flag",
        )
        assertTrue(reason.contains("IllegalStateException"), reason)
        assertTrue(reason.contains("cast failed at 50% of SceneGeometryObserver init"), reason)
        // Consume-once: the flag describes exactly one invocation.
        assertNull(hotSwanConsumeEntryThrowFlag(key), "the flag must be consumed on first read")
    }

    // ── the app-own-frames half ([hotSwanContainEntryBodyThrow]) ───────────────────────────────────
    //
    // The compiler pass wraps the app's whole entry body in
    // `try { … } catch (t: Throwable) { return hotSwanContainEntryBodyThrow(t) }`, so a throw in the
    // statements before the hotswan-owned expression (the DI-graph line) is caught in an ordinary Kotlin
    // frame instead of aborting at the reload image's ObjC-export bridge. These pin the handler's two
    // branches; the compiler half is pinned by `ComposeEntryRootWrapperTest`, and the container half is the
    // same env-flag channel `resolveViewController` already reads (see `HotSwanEntryErrorBridgeTest`).

    @Test
    fun entryBodyThrowIsRETHROWNAtBaselineSoAStartupCrashStillCrashes() {
        // Same rule as the wrapped-expression catch: a cold-launch entry throw is the developer's real
        // defect. Containing it would replace their crash with a blank screen and no stack.
        val key = "HOTSWAN_TEST_ENTRY_BODY_BASELINE"
        val original = IllegalStateException("no definition found for HttpClient")
        val rethrown = assertFailsWith<IllegalStateException> {
            hotSwanContainEntryBodyThrow(original, isReloadImage = false, envKey = key)
        }
        // The same throwable, not a wrapper: the developer's stack trace must survive untouched.
        assertSame(original, rethrown)
        assertNull(hotSwanConsumeEntryThrowFlag(key), "a rethrown baseline throw must not set the flag")
    }

    @Test
    fun entryBodyThrowInAReloadImageIsContainedAndRecordedForTheContainer() {
        // A DI-graph throw out of the app's own entry statements comes back as a value for the bridge (so
        // nothing traps) plus a consume-once reason the container abandons the delivered framework on.
        val key = "HOTSWAN_TEST_ENTRY_BODY_CONTAINED"
        val out = hotSwanContainEntryBodyThrow(
            IllegalStateException("KoinAppAlreadyStartedException at 50% of startKoin"),
            isReloadImage = true,
            envKey = key,
        )
        assertNotNull(out, "the export bridge must be handed a value, never an exception")
        val reason = assertNotNull(
            hotSwanConsumeEntryThrowFlag(key),
            "a contained entry-body throw must leave the cross-image reason flag",
        )
        assertTrue(reason.contains("IllegalStateException"), reason)
        assertTrue(reason.contains("KoinAppAlreadyStartedException at 50% of startKoin"), reason)
        assertNull(hotSwanConsumeEntryThrowFlag(key), "the flag must be consumed on first read")
    }

    @Test
    fun entryBodyContainmentDefaultGateTreatsTheTestBinaryAsBaseline() {
        // The production overload (the one the compiler injects, with no seams). `dladdr` on this image
        // yields a bundle path, never one under the Documents delivery dir, so it must rethrow: the injected
        // call is inert everywhere except inside a delivered reload framework.
        val original = IllegalStateException("startup defect")
        assertSame(original, assertFailsWith<IllegalStateException> { hotSwanContainEntryBodyThrow(original) })
        assertNull(hotSwanConsumeEntryThrowFlag(), "the real wire key must stay clean")
    }

    // ── the cross-image signal primitives ──────────────────────────────────────────────────────────

    @Test
    fun recordAndConsumeRoundTripThroughTheProcessEnvironment() {
        val key = "HOTSWAN_TEST_ENTRY_THREW_ROUNDTRIP"
        assertNull(hotSwanConsumeEntryThrowFlag(key))
        hotSwanRecordEntryThrowForContainer("TypeCastException: X cannot be cast to Y", key)
        assertEquals("TypeCastException: X cannot be cast to Y", hotSwanConsumeEntryThrowFlag(key))
        assertNull(hotSwanConsumeEntryThrowFlag(key))
    }

    @Test
    fun theFlagKeyIsTheDocumentedCrossImageWireConstant() {
        // Like HOTSWAN_CONTAINER_LATCH: the reload image writes it, the base image reads it, and in a
        // version-skew reload the two come from different hotswan-ios builds. Pinned so a rename has to be
        // deliberate.
        assertEquals("HOTSWAN_RELOAD_ENTRY_THREW", HOTSWAN_ENTRY_THREW_ENV)
    }

    // ── the pure pieces: reason sanitising + NSLog format safety ───────────────────────────────────

    @Test
    fun sanitizedReasonIsSingleLineAndBounded() {
        assertEquals(
            "IllegalStateException: line one  line two",
            hotSwanSanitizeEntryThrowReason("IllegalStateException", "line one\n\rline two"),
        )
        // Bounded: the reason travels via setenv + NSLog, never as a dump.
        val long = hotSwanSanitizeEntryThrowReason("E", "x".repeat(4096))
        assertEquals(240, long.length)
        assertTrue(long.endsWith("…"), "truncation must be visible, not silent")
    }

    @Test
    fun sanitizedReasonHandlesMissingParts() {
        assertEquals("TypeCastException", hotSwanSanitizeEntryThrowReason("TypeCastException", null))
        assertEquals("TypeCastException", hotSwanSanitizeEntryThrowReason("TypeCastException", "  "))
        assertEquals("UnknownThrowable: boom", hotSwanSanitizeEntryThrowReason(null, "boom"))
        assertEquals("UnknownThrowable", hotSwanSanitizeEntryThrowReason("", null))
    }

    @Test
    fun nsLogFormatEscapeNeutralisesEveryDirective() {
        // NSLog with a Kotlin string in a variadic slot SIGTRAPs on KN, so all containment logs are
        // single-arg, which makes the one argument a format string. `%` must therefore be inert.
        assertEquals("100%% done, %%@ and %%d too", hotSwanEscapeNSLogFormat("100% done, %@ and %d too"))
        assertEquals("no directives here", hotSwanEscapeNSLogFormat("no directives here"))
        assertEquals("", hotSwanEscapeNSLogFormat(""))
    }
}
