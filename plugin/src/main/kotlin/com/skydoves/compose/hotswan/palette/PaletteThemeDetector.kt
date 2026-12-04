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

/**
 * Locates a project's Material 3 colour declarations and the `ColorScheme` token each one feeds.
 *
 * Palette rewrites the source rather than using the literal fast path, because no literal key exists for
 * a theme colour: `LiteralWrapTransformer` wraps constants only inside `@Composable` bodies, and a
 * file-scope `val Purple40 = Color(0xFF6650A4)` runs once in `<clinit>` into a `static final` field that
 * never re-reads the overlay. The device answers `patched: N` for any key, so a phantom key would report
 * success over an unchanged screen. This detector therefore produces an exact source span per declaration.
 *
 * ### Strategy (regex-based)
 *
 *  1. Walk the project's `.kt` files (skipping `/build/`), keeping those that mention a colour.
 *  2. Collect `name -> ColorScheme token` mappings from every `lightColorScheme(...)` /
 *     `darkColorScheme(...)` argument list in the project.
 *  3. Collect `val Name = Color(0x…)` declarations, preferring the directory of the best-scoring scheme
 *     file, so the Android Studio template's split of `Theme.kt` (the scheme) and `Color.kt` (the
 *     declarations) resolves.
 *  4. Keep the declarations whose name is a mapped token.
 */
object PaletteThemeDetector {

  /**
   * One colour declaration, located precisely enough to be rewritten.
   *
   * @param absolutePath the file that declares it
   * @param relativePath path relative to project root, for display
   * @param varName the declared name, e.g. `Purple40`
   * @param callStart offset of the `C` of `Color(`
   * @param callEnd offset just past the matching `)`
   * @param valueArgb the declared ARGB value, e.g. `0xFF6650A4`
   * @param tokenName the Material 3 token this declaration feeds, e.g. `primary`; null if unmapped
   */
  data class ColorLiteral(
    val absolutePath: String,
    val relativePath: String,
    val varName: String,
    val callStart: Int,
    val callEnd: Int,
    val valueArgb: Long,
    val tokenName: String?,
  )

  data class ThemeInfo(
    /** The file whose `lightColorScheme(...)` / `darkColorScheme(...)` supplied the token mappings. */
    val schemeFile: File,
    /** The file owning the most mapped declarations, reported by Palette as "the theme file". */
    val primaryFile: File,
    val literals: List<ColorLiteral>,
  )

  /** A `val Name = Color(0x…)` declaration inside one file. */
  internal data class ValDeclaration(
    val varName: String,
    val callStart: Int,
    val callEnd: Int,
    val valueArgb: Long,
  )

  /**
   * @param scopeFile when non-null, only this file's declarations are returned (the MCP `scopeFile`
   *   parameter). Token mappings are still read project-wide, because the scheme call usually lives in a
   *   different file from the declarations.
   */
  fun detect(projectBaseDir: File, scopeFile: File? = null): ThemeInfo? {
    val candidates = collectCandidates(projectBaseDir)
    if (candidates.isEmpty()) return null

    val schemeFile = candidates.maxByOrNull { scoreThemeFile(it.second) }?.first ?: return null

    val nameToToken = mutableMapOf<String, String>()
    for ((_, content) in candidates) {
      for ((name, token) in extractSchemeTokenMappings(content)) nameToToken.putIfAbsent(name, token)
    }
    if (nameToToken.isEmpty()) return null

    // Declarations closest to the scheme file win a name collision (two modules can both declare
    // `Purple40`); ordering is by directory proximity then path, never filesystem walk order, so the same
    // project always resolves to the same files.
    val schemeDir = schemeFile.parentFile?.absolutePath
    val ordered = candidates.sortedWith(
      compareBy(
        { if (it.first.parentFile?.absolutePath == schemeDir) 0 else 1 },
        { it.first.absolutePath },
      ),
    )

    val claimed = mutableSetOf<String>()
    val literals = mutableListOf<ColorLiteral>()
    for ((file, content) in ordered) {
      if (scopeFile != null && file.absolutePath != scopeFile.absolutePath) continue
      val relativePath = file.relativeToOrNull(projectBaseDir)?.path ?: file.name
      for (decl in extractValDeclarations(content)) {
        val token = nameToToken[decl.varName] ?: continue
        if (!claimed.add(decl.varName)) continue
        literals.add(
          ColorLiteral(
            absolutePath = file.absolutePath,
            relativePath = relativePath,
            varName = decl.varName,
            callStart = decl.callStart,
            callEnd = decl.callEnd,
            valueArgb = decl.valueArgb,
            tokenName = token,
          ),
        )
      }
    }
    if (literals.isEmpty()) return null

    val primaryPath = literals.groupingBy { it.absolutePath }.eachCount().maxByOrNull { it.value }?.key
    val primaryFile = primaryPath?.let(::File) ?: schemeFile
    return ThemeInfo(schemeFile = schemeFile, primaryFile = primaryFile, literals = literals)
  }

