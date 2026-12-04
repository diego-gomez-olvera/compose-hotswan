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
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A delivery under an already-used name must be refused visibly, not skipped silently.
 *
 * `pollFramework` selects the newest `*.framework` not already judged. If `loaded` held only names, a second,
 * genuinely different payload arriving under a name the process had already taken would be indistinguishable
 * from "nothing new happened": no `dlopen`, no verdict, no ack, no log line. The host would wait out its ack
 * timeout, record the delivery unconsumed and refuse the socket fast path from then on, and each retry would
 * burn another name.
 *
 * The IDE mints unique names (`hotswanreload<base36-millis><n>`); this is the container half, which also
 * covers a CLI user who chooses their own `-PhotswanIosBaseName`.
 *
 * `loaded` maps `<name>.framework` → the bundle mtime it had when it was judged. "Have I judged these bytes"
 * (the mtime) keeps the poll from re-judging the same bundle every second; "have I used this name" (the key's
 * presence) makes a re-delivery refusable and reportable.
 */
class HotSwanNameCollisionTest {

    private val fm = NSFileManager.defaultManager
    private lateinit var docs: String

    private val ackPath: String get() = assertNotNull(hotSwanContainerAckPath())

    @BeforeTest
    fun setUp() {
        docs = NSTemporaryDirectory().trimEnd('/') + "/hotswan-collision-" +
            Random.nextInt(Int.MAX_VALUE).toString(16)
        fm.createDirectoryAtPath(docs, withIntermediateDirectories = true, attributes = null, error = null)
        deleteAck()
    }

    @AfterTest
    fun tearDown() {
        fm.removeItemAtPath(docs, null)
        deleteAck()
    }

    private fun deleteAck() {
        fm.removeItemAtPath(ackPath, null)
        fm.removeItemAtPath("$ackPath.tmp", null)
    }

    private fun verdictToken(): String? =
        NSString.stringWithContentsOfFile(ackPath, encoding = NSUTF8StringEncoding, error = null)
            ?.split(Regex("\\s+"))?.firstOrNull()

