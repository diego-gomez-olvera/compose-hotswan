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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Detection, and the two things it must produce for a rewrite to be possible: the right
 * declarations and their exact source spans.
 *
 * The `lightColorScheme(...)` mapping and the `val X = Color(0x…)` declarations need not share a
 * file: the Android Studio Compose template puts the scheme in `Theme.kt` and the declarations in
 * `Color.kt`, so a detector that looked in one file only would fail auto mode at the first step on
 * the most common Android theme layout there is.
 */
class PaletteThemeDetectorTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun write(relativePath: String, content: String): File {
    val file = File(tmp.root, relativePath)
    file.parentFile.mkdirs()
    file.writeText(content)
    return file
  }

  private val colorKt = """
    package com.example.ui.theme

    import androidx.compose.ui.graphics.Color

    val Purple80 = Color(0xFFD0BCFF)
    val Pink80 = Color(0xFFEFB8C8)
    val Purple40 = Color(0xFF6650A4)
    val NotATheme = Color(0xFF010203)
  """.trimIndent()

  private val themeKt = """
    package com.example.ui.theme

    import androidx.compose.material3.darkColorScheme
    import androidx.compose.material3.lightColorScheme

    private val DarkColorScheme = darkColorScheme(primary = Purple80, tertiary = Pink80)
    private val LightColorScheme = lightColorScheme(primary = Purple40)
  """.trimIndent()

  @Test fun `the Android Studio template layout resolves across Theme_kt and Color_kt`() {
    write("app/src/main/kotlin/ui/theme/Color.kt", colorKt)
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt)

    val info = PaletteThemeDetector.detect(tmp.root)
    assertNotNull("split Theme.kt/Color.kt must resolve", info)
    assertEquals("Theme.kt", info!!.schemeFile.name)
    assertEquals("declarations live in Color.kt, so that is the file Palette reports", "Color.kt", info.primaryFile.name)
    assertEquals(
      mapOf("Purple80" to "primary", "Pink80" to "tertiary", "Purple40" to "primary"),
      info.literals.associate { it.varName to it.tokenName },
    )
    assertTrue("an unmapped val is not a theme token", info.literals.none { it.varName == "NotATheme" })
  }

  @Test fun `a single-file theme still resolves`() {
    write(
      "app/Theme.kt",
      """
      package p
      import androidx.compose.material3.lightColorScheme
      val Seed = Color(0xFF6650A4)
      val Scheme = lightColorScheme(primary = Seed)
      """.trimIndent(),
    )
    val info = PaletteThemeDetector.detect(tmp.root)
    assertNotNull(info)
    assertEquals(1, info!!.literals.size)
    assertEquals("primary", info.literals.single().tokenName)
  }

  @Test fun `the reported spans are exactly the Color call, so a rewrite lands`() {
    val file = write("app/src/main/kotlin/ui/theme/Color.kt", colorKt)
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt)
    val info = PaletteThemeDetector.detect(tmp.root)!!

    val text = file.readText()
    for (literal in info.literals) {
      assertEquals(
        "span for ${literal.varName}",
        PaletteSourceRewriter.renderColorCall(literal.valueArgb),
        text.substring(literal.callStart, literal.callEnd),
      )
    }
  }

  @Test fun `the recorded offset is NOT the constant token offset the compiler stamps`() {
    // These are source spans for a rewrite, deliberately not literal-patch keys: the compiler stamps
    // a key at the offset of the constant, six characters after the `Color(` anchor.
    write("app/src/main/kotlin/ui/theme/Color.kt", colorKt)
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt)
    val literal = PaletteThemeDetector.detect(tmp.root)!!.literals.first { it.varName == "Purple80" }
    val text = File(tmp.root, "app/src/main/kotlin/ui/theme/Color.kt").readText()
    assertEquals("Color(", text.substring(literal.callStart, literal.callStart + 6))
    assertEquals("0xFFD0BCFF", text.substring(literal.callStart + 6, literal.callStart + 16))
  }

  @Test fun `scopeFile restricts the declarations to that one file`() {
    write("app/src/main/kotlin/ui/theme/Color.kt", colorKt)
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt)
    val extra = write(
      "app/src/main/kotlin/ui/theme/Extra.kt",
      "package p\nval Purple40 = Color(0xFF000001)\n",
    )

    val scoped = PaletteThemeDetector.detect(tmp.root, extra)
    assertNotNull(scoped)
    assertEquals(listOf("Purple40"), scoped!!.literals.map { it.varName })
    assertEquals(extra.absolutePath, scoped.literals.single().absolutePath)
  }

  @Test fun `a name declared twice resolves to the scheme file's own directory`() {
    write("app/src/main/kotlin/ui/theme/Color.kt", colorKt)
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt)
    // Deliberately sorts before the theme directory, so only the proximity tiebreak can pick right;
    // path order alone would hand `Purple40` to the wrong module and rewrite a file at random.
    write("aaa/src/main/kotlin/Color.kt", "package other\nval Purple40 = Color(0xFF000001)\n")

    val literal = PaletteThemeDetector.detect(tmp.root)!!.literals.first { it.varName == "Purple40" }
    assertTrue(
      "the declaration next to the scheme wins: ${literal.absolutePath}",
      literal.absolutePath.endsWith("ui/theme/Color.kt"),
    )
    assertEquals(0xFF6650A4L, literal.valueArgb)
  }

  @Test fun `generated sources under build are never offered for rewriting`() {
    write("app/build/generated/Color.kt", colorKt)
    write("app/build/generated/Theme.kt", themeKt)
    assertNull(PaletteThemeDetector.detect(tmp.root))
  }

  @Test fun `a project with no Material 3 scheme is not force-fitted into one`() {
    write("app/Palette.kt", "package p\nval Brand = Color(0xFF112233)\n")
    assertNull("no scheme call means no token mapping means no auto mode", PaletteThemeDetector.detect(tmp.root))
  }

  @Test fun `a scheme whose arguments name no declaration yields nothing rather than a phantom`() {
    write(
      "app/Theme.kt",
      """
      package p
      import androidx.compose.material3.lightColorScheme
      val Scheme = lightColorScheme(primary = SomeOtherModule.Primary)
      """.trimIndent(),
    )
    assertNull(PaletteThemeDetector.detect(tmp.root))
  }

  @Test fun `a CRLF theme file yields spans that describe the normalised text`() {
    write("app/src/main/kotlin/ui/theme/Color.kt", colorKt.replace("\n", "\r\n"))
    write("app/src/main/kotlin/ui/theme/Theme.kt", themeKt.replace("\n", "\r\n"))

    val info = PaletteThemeDetector.detect(tmp.root)
    assertNotNull("a CRLF file must still be detected", info)
    val normalised = normalizeLineSeparators(File(tmp.root, "app/src/main/kotlin/ui/theme/Color.kt").readText())
    for (literal in info!!.literals) {
      assertEquals(
        "span for ${literal.varName} must describe the \\n-normalised text an IntelliJ Document holds",
        PaletteSourceRewriter.renderColorCall(literal.valueArgb),
        normalised.substring(literal.callStart, literal.callEnd),
      )
    }
  }

  @Test fun `only real ColorScheme parameter names become tokens`() {
    val mappings = PaletteThemeDetector.extractSchemeTokenMappings(
      "lightColorScheme(primary = A, notAToken = B, tertiaryContainer = C)",
    )
    assertEquals(mapOf("A" to "primary", "C" to "tertiaryContainer"), mappings)
  }

  @Test fun `a commented-out declaration never claims the name from the live one`() {
    // Theme files routinely park the previous palette behind `//`. First-match-wins means a
    // commented copy above the real `val` would take the name and leave the live declaration
    // un-rewritten: a variant that changes nothing on screen.
    val decls = PaletteThemeDetector.extractValDeclarations(
      """
      // val Purple40 = Color(0xFF000000)
      val Purple40 = Color(0xFF6650A4)
      val Pink40 = Color(0xFF7D5260) // was Color(0xFF111111)
      """.trimIndent(),
    )
    assertEquals(listOf("Purple40", "Pink40"), decls.map { it.varName })
    assertEquals(0xFF6650A4L, decls[0].valueArgb)
    assertEquals(0xFF7D5260L, decls[1].valueArgb)
  }

  @Test fun `the comment guard only looks at what precedes the match on its own line`() {
    assertTrue(PaletteThemeDetector.isLineCommented("// val A = 1", 3))
    assertFalse(PaletteThemeDetector.isLineCommented("val A = 1 // note", 0))
    assertFalse(PaletteThemeDetector.isLineCommented("// x\nval A = 1", 5))
    assertFalse(PaletteThemeDetector.isLineCommented("val A = 1", 0))
  }

  @Test fun `declaration extraction accepts the shapes a theme file actually uses`() {
    val decls = PaletteThemeDetector.extractValDeclarations(
      """
      val A = Color(0xFF112233)
      private val B: Color = Color(0xFF445566)
      internal val C = Color( 0xFF778899 )
      val D = Color(0xFFAABBCCL)
      val NotColor = 5
      """.trimIndent(),
    )
    assertEquals(listOf("A", "B", "C", "D"), decls.map { it.varName })
    assertEquals(0xFF112233L, decls[0].valueArgb)
    assertEquals(0xFFAABBCCL, decls[3].valueArgb)
  }
}
