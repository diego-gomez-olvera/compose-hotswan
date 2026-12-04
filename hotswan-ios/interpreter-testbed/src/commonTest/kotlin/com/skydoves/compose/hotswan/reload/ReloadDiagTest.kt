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

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The two contracts of the reload seam tracer ([HotSwanReloadDiag]):
 *
 *  1. Silent by default. With the flag off, driving the whole install/consult path emits nothing. A
 *     diagnostic that leaks into a normal run is a product defect, and "off" is the shipped state.
 *  2. The values are real, not placeholders. `blocksIdentity` is the live [HotSwanBlocks] object's own
 *     identity; the generation numbers are the live per-key generation on both sides of the bump; the
 *     image token is derived from this image's actual `dladdr` path. A tracer meant to answer "did the
 *     install and the consult happen in the same image?" is worthless if any of those are stubbed.
 *
 * The install/consult path is driven directly (no composition): [HotSwanBlocks.blockFor] reads its
 * key's generation and the copy-on-write block map the same way with or without a composer; only the
 * snapshot subscription needs a composition, and these lines do not report it.
 */
class ReloadDiagTest {

    /** A minimal stream that passes `validateOpStream`: emit one String const. */
    private val validStream = OpStream(intArrayOf(OP_EMIT, 0), arrayOf("diag"))

