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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A delivered framework must not outlive the base app build it was compiled against.
 *
 * The poll adopts the newest `*.framework` not yet in `loaded`. Without a provenance check, a developer
 * who hot-reloads, then rebuilds fresh source in Xcode and runs, would see the old reload while every
 * channel reports success (the delivery really was consumed).
 *
 * Pinned here:
 *  1. the decision table ([hotSwanJudgeDelivery]), pure, so every row is stated rather than reasoned
 *     about, including the two fail-open rows that keep this gate from becoming a new way for a reload
 *     to stop working;
 *  2. the base image stamp: whitespace-free, and different for a relinked image;
 *  3. the sidecar: beside the delivery, not inside it (the host's `deleteRecursively` + `renameTo`
 *     delivery protocol destroys anything within);
 *  4. the wiring: the container's own poll refuses a stale delivery, leaves the `stale-delivery`
 *     verdict for the host, and still adopts a good one (the anti-vacuity control: a gate that refuses
 *     everything would pass every refusal test and break every reload).
 */
class HotSwanDeliveryProvenanceTest {

    private val fm = NSFileManager.defaultManager
    private lateinit var docs: String

    private val ackPath: String get() = assertNotNull(hotSwanContainerAckPath())

    @BeforeTest
    fun setUp() {
        docs = NSTemporaryDirectory().trimEnd('/') + "/hotswan-provenance-" +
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

    /** Plant a delivered framework bundle (dir + Mach-O) and give its binary [modifiedAt] epoch seconds. */
    private fun plantDelivery(name: String, modifiedAt: Double): String {
        val bundle = "$docs/$name.framework"
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)
        val binary = "$bundle/$name"
        fm.createFileAtPath(binary, null, null)
        setModified(binary, modifiedAt)
        setModified(bundle, modifiedAt)
        return binary
    }

