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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The `0x13` install ledger belongs to the registry, and both writers feed it.
 *
 * [IosReloadStatsRecorder] is the device's own answer to "what reloaded body are you running?" (the
 * `installedStreams` / `installedKeys` / `installedTopN` fields of the `0x14` stats reply), and the host
 * treats it as evidence, not telemetry: a zero-update save may only be reported as success once these
 * numbers agree that nothing unaccounted-for is installed (`HotReloadIosTask`'s stale-install refusal). An
 * instant reload can install a block but cannot remove one, so a block the host cannot see is a screen it
 * cannot reason about: undo the edit that installed it and "already up to date" describes code the
 * developer just threw away.
 *
 * `HotSwanBlocks` has two writers: [HotSwanBlocks.install] (interpreted) and [HotSwanBlocks.installNative]
 * (a natively compiled body from a `dlopen`'d reload delta, which calls the registry directly and never
 * passes through `OpStreamReloadHandler`). Counting in the handler would miss every block from the second
 * writer, so the ledger is written in the shared install tail.
 *
 * What each test pins:
 *  1. [anInterpretedInstallIsOnTheLedger]: measured at the registry rather than at the socket.
 *  2. [aNativeInstallIsOnTheSameLedgerUnderTheSameFunKey]: the native tier's blocks are visible.
 *  3. [bothWritersAggregateIntoOneCountAtOneKey]: one ledger, one key space; not two counters that happen
 *     to agree.
 *  4. [aRefusedInterpretedInstallRecordsNothing] / [aRefusedNativeInstallRecordsNothing]: the other
 *     direction. An inflated count makes the host refuse a save that was fine, which costs a full reload
 *     and the app's state, so only a block that actually reached the registry may be counted.
 *  5. [aRevertDoesNotWriteTheLedger]: a revert is not an install. `revertToBaseline` is shared by the
 *     post-settle slot gate and the runtime crash containment, so this covers both.
 */
class InstallLedgerTest {

    private var flagBefore: Boolean = false

    @BeforeTest
    fun setUp() {
        flagBefore = HotSwanNativeBlocks.enabled
        reset()
    }

    @AfterTest
    fun tearDown() {
        HotSwanNativeBlocks.enabled = flagBefore
        reset()
    }

    private fun reset() {
        HotSwanBlocks.clear()
        IosReloadStatsRecorder.resetForTest()
        IosReloadCrashBackstop.resetForTest() // also resets the shared IosReloadHealthRecorder ledger
        IosReloadRejectionRecorder.resetForTest()
    }

    /** A compiled body of the shape `ComposableLambdaImpl.invoke` casts to for one value param. */
    private fun nativeTextBlock(text: String): (Any?, Composer, Int) -> Any? = { p1, _, _ ->
        (p1 as Sink).text = text
    }

    /** Validation-blind by construction: a compiled body is never validated, so its throw is a runtime fact. */
    private fun throwingNativeBlock(): (Any?, Composer, Int) -> Any? = { _, _, _ ->
        throw IllegalStateException("native boom")
    }

    /** A stream whose third op is not an opcode this runtime knows → `validateOpStream` refuses it. */
    private val unknownOpcodeStream = OpStream(intArrayOf(OP_REMEMBER_STATE, 7, 4242), emptyArray())

    // ── 1: the interpreted writer ───────────────────────────────────────────────────────────────────────

    @Test
    fun anInterpretedInstallIsOnTheLedger() {
        assertTrue(HotSwanBlocks.install(ISO_A_KEY, worldOpStream), "arrange: the stream installs")

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(1L, stats.installedStreams, "one accepted install is one install on the ledger")
        assertEquals(mapOf(ISO_A_KEY to 1L), stats.perKey, "…attributed to the composable's own funKey")
    }

    // ── 2: the native writer ────────────────────────────────────────────────────────────────────────────

    /**
     * The native delta tier installs by calling [HotSwanBlocks.installNative] from inside a `dlopen`'d
     * image; nothing on that path goes near the op-stream handler. Its blocks are in the same registry the
     * screen reads, so they must be in the same ledger the host reads, and under the same identity, because
     * the host resolves a reported funKey back to a declaration by `declKey.hashCode()`. A different key
     * here would not be a smaller signal, it would be an unnameable one.
     */
    @Test
    fun aNativeInstallIsOnTheSameLedgerUnderTheSameFunKey() {
        HotSwanNativeBlocks.enabled = true

        assertTrue(
            HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("NATIVE")),
            "arrange: the native body installs",
        )

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(
            1L,
            stats.installedStreams,
            "a natively-compiled body is an installed block: the `0x13` witness MUST count it, or every " +
                "block this tier installs is invisible to the host's revert check",
        )
        assertEquals(
            mapOf(ISO_A_KEY to 1L),
            stats.perKey,
            "…under the composable's funKey, the identity the host maps back to a declaration",
        )
        assertTrue(
            HotSwanBlocks.isInstalled(ISO_A_KEY),
            "the key the ledger names is the key the registry actually holds — one identity, not two",
        )
    }

    // ── 3: one ledger, one key space ────────────────────────────────────────────────────────────────────

    @Test
    fun bothWritersAggregateIntoOneCountAtOneKey() {
        HotSwanNativeBlocks.enabled = true

        assertTrue(HotSwanBlocks.install(ISO_A_KEY, worldOpStream))
        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("NATIVE")))
        assertTrue(HotSwanBlocks.installNative(ISO_B_KEY, nativeTextBlock("B")))

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(3L, stats.installedStreams, "three accepted installs, whichever writer performed them")
        assertEquals(
            mapOf(ISO_A_KEY to 2L, ISO_B_KEY to 1L),
            stats.perKey,
            "the two writers share ONE per-key histogram — `installedKeys` is a count of composables, so " +
                "a second writer with its own key space would inflate it",
        )
    }

    // ── 4: a refusal is not an install (the over-count direction) ───────────────────────────────────────

    /**
     * Both of [HotSwanBlocks.install]'s refusal shapes: the stream the validator rejects, and the arity
     * above the `ComposableLambda` ceiling, which is refused after validation passes, so it also covers a
     * recording placed between the two.
     */
    @Test
    fun aRefusedInterpretedInstallRecordsNothing() {
        assertFalse(HotSwanBlocks.install(ISO_A_KEY, unknownOpcodeStream), "arrange: the validator refuses")
        assertFalse(
            HotSwanBlocks.install(ISO_A_KEY, worldOpStream, valueParamCount = 19),
            "arrange: 19 value params is past the interpreter's ceiling",
        )

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(0L, stats.installedStreams, "a refused stream never reached the registry — count nothing")
        assertEquals(emptyMap<Int, Long>(), stats.perKey, "…and names no key, so the host cannot be told to refuse a save")
    }

    /** [HotSwanBlocks.installNative]'s two refusals: the path is off, and the arity ceiling. */
    @Test
    fun aRefusedNativeInstallRecordsNothing() {
        HotSwanNativeBlocks.enabled = false
        assertFalse(HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("x")), "arrange: the path is OFF")

        HotSwanNativeBlocks.enabled = true
        assertFalse(
            HotSwanBlocks.installNative(ISO_A_KEY, nativeTextBlock("x"), valueParamCount = 19),
            "arrange: 19 value params is past the native ComposableLambda ceiling",
        )

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(0L, stats.installedStreams, "a refused native body never reached the registry")
        assertEquals(emptyMap<Int, Long>(), stats.perKey, "…and names no key")
    }

    // ── 5: a revert is not an install ───────────────────────────────────────────────────────────────────

    /**
     * Driven through the runtime crash containment, the deterministic way to reach `revertToBaseline`, the
     * same function the post-settle slot gate reverts through, so a ledger write misplaced onto the revert
     * path is caught here whichever revert reaches it first.
     *
     * The counters do not go down either (the host documents the resulting single over-refusal); what must
     * not happen is a revert counting as a second install.
     */
    @Test
    fun aRevertDoesNotWriteTheLedger() = runComposition {
        HotSwanNativeBlocks.enabled = true
        val sink = Sink()
        setContent { IsoA(sink) }
        advance()
        assertEquals("A 0", sink.text, "arrange: the compiled baseline renders")

        assertTrue(HotSwanBlocks.installNative(ISO_A_KEY, throwingNativeBlock()), "arrange: the body installs")
        assertEquals(1L, IosReloadStatsRecorder.snapshot().installedStreams, "the install itself is counted")

        advance() // the body throws at render, is contained, and this key reverts to its compiled baseline

        assertEquals("A 0", sink.text, "arrange: the key is back on its compiled baseline")
        assertEquals(
            1L,
            IosReloadHealthRecorder.snapshot().containedCount,
            "arrange: the revert really happened (otherwise this test asserts nothing)",
        )
        assertFalse(HotSwanBlocks.isInstalled(ISO_A_KEY), "arrange: the block is gone from the registry")

        val stats = IosReloadStatsRecorder.snapshot()
        assertEquals(
            1L,
            stats.installedStreams,
            "a revert is not an install: the ledger must still read ONE, not two",
        )
        assertEquals(mapOf(ISO_A_KEY to 1L), stats.perKey, "…and the per-key histogram likewise")
    }
}
