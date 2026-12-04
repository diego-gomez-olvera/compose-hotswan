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

import com.skydoves.compose.hotswan.reload.HotSwanImageIdentity
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.UIKit.UIViewController
// UIViewController containment is an ObjC *category* -> a KN top-level extension needing an import.
import platform.UIKit.addChildViewController
import platform.UIKit.childViewControllers
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The container must write back a delivery verdict.
 *
 * The container presence marker only says "somebody is polling", not what the poll did. Promoting the gate
 * baseline on that marker alone would let a dead delivery (`dlopen` failure, an unresolvable entry, an
 * entry that threw (`ABANDONED`), an embed failure) produce a green build and fold a never-applied edit
 * into the baseline, excluding it from every later diff.
 *
 * These tests pin both halves: the wire format (exactly three whitespace-separated fields) and the wiring
 * (every terminal path of a delivery leaves a verdict, since the host reads absence as unproven).
 */
class HotSwanDeliveryVerdictTest {

    private val ackPath: String get() = assertNotNull(hotSwanContainerAckPath())

    private fun exists(path: String): Boolean =
        NSFileManager.defaultManager.fileExistsAtPath(path)

    private fun read(path: String): String? =
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)

    private fun deleteAck() {
        NSFileManager.defaultManager.removeItemAtPath(ackPath, null)
        NSFileManager.defaultManager.removeItemAtPath("$ackPath.tmp", null)
    }

    @BeforeTest
    fun clearTheVerdict() = deleteAck()

    @AfterTest
    fun cleanUp() {
        deleteAck()
        // A Resolved delivery also drops the warm-restart marker (it is the containment signal the
        // swapped-in image consumes); do not leave it for the tests that assert on it.
        hotSwanWarmRestartMarkerPath()?.let { NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    // ---- the wire format ---------------------------------------------------------------

    @Test
    fun theVocabularyIsTheExactSixWireTokens() {
        // A cross-process wire contract: the host's reader matches these strings literally, so a rename here
        // would silently turn every verdict into "unrecognised", which reads as unproven. Pinned as literals
        // so the spelling cannot drift with the enum.
        //
        // Tokens are additive: the host's `parseDeliveryAck` maps an unknown token to null (unproven), never
        // to success, so a container that grows one is read safely by a host that has never heard of it.
        // Order matters only for readability here; the host matches by string.
        assertEquals(
            listOf(
                "consumed",
                "no-container",
                "entry-missing",
                "entry-threw",
                "embed-failed",
                "stale-delivery",
                "name-collision",
            ),
            HotSwanDeliveryVerdict.entries.map { it.token },
        )
        assertEquals("hotswan_v2_container.ack", HOTSWAN_CONTAINER_ACK_NAME)
    }

    @Test
    fun aVerdictLineIsExactlyThreeWhitespaceSeparatedFields() {
        for (verdict in HotSwanDeliveryVerdict.entries) {
            val line = hotSwanDeliveryVerdictLine(verdict, "0xabc@App.debug.dylib", 1_700_000_000_123L)
            val fields = line.split(Regex("\\s+"))
            assertEquals(3, fields.size, "expected exactly three fields in: $line")
            assertEquals(verdict.token, fields[0], "field 1 must be the verdict token")
            assertEquals("0xabc@App.debug.dylib", fields[1], "field 2 must be the image identity")
            assertEquals(1_700_000_000_123L, fields[2].toLong(), "field 3 must be epoch millis")
        }
        // No trailing newline: a naive `split(" ")` on the raw text must still yield a parsable timestamp.
        val raw = hotSwanDeliveryVerdictLine(HotSwanDeliveryVerdict.CONSUMED, "0x1@x", 7L)
        assertEquals(7L, raw.split(" ")[2].toLong(), "a trailing newline would make this '7\\n'")
    }

    @Test
    fun anImageNameWithSpacesCannotShiftTheTimestampOutOfPosition() {
        // Not hypothetical: the image token is `<hash>@<Mach-O file name>` and that name is the product name,
        // so `My App.debug.dylib` is an ordinary iOS build. Left alone it would split field 2 in two and put
        // the timestamp in field 4, giving the host a verdict it could not date.
        val line = hotSwanDeliveryVerdictLine(
            HotSwanDeliveryVerdict.CONSUMED,
            "0xdead@My App.debug.dylib",
            42L,
        )
        val fields = line.split(Regex("\\s+"))
        assertEquals(3, fields.size, "whitespace in the image name must not add a field: $line")
        assertEquals("0xdead@My_App.debug.dylib", fields[1])
        assertEquals(42L, fields[2].toLong())
    }

    @Test
    fun aBlankImageTokenStillLeavesThreeFields() {
        val fields = hotSwanDeliveryVerdictLine(HotSwanDeliveryVerdict.ENTRY_THREW, "   ", 9L)
            .split(Regex("\\s+"))
        assertEquals(listOf("entry-threw", "<unknown-image>", "9"), fields)
    }

    // ---- the file ----------------------------------------------------------------------

    @Test
    fun theAckSitsBesideTheMarkerSoTheHostNeedsNoSecondDiscoveryStep() {
        val marker = assertNotNull(hotSwanContainerMarkerPath())
        assertEquals("$marker.ack", ackPath)
        assertEquals(marker.substringBeforeLast('/'), ackPath.substringBeforeLast('/'))
    }

    @Test
    fun theWriteIsAtomicAndLeavesNoStagingFileBehind() {
        val dir = NSTemporaryDirectory().trimEnd('/') + "/hotswan-verdict-${hotSwanNowUnixMs()}"
        NSFileManager.defaultManager.createDirectoryAtPath(
            dir,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        val path = "$dir/$HOTSWAN_CONTAINER_ACK_NAME"

        assertTrue(hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.CONSUMED, path, "0x1@A", 11L))
        assertEquals("consumed 0x1@A 11", read(path))
        assertFalse(exists("$path.tmp"), "the staging file must be renamed away, not left in Documents")

        // Overwriting goes through `rename(2)`, which replaces: there is deliberately no unlink step, because
        // the instant in which the file is absent is exactly the state the host reads as "unproven". A
        // move-based implementation would fail here (the destination exists), which is why this is not
        // `NSFileManager.moveItemAtPath`.
        assertTrue(hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.ENTRY_THREW, path, "0x1@A", 12L))
        assertEquals("entry-threw 0x1@A 12", read(path))
        assertFalse(exists("$path.tmp"))

        NSFileManager.defaultManager.removeItemAtPath(dir, null)
    }

    @Test
    fun aWriteThatCannotSucceedReportsFalseInsteadOfThrowingIntoTheReloadPath() {
        // Called from the arms that exist because something already went wrong. A diagnostic write must
        // never turn "the reload failed, the old UI is intact" into a crash.
        assertFalse(
            hotSwanWriteDeliveryVerdict(
                HotSwanDeliveryVerdict.EMBED_FAILED,
                "/no-such-directory-zzz/$HOTSWAN_CONTAINER_ACK_NAME",
                "0x1@A",
                1L,
            ),
        )
        // A null path (Documents unresolvable) is the same story, and must not throw either.
        assertFalse(hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.CONSUMED, null, "0x1@A", 1L))
        hotSwanClearDeliveryVerdict("/no-such-directory-zzz/$HOTSWAN_CONTAINER_ACK_NAME")
        hotSwanClearDeliveryVerdict(null)
    }

    // ---- every terminal path of a delivery leaves a verdict -----------------------------
    //
    // Each drives the exact production path via [HotSwanReloadContainerViewController.applyEntryResolution],
    // the seam the container exposes so the outcomes can be exercised without a real `dlopen`.

    private fun verdictToken(): String? = read(ackPath)?.split(Regex("\\s+"))?.firstOrNull()

    private fun freshContainer(): HotSwanReloadContainerViewController {
        val container = HotSwanReloadContainerViewController()
        container.view // force viewDidLoad first (it hosts the baseline and clears any stale verdict)
        deleteAck() //  ...so whatever the ack says next can only have come from the delivery below.
        return container
    }

    @Test
    fun anUnresolvableEntryLeavesAnEntryMissingVerdict() {
        val container = freshContainer()
        container.applyEntryResolution("r1", "NoSuchFacadeKt", HotSwanEntryResolution.NotFound)
        assertEquals(
            "entry-missing",
            verdictToken(),
            "a delivery whose entry cannot be resolved is never retried (`loaded` holds its name), so a " +
                "missing verdict here is a permanent silent-green plus a baseline promotion",
        )
    }

    @Test
    fun anEntryThatThrewLeavesAnEntryThrewVerdictRatherThanSilence() {
        val container = freshContainer()
        container.applyEntryResolution(
            "r2",
            "FixtureKt",
            HotSwanEntryResolution.EntryThrew("+mainViewController threw in the reload image: boom"),
        )
        assertEquals(
            "entry-threw",
            verdictToken(),
            "ABANDONED is the most misleading outcome to a marker-only host: the container IS hosting, " +
                "so the marker says 'consumption guaranteed-eventual' about a framework it just refused",
        )
    }

    @Test
    fun aRealSwapLeavesAConsumedVerdictStampedWithThisImage() {
        val container = freshContainer()
        val generation = UIViewController(nibName = null, bundle = null)
        container.applyEntryResolution("r3", "FixtureKt", HotSwanEntryResolution.Resolved(generation))

        // The default embed seam is the real `embed`, proven here so the embed-failure test below cannot be
        // accused of testing only its own substitute.
        assertTrue(container.childViewControllers.contains(generation), "the good delivery must embed")

        val fields = assertNotNull(read(ackPath)).split(Regex("\\s+"))
        assertEquals("consumed", fields[0])
        assertEquals(
            HotSwanImageIdentity.token,
            fields[1],
            "the verdict must name the image that answered, exactly as the port file and the Ok trailer do",
        )
        assertTrue(fields[2].toLong() > 0L, "the timestamp is what lets the host date the verdict")
    }

    @Test
    fun anEmbedFailureLeavesAnEmbedFailedVerdict() {
        val container = freshContainer()
        // The one arm no test can reach through UIKit: `embed` fails only inside the containment dance, and
        // every way to make UIKit fail there raises an ObjC exception (which KN does not convert into a
        // Throwable) or traps on the export bridge. Hence the seam (see [embedResolved]).
        container.embedResolved = { error("simulated UIKit containment failure") }
        val generation = UIViewController(nibName = null, bundle = null)
        container.applyEntryResolution("r4", "FixtureKt", HotSwanEntryResolution.Resolved(generation))

        assertEquals(
            "embed-failed",
            verdictToken(),
            "the previous VC is kept and the delivery is dead — the host must not read that as delivered",
        )
        assertFalse(container.childViewControllers.contains(generation))
    }

    @Test
    fun aContainerThatStartsHostingClearsAPreviousSessionsVerdict() {
        // The cold-launch reset deletes the presence marker; the verdict beside it has to go the same way or
        // a previous session's `consumed` outlives the process that earned it (a false green over a screen
        // no reload touched). Cleared where the container declares its presence, which is also the point
        // after which anything the file says is true of this process.
        assertTrue(hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.CONSUMED, ackPath, "0xstale@Old", 1L))
        assertTrue(exists(ackPath), "precondition: a stale verdict is on disk")

        HotSwanReloadContainerViewController().view // viewDidLoad -> cold-launch reset + marker + clear

        assertFalse(exists(ackPath), "a fresh container has consumed nothing, so it must inherit no verdict")
        assertTrue(
            exists(assertNotNull(hotSwanContainerMarkerPath())),
            "...while still publishing the presence marker the clear is paired with",
        )
    }

    // ---- the launch-time verdict: nothing in this process will consume anything ---------

    @Test
    fun anEntryTheAutoContainerDeclinesToWrapLeavesANoContainerVerdict() {
        // An entry VC the app already placed in a hierarchy is returned unwrapped, because
        // `addChildViewController` would rip it out of its live position. So the compiler injected the
        // container call and the process still has no poller: the one case where the runtime can state "no
        // delivery will ever be consumed here" at launch.
        // Precondition: `no-container` is only the honest verdict when no container is hosting. The slot is
        // claimed by the container factories, and this binary is one process, so an earlier test's factory
        // call would otherwise leave the slot taken and short-circuit this call.
        hotSwanReleaseContainerSlotForTest()
        val parent = UIViewController(nibName = null, bundle = null)
        val entry = UIViewController(nibName = null, bundle = null)
        parent.addChildViewController(entry)

        val hosted = hotSwanHostInReloadContainer(entry, "Main_iosKt")

        assertEquals(entry, hosted, "an already-placed entry must be returned unwrapped")
        assertEquals(
            "no-container",
            verdictToken(),
            "otherwise the only trace is one device log line, and the host is left inferring from an " +
                "absent marker instead of reading a stated cause",
        )
    }
}