    private fun setModified(path: String, epochSeconds: Double) {
        fm.setAttributes(
            mapOf<Any?, Any>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(epochSeconds)),
            ofItemAtPath = path,
            error = null,
        )
    }

    private fun nowSeconds(): Double = NSDate().timeIntervalSince1970

    /**
     * A modification time older than the running binary, which is what every "stale delivery" case here
     * means and what the gate compares against.
     *
     * Anchored to `builtAt` rather than `now - 24h`: the base image is the test executable itself, so a
     * fixed offset from now stops being older than it once the tree has not been rebuilt for a day.
     */
    private fun beforeBaseImage(): Double = assertNotNull(hotSwanBaseImage()).builtAtEpochSeconds - 60.0

    // ── 1. The decision table ────────────────────────────────────────────────────────────────────────

    private fun base(stamp: String, builtAt: Double) = HotSwanBaseImage(stamp, builtAt)

    @Test
    fun aDeliveryOlderThanTheBaseAppBuildIsRefused() {
        // The core defect as one row: the developer rebuilt at t=2000, the reload on disk is from
        // t=1000. Nothing about the delivery itself is wrong; it is simply not this app's code.
        val verdict = hotSwanJudgeDelivery(
            deliveredAtEpochSeconds = 1000.0,
            base = base("App.debug.dylib:100:2000000", builtAt = 2000.0),
            recordedBaseStamp = null,
        )
        assertEquals(
            HotSwanDeliveryProvenance.BaseIsNewer(baseBuiltAt = 2000.0, deliveredAt = 1000.0),
            verdict,
            "a reload delivered BEFORE the running binary was linked predates the code on screen and " +
                "must never be dlopen'd — this is the `RELOAD…` chips that exist in no source file",
        )
    }

    @Test
    fun aDeliveryNewerThanTheBaseAppBuildIsAdopted() {
        // The normal reload: the app was installed, then an edit was delivered into it.
        assertEquals(
            HotSwanDeliveryProvenance.Adopt,
            hotSwanJudgeDelivery(2000.0, base("A:1:1", builtAt = 1000.0), recordedBaseStamp = null),
            "the ordinary hot reload must be untouched by this gate",
        )
    }

    @Test
    fun aDeliveryWrittenInTheSameSecondAsTheBaseIsAdopted() {
        // Strict `>`, no fuzz in either direction: equality is not evidence of staleness, and a real
        // rebuild moves the link time by minutes, so a tolerance would only blunt the check.
        assertEquals(
            HotSwanDeliveryProvenance.Adopt,
            hotSwanJudgeDelivery(1000.0, base("A:1:1", builtAt = 1000.0), recordedBaseStamp = null),
        )
    }

    @Test
    fun aDeliveryRecordedAgainstADifferentBuildIsRefusedEvenThoughItIsNewer() {
        // The half the clock cannot see: an older base installed over a newer delivery. The delivery
        // wins on mtime and is still foreign, which is why the sidecar exists.
        val verdict = hotSwanJudgeDelivery(
            deliveredAtEpochSeconds = 9000.0,
            base = base("App.debug.dylib:222:9", builtAt = 1000.0),
            recordedBaseStamp = "App.debug.dylib:111:8",
        )
        assertEquals(
            HotSwanDeliveryProvenance.ForeignBase("App.debug.dylib:111:8", "App.debug.dylib:222:9"),
            verdict,
            "a delivery adopted by another build of this app is not this build's code, whatever the clock says",
        )
    }

    @Test
    fun aDeliveryRecordedAgainstThisSameBuildIsAdopted() {
        assertEquals(
            HotSwanDeliveryProvenance.Adopt,
            hotSwanJudgeDelivery(9000.0, base("A:1:1", builtAt = 1000.0), recordedBaseStamp = "A:1:1"),
            "re-seeing the delivery this very build adopted must not be turned into a refusal",
        )
    }

    @Test
    fun identityIsCheckedBeforeOrdering() {
        // Both halves fire. The one reported is the one with positive evidence (the recorded stamp)
        // rather than the inference from two clocks, because it names the cause more precisely.
        assertTrue(
            hotSwanJudgeDelivery(1000.0, base("B:1:1", builtAt = 2000.0), "A:1:1")
                is HotSwanDeliveryProvenance.ForeignBase,
        )
    }

    @Test
    fun anUnreadableBaseImageFailsOpen() {
        // Fail-open, deliberately, like HotSwanImageIdentity's ownership probe: a reload runtime must
        // never start refusing pushes because it could not stat a file.
        assertEquals(
            HotSwanDeliveryProvenance.Adopt,
            hotSwanJudgeDelivery(0.0, base = null, recordedBaseStamp = "anything"),
            "no base image ⇒ nothing to compare ⇒ adopt, as if there were no provenance gate",
        )
    }

    @Test
    fun anAbsentOrBlankSidecarFallsBackToTheOrderingRuleAlone() {
        // A delivery made by an older hotswan (or one whose sidecar was lost) still gets the ordering
        // half, which needs no cooperation from anything.
        for (recorded in listOf(null, "", "   ")) {
            assertEquals(
                HotSwanDeliveryProvenance.Adopt,
                hotSwanJudgeDelivery(2000.0, base("A:1:1", 1000.0), recorded),
                "recorded=<$recorded> must not by itself refuse a delivery that is newer than the base",
            )
            assertTrue(
                hotSwanJudgeDelivery(1000.0, base("A:1:1", 2000.0), recorded)
                    is HotSwanDeliveryProvenance.BaseIsNewer,
                "recorded=<$recorded> must still leave the ordering rule in force",
            )
        }
    }

    @Test
    fun aDeliveryWhoseOwnTimestampCannotBeReadIsRefusedRatherThanTrusted() {
        // [hotSwanFileModifiedAt] answers 0.0 for an unreadable file, which reads here as "the dawn of
        // time". Against a base image that has a readable time that is a refusal, the safe direction: a
        // delivery that cannot be shown to be current is not current.
        assertTrue(
            hotSwanJudgeDelivery(hotSwanFileModifiedAt("$docs/no-such-file"), base("A:1:1", 1000.0), null)
                is HotSwanDeliveryProvenance.BaseIsNewer,
        )
    }

    // ── 2. The base image stamp ──────────────────────────────────────────────────────────────────────

    @Test
    fun theStampIsWhitespaceFreeForAnOrdinaryProductNameWithSpaces() {
        // `My App.debug.dylib` is a perfectly ordinary iOS build, and the stamp is read back as a single
        // whitespace-delimited token from the sidecar.
        val stamp = hotSwanBaseImageStamp("/x/y/My App.debug.dylib", 104_057_088L, 1_785_000_000.0)
        assertEquals("My_App.debug.dylib:104057088:1785000000000", stamp)
        assertEquals(1, stamp.split(Regex("\\s+")).size, "a stamp must never split into two tokens")
    }

    @Test
    fun relinkingTheBaseImageChangesItsStamp() {
        val before = hotSwanBaseImageStamp("/x/App.debug.dylib", 100L, 1000.0)
        assertTrue(before != hotSwanBaseImageStamp("/x/App.debug.dylib", 100L, 2000.0), "mtime moved")
        assertTrue(before != hotSwanBaseImageStamp("/x/App.debug.dylib", 101L, 1000.0), "size moved")
        assertEquals(before, hotSwanBaseImageStamp("/other/dir/App.debug.dylib", 100L, 1000.0),
            "only the file NAME is used, so a container-path change is not a rebuild")
    }

    @Test
    fun thisProcessCanIdentifyItsOwnBaseImage() {
        // The production path, end to end, in the real running binary: `dladdr` to the Mach-O this code
        // is in, then stat it. If this ever returns null the whole gate silently degrades to fail-open,
        // so it is asserted rather than assumed.
        val image = assertNotNull(hotSwanBaseImage(), "the running image must be identifiable")
        assertTrue(image.stamp.isNotBlank())
        assertTrue(image.builtAtEpochSeconds > 0.0, "the base image must carry a real link time")
        assertEquals(image.stamp, assertNotNull(hotSwanBaseImage()).stamp, "the stamp must be stable")
    }

    // ── 3. The sidecar ───────────────────────────────────────────────────────────────────────────────

    @Test
    fun theSidecarSitsBesideTheDeliveryNotInsideIt() {
        // Inside the bundle it would be destroyed by the next delivery of the same name, and the IDE's
        // `hotswanreload<N>` counter resets to 0 on every restart, so same-name re-delivery is routine.
        assertEquals(
            "$docs/hotswanreload1.framework.hotswan-base",
            hotSwanDeliveryBaseStampPath(docs, "hotswanreload1.framework"),
        )
    }

    @Test
    fun theSidecarRoundTripsAndAnAbsentOneReadsAsNull() {
        val path = hotSwanDeliveryBaseStampPath(docs, "r.framework")
        assertNull(hotSwanReadDeliveryBaseStamp(path), "no sidecar ⇒ unknown, never a refusal")
        assertTrue(hotSwanRecordDeliveryBaseStamp(path, "App:1:2"))
        assertEquals("App:1:2", hotSwanReadDeliveryBaseStamp(path))
        // Total: an unwritable path is reported, never thrown into the poll.
        assertFalse(hotSwanRecordDeliveryBaseStamp("/no-such-dir-zzz/x", "App:1:2"))
    }

    // ── 4. The wiring: the container's own poll ──────────────────────────────────────────────────────
    //
    // Driven through [HotSwanReloadContainerViewController.poll] with the two seams the container exposes
    // for this ([deliveryDirectoryOverride], [loadDelivery]); `viewDidLoad` is deliberately not run, so
    // no poll timer exists to race these assertions.

    private class PollHarness {
        val container = HotSwanReloadContainerViewController()
        val opened = mutableListOf<String>()
        val reclaimed = mutableListOf<String>()
    }

    private fun harness(): PollHarness = PollHarness().also {
        it.container.deliveryDirectoryOverride = docs
        it.container.loadDelivery = { base, _ -> it.opened += base }
        // Reclamation is recorded, not performed, in this harness: a real delete would remove the
        // sidecar/bundle the assertions inspect, and they would pass because the evidence vanished. The
        // reclaim wiring has its own tests below, driven with the production seam in place.
        it.container.reclaim = { _, name -> it.reclaimed += name }
    }

    @Test
    fun aStaleDeliveryIsNeverDlopenedAndLeavesAStaleDeliveryVerdict() {
        // The headline: a delivery from a previous session, sitting in Documents, older than the running
        // binary, must not be dlopen'd.
        val h = harness()
        plantDelivery("hotswanfix1", modifiedAt = beforeBaseImage())

        h.container.poll()

        assertEquals(
            emptyList(),
            h.opened,
            "a delivery older than the app you just built must NOT be dlopen'd — this is the defect: " +
                "the app rendered a previous session's reload over freshly-built source",
        )
        assertEquals(
            "stale-delivery",
            verdictToken(),
            "the discard must be ON THE WIRE: an ABSENT verdict is read by the host as `unproven`, which " +
                "is what let it print `delivered … BUILD SUCCESSFUL` and promote the gate baseline",
        )
    }

    @Test
    fun aFreshDeliveryIsStillAdoptedAndRecordsWhichBuildAdoptedIt() {
        // Anti-vacuity: a gate that refused everything would pass every refusal test above while
        // breaking hot reload outright, so the adopt arm is checked in the same harness.
        val h = harness()
        plantDelivery("hotswanreload9", modifiedAt = nowSeconds() + 5.0)

        h.container.poll()

        assertEquals(listOf("hotswanreload9"), h.opened, "an ordinary hot reload must still be adopted")
        assertNull(verdictToken(), "an adopted delivery's verdict is written by the swap, not by the gate")
        assertEquals(
            assertNotNull(hotSwanBaseImage()).stamp,
            hotSwanReadDeliveryBaseStamp(hotSwanDeliveryBaseStampPath(docs, "hotswanreload9.framework")),
            "adoption must record WHICH build adopted it, or a later launch has nothing to compare",
        )
    }

    @Test
    fun aDeliveryAdoptedByAnotherBuildIsNeverDlopenedOnThisOne() {
        // The cross-build case the clock cannot see, through the real poll: the delivery is newer than
        // this binary, and its sidecar names a build this is not.
        val h = harness()
        plantDelivery("hotswanreload3", modifiedAt = nowSeconds() + 5.0)
        hotSwanRecordDeliveryBaseStamp(
            hotSwanDeliveryBaseStampPath(docs, "hotswanreload3.framework"),
            "SomeOther.debug.dylib:1:1",
        )

        h.container.poll()

        assertEquals(emptyList(), h.opened, "a delivery belonging to another build must not be adopted")
        assertEquals("stale-delivery", verdictToken())
    }

    @Test
    fun aRefusedDeliveryIsRefusedOnceAndDoesNotBlockTheNextOne() {
        // `loaded` is updated before the judgement, so a refusal is not re-logged every second for the
        // life of the process, and a refusal must not poison the poll for the good delivery that
        // follows it (the developer's very next save).
        val h = harness()
        plantDelivery("hotswanfix1", modifiedAt = beforeBaseImage())
        h.container.poll()
        h.container.poll()
        assertEquals(emptyList(), h.opened, "the stale one stays refused")

        deleteAck()
        plantDelivery("hotswanreload2", modifiedAt = nowSeconds() + 5.0)
        h.container.poll()
        assertEquals(
            listOf("hotswanreload2"),
            h.opened,
            "the next save must reload normally — a refusal is about one delivery, not about the session",
        )
    }

    @Test
    fun aPartiallyDeliveredFrameworkIsStillLeftForTheNextTick() {
        // The order of the provenance gate against the partial-delivery guard: a bundle whose Mach-O has
        // not landed yet must not be judged (and thereby permanently refused); it must simply be retried.
        val h = harness()
        val bundle = "$docs/hotswanreload8.framework"
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)

        h.container.poll()
        assertNull(verdictToken(), "an in-flight delivery is not a refusal")

        fm.createFileAtPath("$bundle/hotswanreload8", null, null)
        setModified("$bundle/hotswanreload8", nowSeconds() + 5.0)
        h.container.poll()
        assertEquals(listOf("hotswanreload8"), h.opened, "the next tick must pick it up once complete")
    }

    // ── 5. Reclamation: the bound on `Documents/` growth during a session ───────────────────────────
    //
    // Each full reload copies a large framework into `Documents/`, and delivery base names are unique,
    // so no delivery overwrites an earlier one. Without in-session reclamation, the only cleanup would
    // be the cold-launch purge, which by definition does not happen during a reload session.

    @Test
    fun onlyADeliveredFrameworkIsEverReclaimable() {
        // The guard on a recursive delete inside the directory that also holds `hotswan_state.bin`, the
        // port file, the presence marker and the verdict. A bug here would not look like a bug; it would
        // look like state loss.
        assertTrue(hotSwanIsReclaimableDelivery("hotswanreload1.framework"))
        assertFalse(hotSwanIsReclaimableDelivery("hotswan_state.bin"))
        assertFalse(hotSwanIsReclaimableDelivery("hotswan_v2_container"))
        assertFalse(hotSwanIsReclaimableDelivery("hotswan_v2_container.ack"))
        assertFalse(hotSwanIsReclaimableDelivery("hotswanreload1.framework.hotswan-base"))
        assertFalse(hotSwanIsReclaimableDelivery(".stg_hotswanreload1.framework"), "still being written")
        assertFalse(hotSwanIsReclaimableDelivery(".framework"), "a bare suffix names no delivery")
        assertFalse(hotSwanIsReclaimableDelivery(""))
    }

    @Test
    fun reclaimingADeliveryTakesItsProvenanceSidecarWithIt() {
        // The sidecar exists so a later process can tell whose build a surviving delivery belongs to. A
        // reclaimed delivery has no later process to confuse, and a sidecar describing a bundle that is
        // gone is the stale answer the gate exists to avoid (the same pairing rule the cold-launch purge
        // applies).
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds())
        val sidecar = hotSwanDeliveryBaseStampPath(docs, "hotswanreload1.framework")
        assertTrue(hotSwanRecordDeliveryBaseStamp(sidecar, "App.debug.dylib:1:1"))

        assertTrue(hotSwanReclaimDelivery(docs, "hotswanreload1.framework"))

        assertFalse(fm.fileExistsAtPath("$docs/hotswanreload1.framework"), "the payload must be gone")
        assertFalse(fm.fileExistsAtPath(sidecar), "and so must the sidecar that only described it")
        // Total: reclaiming what is not there, or what must never be deleted, is a no-op, not a throw.
        assertTrue(hotSwanReclaimDelivery(docs, "neverdelivered.framework"), "absent ⇒ already reclaimed")
        fm.createFileAtPath("$docs/hotswan_state.bin", null, null)
        assertFalse(hotSwanReclaimDelivery(docs, "hotswan_state.bin"))
        assertTrue(fm.fileExistsAtPath("$docs/hotswan_state.bin"), "the state file must survive")
    }

    @Test
    fun everyTerminalVerdictReclaimsItsPayloadThroughTheRealPoll() {
        // The wiring, with the production reclaim in place: adopt, provenance refusal and name collision
        // are the three ways a delivery reaches a terminal verdict, and each must leave nothing behind.
        // `loadDelivery` is still stubbed (a real `dlopen` of a real Mach-O is not drivable here), which
        // is faithful: reclamation happens after it returns, whatever it did.
        val opened = mutableListOf<String>()
        val container = HotSwanReloadContainerViewController()
        container.deliveryDirectoryOverride = docs
        container.loadDelivery = { base, _ -> opened += base }

        // (a) Adopted.
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 5.0)
        container.poll()
        assertEquals(listOf("hotswanreload1"), opened, "precondition: the delivery was adopted")
        assertFalse(
            fm.fileExistsAtPath("$docs/hotswanreload1.framework"),
            "an adopted payload has no remaining consumer — the image is mapped, the file is residue",
        )

        // (b) Name collision: a new payload under the burned name. The record is in memory, so the
        //     reclaim above cannot have weakened it.
        deleteAck()
        plantDelivery("hotswanreload1", modifiedAt = nowSeconds() + 60.0)
        container.poll()
        assertEquals("name-collision", verdictToken(), "reclaiming must not blunt collision detection")
        assertEquals(listOf("hotswanreload1"), opened, "and the colliding payload is still not opened")
        assertFalse(fm.fileExistsAtPath("$docs/hotswanreload1.framework"))

        // (c) Stale: refused by the provenance gate, never opened, reclaimed all the same.
        deleteAck()
        plantDelivery("hotswanold", modifiedAt = beforeBaseImage())
        container.poll()
        assertEquals("stale-delivery", verdictToken())
        assertFalse(fm.fileExistsAtPath("$docs/hotswanold.framework"))

        // Anti-vacuity: reclamation must not become a way for reloads to stop happening.
        deleteAck()
        plantDelivery("hotswanreload2", modifiedAt = nowSeconds() + 5.0)
        container.poll()
        assertEquals(
            listOf("hotswanreload1", "hotswanreload2"),
            opened,
            "the next delivery must still be adopted normally",
        )
    }

    @Test
    fun anInFlightDeliveryIsNeverReclaimed() {
        // The one file in `Documents/` that looks exactly like a delivery and is not ours to touch: a
        // bundle the host is still copying. It is not judged, so it must not be reclaimed either (the
        // partial-delivery guard returns before any terminal verdict).
        val container = HotSwanReloadContainerViewController()
        container.deliveryDirectoryOverride = docs
        container.loadDelivery = { _, _ -> }
        val bundle = "$docs/hotswanreload9.framework"
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)

        container.poll()

        assertTrue(fm.fileExistsAtPath(bundle), "a delivery mid-copy must survive the tick that saw it")
    }
}
