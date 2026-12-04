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
package com.skydoves.compose.hotswan.cli

/** A `name { … }` block: the offsets of its name, its `{` and its matching `}`. */
internal data class Block(val name: String, val nameStart: Int, val open: Int, val close: Int)

/** Lines a change adds and removes, 1-based, against the text before (removed) and after (added). */
internal data class LineDiff(val added: List<Pair<Int, String>>, val removed: List<Pair<Int, String>>)

/**
 * Text edits on Gradle build scripts (Kotlin and Groovy DSL) and version catalogs, on `\n` text (callers turn
 * CRLF files into `\n` and back). Every edit keeps the file's own indentation and leaves the rest byte for byte.
 * Braces inside strings, string templates and comments are skipped, so a `"{"` cannot shift a block's end.
 */
internal object BuildScripts {

  /** The blocks directly inside `[from, until)` (depth 0 there), in order. */
  fun blocks(text: String, from: Int = 0, until: Int = text.length): List<Block> {
    val found = ArrayList<Block>()
    val opens = ArrayList<Int>()
    var i = from
    while (i < until) {
      val skipped = skipNonCode(text, i, until)
      if (skipped != i) {
        i = skipped
        continue
      }
      when (text[i]) {
        '{' -> {
          if (opens.isEmpty()) nameBefore(text, i, from)?.let { found += Block(it.first, it.second, i, -1) }
          opens += i
        }
        '}' -> if (opens.isNotEmpty()) {
          val open = opens.removeAt(opens.lastIndex)
          if (opens.isEmpty()) {
            val idx = found.indexOfLast { it.open == open }
            if (idx >= 0) found[idx] = found[idx].copy(close = i)
          }
        }
      }
      i++
    }
    return found.filter { it.close > it.open }
  }

  /** The first block called [name] directly inside [parent] (or at the top level). */
  fun find(text: String, name: String, parent: Block? = null): Block? =
    blocks(text, parent?.let { it.open + 1 } ?: 0, parent?.close ?: text.length).firstOrNull { it.name == name }

  /** The text between a block's braces. */
  fun body(text: String, block: Block): String = text.substring(block.open + 1, block.close)

