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
package com.skydoves.compose.hotswan.interpreter.compiler

/**
 * **The op-19 (OP_MAKE_LAMBDA) fingerprint oracle**: the one place this module's tests re-derive the
 * baseline-lambda id, independently of production code.
 *
 * ```
 * "HotSwanLambda|<filePath>|<uniqueSpanText>|<captureSig>".hashCode()
 * ```
 * where `uniqueSpanText` is the lambda's own `[start, end)` characters widened leftwards until they occur
 * exactly once in the file ([uniqueSpanText]).
 *
 * The id is computed twice in production, by two compiler halves at different vantages, and they must agree
 * byte-for-byte or the producer's op-19 addresses a factory nobody registered and the whole op-stream is
 * refused at install:
 *  - `OpStreamProducer` (`:interpreter-compiler-pre`, pre-Compose) writes it into the op-stream;
 *  - [ComposableThunkInjector] (post-Compose) registers `HotSwanLambdaRegistry.register(<id>, factory)`.
 *
 * This oracle deliberately **re-implements** the formula from pure text inputs rather than calling either
 * half, because delegating would make every assertion in this module vacuous. `:interpreter-compiler-pre`
 * keeps its own mirror (that module takes no dependency on this one); the two are pinned against each other
 * by the literal [GOLDEN_SPAN_KEY] / [GOLDEN_FP_STRING] / [GOLDEN_FP_ID] values, asserted verbatim in both
 * modules.
 *
 * ## Why the key carries no source position
 * An absolute `startOffset` in the key would shift with any edit earlier in the same file and re-key every
 * capturing lambda below it, so those composables' streams would be refused at install even though their
 * lambdas were untouched. Identity is a window of source text that names exactly one place in the file: an
 * untouched lambda keeps its id through any unrelated edit, while an edit to the lambda itself still moves
 * the id (the interpreter must never run edited code).
 *
 * Uniqueness is what makes a position-free key sound. A rank among identical spans would not be stable
 * across builds: a plain declaration reorder would swap two byte-identical lambdas' ids while both stay
 * registered, a silent cross-wire strictly worse than a refusal.
 */
internal object MakeLambdaFingerprintOracle {

  /** True iff [spanText] occurs exactly once in [srcText]. Mirrors both halves' `spanTextIsUniqueInFile`. */
  fun spanTextIsUniqueInFile(srcText: String, spanText: String): Boolean {
    val first = srcText.indexOf(spanText)
    return first >= 0 && srcText.indexOf(spanText, first + 1) < 0
  }

  /**
   * The lambda's `[start, end)` characters widened leftwards by the doubling sequence `0, 1, 2, 4, … , 512`
   * (clamped at the file start) until unique in [srcText], or null when even the widest window is ambiguous.
   * Mirrors both halves' `uniqueSpanText`.
   */
  fun uniqueSpanText(srcText: String, start: Int, end: Int): String? {
    var k = 0
    while (true) {
      val from = start - k
      val candidate = srcText.substring(from, end)
      if (spanTextIsUniqueInFile(srcText, candidate)) return candidate
      if (from == 0 || k >= 512) return null
      k = if (k == 0) 1 else k * 2
      if (start - k < 0) k = start
    }
  }

  /** The span key `"<filePath>|<uniqueSpanText>"`, both halves' `lambdaSourceSpanText`. */
  fun spanKey(path: String, uniqueSpanText: String): String = "$path|$uniqueSpanText"

  /** The full un-hashed fingerprint string, both halves' `hotswanLambdaFingerprint`. */
  fun fpString(path: String, uniqueSpanText: String, captureSig: String): String =
    "HotSwanLambda|${spanKey(path, uniqueSpanText)}|$captureSig"

  /** The op-19 factory id for a lambda at `[start, end)`, or null when no unique window exists. */
  fun fingerprintOrNull(path: String, srcText: String, start: Int, end: Int, captureSig: String): Int? =
    uniqueSpanText(srcText, start, end)?.let { fpString(path, it, captureSig).hashCode() }

