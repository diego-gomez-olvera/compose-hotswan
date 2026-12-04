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
package com.skydoves.compose.hotswan.receipt

/**
 * A minimal, strict, dependency-free JSON reader, just enough for the reload receipt.
 *
 * The IDE plugin carries no JSON library: `:protocol`'s kotlinx-serialization would clash with the
 * IntelliJ platform's own copy, and the platform ships neither Gson nor `kotlinx-serialization-json` on
 * the plugin classpath. Per-key regex scraping is what the receipt exists to replace.
 *
 * Strict and total: malformed input yields `null`, never a partial value or a throw, so a corrupt receipt
 * degrades to "no receipt" and the caller falls back to prose parsing. Trailing content after the
 * top-level value is an error. Numbers are read as [Double] and narrowed by the accessors, which is exact
 * for every integer the receipt carries (all well inside 2^53).
 *
 * Not supported, because the receipt schema forbids them: comments, trailing commas, unquoted keys and
 * `NaN`/`Infinity`. Duplicate keys are not rejected (the last one wins); the schema is flat enough that
 * this cannot hide a semantic difference.
 */
internal sealed interface JsonValue {
  data class Obj(val fields: Map<String, JsonValue>) : JsonValue
  data class Arr(val items: List<JsonValue>) : JsonValue
  data class Str(val value: String) : JsonValue
  data class Num(val value: Double) : JsonValue
  data class Bool(val value: Boolean) : JsonValue
  data object Null : JsonValue
}

/** Parse [text] as one complete JSON document, or `null` when it is not valid JSON. */
internal fun parseJson(text: String): JsonValue? = runCatching {
  val reader = JsonReader(text)
  reader.skipWhitespace()
  val value = reader.readValue()
  reader.skipWhitespace()
  if (!reader.atEnd) null else value
}.getOrNull()

// ── typed accessors ─────────────────────────────────────────────────────────────────────────────
// All of them are total: a missing key, a null, or a wrong type yields the default. The receipt is
// forward-compatible by contract (an unknown field is ignored, a missing field takes its default), so
// a newer writer can add fields without breaking an older IDE.

internal fun JsonValue?.obj(): JsonValue.Obj? = this as? JsonValue.Obj

internal fun JsonValue?.field(name: String): JsonValue? = this.obj()?.fields?.get(name)

internal fun JsonValue?.string(name: String, default: String = ""): String =
  (field(name) as? JsonValue.Str)?.value ?: default

internal fun JsonValue?.int(name: String, default: Int = 0): Int =
  (field(name) as? JsonValue.Num)?.value?.toInt() ?: default

internal fun JsonValue?.long(name: String, default: Long = 0L): Long =
  (field(name) as? JsonValue.Num)?.value?.toLong() ?: default

internal fun JsonValue?.bool(name: String, default: Boolean = false): Boolean =
  (field(name) as? JsonValue.Bool)?.value ?: default

/** Tri-state read: `true` / `false` / `null` for absent or JSON null (the receipt's "unknown"). */
internal fun JsonValue?.boolOrNull(name: String): Boolean? = (field(name) as? JsonValue.Bool)?.value

/** Tri-state read for a count: the number, or `null` for absent or JSON null ("nothing measured it"). */
internal fun JsonValue?.intOrNull(name: String): Int? = (field(name) as? JsonValue.Num)?.value?.toInt()

internal fun JsonValue?.array(name: String): List<JsonValue> =
  (field(name) as? JsonValue.Arr)?.items ?: emptyList()

// ── the reader ──────────────────────────────────────────────────────────────────────────────────

/** Throws on malformed input; [parseJson] is the total entry point that turns that into `null`. */
private class JsonReader(private val text: String) {
  private var index = 0

  val atEnd: Boolean get() = index >= text.length

  fun skipWhitespace() {
    while (index < text.length && text[index].isJsonWhitespace()) index++
  }

  fun readValue(): JsonValue {
    if (atEnd) error("unexpected end of input")
    return when (val c = text[index]) {
      '{' -> readObject()
      '[' -> readArray()
      '"' -> JsonValue.Str(readString())
      't' -> { expect("true"); JsonValue.Bool(true) }
      'f' -> { expect("false"); JsonValue.Bool(false) }
      'n' -> { expect("null"); JsonValue.Null }
      else -> if (c == '-' || c.isDigit()) readNumber() else error("unexpected character '$c' at $index")
    }
  }

  private fun readObject(): JsonValue.Obj {
    index++ // '{'
    val fields = LinkedHashMap<String, JsonValue>()
    skipWhitespace()
    if (peek() == '}') { index++; return JsonValue.Obj(fields) }
    while (true) {
      skipWhitespace()
      val key = readString()
      skipWhitespace()
      require(peek() == ':') { "expected ':' at $index" }
      index++
      skipWhitespace()
      fields[key] = readValue()
      skipWhitespace()
      when (peek()) {
        ',' -> index++
        '}' -> { index++; return JsonValue.Obj(fields) }
        else -> error("expected ',' or '}' at $index")
      }
    }
  }

  private fun readArray(): JsonValue.Arr {
    index++ // '['
    val items = ArrayList<JsonValue>()
    skipWhitespace()
    if (peek() == ']') { index++; return JsonValue.Arr(items) }
    while (true) {
      skipWhitespace()
      items.add(readValue())
      skipWhitespace()
      when (peek()) {
        ',' -> index++
        ']' -> { index++; return JsonValue.Arr(items) }
        else -> error("expected ',' or ']' at $index")
      }
    }
  }

  private fun readString(): String {
    require(peek() == '"') { "expected '\"' at $index" }
    index++
    val sb = StringBuilder()
    while (true) {
      require(index < text.length) { "unterminated string" }
      when (val c = text[index++]) {
        '"' -> return sb.toString()
        '\\' -> {
          require(index < text.length) { "unterminated escape" }
          when (val e = text[index++]) {
            '"' -> sb.append('"')
            '\\' -> sb.append('\\')
            '/' -> sb.append('/')
            'b' -> sb.append('\b')
            'f' -> sb.append('\u000C')
            'n' -> sb.append('\n')
            'r' -> sb.append('\r')
            't' -> sb.append('\t')
            'u' -> {
              require(index + 4 <= text.length) { "truncated \\u escape" }
              sb.append(text.substring(index, index + 4).toInt(16).toChar())
              index += 4
            }
            else -> error("bad escape '\\$e' at ${index - 1}")
          }
        }
        else -> {
          require(c.code >= 0x20) { "raw control character in string at ${index - 1}" }
          sb.append(c)
        }
      }
    }
  }

  private fun readNumber(): JsonValue.Num {
    val start = index
    if (peek() == '-') index++
    while (index < text.length && text[index].isDigit()) index++
    if (peek() == '.') {
      index++
      while (index < text.length && text[index].isDigit()) index++
    }
    if (peek() == 'e' || peek() == 'E') {
      index++
      if (peek() == '+' || peek() == '-') index++
      while (index < text.length && text[index].isDigit()) index++
    }
    val raw = text.substring(start, index)
    return JsonValue.Num(raw.toDoubleOrNull() ?: error("bad number '$raw' at $start"))
  }

  private fun peek(): Char? = if (index < text.length) text[index] else null

  private fun expect(literal: String) {
    require(text.startsWith(literal, index)) { "expected '$literal' at $index" }
    index += literal.length
  }
}

private fun Char.isJsonWhitespace(): Boolean = this == ' ' || this == '\t' || this == '\n' || this == '\r'
