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
package com.skydoves.compose.hotswan.palette

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Palette's source rewrite of theme color declarations.
 *
 * A theme's `val X = Color(0x…)` declarations cannot be patched as `"<file>:<offset>"` literals:
 * `LiteralWrapTransformer` wraps constants only inside a `@Composable` body, and a file-scope
 * initializer bakes into a `static final` field in `<clinit>` regardless. `LiteralDiffAnalyzer`
 * refuses the same shape and routes it to a full reload, so Palette rewrites the declaration itself
 * and lets the ordinary pipeline carry it.
 *
 * The invariant these tests hold is offset stability: every rewrite is computed from the pristine
 * baseline text. Canonicalising `Color(0x6650a4)` to `Color(0xFF6650A4)` lengthens the file, so a
 * second pass over already-rewritten text would land in the wrong place.
 */
class PaletteSourceRewriterTest {

  private fun literal(varName: String, source: String, token: String): PaletteThemeDetector.ColorLiteral {
    val decl = PaletteThemeDetector.extractValDeclarations(source).first { it.varName == varName }
    return PaletteThemeDetector.ColorLiteral(
      absolutePath = "/p/Color.kt",
      relativePath = "Color.kt",
      varName = varName,
      callStart = decl.callStart,
      callEnd = decl.callEnd,
      valueArgb = decl.valueArgb,
      tokenName = token,
    )
  }

  private val source = """
    package p
    val Purple40 = Color(0xFF6650A4)
    val Pink40 = Color(0xFF7D5260)
    val Unmapped = Color(0xFF123456)
  """.trimIndent()

  private val literals = listOf(
    literal("Purple40", source, "primary"),
    literal("Pink40", source, "tertiary"),
  )

  @Test fun `each mapped declaration is replaced with the variant's colour`() {
    val out = PaletteSourceRewriter.rewrite(
      source,
      literals,
      mapOf("primary" to 0xFF8B5CF6, "tertiary" to 0xFFF59E0B),
    )
    assertNotNull(out)
    assertTrue(out!!.contains("val Purple40 = Color(0xFF8B5CF6)"))
    assertTrue(out.contains("val Pink40 = Color(0xFFF59E0B)"))
  }

  @Test fun `a declaration outside the scheme mapping is left alone`() {
    val out = PaletteSourceRewriter.rewrite(source, literals, mapOf("primary" to 0xFF8B5CF6))!!
    assertTrue("an unmapped val must survive untouched", out.contains("val Unmapped = Color(0xFF123456)"))
    assertTrue("a mapped val with no token value must survive", out.contains("val Pink40 = Color(0xFF7D5260)"))
  }

  @Test fun `everything around the declarations survives byte for byte`() {
    val out = PaletteSourceRewriter.rewrite(source, literals, mapOf("primary" to 0xFF8B5CF6))!!
    assertEquals(source.lines().size, out.lines().size)
    assertEquals("package p", out.lines().first())
  }

  @Test fun `a variant that changes nothing returns null instead of a no-op success`() {
    // The whole defect class in one assertion: "we wrote the same bytes back" must not read as
    // "we applied a variant".
    assertNull(PaletteSourceRewriter.rewrite(source, literals, mapOf("primary" to 0xFF6650A4L, "tertiary" to 0xFF7D5260L)))
    assertNull(PaletteSourceRewriter.rewrite(source, literals, emptyMap()))
    assertNull(PaletteSourceRewriter.rewrite(source, emptyList(), mapOf("primary" to 0xFF8B5CF6)))
  }

  @Test fun `a partially-changing variant still rewrites`() {
    val out = PaletteSourceRewriter.rewrite(
      source,
      literals,
      mapOf("primary" to 0xFF6650A4L, "tertiary" to 0xFFF59E0B),
    )
    assertNotNull(out)
    assertTrue(out!!.contains("val Purple40 = Color(0xFF6650A4)"))
    assertTrue(out.contains("val Pink40 = Color(0xFFF59E0B)"))
  }

  @Test fun `a short hex literal is canonicalised and the later declarations still land correctly`() {
    // `Color(0x6650a4)` is 15 chars, the canonical form is 17: every offset after it shifts by two.
    // Applying descending by offset is what makes one pass safe.
    val shortHex = """
      val A = Color(0x6650a4)
      val B = Color(0xFF7D5260)
    """.trimIndent()
    val lits = listOf(literal("A", shortHex, "primary"), literal("B", shortHex, "tertiary"))
    val out = PaletteSourceRewriter.rewrite(shortHex, lits, mapOf("primary" to 0xFF111111, "tertiary" to 0xFF222222))!!
    assertEquals("val A = Color(0xFF111111)\nval B = Color(0xFF222222)", out)
  }

