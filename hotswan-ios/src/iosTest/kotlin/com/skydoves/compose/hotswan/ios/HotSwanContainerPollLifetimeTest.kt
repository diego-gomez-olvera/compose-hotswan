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

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSTimer
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.posix.setenv
import platform.posix.unsetenv
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The container poll timer's lifetime, and its ObjC-block boundary.
 *
 *  1. The timer must be stoppable and must not keep the container alive. `NSRunLoop` retains the timer and
 *     the timer retains its block; a block that captured the container strongly would form a cycle with no
 *     owner, so a container removed from the hierarchy would keep a whole Compose world alive and keep
 *     adjudicating deliveries, `dlopen`ing and writing verdicts for a UI nobody can see.
 *  2. A tick must not throw. The timer's block is an Objective-C block, so a Kotlin exception escaping into
 *     it is an undeclared exception at an ObjC boundary, which Kotlin/Native answers with `abort()`.
 *     `poll()` stats bundles, reads sidecars and `dlopen`s frameworks the host may be rewriting underneath
 *     it; a failed tick must cost one tick, never the user's app.
 *
 * The cleanup is instance-scoped because of the two-container case: the process container slot
 * ([hotSwanClaimContainerSlot]) has no production release path on purpose, and a disposed container's
 * cleanup must never stop the container that owns the process. See
 * [aDisposedContainersCleanupCannotStopTheContainerThatOwnsTheProcess].
 */
class HotSwanContainerPollLifetimeTest {

    private val fm = NSFileManager.defaultManager
    private lateinit var docs: String

    @BeforeTest
    fun setUp() {
        docs = NSTemporaryDirectory().trimEnd('/') + "/hotswan-polllife-" +
            Random.nextInt(Int.MAX_VALUE).toString(16)
        fm.createDirectoryAtPath(docs, withIntermediateDirectories = true, attributes = null, error = null)
        hotSwanResetPollFailureStatsForTest()
    }

    @AfterTest
    fun tearDown() {
        fm.removeItemAtPath(docs, null)
        hotSwanResetPollFailureStatsForTest()
    }

    private fun container(): HotSwanReloadContainerViewController =
        HotSwanReloadContainerViewController().apply {
            deliveryDirectoryOverride = docs
            loadDelivery = { _, _ -> }
            reclaim = { _, _ -> }
        }