    private val captured = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        // Restore the shipped state no matter how a test exits; a leaked `enabled = true` would make
        // every later test in this binary emit.
        HotSwanReloadDiag.enabled = false
        HotSwanReloadDiag.sink = null
        HotSwanBlocks.clear()
    }

    private fun arm() {
        captured.clear()
        HotSwanReloadDiag.sink = { captured += it }
    }

    private fun lineStartingWith(prefix: String): String =
        assertNotNull(captured.firstOrNull { it.startsWith(prefix) }, "no line starting `$prefix` in $captured")

    /** `key=value` field out of one emitted line. */
    private fun field(line: String, name: String): String {
        val at = line.indexOf(" $name=")
        assertTrue(at >= 0, "line has no `$name=` field: $line")
        return line.substring(at + name.length + 2).substringBefore(' ')
    }

    // ── 1. Silence ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun emitsNothingWhenTheFlagIsUnset() {
        arm()
        HotSwanReloadDiag.enabled = false // the shipped default; asserted below against the env predicate

        val key = 0x0D1A6001
        assertTrue(HotSwanBlocks.install(key, validStream), "precondition: the stream installs")
        HotSwanBlocks.blockFor(key, baseline = "baseline")
        HotSwanBlocks.consultValue(key + 1, emptyArray(), c = "not-a-composer")
        HotSwanBlocks.finishReloadGate(key)
        HotSwanReloadDiag.log("composition", "root=Whatever")

        assertEquals(
            emptyList(),
            captured,
            "the tracer must emit NOTHING while disabled — install, consult, gate and the shell-side " +
                "log() entry point all included",
        )
    }

    @Test
    fun theEnvPredicateIsWhatDecidesAndItDefaultsToOff() {
        // Off spellings: absent, blank, and the four negative words.
        for (raw in listOf(null, "", "   ", "0", "false", "FALSE", "no", "off", "Off")) {
            assertFalse(hotSwanDiagFlagEnabled(raw), "`$raw` must NOT arm the tracer")
        }
        // On spellings.
        for (raw in listOf("1", "true", "TRUE", "yes", "on", " 1 ")) {
            assertTrue(hotSwanDiagFlagEnabled(raw), "`$raw` must arm the tracer")
        }
        // The test binary is launched without HOTSWAN_DIAG, so the object's env-derived initial state is
        // off. That makes the silence test above a statement about the shipped default rather than about
        // an assignment the test itself performed.
        assertFalse(
            hotSwanDiagFlagEnabled(null),
            "an unset HOTSWAN_DIAG is the shipped state and must leave the tracer off",
        )
    }

    // ── 2. The values are real ──────────────────────────────────────────────────────────────────────

    @Test
    fun installAndConsultReportTheLiveRegistryIdentityAndGeneration() {
        arm()
        HotSwanReloadDiag.enabled = true
        val key = 0x0D1A6002

        // The generation this key is really at before the install (0 = never bumped).
        HotSwanBlocks.blockFor(key, baseline = "baseline") // creates + reads the generation state
        val consultBefore = lineStartingWith("HOTSWAN DIAG consult")
        assertEquals("0", field(consultBefore, "generation"), "a never-installed key is at generation 0")
        assertEquals("baseline", field(consultBefore, "hit"), "…and consults the compiled baseline")

        captured.clear()
        assertTrue(HotSwanBlocks.install(key, validStream), "the stream installs")

        val install = lineStartingWith("HOTSWAN DIAG install")
        assertEquals("true", field(install, "accepted"))
        assertEquals("$key", field(install, "funKey"))
        // The real generation on both sides of the real bump, not a constant.
        assertEquals("0", field(install, "generationBefore"))
        assertEquals("1", field(install, "generationAfter"))
        assertEquals("2", field(install, "ops"), "the real op count of the installed stream")

        // The real registry identity: the identity hash of the very object that took the block.
        val expectedIdentity = "0x" + HotSwanBlocks.hashCode().toUInt().toString(16)
        assertEquals(expectedIdentity, field(install, "blocksIdentity"))

        // The consult after the install reports the same registry, the bumped generation, and a hit.
        captured.clear()
        HotSwanBlocks.blockFor(key, baseline = "baseline")
        val consultAfter = lineStartingWith("HOTSWAN DIAG consult")
        assertEquals(expectedIdentity, field(consultAfter, "blocksIdentity"), "same registry object")
        assertEquals("1", field(consultAfter, "generation"), "the consult sees the bumped generation")
        assertEquals("installed", field(consultAfter, "hit"))
        assertEquals("blockFor", field(consultAfter, "via"))
    }

    @Test
    fun aRejectedInstallIsReportedWithAnUnchangedGeneration() {
        arm()
        HotSwanReloadDiag.enabled = true
        val key = 0x0D1A6003
        // An OP_EMIT whose const index is out of bounds, so validateOpStream rejects it.
        val malformed = OpStream(intArrayOf(OP_EMIT, 7), arrayOf("only-one"))

        assertFalse(HotSwanBlocks.install(key, malformed), "a malformed stream is rejected")

        val install = lineStartingWith("HOTSWAN DIAG install")
        assertEquals("false", field(install, "accepted"))
        // The generation must not have moved: a rejected install leaves the composable alone, and a
        // phantom bump here would send a reader hunting a recompose that never happened.
        assertEquals("0", field(install, "generationBefore"))
        assertEquals("0", field(install, "generationAfter"))
        assertEquals("0", field(install, "installedKeys"), "nothing was installed")
    }

    @Test
    fun consultIsDedupedPerGenerationNotPerRecomposition() {
        arm()
        HotSwanReloadDiag.enabled = true
        val key = 0x0D1A6004

        repeat(25) { HotSwanBlocks.blockFor(key, baseline = "baseline") }
        assertEquals(
            1,
            captured.count { it.startsWith("HOTSWAN DIAG consult") },
            "25 consults at one generation must produce ONE line — a per-recomposition line would bury " +
                "the transition this tracer exists to show",
        )

        // A real install moves the generation, so exactly one more line reports the transition.
        assertTrue(HotSwanBlocks.install(key, validStream))
        repeat(25) { HotSwanBlocks.blockFor(key, baseline = "baseline") }
        val consults = captured.filter { it.startsWith("HOTSWAN DIAG consult") }
        assertEquals(2, consults.size, "the generation transition emits exactly one further consult line")
        assertEquals("baseline", field(consults[0], "hit"))
        assertEquals("installed", field(consults[1], "hit"))
    }

    @Test
    fun everyLineCarriesThisImagesRealIdentityToken() {
        arm()
        HotSwanReloadDiag.enabled = true
        HotSwanReloadDiag.log("composition", "root=HotSwanReloadableRoot")

        // The banner precedes the first line and names the image.
        val banner = lineStartingWith("HOTSWAN DIAG image")
        val body = lineStartingWith("HOTSWAN DIAG composition")

        // The real identity, derived from this image's own singleton, not a literal. Two Kotlin/Native
        // images hold two instances at two addresses, which is what makes the token distinguishing.
        val expected = "0x" + HotSwanReloadDiag.hashCode().toUInt().toString(16)
        assertTrue(
            HotSwanReloadDiag.imageToken.startsWith("$expected@"),
            "the token must start with this object's real identity hash: ${HotSwanReloadDiag.imageToken}",
        )
        assertEquals(HotSwanReloadDiag.imageToken, field(banner, "image"))
        assertEquals(HotSwanReloadDiag.imageToken, field(body, "image"), "EVERY line is image-stamped")

        // The real path: `dladdr` resolved an actual on-disk Mach-O image for this test binary, and the
        // token's readable half is its file name. A placeholder would fail both halves.
        assertTrue(
            HotSwanReloadDiag.imagePath.startsWith("/"),
            "dladdr must resolve a real absolute image path, was `${HotSwanReloadDiag.imagePath}`",
        )
        assertContains(banner, "path=${HotSwanReloadDiag.imagePath}")
        assertEquals(
            HotSwanReloadDiag.imagePath.substringAfterLast('/'),
            HotSwanReloadDiag.imageToken.substringAfter('@'),
            "the token's readable half is the real image file name",
        )
    }

    // ── 3. The gate's shape diff ────────────────────────────────────────────────────────────────────

    /**
     * `gate-shape`: the line that turns a slot verdict into evidence.
     *
     * A bare `gate ... verdict=revert reason=slot-shape-mismatch` names an outcome and hides which slot
     * moved, in which direction, and by how much. That is the difference between "the interpreted body
     * is one compiler-synthesized slot short at the tail" (which `CompositionShape.ownSlotsAlignWith`
     * admits) and "a `remember` landed on a foreign slot" (which it refuses). Both signatures and the
     * first divergent index are one comparison away from the verdict the gate has already computed, so
     * the tracer emits them on both verdicts.
     */
    @Test
    fun theGateShapeDiffNamesBothSignaturesAndWhereTheyPartCompany() {
        arm()
        HotSwanReloadDiag.enabled = true
        val key = 0x0D1A6005
        val baseline = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState", null)

        // Accept side: a clean prefix (Compose's memoization tail), so there is no divergence index.
        val tailOmitted = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", "MutableState")
        HotSwanReloadDiag.logGateShapeDiff(key, true, tailOmitted.renderOwnSlotDiff(baseline))
        val accepted = lineStartingWith("HOTSWAN DIAG gate-shape")
        assertEquals("accept", field(accepted, "verdict"))
        assertEquals("$key", field(accepted, "funKey"))
        assertEquals("-1", field(accepted, "divergeAt"), "a clean prefix has no divergent index")
        assertEquals("4", field(accepted, "baselineLen"))
        assertEquals("3", field(accepted, "reloadedLen"))
        assertContains(accepted, "baseline=RecomposeScopeImpl,ComposableLambdaImpl,MutableState,?")
        assertContains(accepted, "reloaded=RecomposeScopeImpl,ComposableLambdaImpl,MutableState")

        // Revert side: a displaced read; the reloaded body's slot 2 is not what the baseline put there.
        captured.clear()
        val displaced = shapeOf("RecomposeScopeImpl", "ComposableLambdaImpl", null)
        HotSwanReloadDiag.logGateShapeDiff(key, false, displaced.renderOwnSlotDiff(baseline))
        val reverted = lineStartingWith("HOTSWAN DIAG gate-shape")
        assertEquals("revert", field(reverted, "verdict"))
        assertEquals(
            "2",
            field(reverted, "divergeAt"),
            "the revert line must name the exact slot index that moved — that index IS the diagnosis",
        )
    }

    /** One line per root, so a multi-instance composable cannot produce one unbounded line. */
    @Test
    fun theGateShapeDiffEmitsOneLinePerRootAndIsSilentWhenTheFlagIsUnset() {
        arm()
        HotSwanReloadDiag.enabled = false
        HotSwanReloadDiag.logGateShapeDiff(1, false, listOf("root=0/1 divergeAt=0 x", "root=1/1 divergeAt=1 y"))
        assertTrue(captured.isEmpty(), "the tracer must stay silent with the flag unset, was $captured")

        HotSwanReloadDiag.enabled = true
        val threeInstances = CompositionShape(
            List(3) { GroupShape(it, 2, listOf("RecomposeScopeImpl", "ComposableLambdaImpl"), 2, emptyList()) },
        )
        val baseline = CompositionShape(
            List(3) { GroupShape(it, 3, listOf("RecomposeScopeImpl", "ComposableLambdaImpl", null), 3, emptyList()) },
        )
        HotSwanReloadDiag.logGateShapeDiff(1, true, threeInstances.renderOwnSlotDiff(baseline))
        assertEquals(
            3,
            captured.count { it.startsWith("HOTSWAN DIAG gate-shape") },
            "three live instances of the composable ⇒ three roots ⇒ three lines, in $captured",
        )
    }

    private fun shapeOf(vararg types: String?): CompositionShape =
        CompositionShape(listOf(GroupShape(1, types.size, types.toList(), types.size, emptyList())))
}