  private fun collectCandidates(projectBaseDir: File): List<Pair<File, String>> {
    val out = mutableListOf<Pair<File, String>>()
    projectBaseDir.walkTopDown()
      .filter { it.isFile && it.extension == "kt" && !isBuildOutput(it) }
      .forEach { file ->
        // Normalized once here, so every reported offset describes the text an IntelliJ Document holds
        // (see `normalizeLineSeparators`).
        val content = runCatching { normalizeLineSeparators(file.readText()) }.getOrNull() ?: return@forEach
        if (content.contains("Color(") || content.contains("ColorScheme(")) out.add(file to content)
      }
    return out
  }

  /** Generated sources are never rewritable. Both separators, because the plugin also runs on Windows. */
  internal fun isBuildOutput(file: File): Boolean {
    val path = file.absolutePath
    return path.contains("/build/") || path.contains("\\build\\")
  }

  internal fun scoreThemeFile(content: String): Int {
    var score = 0
    if (content.contains("lightColorScheme(")) score += 50
    if (content.contains("darkColorScheme(")) score += 50
    if (content.contains("androidx.compose.material3.lightColorScheme") ||
      content.contains("import androidx.compose.material3")
    ) score += 20
    val colorCalls = COLOR_LITERAL_PATTERN.findAll(content).count()
    score += colorCalls.coerceAtMost(40)
    return score
  }

  internal fun extractValDeclarations(content: String): List<ValDeclaration> {
    val out = mutableListOf<ValDeclaration>()
    VAL_COLOR_PATTERN.findAll(content).forEach { match ->
      // Skip commented-out declarations. Theme files often keep an old palette behind `//`, and since the
      // first match per name wins, one above the live `val` would claim the name and leave the real
      // declaration un-rewritten.
      if (isLineCommented(content, match.range.first)) return@forEach
      val varName = match.groupValues[1]
      val call = match.groups[2] ?: return@forEach
      val argb = parseHexLiteral(match.groupValues[3]) ?: return@forEach
      out.add(
        ValDeclaration(
          varName = varName,
          callStart = call.range.first,
          callEnd = call.range.last + 1,
          valueArgb = argb,
        ),
      )
    }
    return out
  }

  internal fun extractSchemeTokenMappings(content: String): Map<String, String> {
    val mappings = mutableMapOf<String, String>()
    SCHEME_HEAD_PATTERN.findAll(content).forEach { head ->
      val open = head.range.last
      val close = matchingParen(content, open) ?: return@forEach
      val args = content.substring(open + 1, close)
      TOKEN_ARG_PATTERN.findAll(args).forEach { argMatch ->
        val token = argMatch.groupValues[1]
        val varName = argMatch.groupValues[2]
        // `primary = Color(0xFF6650A4)` is an inline literal, not a named declaration: the captured word is
        // a function call, and mapping it would register a phantom declaration named `Color`.
        val after = argMatch.range.last + 1
        if (after < args.length && args[after] == '(') return@forEach
        if (token in PaletteVariantGenerator.MATERIAL3_TOKENS && varName.isNotEmpty()) {
          mappings.putIfAbsent(varName, token)
        }
      }
    }
    return mappings
  }

  /**
   * Index of the `)` closing the `(` at [openIndex], or null when unbalanced.
   *
   * Balanced rather than "up to the first `)`", so a scheme like
   * `lightColorScheme(primary = Color(0xFF6650A4), secondary = Purple40, …)` keeps every mapping after
   * the inline `Color(...)`.
   */
  internal fun matchingParen(content: String, openIndex: Int): Int? {
    if (openIndex !in content.indices || content[openIndex] != '(') return null
    var depth = 0
    for (i in openIndex until content.length) {
      when (content[i]) {
        '(' -> depth++
        ')' -> {
          depth--
          if (depth == 0) return i
        }
      }
    }
    return null
  }

  /** True when a `//` opens before [offset] on the same line. */
  internal fun isLineCommented(content: String, offset: Int): Boolean {
    val lineStart = content.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
    return content.substring(lineStart, offset).contains("//")
  }

  private fun parseHexLiteral(hex: String): Long? {
    val cleaned = hex.removePrefix("0x").removePrefix("0X").removeSuffix("L").removeSuffix("l")
    return runCatching { java.lang.Long.parseUnsignedLong(cleaned, 16) }.getOrNull()
  }

  private val COLOR_LITERAL_PATTERN = Regex("""Color\(\s*0[xX][0-9A-Fa-f]+L?\s*\)""")
  private val VAL_COLOR_PATTERN = Regex(
    """val\s+(\w+)\s*(?::\s*Color\s*)?=\s*(Color\(\s*(0[xX][0-9A-Fa-f]+L?)\s*\))""",
  )
  private val SCHEME_HEAD_PATTERN = Regex("""(?:lightColorScheme|darkColorScheme)\s*\(""")
  private val TOKEN_ARG_PATTERN = Regex("""(\w+)\s*=\s*(\w+)""")
}