    /** Plant (or replace) a delivered framework bundle and stamp it [modifiedAt] epoch seconds. */
    private fun plantDelivery(name: String, modifiedAt: Double) {
        val bundle = "$docs/$name.framework"
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)
        val binary = "$bundle/$name"
        fm.createFileAtPath(binary, null, null)
        setModified(binary, modifiedAt)
        setModified(bundle, modifiedAt)
    }

    private fun setModified(path: String, epochSeconds: Double) {
        fm.setAttributes(
            mapOf<Any?, Any>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(epochSeconds)),
            ofItemAtPath = path,
            error = null,
        )
    }

    private fun nowSeconds(): Double = NSDate().timeIntervalSince1970

    private class PollHarness {
        val container = HotSwanReloadContainerViewController()
        val opened = mutableListOf<String>()
        val reclaimed = mutableListOf<String>()
    }

    private fun harness(): PollHarness = PollHarness().also {
        it.container.deliveryDirectoryOverride = docs
        it.container.loadDelivery = { base, _ -> it.opened += base }
        // Recorded, not performed: a real reclaim would delete the bundle these tests re-plant under, so
        // "refuse once per payload" would pass because there was nothing left to judge rather than because
        // the refuse-once record works. See the same note in `HotSwanDeliveryProvenanceTest`.
        it.container.reclaim = { _, name -> it.reclaimed += name }
    }

    // ── the headline ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aSecondDeliveryUnderAnAlreadyLoadedNameIsRefusedOUTLOUD() {
        // Both deliveries are good payloads; the second one merely reuses a name.
        val h = harness()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        assertEquals(listOf("hotswanreload1"), h.opened, "the first delivery must load normally")
        deleteAck()

        // The host deletes + renames a whole bundle into place, so a re-delivery always moves the mtime.
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 60.0)
        h.container.poll()

        assertEquals(
            listOf("hotswanreload1"),
            h.opened,
            "the second payload must NOT be dlopen'd: iOS cannot unload the first image and KN bakes the " +
                "ObjC class prefix from the base name, so it would render the STALE classes",
        )
        assertEquals(
            "name-collision",
            verdictToken(),
            "a collision must write a verdict: without one the host waits out its whole 12 s ack timeout and " +
                "then reports `the container never reported what it did with it`",
        )
    }

    @Test
    fun theCollisionIsReportedOncePerPAYLOADAndNotOncePerTick() {
        // The poll fires every second for the life of the process. A refusal that re-armed itself would spam
        // the device log and rewrite the ack under the host's feet. Keying on the mtime keeps "refuse once"
        // while making a new payload visible.
        val h = harness()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        deleteAck()

        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 60.0)
        h.container.poll()
        assertEquals("name-collision", verdictToken())

        deleteAck()
        h.container.poll()
        h.container.poll()
        assertNull(verdictToken(), "the same payload must not be re-judged (and re-acked) every tick")
    }

    @Test
    fun aCollisionDoesNotPoisonTheNextGOODDelivery() {
        // Anti-vacuity, and the property the user needs: after the refusal, a delivery under a fresh name
        // (what the IDE mints, and what the CLI hint tells you to generate) must reload normally.
        val h = harness()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 60.0)
        h.container.poll()
        assertEquals("name-collision", verdictToken())

        deleteAck()
        plantDelivery("hotswanreloadm2x7q1ab1", modifiedAt = nowSeconds() + 120.0)
        h.container.poll()
        assertEquals(
            listOf("hotswanreload1", "hotswanreloadm2x7q1ab1"),
            h.opened,
            "a name the process has never seen must load, or the refusal has become the new silent stale",
        )
    }

    @Test
    fun anUNCHANGEDDeliveryIsStillNotReJudged() {
        // The easiest mistake here: re-`dlopen`ing (or re-refusing) the same bundle on every tick because the
        // identity involves a value that is read from the filesystem.
        val h = harness()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        h.container.poll()
        h.container.poll()
        assertEquals(listOf("hotswanreload1"), h.opened, "one payload, one dlopen")
        assertNull(verdictToken(), "an adopted delivery's verdict is written by the swap, not by the poll")
    }

    @Test
    fun aPartialReDeliveryIsLeftForTheNextTickRatherThanBurnedAsACollision() {
        // The partial-delivery guard must still win over the collision check: a bundle whose Mach-O has not
        // landed yet is in flight, not a collision, and recording it would permanently refuse the payload that
        // is still being copied.
        val h = harness()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        deleteAck()

        val bundle = "$docs/hotswanreload1.framework"
        fm.removeItemAtPath(bundle, null)
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)
        setModified(bundle, nowSeconds() + 60.0)
        h.container.poll()
        assertNull(verdictToken(), "an in-flight re-delivery is not yet a collision")

        fm.createFileAtPath("$bundle/hotswanreload1", null, null)
        setModified("$bundle/hotswanreload1", nowSeconds() + 60.0)
        setModified(bundle, nowSeconds() + 61.0)
        h.container.poll()
        assertEquals("name-collision", verdictToken(), "…and once complete it is judged, exactly once")
    }

    // ── the message ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theDeviceLogLineNamesTheCauseAndTheRemedy() {
        val described = hotSwanDescribeNameCollision("hotswanreload1.framework")
        assertTrue(described.contains("hotswanreload1.framework"), described)
        assertTrue(described.contains("NOT applied"), "it must say nothing was applied: $described")
        assertTrue(described.contains("Kotlin/Native"), "it must name the mechanism: $described")
        assertTrue(
            described.contains("-PhotswanIosBaseName=hotswanreload\$(date +%s)"),
            "it must hand a CLI user a name that cannot collide, not ask them to remember one: $described",
        )
        assertTrue(described.contains("Relaunching the app"), "relaunching really does clear it: $described")
    }

    @Test
    fun theVerdictTokenIsTheOneTheHostParses() {
        // Lockstep with the host's `IosDeliveryVerdict` (a separate Gradle build). A token the host cannot
        // read costs a full ack timeout plus a factually wrong message.
        assertEquals("name-collision", HotSwanDeliveryVerdict.NAME_COLLISION.token)
        assertEquals(
            "name-collision img 7",
            hotSwanDeliveryVerdictLine(HotSwanDeliveryVerdict.NAME_COLLISION, "img", 7L),
        )
    }
}