    private fun plantDelivery(name: String) {
        val bundle = "$docs/$name.framework"
        val at = NSDate().timeIntervalSince1970 + 5.0
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)
        fm.createFileAtPath("$bundle/$name", null, null)
        for (p in listOf("$bundle/$name", bundle)) {
            fm.setAttributes(
                mapOf<Any?, Any>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(at)),
                ofItemAtPath = p,
                error = null,
            )
        }
    }

    // ── (1) the timer is stoppable, and stops ─────────────────────────────────────────────────────

    @Test
    fun stopPollingInvalidatesTheTimerTheRunLoopIsHolding() {
        val c = container()
        c.startPolling()
        val t = assertNotNull(c.pollTimerForTest, "startPolling must schedule a timer")
        assertTrue(t.valid, "the scheduled timer is live")

        c.stopPolling()
        assertFalse(t.valid, "the run loop's timer must actually be invalidated, not merely forgotten")
        assertNull(c.pollTimerForTest, "and the container must let go of it")
    }

    @Test
    fun stopPollingIsIdempotent() {
        val c = container()
        c.startPolling()
        c.stopPolling()
        c.stopPolling() // a second disposal signal must not be an error
        assertNull(c.pollTimerForTest)
    }

    @Test
    fun theTimerRunsAtThePollRateAndTheLaunchEnvironmentCanSetIt() {
        // Set in this process, or the timer would equal the constant whether or not it asks the switch.
        setenv(HOTSWAN_CONTAINER_POLL_MS_ENV, "250", 1)
        try {
            val c = container()
            c.startPolling()
            val t = assertNotNull(c.pollTimerForTest)
            assertEquals(0.25, t.timeInterval, "the timer runs at the rate the launch environment set")
            c.stopPolling()
        } finally {
            unsetenv(HOTSWAN_CONTAINER_POLL_MS_ENV)
        }
        assertEquals(HOTSWAN_CONTAINER_POLL_SECONDS, hotSwanContainerPollSeconds { null })
        assertEquals(0.25, hotSwanContainerPollSeconds { if (it == HOTSWAN_CONTAINER_POLL_MS_ENV) "250" else null })
        for (ignored in listOf("9", "1001", "-50", "fast", "")) {
            assertEquals(HOTSWAN_CONTAINER_POLL_SECONDS, hotSwanContainerPollSeconds { ignored }, "for '$ignored'")
        }
    }

    @Test
    fun startPollingNeverSchedulesASecondWakeUp() {
        val c = container()
        c.startPolling()
        val first = assertNotNull(c.pollTimerForTest)
        c.startPolling()
        assertSame(first, c.pollTimerForTest, "a re-entered start must not add a second 1 Hz adjudicator")
        c.stopPolling()
    }

    @Test
    fun aTickWhoseContainerIsGoneInvalidatesItsOwnTimer() {
        // The self-healing half: the block holds the container weakly, so `null` here means the container has
        // been released, including through disposal paths a UIViewController cannot observe at all, such as
        // its window's rootViewController being replaced.
        val t = NSTimer.timerWithTimeInterval(1.0, repeats = true) { }
        assertTrue(t.valid)
        hotSwanFirePollTick(t, container = null)
        assertFalse(t.valid, "a tick with nothing left to poll for must stop the timer")
    }

    @Test
    fun aDisposedContainersCleanupCannotStopTheContainerThatOwnsTheProcess() {
        // Two containers exist and the loser is disposed. Its cleanup must be instance-scoped: if it reached
        // anything process-global (the container slot, the presence marker, the verdict file, or the winner's
        // timer) it would disable reload for the container that is actually hosting.
        val owner = container()
        owner.startPolling()
        val ownerTimer = assertNotNull(owner.pollTimerForTest)

        val loser = container().apply { hosting = false }
        loser.startPolling()
        assertNull(loser.pollTimerForTest, "a container that lost the slot must never schedule a wake-up")
        loser.stopPolling()
        // Also exercise the "container was released" arm with the loser's (absent) timer.
        hotSwanFirePollTick(loser.pollTimerForTest, container = null)

        assertTrue(ownerTimer.valid, "the owner must still be polling after a sibling was disposed")
        assertSame(ownerTimer, owner.pollTimerForTest)
        owner.stopPolling()
    }

    // ── (2) a throwing tick is contained, not an abort() ──────────────────────────────────────────

    @Test
    fun aPollThatThrowsIsContainedAtTheObjCBlockBoundary() {
        val c = container()
        c.reclaim = { _, _ -> throw IllegalStateException("simulated reclaim failure") }
        plantDelivery("hotswanreloadA")

        // A direct call still propagates, deliberately, so a test can see the failure. It is the timer's tick
        // that must not, because that frame's caller is an ObjC block.
        assertFailsWith<IllegalStateException>("the planted failure must be real") { c.poll() }

        val c2 = container()
        c2.reclaim = { _, _ -> throw IllegalStateException("simulated reclaim failure") }
        plantDelivery("hotswanreloadB")
        val t = NSTimer.timerWithTimeInterval(1.0, repeats = true) { }
        hotSwanFirePollTick(t, c2) // must not throw
        assertTrue(t.valid, "a contained failure must not stop the poll — the next tick tries again")
        assertEquals(
            1,
            hotSwanPollFailureCountForTest("IllegalStateException: simulated reclaim failure"),
            "the contained failure must be recorded, never silently swallowed",
        )
    }

    @Test
    fun aRepeatingFailureIsCountedButReportedOnlyOnce() {
        // This runs at 1 Hz for the whole dev session, so an unlatched log line here would flood the device
        // log.
        val c = container()
        c.reclaim = { _, _ -> throw IllegalStateException("stuck") }
        val t = NSTimer.timerWithTimeInterval(1.0, repeats = true) { }
        repeat(4) {
            plantDelivery("hotswanreloadR$it")
            hotSwanFirePollTick(t, c)
        }
        assertEquals(4, hotSwanPollFailureCountForTest("IllegalStateException: stuck"))
    }

    @Test
    fun aHealthyTickIsUnaffected() {
        val opened = mutableListOf<String>()
        val c = container()
        c.loadDelivery = { base, _ -> opened += base }
        plantDelivery("hotswanreloadOk")
        val t = NSTimer.timerWithTimeInterval(1.0, repeats = true) { }
        hotSwanFirePollTick(t, c)
        assertEquals(listOf("hotswanreloadOk"), opened, "the containment must not change what a good tick does")
        assertTrue(t.valid)
    }
}
