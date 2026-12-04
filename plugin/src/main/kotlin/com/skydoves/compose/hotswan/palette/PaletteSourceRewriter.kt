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

/**
 * Turns a variant into a file's new text. Pure, so it can be tested without a device, project or IDE.
 *
 * Every rewrite must be computed from the pristine baseline text, never from a previously rewritten one.
 * `PaletteThemeDetector` offsets are recorded against the file as it was when the session opened, and
 * replacing `Color(0x6650a4)` with the canonical `Color(0xFF6650A4)` shifts every later offset. Applying
 * edits in descending offset order keeps one pass safe; restoring the baseline keeps the next pass safe.
 * [rewrite] therefore takes the baseline and returns a whole new text for a single document update.
 *
 * A span that no longer reads as a `Color(...)` call is skipped, and if nothing could be replaced
 * [rewrite] returns null so the caller reports "this variant changed nothing" instead of a green.
 */
internal object PaletteSourceRewriter {

  /**
   * @param baselineText the file exactly as it was when the palette session opened
   * @param literals declarations in [baselineText], with offsets taken against it
   * @param tokens the variant's `token -> ARGB` map
   * @return the new file text, or null when no declaration would change
   */
  fun rewrite(
    baselineText: String,
    literals: List<PaletteThemeDetector.ColorLiteral>,
    tokens: Map<String, Long>,
  ): String? {
    val applicable = literals
      .filter { it.callStart >= 0 && it.callEnd <= baselineText.length && it.callStart < it.callEnd }
      .sortedByDescending { it.callStart }

    val sb = StringBuilder(baselineText)
    var changed = 0
    for (literal in applicable) {
      val token = literal.tokenName ?: continue
      val newValue = tokens[token] ?: continue
      val span = baselineText.substring(literal.callStart, literal.callEnd)
      if (!span.startsWith("Color(") || !span.endsWith(")")) continue
      val replacement = renderColorCall(newValue)
      if (span == replacement) continue
      sb.replace(literal.callStart, literal.callEnd, replacement)
      changed++
    }
    return if (changed == 0) null else sb.toString()
  }

  /** Canonical `Color(0xAARRGGBB)` rendering: always 8 hex digits, upper case. */
  fun renderColorCall(argb: Long): String = "Color(0x%08X)".format(argb)
}

/**
 * Applies an ordered list of find/replace edits to one file's text, all or nothing.
 *
 * A half-applied variant must not count as success: `apply` clears the session, which discards the
 * baseline that could undo it. A `find` string that occurs more than once (also in an import or a comment)
 * is refused rather than patched at the first occurrence.
 *
 * @return the new text, or null if any edit is missing or ambiguous, in which case nothing is written.
 */
internal fun applyEditsToText(text: String, edits: List<Pair<String, String>>): String? {
  if (edits.isEmpty()) return null
  var current = text
  for ((find, replace) in edits) {
    if (find.isEmpty()) return null
    val first = current.indexOf(find)
    if (first < 0) return null
    if (current.indexOf(find, first + 1) >= 0) return null // ambiguous: refuse to guess a site
    current = current.substring(0, first) + replace + current.substring(first + find.length)
  }
  return if (current == text) null else current
}

/**
 * Line separators as an IntelliJ `Document` sees them.
 *
 * A `Document`'s text is always `\n`-separated, and `setText` rejects `\r`. A CRLF theme file read from
 * disk would otherwise never equal its own unmodified document (tripping the unsaved-buffer guard) and
 * could not be written back. Everything Palette measures offsets against (detection and the session
 * baseline) goes through here first, so a span found on disk still describes the buffer that is written.
 */
internal fun normalizeLineSeparators(text: String): String {
  // A UTF-8 BOM survives `File.readText()` but never appears in a Document; left in place it would make
  // an untouched file look like an unsaved buffer.
  val body = text.removePrefix("\uFEFF")
  return if (body.indexOf('\r') < 0) body else body.replace("\r\n", "\n").replace('\r', '\n')
}