  @Test fun `rewriting twice from the baseline is stable, which is why callers must never chain`() {
    // Chaining (rewriting the output of a rewrite) is what offset drift would break. The service
    // always feeds the pristine baseline, so two different variants must both land exactly.
    val shortHex = """
      val A = Color(0x6650a4)
      val B = Color(0xFF7D5260)
    """.trimIndent()
    val lits = listOf(literal("A", shortHex, "primary"), literal("B", shortHex, "tertiary"))
    val first = PaletteSourceRewriter.rewrite(shortHex, lits, mapOf("primary" to 0xFF111111, "tertiary" to 0xFF222222))!!
    val second = PaletteSourceRewriter.rewrite(shortHex, lits, mapOf("primary" to 0xFF333333, "tertiary" to 0xFF444444))!!
    assertEquals("val A = Color(0xFF333333)\nval B = Color(0xFF444444)", second)
    assertFalse(first == second)

    // And the proof that chaining would have been wrong: the offsets no longer describe `first`.
    val chained = PaletteSourceRewriter.rewrite(first, lits, mapOf("primary" to 0xFF333333, "tertiary" to 0xFF444444))
    assertFalse("chaining must not accidentally look correct", chained == second)
  }

  @Test fun `a span that no longer reads as a Color call is skipped rather than corrupted`() {
    val stale = listOf(
      PaletteThemeDetector.ColorLiteral("/p/Color.kt", "Color.kt", "X", 0, 9, 0xFF000000, "primary"),
    )
    assertNull(PaletteSourceRewriter.rewrite("package p\nval X = 1", stale, mapOf("primary" to 0xFF111111)))
  }

  @Test fun `out-of-range offsets cannot throw or corrupt`() {
    val bogus = listOf(
      PaletteThemeDetector.ColorLiteral("/p/Color.kt", "Color.kt", "X", 5, 9_999, 0xFF000000, "primary"),
      PaletteThemeDetector.ColorLiteral("/p/Color.kt", "Color.kt", "Y", -3, 4, 0xFF000000, "primary"),
    )
    assertNull(PaletteSourceRewriter.rewrite(source, bogus, mapOf("primary" to 0xFF111111)))
  }

  @Test fun `CRLF is normalised, because a Document rejects a carriage return outright`() {
    // A CRLF theme file read straight off disk can never equal its own untouched Document (whose
    // text is always \n), so the unsaved-buffer guard would refuse a file nobody had edited, and
    // if it got past that, `Document.setText` forbids '\r'. Offsets must be measured on the same
    // normalised text that gets written back.
    assertEquals("a\nb\nc", normalizeLineSeparators("a\r\nb\r\nc"))
    assertEquals("a\nb", normalizeLineSeparators("a\rb"))
    val plain = "val A = Color(0xFF112233)\nval B = 1"
    assertTrue("a file with no CR must be returned unchanged", plain === normalizeLineSeparators(plain))
  }

  @Test fun `offsets taken from normalised text still describe it after a rewrite`() {
    val normalised = normalizeLineSeparators("val A = Color(0x6650a4)\r\nval B = Color(0xFF7D5260)")
    val lits = listOf(literal("A", normalised, "primary"), literal("B", normalised, "tertiary"))
    val out = PaletteSourceRewriter.rewrite(normalised, lits, mapOf("primary" to 0xFF111111, "tertiary" to 0xFF222222))!!
    assertEquals("val A = Color(0xFF111111)\nval B = Color(0xFF222222)", out)
    assertFalse("nothing written to a Document may contain a carriage return", out.contains('\r'))
  }

  @Test fun `the rendered call is always eight upper-case hex digits`() {
    assertEquals("Color(0xFF6650A4)", PaletteSourceRewriter.renderColorCall(0xFF6650A4))
    assertEquals("Color(0x0000000F)", PaletteSourceRewriter.renderColorCall(0xFL))
    assertEquals("Color(0xFFFFFFFF)", PaletteSourceRewriter.renderColorCall(0xFFFFFFFFL))
  }
}