  /** [text] with every comment removed; strings are kept, so a `//` inside a URL survives. */
  fun stripComments(text: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
      val end = skipNonCode(text, i, text.length)
      when {
        end == i -> out.append(text[i++])
        text.startsWith("//", i) || text.startsWith("/*", i) -> {
          out.append(if ('\n' in text.substring(i, end)) "\n" else " ")
          i = end
        }
        else -> {
          out.append(text, i, end)
          i = end
        }
      }
    }
    return out.toString()
  }

  /** Inserts [line] as the last statement of [block], indented like the block's other statements. */
  fun insertInto(text: String, block: Block, line: String): String {
    val inner = body(text, block)
    val base = indentOfLineAt(text, block.open)
    // The indentation of the first statement on its own line; comments and the text after `{` do not count.
    val firstStatement = if ('\n' in inner) {
      inner.split('\n').drop(1).firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("//") && !it.trimStart().startsWith("*") }
    } else {
      null
    }
    val child = firstStatement?.takeWhile { it == ' ' || it == '\t' } ?: (base + indentUnit(text))
    if ('\n' !in inner) {
      // A one-line block (`plugins { id("a") }`) becomes a multi-line one.
      val existing = inner.trim()
      val bodyText = buildString {
        if (existing.isNotEmpty()) append("\n").append(child).append(existing)
        append("\n").append(child).append(line).append("\n").append(base)
      }
      return text.substring(0, block.open + 1) + bodyText + text.substring(block.close)
    }
    val closeLineStart = text.lastIndexOf('\n', block.close - 1) + 1
    return if (text.substring(closeLineStart, block.close).isBlank()) {
      text.substring(0, closeLineStart) + child + line + "\n" + text.substring(closeLineStart)
    } else {
      text.substring(0, block.close).trimEnd() + "\n" + child + line + "\n" + base + text.substring(block.close)
    }
  }

  /**
   * Inserts a whole block at the top of a script: after the leading comments, `@file:` annotations and imports,
   * and after the blocks [after] names (in a settings script, `plugins {}` must follow `pluginManagement {}`).
   */
  fun insertTopLevel(text: String, blockText: String, after: List<String> = emptyList()): String {
    val anchor = blocks(text).filter { it.name in after }.maxOfOrNull { it.close + 1 }
      ?: headerEnd(text)
    val head = text.substring(0, anchor)
    val tail = text.substring(anchor).trimStart('\n')
    val sep = if (head.isEmpty() || head.endsWith("\n\n")) "" else if (head.endsWith("\n")) "\n" else "\n\n"
    return head + sep + blockText.trimEnd() + "\n" + (if (tail.isEmpty()) "" else "\n" + tail)
  }

  /** What [after] adds to and removes from [before], by longest common subsequence of lines. */
  fun diff(before: String, after: String): LineDiff {
    val a = before.split('\n')
    val b = after.split('\n')
    val lcs = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.indices.reversed()) {
      for (j in b.indices.reversed()) {
        lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
      }
    }
    val added = ArrayList<Pair<Int, String>>()
    val removed = ArrayList<Pair<Int, String>>()
    var i = 0
    var j = 0
    while (i < a.size || j < b.size) {
      when {
        i < a.size && j < b.size && a[i] == b[j] -> {
          i++
          j++
        }
        j < b.size && (i >= a.size || lcs[i][j + 1] >= lcs[i + 1][j]) -> added += (j + 1) to b[j++]
        else -> removed += (i + 1) to a[i++]
      }
    }
    return LineDiff(added, removed)
  }

  // ── Version catalogs ────────────────────────────────────────────────────────────────────────────────────────

  private val TABLE_HEADER = Regex("""^\s*\[\s*([A-Za-z0-9_.-]+)\s*]\s*(#.*)?$""")

  /** The line range `[header, end)` of a `[name]` table, or `null`. */
  fun tomlTable(text: String, name: String): IntRange? {
    val lines = text.split('\n')
    val start = lines.indexOfFirst { TABLE_HEADER.matchEntire(it)?.groupValues?.get(1) == name }
    if (start < 0) return null
    val next = (start + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("[") }
    return start until (next ?: lines.size)
  }

  /** The value of `key = "…"` (the key quoted or not) in table [table], or `null`. */
  fun tomlString(text: String, table: String, key: String): String? {
    val range = tomlTable(text, table) ?: return null
    val pattern = Regex("""^\s*"?${Regex.escape(key)}"?\s*=\s*"([^"]*)"""")
    return text.split('\n').slice(range).firstNotNullOfOrNull { pattern.find(it)?.groupValues?.get(1) }
  }

  /** Whether table [table] has an entry called [key], quoted or not. */
  fun tomlHasKey(text: String, table: String, key: String): Boolean {
    val range = tomlTable(text, table) ?: return false
    val pattern = Regex("""^\s*"?${Regex.escape(key)}"?\s*=""")
    return text.split('\n').slice(range).any { pattern.containsMatchIn(it) }
  }

  /** The keys of table [table], unquoted. */
  fun tomlKeys(text: String, table: String): List<String> {
    val range = tomlTable(text, table) ?: return emptyList()
    return text.split('\n').slice(range).drop(1)
      .filter { '=' in it && !it.trimStart().startsWith("#") }
      .map { tomlKey(it) }
  }

  /** The entry line in table [table] that mentions [needle], or `null`. */
  fun tomlLineMentioning(text: String, table: String, needle: String): String? {
    val range = tomlTable(text, table) ?: return null
    return text.split('\n').slice(range).drop(1).firstOrNull { !it.trimStart().startsWith("#") && needle in it }
  }

  /** The key of a TOML entry line. */
  fun tomlKey(line: String): String = line.substringBefore('=').trim().trim('"')

  /** Appends [entry] as the last entry of table [table], creating the table at the end of the file if needed. */
  fun tomlAppend(text: String, table: String, entry: String): String {
    val lines = text.split('\n').toMutableList()
    val range = tomlTable(text, table)
    if (range == null) {
      val body = text.trimEnd('\n')
      return (if (body.isEmpty()) "" else "$body\n\n") + "[$table]\n$entry\n"
    }
    val last = range.reversed().first { it == range.first || (lines[it].isNotBlank() && !lines[it].trimStart().startsWith("#")) }
    lines.add(last + 1, entry)
    return lines.joinToString("\n")
  }

  /** `libs.plugins.<alias>` for a catalog alias: Gradle reads `-`, `_` and `.` in an alias as separators. */
  fun pluginAccessor(alias: String): String = "libs.plugins." + alias.replace('-', '.').replace('_', '.')

  /** The file's indentation step: the smallest leading run of spaces on an indented code line, else 4. */
  fun indentUnit(text: String): String {
    val code = text.split('\n').filter { line ->
      val t = line.trimStart()
      t.isNotEmpty() && !t.startsWith("*") && !t.startsWith("/*") && !t.startsWith("//")
    }
    if (code.any { it.startsWith("\t") }) return "\t"
    val step = code.map { line -> line.takeWhile { it == ' ' }.length }.filter { it in 2..8 }.minOrNull() ?: 4
    return " ".repeat(step)
  }

  // ── Helpers ─────────────────────────────────────────────────────────────────────────────────────────────────

  /** The offset after a comment or string literal starting at [i], or [i] when none starts there. */
  private fun skipNonCode(text: String, i: Int, until: Int): Int = when {
    text.startsWith("//", i) -> text.indexOf('\n', i).let { if (it < 0 || it > until) until else it }
    text.startsWith("/*", i) -> text.indexOf("*/", i + 2).let { if (it < 0) until else it + 2 }
    text.startsWith("\"\"\"", i) -> skipRaw(text, i, until, "\"\"\"")
    text.startsWith("'''", i) -> skipRaw(text, i, until, "'''")
    text[i] == '"' || text[i] == '\'' -> skipQuoted(text, i, until)
    else -> i
  }

  private fun skipRaw(text: String, start: Int, until: Int, quote: String): Int {
    var i = start + 3
    while (i < until) {
      if (text.startsWith(quote, i)) return i + 3
      i = if (quote == "\"\"\"" && text.startsWith("\${", i)) skipTemplate(text, i + 2, until) else i + 1
    }
    return until
  }

  private fun skipQuoted(text: String, start: Int, until: Int): Int {
    val quote = text[start]
    var i = start + 1
    while (i < until) {
      when {
        text[i] == '\\' -> i += 2
        text[i] == quote -> return i + 1
        quote == '"' && text.startsWith("\${", i) -> i = skipTemplate(text, i + 2, until)
        text[i] == '\n' -> return i // An unterminated literal ends at its line, so a stray apostrophe cannot hide the file.
        else -> i++
      }
    }
    return until
  }

  /** Skips a `${ … }` template body that starts at [start] (after the `{`), with its own strings and braces. */
  private fun skipTemplate(text: String, start: Int, until: Int): Int {
    var depth = 1
    var i = start
    while (i < until) {
      val skipped = skipNonCode(text, i, until)
      if (skipped != i) {
        i = skipped
        continue
      }
      when (text[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) return i + 1
      }
      i++
    }
    return until
  }

  /**
   * The identifier right before a `{`, with its offset, when it starts a statement: at the start of a line or
   * after `;`, `{`, or annotations on the same line (`@Suppress("x") plugins {`). `foo.bar {` is not one.
   */
  private fun nameBefore(text: String, brace: Int, from: Int): Pair<String, Int>? {
    var end = brace
    while (end > from && text[end - 1].isWhitespace()) end--
    var start = end
    while (start > from && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) start--
    if (start == end) return null
    var k = start
    while (k > from && (text[k - 1] == ' ' || text[k - 1] == '\t')) k--
    if (k > from && text[k - 1] != '\n' && text[k - 1] != ';' && text[k - 1] != '{') {
      val lineStart = maxOf(from, text.lastIndexOf('\n', k - 1) + 1)
      if (!ANNOTATIONS.matches(text.substring(lineStart, k))) return null
    }
    return text.substring(start, end) to start
  }

  private val ANNOTATIONS = Regex("""\s*(@[\w.:]+(\([^()]*\))?\s*)+""")

  private fun indentOfLineAt(text: String, offset: Int): String {
    val lineStart = text.lastIndexOf('\n', offset - 1) + 1
    return text.substring(lineStart).takeWhile { it == ' ' || it == '\t' }
  }

  /** The offset after the leading comments, blank lines, `@file:` annotations and `import` lines. */
  private fun headerEnd(text: String): Int {
    var offset = 0
    var inComment = false
    while (offset < text.length) {
      val nl = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
      val t = text.substring(offset, nl).trim()
      val skip = inComment || t.isEmpty() || t.startsWith("//") || t.startsWith("/*") || t.startsWith("@file:") || t.startsWith("import ")
      if (!skip) break
      if (t.startsWith("/*") && !t.contains("*/")) inComment = true else if (inComment && t.contains("*/")) inComment = false
      offset = minOf(text.length, nl + 1)
    }
    return offset
  }
}