  /** [fingerprintOrNull], failing loudly when there is no id; inventing one is how an assertion goes vacuous. */
  fun fingerprint(path: String, srcText: String, start: Int, end: Int, captureSig: String): Int =
    fingerprintOrNull(path, srcText, start, end, captureSig)
      ?: error("no unique span window for [$start,$end) — production bails, so there is no id to compare")

  /**
   * [fingerprint] for a span given by its text. Its first occurrence in [srcText] is used, so a caller passing
   * a duplicated text is naming the first of them deliberately.
   */
  fun fingerprintOfSpan(path: String, srcText: String, spanText: String, captureSig: String): Int {
    val at = srcText.indexOf(spanText)
    require(at >= 0) { "span `$spanText` not found in the source" }
    return fingerprint(path, srcText, at, at + spanText.length, captureSig)
  }

  /**
   * The span text of the single lambda literal that follows [afterMarker] inside [hostFn]'s declaration, and
   * its start offset, taken from [srcText]'s actual characters. Brace-matched: a naive `indexOf('}')` yields a
   * wrong span for any fixture with nested braces, which silently makes a negative assertion pass vacuously.
   */
  fun spanOf(srcText: String, hostFn: String, afterMarker: String): Pair<Int, String> {
    // Anchor on the declaration `fun <name>(` when there is one: the name + `(` alone is a substring of any
    // longer host name (`CapHost(` matches inside `TwoCapHost(`) and of any earlier call site. Fall back to the
    // bare name for a generic host, which is declared `fun <T> Name(...)` and so has no `fun Name(`.
    val hostAt = srcText.indexOf("fun $hostFn(").takeIf { it >= 0 } ?: srcText.indexOf("$hostFn(")
    require(hostAt >= 0) { "host $hostFn not found" }
    val markerAt = srcText.indexOf(afterMarker, hostAt)
    require(markerAt >= 0) { "marker $afterMarker not found after $hostFn" }
    val braceStart = srcText.indexOf('{', markerAt)
    require(braceStart >= 0) { "no opening brace after marker in $hostFn" }
    var depth = 0
    var braceEnd = -1
    for (i in braceStart until srcText.length) {
      when (srcText[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) {
          braceEnd = i
          break
        }
      }
    }
    require(braceEnd >= 0) { "no matching closing brace in $hostFn" }
    return braceStart to srcText.substring(braceStart, braceEnd + 1)
  }

  /** [fingerprint] of the lambda [spanOf] locates. */
  fun fingerprintOf(
    path: String,
    srcText: String,
    hostFn: String,
    afterMarker: String,
    captureSig: String = "",
  ): Int = spanOf(srcText, hostFn, afterMarker).let { (at, t) ->
    fingerprint(path, srcText, at, at + t.length, captureSig)
  }

  /**
   * Cross-module pin. `:interpreter-compiler-pre`'s mirror asserts these very values, so the two independent
   * re-derivations cannot drift apart silently. [GOLDEN_SRC] deliberately carries both a unique span (`{v}`)
   * and a duplicated one (`{u}`, twice), so the left-extension itself is pinned: `{v}` keys as itself, while
   * the second `{u}` must widen to `C{u}` to become unique.
   */
  const val GOLDEN_PATH: String = "/x/Y.kt"
  const val GOLDEN_SRC: String = "A{u}B{v}C{u}"
  const val GOLDEN_SPAN_TEXT: String = "{v}"
  const val GOLDEN_SPAN_START: Int = 5
  const val GOLDEN_DUP_SPAN_START: Int = 9
  const val GOLDEN_DUP_WIDENED: String = "C{u}"
  const val GOLDEN_CAPTURE_SIG: String = "n:kotlin.Int"
  const val GOLDEN_SPAN_KEY: String = "/x/Y.kt|{v}"
  const val GOLDEN_FP_STRING: String = "HotSwanLambda|/x/Y.kt|{v}|n:kotlin.Int"
  const val GOLDEN_FP_ID: Int = -468794825
}
