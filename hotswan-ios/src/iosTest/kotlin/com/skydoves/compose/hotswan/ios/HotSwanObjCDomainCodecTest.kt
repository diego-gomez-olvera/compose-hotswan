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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a unit-test binary can verify about the ObjC-export domain codec.
 *
 * The codec rebuilds a domain object through Kotlin/Native's ObjC export (a designated initializer
 * mirroring the primary constructor, a getter per property, a setter per `var`), driven with
 * `NSInvocation`, across two `dlopen`'d KN frameworks in one process.
 *
 * That cannot be exercised end-to-end here: a Kotlin/Native test executable is not a framework, so its
 * Kotlin classes get an opaque ObjC wrapper instead of an exported one (on `iosSimulatorArm64`):
 *
 * ```
 *   ProbePage objc class = Test_kobjcc1
 *   methods              = [description, hash, isEqual:]      ← no initializer, no getters
 *   NSMutableArray       = 126 methods                        ← control: the machinery works
 * ```
 *
 * That is the same opaque shape a non-exported dependency-klib type produces, which makes it a useful
 * fixture: when the export surface is absent, the codec must detect it, say so once, and fall through,
 * never guess, never crash, and never half-encode. Everything below either checks that, or exercises the
 * recipe grammar, which is pure and needs no ObjC runtime at all.
 */
class HotSwanObjCDomainCodecTest {

    data class Page(val id: Int, val title: String)

    // ── This image has no export surface, and the codec knows it ──────────────────────────────────

    @Test
    fun exportSurfaceIsAbsentInATestExecutableAndRungTwoDetectsIt() {
        assertNull(
            HotSwanObjCDomainCodec.exportPrefix(),
            "a KN test executable publishes Kotlin classes as opaque ObjC wrappers (Test_kobjcc*), so " +
                "rung 2 must report itself unavailable rather than guessing a prefix",
        )
        // Idempotent: the answer is a static property of the image and must be resolved once.
        assertNull(HotSwanObjCDomainCodec.exportPrefix())
    }

    @Test
    fun withoutAnExportSurfaceEveryRungTwoEntryPointFallsThroughGracefully() {
        assertNull(HotSwanObjCDomainCodec.codecFor(Page(1, "a")), "no codec is offered")
        assertNull(HotSwanObjCDomainCodec.codecForStem("Page"), "and none can be resolved by stem")
        assertNull(HotSwanObjCDomainCodec.recipeFor(Page(1, "a")), "no recipe is produced")
        assertNull(HotSwanObjCDomainCodec.fromRecipe("k4;Page2;2;idi1;5;titles1;a"), "and none is consumed")
        assertTrue(
            HotSwanObjCDomainCodec.refusalReason(Page(1, "a")).contains("no ObjC export surface"),
            "the refusal must name the real reason so a developer can act on it: " +
                HotSwanObjCDomainCodec.refusalReason(Page(1, "a")),
        )
    }

    @Test
    fun garbageRecipesNeverThrow() {
        // A corrupt state file must degrade to "that slot resets", never to a crash on the first frame.
        for (garbage in listOf("", "k", "k4", "k4;", "kZZ;Page", "a99;", "a-1;", "s5;ab", "?", "m")) {
            assertNull(HotSwanObjCDomainCodec.fromRecipe(garbage), "garbage recipe '$garbage'")
        }
    }

    // ── The recipe grammar: pure, and exercised without the ObjC runtime ──────────────────────────

    @Test
    fun lengthPrefixedStringsRoundTripIncludingTheDelimiterItself() {
        // The grammar is length-prefixed precisely so a payload may contain ';' and digits: a route
        // title such as "3;4" must not be able to re-frame the recipe.
        for (s in listOf("", "a", "3;4", "12;;;", "Pikachu", "a b c;")) {
            val encoded = StringBuilder().apply { putRecipeStr(s) }.toString()
            assertEquals(s, HotSwanRecipeReader(encoded).str(), "round trip of '$s' via '$encoded'")
        }
    }

    @Test
    fun theReaderIsBoundsSafeOnEveryTruncation() {
        // A recipe truncated at any offset must read as null, never index out of bounds: the state
        // file is written ~3x/s and can be cut short by a swap at any moment.
        val full = StringBuilder().apply { putRecipeStr("Pikachu"); putRecipeStr("7") }.toString()
        for (cut in 0..full.length) {
            val r = HotSwanRecipeReader(full.substring(0, cut))
            // Reading two strings out of a truncated buffer either succeeds or returns null.
            val a = r.str()
            val b = r.str()
            if (cut < full.length) assertTrue(a == null || b == null, "cut=$cut must not read past the end")
        }
        assertNull(HotSwanRecipeReader("5;ab").str(), "a length longer than the buffer is refused")
        assertNull(HotSwanRecipeReader("-1;abc").str(), "a negative length is refused")
        assertNull(HotSwanRecipeReader("abc").num(), "a number with no terminator is refused")
        assertNull(HotSwanRecipeReader("").ch(), "and an empty recipe reads nothing")
    }
}
