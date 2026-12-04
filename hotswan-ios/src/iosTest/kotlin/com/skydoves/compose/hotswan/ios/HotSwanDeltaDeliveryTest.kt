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

import com.skydoves.compose.hotswan.reload.HotSwanDeltaOutcome
import com.skydoves.compose.hotswan.reload.HotSwanDeltaRefusal
import com.skydoves.compose.hotswan.reload.HotSwanNativeBlocks
import com.skydoves.compose.hotswan.reload.HotSwanNativeDelta
import com.skydoves.compose.hotswan.reload.HotSwanReloadDiag
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.posix.memcpy
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

/**
 * Pins the delta delivery contract.
 *
 * A compiled reload delta is a different artifact class from a `.framework` delivery, so it has its own
 * provenance and ack contract; see [HotSwanDeltaProvenance] for the design and [HotSwanDeltaPoll] for the
 * wiring. This file covers, in order:
 *  1. the decision table ([hotSwanJudgeDelta]): pure, so every row is stated, including the fail-open
 *     rows that keep this gate from blocking reloads and the delta-specific closure row;
 *  2. the ack vocabulary: a separate file and a disjoint token space, so a delta verdict can never turn
 *     a consumed framework into an unknown token, plus a total refusal mapping;
 *  3. the pass ([HotSwanDeltaPoll]): every arm, including unrelocated, zero-install and
 *     installed-then-reverted, which separate a refused reload from a dead process or a silent lie;
 *  4. the container wiring: one tick runs both legs, they do not see each other's files, and a warm
 *     restart shuts the delta leg down instead of letting it install into a registry nothing renders.
 *
 * A unit test here cannot install a real Kotlin delta: a delta is a `-p dynamic_cache` image that binds
 * to the running Kotlin world through `LC_LOAD_DYLIB`, and a Kotlin/Native test binary statically links
 * its own `HotSwanBlocks`. So the arms after a successful `dlopen` (`delta-installed`, `delta-zero-install`,
 * `delta-reverted`) go through the [HotSwanDeltaPoll.loadDelta] seam, while the arms reachable with a real
 * file (malformed, unrelocated, entry missing) go through the real `HotSwanNativeDelta.load`, `dlopen`
 * included. The end-to-end proof that a real delta renders lives in the dynamic-cache harness.
 */
class HotSwanDeltaDeliveryTest {

    private val fm = NSFileManager.defaultManager
    private lateinit var docs: String
    private var flagBefore: Boolean = false

    private val ackPath: String get() = assertNotNull(hotSwanDeltaAckPath())

    @BeforeTest
    fun setUp() {
        docs = NSTemporaryDirectory().trimEnd('/') + "/hotswan-delta-" +
            Random.nextInt(Int.MAX_VALUE).toString(16)
        fm.createDirectoryAtPath(docs, withIntermediateDirectories = true, attributes = null, error = null)
        flagBefore = HotSwanNativeBlocks.enabled
        HotSwanNativeBlocks.enabled = true
        HotSwanNativeDelta.resetForTest()
        clearAcks()
    }

    @AfterTest
    fun tearDown() {
        fm.removeItemAtPath(docs, null)
        HotSwanNativeBlocks.enabled = flagBefore
        HotSwanNativeDelta.resetForTest()
        clearAcks()
    }

    private fun clearAcks() {
        hotSwanClearDeltaVerdict()
        hotSwanClearDeliveryVerdict()
    }

    private fun deltaToken(): String? = firstToken(ackPath)

    private fun frameworkToken(): String? = firstToken(assertNotNull(hotSwanContainerAckPath()))

    private fun firstToken(path: String): String? =
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
            ?.split(Regex("\\s+"))?.firstOrNull()

    private fun nowSeconds(): Double = NSDate().timeIntervalSince1970

    private fun setModified(path: String, epochSeconds: Double) {
        fm.setAttributes(
            mapOf<Any?, Any>(NSFileModificationDate to NSDate.dateWithTimeIntervalSince1970(epochSeconds)),
            ofItemAtPath = path,
            error = null,
        )
    }

    /** Plant a delta file made of [bytes] and give it [modifiedAt]. Returns its full path. */
    private fun plantDelta(
        name: String,
        modifiedAt: Double = nowSeconds() + 5.0,
        bytes: ByteArray = machO64(listOf(SYSTEM_DEP)),
    ): String {
        val path = "$docs/$name${HotSwanNativeDelta.DELTA_SUFFIX}"
        writeBytes(path, bytes)
        setModified(path, modifiedAt)
        return path
    }

    private fun writeBytes(path: String, bytes: ByteArray) {
        val file = fopen(path, "wb") ?: error("cannot create $path")
        try {
            bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), file) }
        } finally {
            fclose(file)
        }
    }

    /** A pass with everything stubbed but the piece under test; production defaults are opted into. */
    private fun poll(
        load: (String) -> HotSwanDeltaOutcome = { refused(HotSwanDeltaRefusal.ENTRY_MISSING) },
        base: () -> HotSwanBaseImage? = { HotSwanBaseImage("Test.kexe:1:1000", 1_000.0) },
        superseded: () -> Boolean = { false },
        installed: (Int) -> Boolean = { true },
        gatePending: (Int) -> Boolean = { false },
        hasComposed: (Int) -> Boolean = { true },
        revertSibling: ((Int) -> Unit)? = null,
    ) = HotSwanDeltaPoll(
        directory = { docs },
        loadDelta = load,
        baseImage = base,
        isSuperseded = superseded,
        stillInstalled = installed,
        gatePending = gatePending,
        hasComposed = hasComposed,
        nowMs = { clockMs },
    ).also { p -> revertSibling?.let { p.revertSibling = it } }

    /**
     * The clock every poll built by [poll] reads.
     *
     * The settle window is a stated number of milliseconds since the install ([HOTSWAN_DELTA_SETTLE_MIN_MS]
     * / [HOTSWAN_DELTA_SETTLE_MAX_MS]) rather than "one timer tick", so a test that wants the verdict has
     * to say that time passed. Advancing it explicitly is the point: a test that ticks twice with no time
     * in between is asserting something the device never does.
     */
    private var clockMs: Long = 1_000L

    /** Tick with the whole settle window behind it: the pass that is entitled to reach a verdict. */
    private fun HotSwanDeltaPoll.settleTick() {
        clockMs += HOTSWAN_DELTA_SETTLE_MAX_MS
        tick()
    }

    /**
     * Read a repo-relative source file, walking up from every anchor this process can name.
     *
     * A Kotlin/Native simulator test binary does not run with the Gradle project as its working
     * directory, so the executable's own path (`.../hotswan-ios/build/bin/iosSimulatorArm64/debugTest/…`)
     * is the anchor that actually reaches the tree. Both are tried, and the caller asserts non-null: a
     * source pin that silently reads nothing is worse than no pin at all.
     */
    private fun sourceFileNamed(relative: String): String? {
        val anchors = listOfNotNull(
            NSFileManager.defaultManager.currentDirectoryPath,
            NSProcessInfo.processInfo.arguments.firstOrNull() as? String,
            NSBundle.mainBundle.executablePath,
        )
        for (anchor in anchors) {
            var dir: String? = anchor
            repeat(12) {
                val here = dir ?: return@repeat
                for (candidate in listOf("$here/$relative", "$here/hotswan-ios/$relative")) {
                    if (fm.fileExistsAtPath(candidate)) return readText(candidate)
                }
                dir = here.trimEnd('/').substringBeforeLast('/').ifEmpty { null }
            }
        }
        return null
    }

    private fun readText(path: String): String? =
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)

    private fun refused(cause: HotSwanDeltaRefusal) =
        HotSwanDeltaOutcome.Refused("refused for the test: $cause", cause)

    // ── 1. the decision table ────────────────────────────────────────────────────────────────────────

    private fun judge(
        deliveredAt: Double,
        base: HotSwanBaseImage? = HotSwanBaseImage("App.dylib:10:1000", 100.0),
        sidecar: String? = null,
        closure: List<HotSwanDeltaClosureEntry> = emptyList(),
    ) = hotSwanJudgeDelta(deliveredAt, base, sidecar, closure)

    @Test
    fun aDeltaNewerThanTheBaseWithNothingElseAgainstItIsAdopted() {
        assertEquals(HotSwanDeltaProvenance.Adopt, judge(deliveredAt = 200.0))
    }

    @Test
    fun aDeltaOlderThanTheBaseAppBuildIsRefused() {
        val verdict = judge(deliveredAt = 50.0)
        val ordering = verdict as? HotSwanDeltaProvenance.BaseIsNewer
        assertNotNull(ordering, "a delta predating the running binary must be refused: $verdict")
        assertEquals(100.0, ordering.baseBuiltAt)
        assertEquals(50.0, ordering.deliveredAt)
    }

    @Test
    fun aDeltaWrittenInTheSameSecondAsTheBaseIsAdopted() {
        // Strict `>`, exactly like the framework gate: same-second is not evidence of staleness, and a
        // tolerance in the other direction would only blunt the check.
        assertEquals(HotSwanDeltaProvenance.Adopt, judge(deliveredAt = 100.0))
    }

    @Test
    fun aDeltaRecordedAgainstADifferentBuildIsRefusedEvenThoughItIsNewer() {
        val verdict = judge(deliveredAt = 5_000.0, sidecar = "Other.dylib:9:9")
        val foreign = verdict as? HotSwanDeltaProvenance.ForeignBase
        assertNotNull(foreign, "identity must catch what the clock cannot: $verdict")
        assertEquals("Other.dylib:9:9", foreign.recorded)
        assertEquals("App.dylib:10:1000", foreign.current)
    }

    @Test
    fun identityIsCheckedBeforeOrdering() {
        // Both halves fire; the positive evidence must win, so the message names the real cause.
        val verdict = judge(deliveredAt = 1.0, sidecar = "Other.dylib:9:9")
        assertTrue(verdict is HotSwanDeltaProvenance.ForeignBase, "got $verdict")
    }

    @Test
    fun aDeltaOlderThanAnImageInItsOwnCacheClosureIsRefused() {
        // The delta-specific half, with no framework analogue. `preflight` proves the named path is loaded
        // (a safety question); it cannot prove the image now at that path is still the one the delta was
        // compiled against, because a rebuild replaces a cache dylib in place.
        val verdict = judge(
            deliveredAt = 200.0,
            closure = listOf(
                HotSwanDeltaClosureEntry("/x/libstdlib-cache.dylib", 150.0),
                HotSwanDeltaClosureEntry("/x/libapp-cache.dylib", 900.0),
            ),
        )
        val moved = verdict as? HotSwanDeltaProvenance.ClosureMoved
        assertNotNull(moved, "a delta predating its own closure must be refused: $verdict")
        assertEquals("/x/libapp-cache.dylib", moved.dependency)
        assertEquals(900.0, moved.dependencyBuiltAt)
        assertEquals(200.0, moved.deliveredAt)
    }

    @Test
    fun aClosureEntryWhoseTimeCannotBeReadAbstainsRatherThanRefusing() {
        // Fail open on missing information. `0.0` is the one spelling of "unknown" this codebase uses for a
        // modification time, so it must never read as "linked in 1970".
        assertEquals(
            HotSwanDeltaProvenance.Adopt,
            judge(deliveredAt = 200.0, closure = listOf(HotSwanDeltaClosureEntry("/x/lib.dylib", 0.0))),
        )
    }

    @Test
    fun anUnknownBaseImageFailsOpenAndLeavesTheClosureRuleRunningAlone() {
        // A reload runtime must never start refusing pushes because it could not read a diagnostic file.
        assertEquals(HotSwanDeltaProvenance.Adopt, judge(deliveredAt = 1.0, base = null))
        // …but the half that needs no base image still works.
        assertTrue(
            judge(
                deliveredAt = 1.0,
                base = null,
                closure = listOf(HotSwanDeltaClosureEntry("/x/lib.dylib", 2.0)),
            ) is HotSwanDeltaProvenance.ClosureMoved,
        )
    }

    @Test
    fun anAbsentOrBlankSidecarFallsBackToTheOrderingRulesAlone() {
        assertEquals(HotSwanDeltaProvenance.Adopt, judge(deliveredAt = 200.0, sidecar = null))
        assertEquals(HotSwanDeltaProvenance.Adopt, judge(deliveredAt = 200.0, sidecar = "   "))
    }

    @Test
    fun aDeltaWhoseOwnTimestampCannotBeReadIsRefusedRatherThanTrusted() {
        // `0.0` on the delivery side reads as "the dawn of time" and, against a base with a readable time,
        // refuses. This is the opposite direction from the closure entry above on purpose: a file whose own
        // timestamp cannot be read cannot be shown to be current.
        assertTrue(judge(deliveredAt = 0.0) is HotSwanDeltaProvenance.BaseIsNewer)
    }

    @Test
    fun everyRefusalNamesTheArtifactAndTheRemedy() {
        val refusals = listOf(
            HotSwanDeltaProvenance.ForeignBase("a", "b"),
            HotSwanDeltaProvenance.BaseIsNewer(2.0, 1.0),
            HotSwanDeltaProvenance.ClosureMoved("/x/lib.dylib", 2.0, 1.0),
        )
        refusals.forEach {
            val text = hotSwanDescribeDeltaRefusal("edit1.hotswandelta", it)
            assertTrue(text.contains("edit1.hotswandelta"), "must name the artifact: $text")
            assertTrue(text.contains("NOT loaded"), "must say it was not applied: $text")
        }
    }

    // ── 2. the ack vocabulary ────────────────────────────────────────────────────────────────────────

    @Test
    fun theDeltaAckIsASeparateFileFromTheFrameworkAck() {
        // Sharing one file would turn a `.framework` delivery that really was `consumed` into an unknown
        // token (unproven) on a host that has not learned the delta vocabulary: a false negative.
        val framework = assertNotNull(hotSwanContainerAckPath())
        assertTrue(ackPath != framework, "the two acks must not be the same file")
        assertTrue(ackPath.startsWith(framework.removeSuffix(".ack")), "both derive from the marker path")
    }

    @Test
    fun noDeltaTokenCollidesWithAFrameworkToken() {
        // The two vocabularies are parallel, not overlapping: a reader that mixes the files up must get an
        // unknown token (unproven) rather than a plausible-looking wrong answer.
        val framework = HotSwanDeliveryVerdict.entries.map { it.token }.toSet()
        HotSwanDeltaVerdict.entries.forEach {
            assertFalse(it.token in framework, "${it.token} collides with the framework vocabulary")
            assertTrue(it.token.startsWith("delta-"), "${it.token} must be self-identifying")
        }
        assertEquals(
            HotSwanDeltaVerdict.entries.size,
            HotSwanDeltaVerdict.entries.map { it.token }.toSet().size,
            "tokens must be distinct",
        )
    }

    @Test
    fun everyRefusalCauseMapsToATokenAndTheTwoNoEntryCausesShareOne() {
        // Totality is the point of the enum: adding a cause upstream must fail this `when` to compile
        // rather than silently ack as a neighbouring outcome.
        HotSwanDeltaRefusal.entries.forEach { assertNotNull(hotSwanDeltaVerdictOf(it)) }
        assertEquals(
            hotSwanDeltaVerdictOf(HotSwanDeltaRefusal.DLOPEN_FAILED),
            hotSwanDeltaVerdictOf(HotSwanDeltaRefusal.ENTRY_MISSING),
            "a framework's `dlopen` failure folds into entry-missing for the same reason a delta's does",
        )
        assertEquals(HotSwanDeltaVerdict.UNRELOCATED, hotSwanDeltaVerdictOf(HotSwanDeltaRefusal.UNRELOCATED))
        assertEquals(HotSwanDeltaVerdict.ZERO_INSTALL, hotSwanDeltaVerdictOf(HotSwanDeltaRefusal.ZERO_INSTALL))
        assertEquals(HotSwanDeltaVerdict.OFF, hotSwanDeltaVerdictOf(HotSwanDeltaRefusal.FLAG_OFF))
    }

    @Test
    fun theVerdictLineIsThreeWhitespaceFreeTokensWithNoTrailingNewline() {
        val line = hotSwanDeltaVerdictLine(HotSwanDeltaVerdict.INSTALLED, "abc@My App.debug.dylib", 42L)
        assertEquals("delta-installed abc@My_App.debug.dylib 42", line)
        assertEquals(3, line.split(" ").size)
        assertFalse(line.endsWith("\n"))
    }

    @Test
    fun writingAVerdictIsAtomicOverwritingAndClearingRemovesTheStagingFileToo() {
        assertTrue(hotSwanWriteDeltaVerdict(HotSwanDeltaVerdict.INSTALLED))
        assertEquals("delta-installed", deltaToken())
        // Overwrite in place: there must be no instant at which the file is absent, because absent is
        // exactly the state a host reads as `unproven`.
        assertTrue(hotSwanWriteDeltaVerdict(HotSwanDeltaVerdict.REVERTED))
        assertEquals("delta-reverted", deltaToken())
        writeBytes("$ackPath.tmp", ByteArray(4))
        hotSwanClearDeltaVerdict()
        assertNull(deltaToken())
        assertFalse(fm.fileExistsAtPath("$ackPath.tmp"), "a crash between stage and rename must not linger")
    }

    // ── 3. the pass ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun withTheFlagClearADeliveredDeltaIsNamedRatherThanSilentlyIgnored() {
        // The path ships off, so this is the likeliest thing a first-time user meets. An absent ack would
        // tell them only that something unproven happened; this tells them which variable to set.
        HotSwanNativeBlocks.enabled = false
        val opened = mutableListOf<String>()
        plantDelta("edit1")

        poll(load = { opened += it; refused(HotSwanDeltaRefusal.FLAG_OFF) }).tick()

        assertEquals(emptyList(), opened, "with the flag clear nothing may be opened")
        assertEquals("delta-off", deltaToken())
    }

    @Test
    fun withNoDeltaDeliveredNothingIsSaidAtAll() {
        // The common tick: silence, not a verdict about a file that does not exist. The ack describes
        // deliveries, not the absence of them.
        HotSwanNativeBlocks.enabled = false
        poll().tick()
        assertNull(deltaToken())
    }

    @Test
    fun aDeltaIsRefusedOnceAndDoesNotBlockTheNextOne() {
        val opened = mutableListOf<String>()
        val p = poll(load = { opened += it; refused(HotSwanDeltaRefusal.ZERO_INSTALL) })
        plantDelta("edit1")

        p.tick()
        p.tick()
        assertEquals(1, opened.size, "a judged delta must be judged ONCE, not re-judged every second")
        assertEquals("delta-zero-install", deltaToken())

        plantDelta("edit2", modifiedAt = nowSeconds() + 10.0)
        p.tick()
        assertEquals(2, opened.size, "the developer's very next save must still be judged")
        assertEquals(setOf("edit1.hotswandelta", "edit2.hotswandelta"), p.judgedNames)
    }

    @Test
    fun aStaleDeltaIsNeverOpenedAndSaysSoOnTheWire() {
        val opened = mutableListOf<String>()
        plantDelta("edit1", modifiedAt = 1_000.0) // older than the base image below

        poll(
            load = { opened += it; refused(HotSwanDeltaRefusal.ENTRY_MISSING) },
            base = { HotSwanBaseImage("App.dylib:1:1", 9_000.0) },
        ).tick()

        assertEquals(emptyList(), opened, "a stale delta must never reach dlopen")
        assertEquals("delta-stale", deltaToken())
    }

    @Test
    fun aDeltaAdoptedByAnotherBuildIsNeverOpenedOnThisOne() {
        val opened = mutableListOf<String>()
        plantDelta("edit1")
        hotSwanRecordDeliveryBaseStamp(
            hotSwanDeliveryBaseStampPath(docs, "edit1${HotSwanNativeDelta.DELTA_SUFFIX}"),
            "SomeOther.debug.dylib:1:1",
        )

        poll(load = { opened += it; refused(HotSwanDeltaRefusal.ENTRY_MISSING) }).tick()

        assertEquals(emptyList(), opened)
        assertEquals("delta-stale", deltaToken())
    }

    @Test
    fun aDeltaOlderThanARealImageInItsDeclaredClosureIsRefusedThroughThePass() {
        // The closure rule end to end, against a real loaded image so the path really is one dyld holds.
        // The base halves abstain (unknown base), so only the closure rule can produce this.
        val loadedImage = assertNotNull(firstNonSystemLoadedImage(), "this process must have one")
        val opened = mutableListOf<String>()
        plantDelta("edit1", modifiedAt = 1_000.0, bytes = machO64(listOf(SYSTEM_DEP, loadedImage)))

        poll(load = { opened += it; refused(HotSwanDeltaRefusal.ENTRY_MISSING) }, base = { null }).tick()

        assertEquals(emptyList(), opened, "a delta predating its own closure must never be opened")
        assertEquals("delta-stale", deltaToken())
    }

    @Test
    fun aFreshDeltaIsAdoptedLoadedAndRecordsWhichBuildAdoptedIt() {
        // A gate that refused everything would pass every refusal test above while breaking the feature,
        // so the adopt arm is proven in the same instrument, including the sidecar write without which a
        // later launch has nothing to compare against.
        val opened = mutableListOf<String>()
        val path = plantDelta("edit1")
        val base = HotSwanBaseImage("App.dylib:7:7", 1.0)

        val p = poll(
            load = { opened += it; HotSwanDeltaOutcome.Installed(blocks = 2, imagePath = it, keys = setOf(7)) },
            base = { base },
        )
        p.tick()

        assertEquals(listOf(path), opened, "an ordinary delta push must be loaded")
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "the VERDICT is withheld until the composition has had its say — and the withholding is said",
        )
        p.settleTick()
        assertEquals("delta-installed", deltaToken())
        assertEquals(
            base.stamp,
            hotSwanReadDeliveryBaseStamp(
                hotSwanDeliveryBaseStampPath(docs, "edit1${HotSwanNativeDelta.DELTA_SUFFIX}"),
            ),
            "adoption must record WHICH build adopted it",
        )
    }

    @Test
    fun anInstallTheGateLaterTakesBackBecomesReverted() {
        // A delta's body is judged after it renders, so "accepted, then withdrawn" is a real terminal state
        // the framework path does not have. It is silent (nothing throws, the screen shows the old code
        // again), so an ack that stopped at `delta-installed` would announce it as a success.
        var live = true
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            installed = { live },
        )

        p.tick()
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "nothing may be CLAIMED before the composition has run the body — only that a verdict is owed",
        )
        assertNull(
            HotSwanDeltaVerdict.entries.firstOrNull { it.token == deltaToken() },
            "…and what is written must not be a verdict, or the withholding was for nothing",
        )

        p.settleTick()
        assertEquals("delta-installed", deltaToken(), "a block that survived its settle really did install")

        // One statement per delivery: the settled verdict is not re-announced every second thereafter.
        hotSwanClearDeltaVerdict()
        live = false
        p.settleTick()
        assertNull(deltaToken(), "a settled delivery must be reported ONCE")
    }

    /**
     * The all-or-nothing rule on a delta that carries more than one block, as every real one does.
     *
     * `settleWatchedInstall` derives `dropped` from `stillInstalled` and then puts back every block that
     * survived, because a delta is one edit: either all of it renders or none of it does. A single-key
     * delta leaves `kept` empty, so only a multi-block delta exercises `kept.forEach { revertSibling(it) }`.
     */
    @Test
    fun aMixedDeltaPutsBackTheSIBLINGSOfTheBlockTheGateDropped() {
        val reverted = mutableListOf<Int>()
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 3, imagePath = it, keys = setOf(7, 8, 9)) },
            installed = { it != 7 }, // the gate dropped one of the three
            revertSibling = { reverted += it },
        )

        p.tick()
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "arrange: the verdict is owed, not given")

        p.settleTick()

        assertEquals(
            listOf(8, 9),
            reverted.sorted(),
            "the two SURVIVORS are put back — not the dropped one, which is already off, and not nothing, " +
                "which would leave the screen half-new",
        )
        assertEquals("delta-reverted", deltaToken(), "…and the delivery reports the retraction, once")
    }

    /**
     * The other arm, produced by a shape-moved keep: nothing was dropped, so nothing is put back. A keep
     * leaves its block installed, so it can never appear in `dropped`.
     */
    @Test
    fun aMultiKeyDeltaWhereEveryBlockSurvivesPutsNothingBack() {
        val reverted = mutableListOf<Int>()
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 3, imagePath = it, keys = setOf(7, 8, 9)) },
            installed = { true },
            revertSibling = { reverted += it },
        )

        p.tick()
        p.settleTick()

        assertTrue(reverted.isEmpty(), "no block was dropped, so no sibling may be put back: $reverted")
        assertEquals("delta-installed", deltaToken(), "and the delivery says the edit is on screen")
    }

    @Test
    fun aBodyContainedBeforeTheSettleIsREVERTEDAndNeverInstalled() {
        // The one statement this delivery makes must be the retraction. The host's ack wait returns on the
        // first parseable verdict, so acking `delta-installed` the instant the entry returned would report a
        // reload that the runtime then contains.
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            installed = { false }, // the body threw on its first recomposition and was contained
        )

        p.tick()
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "an install the composition is about to reject may not be acked as success — and `delta-pending` " +
                "is not success: it is the statement that the verdict has not been reached",
        )

        p.settleTick()
        assertEquals(
            "delta-reverted",
            deltaToken(),
            "the host is still waiting, so the ONE statement it reads must be the honest one",
        )
    }

    @Test
    fun theWithheldVerdictIsAnnouncedOnceSoTheHostCanTellASlowSettleFromSilence() {
        // The settle window costs time, and the host waits on a fixed budget: with nothing in the ack file it
        // cannot tell "this app owes me a verdict" from "nothing here will ever answer", and a timeout routes
        // an accepted delta to the full leg. Claiming the notice was written without writing it
        // (`pending = { true }`) makes the first assertion below fail with `null`.
        val notices = mutableListOf<Long>()
        plantDelta("edit1")
        val p = poll(load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) })
        val write = p.pending
        p.pending = { notices += 1L; write() }

        p.tick()
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "the host must be told a verdict is owed")
        assertEquals(1, notices.size, "one delivery, one notice")

        p.settleTick()
        assertEquals("delta-installed", deltaToken(), "…and the notice is REPLACED by the one statement")
        assertEquals(1, notices.size, "the notice is not re-written every tick for the rest of the process")
    }

    @Test
    fun noVerdictIsReachedBeforeTheCompositionHasBeenOFFEREDAFrame() {
        // The window is stated in milliseconds rather than being an emergent property of the poll tick
        // (HOTSWAN_CONTAINER_POLL_SECONDS). A verdict at +100 ms would be written before the recomposition
        // the install triggered has run.
        var owing = true
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            gatePending = { owing },
        )

        p.tick()
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "the install owes a verdict")
        owing = false // the composition ran the body: the evidence the short window rests on

        clockMs += HOTSWAN_DELTA_SETTLE_MIN_MS - 1
        p.tick()
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "one millisecond short of the window is still short of it, evidence or no evidence",
        )

        clockMs += 1
        p.tick()
        assertEquals("delta-installed", deltaToken(), "…and at the window, with the gate run, it is due")
    }

    @Test
    fun anInstallWithNOGateToWaitOnKeepsTheWHOLEOldWindow() {
        // The reason [gateArmed] is snapshotted rather than re-asked. `isReloadGatePending` is armed only
        // when the install captured a baseline, which needs a live composition handle, so a key installed
        // while its composable is off screen never arms one. Treating that immediate `false` as "the
        // composition has had its say" would write a green verdict about a composition that never ran.
        // With no armed gate there is no evidence, so the full window applies.
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            gatePending = { false }, // never armed: the first install for this key landed off screen
            hasComposed = { true }, // …but the body does run now, so a throw can still be contained
        )

        p.tick()
        clockMs += HOTSWAN_DELTA_SETTLE_MIN_MS
        p.tick()
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "no gate ever armed, so nothing has been learned and the short window may not apply",
        )

        clockMs += HOTSWAN_DELTA_SETTLE_MAX_MS - HOTSWAN_DELTA_SETTLE_MIN_MS
        p.tick()
        assertEquals("delta-installed", deltaToken(), "…and at the one-second cap it settles anyway")
    }

    @Test
    fun aKeyWhoseBodyHasNeverRunHasNothingToWaitForAndDoesNotWait() {
        // The other half of "no gate armed", and the reason the condition is per-key. A composable that has
        // never composed in this process cannot revert (no slot shape was captured) and cannot throw (nothing
        // runs its body until the developer navigates to it). Holding the host's ack for it buys nothing, and
        // it is the common case: most saves edit something that is not on screen.
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            gatePending = { false },
            hasComposed = { false }, // never composed: there is nothing this window could observe
        )

        p.tick()
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "the install still owes a verdict")

        clockMs += HOTSWAN_DELTA_SETTLE_MIN_MS
        p.tick()
        assertEquals(
            "delta-installed",
            deltaToken(),
            "nothing can happen to a body that never runs, so the floor is the whole of the wait",
        )
    }

    @Test
    fun aKeyThatStillOwesItsReloadGateIsWaitedFORRatherThanSettledOVER() {
        // The evidence half of the settle: a composition that has not yet run its gate is waited for. This
        // makes the verdict stricter, which is why the window could be shorter without making it cheaper.
        var owing = true
        plantDelta("edit1")
        val p = poll(
            load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            gatePending = { owing },
        )

        p.tick()
        clockMs += HOTSWAN_DELTA_SETTLE_MIN_MS
        p.tick()
        assertEquals(
            HOTSWAN_DELTA_PENDING_TOKEN,
            deltaToken(),
            "the minimum window passed, but the composition has not run this key's gate yet",
        )

        owing = false
        p.tick()
        assertEquals("delta-installed", deltaToken(), "the gate ran, so the delivery may finally speak")
    }

    @Test
    fun aGateThatNeverRunsStillSettlesWhereTheOldOneTickShapeSettledIt() {
        // The cap is measured from the tick, not from the moment `dlopen` returned (a fake clock that only
        // advances between ticks cannot see this). Stamping the window after the load makes every later
        // `waited` short by the load duration, so the verdict lands a whole tick late and eats into the host's
        // ack budget. `load` therefore burns clock as a real `dlopen` plus entry call does.
        plantDelta("edit1")
        val p = poll(
            load = {
                clockMs += 40 // the install is not instantaneous, and the window may not start after it
                HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99))
            },
            gatePending = { true },
            hasComposed = { true },
        )

        // Anchored on the tick's clock, so the assertions below are about the install moment and not about
        // the install moment plus however long the load took.
        val installTick = clockMs
        p.tick()
        clockMs = installTick + HOTSWAN_DELTA_SETTLE_MAX_MS - 1
        p.tick()
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "still inside the one-second cap")

        clockMs = installTick + HOTSWAN_DELTA_SETTLE_MAX_MS
        p.tick()
        assertEquals(
            "delta-installed",
            deltaToken(),
            "at the cap — measured from the tick, so the load's own duration cannot push it past. " +
                "Stamp the window after the load instead and this lands a whole tick late.",
        )
    }

    @Test
    fun aSecondDeltaIsNotJudgedWhileTheFirstStillOwesAVerdict() {
        // One delivery, one statement. A settle that spans several ticks would let a second delta found
        // inside the window take the watch, so the first delivery's statement would never be written and
        // its host would time out. A refused second delta announces immediately, so the host waiting on the
        // first would also read the second's refusal as its own answer.
        var owing = true
        val opened = mutableListOf<String>()
        val said = mutableListOf<HotSwanDeltaVerdict>()
        plantDelta("edit1")
        val p = poll(
            load = { opened += it; HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) },
            gatePending = { owing },
        )
        // Recorded at the ack seam rather than read off the token file: the file holds one statement and a
        // later delivery legitimately overwrites it ("newest wins"), so only this can answer "did delivery
        // #1 ever speak?".
        val write = p.ack
        p.ack = { verdict -> said += verdict; write(verdict) }

        p.tick()
        assertEquals(1, opened.size, "the first delta was taken")

        plantDelta("edit2")
        clockMs += HOTSWAN_DELTA_SETTLE_MIN_MS
        p.tick()
        assertEquals(1, opened.size, "the second delta may NOT be judged while a verdict is owed")
        assertEquals(HOTSWAN_DELTA_PENDING_TOKEN, deltaToken(), "…and the first delivery still owes one")
        assertTrue(said.isEmpty(), "nothing has been decided yet: $said")

        owing = false
        p.tick()
        assertEquals(
            listOf(HotSwanDeltaVerdict.INSTALLED),
            said,
            "the first delivery makes its ONE statement before anything can displace it",
        )
        assertEquals(2, opened.size, "…and only once it has spoken is the second delta taken up")
    }

    @Test
    fun theSettleWindowAndThePollRateAreSEPARATEAndTheWindowNeverGREW() {
        // Two invariants that keep the settle window from growing:
        //  - the cap stays at one second, so no delivery is answered later than the one-tick settle;
        //  - the poll is fast enough that the minimum window is observable in one tick, or the granularity
        //    would quietly round the window back up.
        assertEquals(
            1_000L,
            HOTSWAN_DELTA_SETTLE_MAX_MS,
            "the cap stays at one second — it may not be raised",
        )
        assertTrue(
            (HOTSWAN_CONTAINER_POLL_SECONDS * 1000.0).toLong() <= HOTSWAN_DELTA_SETTLE_MIN_MS,
            "the poll must be at least as fast as the settle floor, or the floor is not the floor",
        )
        assertTrue(
            HOTSWAN_DELTA_SETTLE_MIN_MS < HOTSWAN_DELTA_SETTLE_MAX_MS,
            "the floor must leave room under the cap for the gate evidence to matter",
        )
    }

    @Test
    fun aRefusedDeltaIsStillAnsweredIMMEDIATELYAndIsNeverPrecededByANotice() {
        // The notice exists for the one outcome the composition can still overturn. Every refusal is decided
        // before anything is installed, so a notice for one would spend the host's extra budget on a delivery
        // whose answer is already on disk.
        var noticed = 0
        plantDelta("edit1")
        val p = poll(load = { refused(HotSwanDeltaRefusal.ENTRY_MISSING) })
        p.pending = { noticed++; true }

        p.tick()

        assertEquals("delta-entry-missing", deltaToken(), "a refusal is answered on the first tick, as it always was")
        assertEquals(0, noticed, "and no notice is owed for a delivery that was never installed")
    }

    @Test
    fun aNoticeThatCannotBeWrittenDegradesToTheOldBlindBudgetAndNeverBlocksTheVerdict() {
        // The notice is a speed aid, not a decision: a failed write leaves the host on its blind budget while
        // the device still settles and states its one verdict. It is deliberately not loud (contrast
        // `announce`): nothing was decided and nothing was lost.
        val lines = mutableListOf<String>()
        plantDelta("edit1")
        val p = poll(load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) })
        p.pending = { false }

        val diagBefore = HotSwanReloadDiag.enabled
        HotSwanReloadDiag.enabled = true
        HotSwanReloadDiag.sink = { lines += it }
        try {
            p.tick()
            assertNull(deltaToken(), "a failed notice writes nothing — the host stays on its blind budget")
            p.settleTick()
        } finally {
            HotSwanReloadDiag.sink = null
            HotSwanReloadDiag.enabled = diagBefore
        }

        assertEquals("delta-installed", deltaToken(), "the verdict is unaffected by a failed notice")
        assertTrue(
            lines.any { "pending notice not written" in it },
            "…and the degradation is at least traceable: $lines",
        )
    }

    @Test
    fun theWatchedSetIsDerivedFromBLOCKIDENTITYAndNotFromAKeySetDifference() {
        // Pinned on the source, because the arm it guards cannot be reached from a Kotlin/Native test
        // binary (see this class's KDoc), and the watched `keys` come from `HotSwanNativeDelta.load` in
        // another Gradle module.
        //
        // It forbids `installedKeys() - keysBefore`: that names only the keys a delta added, which is empty
        // for every save after the first (the second save on a screen re-installs over live keys), and an
        // empty watch disarms `settleWatchedInstall` so a contained body is never reported as reverted.
        val source = assertNotNull(
            sourceFileNamed("interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/" +
                "hotswan/reload/HotSwanNativeDelta.kt"),
            "HotSwanNativeDelta.kt must be findable — this pin is worthless if it silently reads nothing",
        )
        val code = source.lineSequence().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")
        assertTrue(
            code.contains("HotSwanBlocks.installedBlocks()") && code.contains("blocksBefore[key] !== block"),
            "the watch must be derived from the block OBJECTS",
        )
        assertFalse(
            code.contains("installedKeys() - keysBefore"),
            "a key-set difference under-reports exactly the save the tier spends its life on",
        )
    }

    @Test
    fun aDeliveryWhoseAckCannotBeWrittenSaysSoInTheDeviceLogInsteadOfGoingSilent() {
        // A failed ack write must be logged. Otherwise the host times out and reports "the app never reported
        // what it did with it", which is false here: the app judged promptly and could not write it down.
        plantDelta("edit1")
        val lines = mutableListOf<String>()
        val p = poll(load = { HotSwanDeltaOutcome.Installed(blocks = 1, imagePath = it, keys = setOf(99)) })
        p.ack = { false }

        HotSwanReloadDiag.sink = { lines += it }
        try {
            p.tick()
            p.settleTick()
        } finally {
            HotSwanReloadDiag.sink = null
        }

        assertTrue(
            lines.any { "delta-installed" in it && "could NOT be written" in it },
            "the verdict must survive as a log line when the file cannot: $lines",
        )
    }

    @Test
    fun aWarmRestartShutsTheDeltaLegDownRatherThanInstallingIntoADeadRegistry() {
        val opened = mutableListOf<String>()
        plantDelta("edit1")

        poll(load = { opened += it; refused(HotSwanDeltaRefusal.ENTRY_MISSING) }, superseded = { true }).tick()

        assertEquals(emptyList(), opened, "a delta cannot reach the registry a swapped-in image renders")
        assertEquals("delta-superseded", deltaToken())
    }

    // ── 3b. the arms that go through the real loader ─────────────────────────────────────────────────

    @Test
    fun anUnrelocatedDeltaIsRefusedBeforeDlopenAndNothingIsMapped() {
        // The lethal arm: an unrelocated delta maps a second copy of the entire Kotlin world and kills the
        // process at the first call. This goes through the production `HotSwanNativeDelta.load` (the load
        // seam stays at its default) to prove the pass has no route to `dlopen` around the preflight.
        plantDelta(
            "edit1",
            bytes = machO64(listOf(SYSTEM_DEP, "/hotswan-nowhere/dyncache/stdlib-cache/bin/libstdlib-cache.dylib")),
        )

        HotSwanDeltaPoll(directory = { docs }, baseImage = { null }).tick()

        assertEquals("delta-unrelocated", deltaToken())
        assertTrue(HotSwanNativeDelta.retainedImagePaths.isEmpty(), "nothing may be mapped or retained")
    }

    @Test
    fun aHalfWrittenDeltaIsRefusedAsMalformedNotAsStale() {
        // The remedies differ, so the tokens must: "your file is truncated" is not "your file is old".
        plantDelta("edit1", bytes = ByteArray(12))

        HotSwanDeltaPoll(directory = { docs }, baseImage = { null }).tick()

        assertEquals("delta-malformed", deltaToken())
    }

    @Test
    fun aRealDylibWithoutTheDeltaEntryIsRefusedAfterDlopen() {
        // A real, loadable image that is not a delta: `dlopen` succeeding says nothing about the agreed
        // entry. Whether dyld admits a copy of a system dylib or rejects it, both causes (`DLOPEN_FAILED`,
        // `ENTRY_MISSING`) ack as the same token by design, so the assertion is stable either way.
        val bytes = readAll(SYSTEM_DYLIB_ON_DISK)
        assertTrue(bytes.size > 1024, "the fixture dylib must be readable on this host")
        plantDelta("edit1", bytes = bytes)

        HotSwanDeltaPoll(directory = { docs }, baseImage = { null }).tick()

        assertEquals("delta-entry-missing", deltaToken())
    }

    @Test
    fun theEntrySymbolTheContractAcksOnIsTheOneTheRuntimeLooksFor() {
        // The ABI, restated where the contract lives: a delta that exports anything else is `entry-missing`.
        assertEquals(
            "kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int",
            HotSwanNativeDelta.ENTRY_SYMBOL,
        )
    }

    // ── 4. the container wiring ──────────────────────────────────────────────────────────────────────

    @Test
    fun oneContainerTickRunsBothLegsAndTheyDoNotSeeEachOthersFiles() {
        // The framework leg's early `return`s must not end the tick before the delta leg runs. And neither
        // selection may pick up the other's artifact: one shared "newest wins" would let the newer file hide
        // the older one for a tick.
        val container = HotSwanReloadContainerViewController()
        container.deliveryDirectoryOverride = docs
        val frameworks = mutableListOf<String>()
        val deltas = mutableListOf<String>()
        container.loadDelivery = { base, _ -> frameworks += base }
        container.deltaPoll.loadDelta = { deltas += it; refused(HotSwanDeltaRefusal.ZERO_INSTALL) }
        container.deltaPoll.baseImage = { null }

        // A framework delivered later than the delta, so a merged selection would starve the delta leg.
        plantDelta("edit1", modifiedAt = nowSeconds() + 1.0)
        val bundle = "$docs/hotswanreload1.framework"
        fm.createDirectoryAtPath(bundle, withIntermediateDirectories = true, attributes = null, error = null)
        fm.createFileAtPath("$bundle/hotswanreload1", null, null)
        setModified("$bundle/hotswanreload1", nowSeconds() + 30.0)

        container.poll()

        assertEquals(listOf("hotswanreload1"), frameworks, "the framework leg must still run")
        assertEquals(1, deltas.size, "the delta leg must run in the SAME tick, not be starved by it")
        assertEquals("delta-zero-install", deltaToken())
        assertNull(frameworkToken(), "an adopted framework's verdict is written by the swap, not the gate")
    }

    @Test
    fun theFrameworkLegNeverPicksUpADeltaAndViceVersa() {
        val container = HotSwanReloadContainerViewController()
        container.deliveryDirectoryOverride = docs
        val frameworks = mutableListOf<String>()
        container.loadDelivery = { base, _ -> frameworks += base }
        container.deltaPoll.baseImage = { null }
        container.deltaPoll.loadDelta = { refused(HotSwanDeltaRefusal.ZERO_INSTALL) }
        plantDelta("edit1")

        container.poll()

        assertEquals(emptyList(), frameworks, "a delta is not a framework delivery")
        assertEquals("delta-zero-install", deltaToken())
    }

    @Test
    fun theColdLaunchPurgeTakesDeltasAndTheirSidecarsWithIt() {
        // A delta left behind is the same "I rebuilt and see last session's code" hazard the framework
        // purge exists for, and worse: it is tens of kilobytes, so nothing about it is noticeable.
        val delta = plantDelta("edit1")
        val sidecar = hotSwanDeliveryBaseStampPath(docs, "edit1${HotSwanNativeDelta.DELTA_SUFFIX}")
        hotSwanRecordDeliveryBaseStamp(sidecar, "App.dylib:1:1")
        assertTrue(fm.fileExistsAtPath(delta) && fm.fileExistsAtPath(sidecar))

        hotSwanColdLaunchReset(
            stateFilePath = "$docs/hotswan_state.bin",
            warmRestartMarkerPath = null,
            documentsPath = docs,
        )

        assertFalse(fm.fileExistsAtPath(delta), "a delta must not survive a cold launch")
        assertFalse(fm.fileExistsAtPath(sidecar), "nor may its recorded base identity")
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * A byte-exact `mach_header_64` plus one `LC_LOAD_DYLIB` per dependency, hand-built because the
     * unrelocated case cannot be produced any other way inside a unit test, and so the parser is driven by
     * the structure it claims to read rather than by whatever a toolchain happened to emit.
     */
    private fun machO64(dependencies: List<String>): ByteArray {
        val commands = dependencies.map { name ->
            val bytes = name.encodeToByteArray()
            val size = (DYLIB_COMMAND_HEADER + bytes.size + 1 + 7) and 7.inv()
            ByteArray(size).also { cmd ->
                putU32(cmd, 0, LC_LOAD_DYLIB)
                putU32(cmd, 4, size.toUInt())
                putU32(cmd, 8, DYLIB_COMMAND_HEADER.toUInt())
                bytes.copyInto(cmd, DYLIB_COMMAND_HEADER)
            }
        }
        val sizeOfCmds = commands.sumOf { it.size }
        val out = ByteArray(MACH_HEADER_64 + sizeOfCmds)
        putU32(out, 0, 0xfeedfacfu) // MH_MAGIC_64
        putU32(out, 4, 0x0100000Cu) // CPU_TYPE_ARM64
        putU32(out, 12, 6u) // MH_DYLIB
        putU32(out, 16, commands.size.toUInt())
        putU32(out, 20, sizeOfCmds.toUInt())
        var offset = MACH_HEADER_64
        commands.forEach { cmd ->
            cmd.copyInto(out, offset)
            offset += cmd.size
        }
        return out
    }

    private fun readAll(path: String): ByteArray {
        val data = NSData.dataWithContentsOfFile(path) ?: return ByteArray(0)
        val size = data.length.toInt()
        val out = ByteArray(size)
        if (size > 0) {
            out.usePinned { memcpy(it.addressOf(0), data.bytes, size.convert()) }
        }
        return out
    }

    private companion object {
        const val MACH_HEADER_64 = 32
        const val DYLIB_COMMAND_HEADER = 24
        val LC_LOAD_DYLIB: UInt = 0x0cu
        const val SYSTEM_DEP = "/usr/lib/libSystem.B.dylib"

        /** A real, on-disk, dependency-light OS dylib that does not replace the allocator when loaded. */
        const val SYSTEM_DYLIB_ON_DISK = "/usr/lib/libffi-trampolines.dylib"

        fun putU32(bytes: ByteArray, offset: Int, value: UInt) {
            bytes[offset] = (value and 0xFFu).toByte()
            bytes[offset + 1] = ((value shr 8) and 0xFFu).toByte()
            bytes[offset + 2] = ((value shr 16) and 0xFFu).toByte()
            bytes[offset + 3] = ((value shr 24) and 0xFFu).toByte()
        }

        // The same `dlsym` reach for dyld the runtime uses; see HotSwanNativeDelta's Kdoc for why
        // `_dyld_image_count` is not available as a Kotlin declaration.
        val globalHandle: COpaquePointer? by lazy { dlopen(null, RTLD_NOW) }

        fun dyldImageCount(): Int =
            dlsym(globalHandle, "_dyld_image_count")
                ?.reinterpret<CFunction<() -> UInt>>()?.invoke()?.toInt() ?: 0

        fun dyldImageName(index: Int): String? =
            dlsym(globalHandle, "_dyld_get_image_name")
                ?.reinterpret<CFunction<(UInt) -> CPointer<ByteVar>?>>()
                ?.invoke(index.toUInt())?.toKString()

        fun firstNonSystemLoadedImage(): String? =
            (0 until dyldImageCount()).asSequence()
                .mapNotNull { dyldImageName(it) }
                .firstOrNull { !it.startsWith("/usr/lib/") && !it.startsWith("/System/") }
    }
}
