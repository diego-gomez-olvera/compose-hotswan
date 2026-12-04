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
package com.skydoves.compose.hotswan.analyzer

/**
 * IDE-side mirror of the compiler's literal-wrap admission.
 *
 * `LiteralWrapTransformer` in `:interpreter-compiler` is the source of truth: it decides on the lowered IR
 * which constants become `Interpreter.literalXxx(key, default)` lookup sites, and only those keys can be
 * patched. This object restates the rules over text so [LiteralDiffAnalyzer] never offers a key that does
 * not exist. `LiteralPatchContractTest` and `RealComposeLiteralWrapParityTest` keep the two in sync.
 *
 * The device counts a patch as applied when its value parses, not when its key names a wrapper, so a
 * phantom key passes the success gate, skips the Gradle fallback and leaves a stale screen. Rejecting a
 * wrapped constant only costs a full reload. Every rule therefore errs toward rejection, and [scan] fails
 * closed on a file it cannot balance.
 *
 * | Rule | Compiler site | Restated here as |
 * |---|---|---|
 * | only inside a `@Composable` body (sticky through nested lambdas / local funs) | `visitConst`'s `insideComposable`, seeded by `isComposableContext` | [scan] ⇒ [PatchableOffsets.isPatchable] |
 * | never inside `remember`/`cache`/…, whose cached slot would never re-init | `visitCall`'s `insideRememberInit` depth counter (IR scope, so a multi-line `remember { }` is covered) | [scan]'s brace/paren-scoped remember tracking |
 * | never inside annotation arguments, which must stay compile-time constants | `visitConstructorCall`'s `insideAnnotation` | [scan]'s annotation-argument tracking |
 * | never inside an effect's block (`LaunchedEffect`/`DisposableEffect`), which runs once per launch | `visitEffectCall` | [scan] treats the whole call as a `remember` scope ([EFFECT_NAMES]) |
 * | `Int`/`Long` `0` and `1` are skipped (control-flow flags, not UI) | `visitConst`'s `when (value)` | [isTrivialConstant] |
 * | `Boolean` and `Char` are never wrapped | same `when (value)` | [isWrappableType] |
 * | only `String`/`Int`/`Long`/`Float`/`Double` have a getter | `visitConst`'s getter `when` | [isWrappableType] |
 *
 * `Interpreter.literalBoolean` exists in the runtime, so a boolean patch parses on the device even though
 * the compiler never emits a boolean key: exactly the silent-stale case above.
 */
internal object LiteralPatchRules {

  /**
   * Compose runtime calls whose literal arguments must not become patchable; mirrors
   * `LiteralWrapTransformer.REMEMBER_LIKE_NAMES`.
   *
   * The compiler also requires the callee's package to be `androidx.compose.runtime*`. Text cannot resolve
   * a package, so this matches on the name alone; over-matching a user `cache(…)` or `key(…)` costs a full
   * reload, the safe direction.
   */
  val REMEMBER_LIKE_NAMES: Set<String> = setOf(
    "remember",
    "cache",
    "rememberSaveable",
    "rememberCoroutineScope",
    "rememberUpdatedState",
    "rememberInfiniteTransition",
    "produceState",
    "derivedStateOf",
    "mutableStateOf",
    "mutableStateListOf",
    "mutableStateMapOf",
    "key",
    "movableContentOf",
  )

  /**
   * Compose effects whose block literals the compiler leaves unwrapped, since the block runs once per launch
   * and a patched literal would never be read again; mirrors `LiteralWrapTransformer.EFFECT_NAMES`. The
   * compiler still wraps the effect's keys, but text cannot tell a key from a block passed inside the
   * parentheses, so [scan] treats the whole call as a `remember` scope. Refusing a wrapped key costs a full
   * reload, the safe direction, and only where no key manifest decides.
   */
  val EFFECT_NAMES: Set<String> = setOf("LaunchedEffect", "DisposableEffect")

  /** The literal types the compiler has a `Interpreter.literalXxx` getter for. */
  val WRAPPABLE_TYPES: Set<String> = setOf("string", "int", "long", "float", "double")

  /** True iff a constant of this analyzer type could have been wrapped at all (excludes boolean/char). */
  fun isWrappableType(type: String): Boolean = type in WRAPPABLE_TYPES

  /**
   * True iff a constant with this analyzer [type] and compiled [rawValue] is one the compiler leaves
   * unwrapped as a likely control-flow flag: `Int` `0`/`1`, `Long` `0L`/`1L`.
   *
   * Apply it to the compiled (pre-edit) token, since that is what the compiler saw: `0.dp` → `8.dp` is
   * rejected (no wrapper exists at `0`), while `8.dp` → `0.dp` is accepted.
   */
  fun isTrivialConstant(type: String, rawValue: String): Boolean = when (type) {
    "int", "long" -> parseIntegral(rawValue)?.let { it == 0L || it == 1L } ?: false
    else -> false
  }

  /** Decimal / hex (`0x…`) / binary (`0b…`) integral parse, tolerating a `L` suffix and a leading `-`. */
  private fun parseIntegral(raw: String): Long? {
    var s = raw.trim().removeSuffix("L").removeSuffix("l")
    if (s.isEmpty()) return null
    val negative = s.startsWith("-")
    if (negative) s = s.substring(1)
    val v = when {
      s.startsWith("0x") || s.startsWith("0X") -> s.substring(2).toLongOrNull(16)
      s.startsWith("0b") || s.startsWith("0B") -> s.substring(2).toLongOrNull(2)
      else -> s.toLongOrNull()
    } ?: return null
    return if (negative) -v else v
  }

  /**
   * Per-character verdicts produced by [scan]: could `LiteralWrapTransformer` have emitted a wrapper for a
   * constant starting here.
   *
   * Per character rather than per line because `@Composable fun Screen() = Text("Hi")` and
   * `@Composable fun Screen(label: String = "Hi")` put a non-composable header and a composable body on
   * one line. The analyzer already knows the exact offset it will send as a key, so that is what it asks.
   */
  internal class PatchableOffsets(private val patchable: BooleanArray) {
    /** True iff a wrapped constant could start at [charOffset] (an offset into the scanned content). */
    fun isPatchable(charOffset: Int): Boolean = charOffset in patchable.indices && patchable[charOffset]
  }

  private const val SCOPE_PLAIN = 0
  private const val SCOPE_COMPOSABLE = 1
  private const val SCOPE_REMEMBER = 2
  private const val SCOPE_ANNOTATION = 3

  /**
   * Characters that may follow a `@Composable fun` header across a line break while the declaration is
   * unfinished: its body (`{`), expression body (`=`), return type (`:`), a continued parameter list, or a
   * generic bound. Anything else means the declaration ended without a body (an
   * `interface`/`abstract`/`expect` composable), and the pending state must not survive it.
   */
  private val SIGNATURE_CONTINUATIONS: Set<Char> = setOf('{', '=', ':', '(', ')', ',', '<', '>', '?', '.')

  /**
   * Tokens allowed between `@Composable` and the `fun` it annotates. Any other identifier resets the
   * pending annotation; otherwise a `@Composable` on a lambda type (`val x: @Composable () -> Unit`) would
   * leak onto the next unrelated `fun` and mark a plain function's body patchable (a silent stale).
   */
  private val DECLARATION_MODIFIERS: Set<String> = setOf(
    "public", "private", "internal", "protected", "inline", "noinline", "crossinline", "suspend",
    "override", "open", "final", "abstract", "expect", "actual", "operator", "infix", "tailrec",
    "external", "const", "lateinit", "vararg", "reified", "context",
  )

  /**
   * Marks every character offset of [content] where a wrapped constant could start, walking the file once
   * and tracking the three scopes `LiteralWrapTransformer` tracks on the IR: `insideComposable`,
   * `insideRememberInit` and `insideAnnotation`.
   *
   * @return null when the file cannot be scanned coherently (unbalanced braces at EOF, an unterminated
   *   string). The caller must then treat the file as un-patchable.
   */
  @Suppress("detekt.CyclomaticComplexMethod", "detekt.NestedBlockDepth", "detekt.LongMethod")
  fun scan(content: String): PatchableOffsets? {
    val patchable = BooleanArray(content.length)

    // Open scopes, innermost last. Each entry is the SCOPE_* kind the matching closer will pop.
    val scopes = ArrayDeque<Int>()
    var composableOpen = 0
    var rememberOpen = 0
    var annotationOpen = 0

    // Declaration-level pending state.
    var sawComposableAnnotation = false
    // Scope depth at which the pending composable `fun` was seen, or -1. Pinning the depth stops a lambda
    // default value in the parameter list (`fun Foo(onClick: () -> Unit = {})`) from consuming the pending
    // body and leaving the real body unmarked.
    var composableFunDepth = -1
    var pendingRemember = false
    var pendingAnnotationArgs = false
    // An expression-bodied composable (`@Composable fun F() = Text("x")`) has no brace to hang a scope on;
    // it stays open until the first newline that is not inside a paren/brace opened after the `=`.
    var exprBodyDepth = -1

    var i = 0
    val n = content.length

    /** True iff a wrapper could exist at the position(s) about to be consumed, given the CURRENT state. */
    fun ok(): Boolean =
      (composableOpen > 0 || exprBodyDepth >= 0) && rememberOpen == 0 && annotationOpen == 0

    /** Stamps the current verdict across `[from, to)`, string interiors included: a string literal's key
     *  offset points at its opening quote and its fragments at offsets inside it. */
    fun fill(from: Int, to: Int) {
      val v = ok()
      for (k in from until minOf(to, n)) patchable[k] = v
    }

    /** The next character that is not a space/tab/newline at or after [from], or `'\u0000'` at EOF. */
    fun peekNonBlank(from: Int): Char {
      var k = from
      while (k < n && (content[k] == ' ' || content[k] == '\t' || content[k] == '\n' || content[k] == '\r')) k++
      return if (k < n) content[k] else '\u0000'
    }

    while (i < n) {
      val c = content[i]
      when {
        // A declaration separator ends the pending signature outright (`@Composable fun A(); val t = "x"`).
        c == ';' -> {
          fill(i, i + 1)
          composableFunDepth = -1
          sawComposableAnnotation = false
          i++
          continue
        }
        c == '\n' -> {
          if (exprBodyDepth >= 0 && scopes.size == exprBodyDepth) exprBodyDepth = -1
          // A pending composable `fun` that never got a body (`interface`/`abstract`/`expect`) must not
          // donate its depth to the next declaration at the same level, which would mark a plain function's
          // body composable. Only tokens that continue a signature keep it alive.
          if (composableFunDepth == scopes.size && peekNonBlank(i + 1) !in SIGNATURE_CONTINUATIONS) {
            composableFunDepth = -1
          }
          i++
          continue
        }


        c.isWhitespace() -> { fill(i, i + 1); i++; continue }

        // ── comments ──────────────────────────────────────────────────────────────────────────
        c == '/' && i + 1 < n && content[i + 1] == '/' -> {
          while (i < n && content[i] != '\n') i++
          continue
        }
        c == '/' && i + 1 < n && content[i + 1] == '*' -> {
          // Kotlin block comments nest. Stopping at the first close marker would scan the outer comment's
          // tail as code, so a commented-out `@Composable fun` could mark commented text patchable.
          var depth = 0
          while (i + 1 < n) {
            if (content[i] == '/' && content[i + 1] == '*') { depth++; i += 2; continue }
            if (content[i] == '*' && content[i + 1] == '/') { depth--; i += 2; if (depth == 0) break; continue }
            i++
          }
          if (depth != 0) return null // unterminated block comment
          continue
        }

        // ── strings (raw + regular, template-aware) ───────────────────────────────────────────
        c == '"' -> {
          val end = skipString(content, i) ?: return null
          fill(i, end)
          i = end
          continue
        }
        c == '\'' -> {
          var j = i + 1
          while (j < n && content[j] != '\'') {
            if (content[j] == '\\') j++
            if (j < n && content[j] == '\n') return null
            j++
          }
          if (j >= n) return null
          fill(i, j + 1)
          i = j + 1
          continue
        }
        // A backtick-quoted declaration name may contain `{`, `(` and spaces; scanning its interior as
        // code would corrupt the depth and fail the whole file closed.
        c == '`' -> {
          var j = i + 1
          while (j < n && content[j] != '`' && content[j] != '\n') j++
          if (j >= n || content[j] == '\n') return null
          fill(i, j + 1)
          sawComposableAnnotation = false // a declaration name ends the annotation's reach like an identifier
          i = j + 1
          continue
        }

        // ── scope openers / closers ───────────────────────────────────────────────────────────
        c == '{' -> {
          fill(i, i + 1)
          val kind = when {
            pendingRemember -> SCOPE_REMEMBER
            composableFunDepth == scopes.size -> SCOPE_COMPOSABLE
            else -> SCOPE_PLAIN
          }
          pendingRemember = false
          // Any brace ends the annotation's reach, including `@Composable { }` (a bare composable-lambda
          // literal), which would otherwise carry the flag onto the next unrelated `fun`.
          sawComposableAnnotation = false
          if (kind == SCOPE_COMPOSABLE) {
            composableFunDepth = -1
            composableOpen++
          }
          if (kind == SCOPE_REMEMBER) rememberOpen++
          scopes.addLast(kind)
          i++
          continue
        }
        c == '(' -> {
          fill(i, i + 1)
          val kind = when {
            pendingRemember -> SCOPE_REMEMBER
            pendingAnnotationArgs -> SCOPE_ANNOTATION
            else -> SCOPE_PLAIN
          }
          pendingRemember = false
          pendingAnnotationArgs = false
          if (kind != SCOPE_ANNOTATION) sawComposableAnnotation = false
          if (kind == SCOPE_REMEMBER) rememberOpen++
          if (kind == SCOPE_ANNOTATION) annotationOpen++
          scopes.addLast(kind)
          i++
          continue
        }
        c == '}' || c == ')' -> {
          fill(i, i + 1)
          val kind = scopes.removeLastOrNull() ?: return null // unbalanced
          when (kind) {
            SCOPE_COMPOSABLE -> composableOpen--
            SCOPE_REMEMBER -> rememberOpen--
            SCOPE_ANNOTATION -> annotationOpen--
          }
          // `remember(keys) { … }`: the argument list closes here but the trailing lambda belongs to the
          // same call, so re-arm for it. The compiler wraps nothing inside `remember(k) { … }`,
          // `rememberSaveable(k) { … }` or `key(id) { … }`, so any key offered from there is a phantom.
          if (kind == SCOPE_REMEMBER && c == ')' && peekNonBlank(i + 1) == '{') pendingRemember = true
          if (exprBodyDepth > scopes.size) exprBodyDepth = -1
          if (composableFunDepth > scopes.size) composableFunDepth = -1
          i++
          continue
        }

        // ── expression body of a composable: `@Composable fun F() = <expr>` ────────────────────
        c == '=' && composableFunDepth == scopes.size && (i + 1 >= n || content[i + 1] != '=') -> {
          fill(i, i + 1)
          composableFunDepth = -1
          sawComposableAnnotation = false
          exprBodyDepth = scopes.size
          i++
          continue
        }

        // ── identifiers / annotations ─────────────────────────────────────────────────────────
        c == '@' -> {
          fill(i, i + 1)
          var j = i + 1
          while (j < n && (content[j].isLetterOrDigit() || content[j] == '_' || content[j] == '.')) j++
          val name = content.substring(i + 1, j)
          if (name.substringAfterLast('.') == "Composable") sawComposableAnnotation = true
          // `@Foo(` opens an annotation-argument scope; a bare `@Foo` does not.
          var k = j
          while (k < n && content[k] == ' ') k++
          if (k < n && content[k] == '(') pendingAnnotationArgs = true
          i = j
          continue
        }
        c.isLetter() || c == '_' -> {
          var j = i
          while (j < n && (content[j].isLetterOrDigit() || content[j] == '_')) j++
          fill(i, j)
          val word = content.substring(i, j)
          // Where the outer walk resumes. Only the remember-like branch moves it, to step over an explicit
          // type-argument list.
          var resumeAt = j
          when {
            word == "fun" -> {
              // Always assign: a plain `fun` at the same depth must clear a pending composable header that
              // never got a body, not inherit it (`interface { @Composable fun A(); fun b() {…} }`).
              composableFunDepth = if (sawComposableAnnotation) scopes.size else -1
              sawComposableAnnotation = false
            }
            word in REMEMBER_LIKE_NAMES || word in EFFECT_NAMES -> {
              sawComposableAnnotation = false
              var k = j
              while (k < n && (content[k] == ' ' || content[k] == '\t')) k++
              // An explicit type argument may sit between the callee name and its argument list
              // (`remember<String> { … }`, `produceState<Data>(initial) { … }`). The compiler gates on the
              // resolved callee, so the call must still open a remember scope here.
              //
              // The walk must also resume past the list, not just peek across it: a function type argument
              // has its own parens (`remember<() -> Unit> { … }`), and the `(` branch would consume
              // `pendingRemember` on those, leaving the real trailing lambda unguarded. The skipped span
              // keeps its default `false` verdict; no literal can start inside a type.
              if (k < n && content[k] == '<') {
                val listEnd = typeArgumentEnd(content, k)
                if (listEnd != null) {
                  var m = listEnd
                  while (m < n && (content[m] == ' ' || content[m] == '\t')) m++
                  if (m < n && (content[m] == '(' || content[m] == '{')) {
                    pendingRemember = true
                    resumeAt = listEnd
                  }
                }
              } else if (k < n && (content[k] == '(' || content[k] == '{')) {
                pendingRemember = true
              }
            }
            // Any non-modifier identifier ends the annotation's reach (see DECLARATION_MODIFIERS).
            word !in DECLARATION_MODIFIERS -> sawComposableAnnotation = false
          }
          i = resumeAt
          continue
        }

        else -> { fill(i, i + 1); i++ }
      }
    }

    if (scopes.isNotEmpty()) return null // unbalanced at EOF: fail closed
    return PatchableOffsets(patchable)
  }

  /**
   * The index just past the `>` closing the type-argument list that starts at [start]
   * (`content[start] == '<'`), or null when the `<` is not a type-argument list at all.
   *
   * Only characters a type argument can contain are accepted (identifiers, `.`, `,`, `?`, `*`, `@`,
   * function-type parens, whitespace), and `->` is consumed as one token so a function type does not close
   * the list on its arrow. Anything else means an ordinary `<` (a comparison on a variable named `key`,
   * say); returning null leaves the caller unarmed, so this helper only adds remember scopes for real
   * generic calls and never invents one from a comparison.
   */
  private fun typeArgumentEnd(content: String, start: Int): Int? {
    var depth = 0
    var i = start
    val n = content.length
    while (i < n) {
      val c = content[i]
      when {
        c == '-' && i + 1 < n && content[i + 1] == '>' -> i += 2
        c == '<' -> { depth++; i++ }
        c == '>' -> {
          depth--
          i++
          if (depth == 0) return i
        }
        c.isLetterOrDigit() || c == '_' || c == '.' || c == ',' || c == '?' || c == '*' ||
          c == '@' || c == '(' || c == ')' || c.isWhitespace() -> i++
        else -> return null
      }
    }
    return null
  }

  /**
   * The file's code lines with every comment removed, trimmed and without blanks, or `null` when the text
   * cannot be scanned.
   *
   * Answers whether a save changed anything the compiler would notice, so a comment, blank-line or
   * whitespace edit does not pay a full reload.
   *
   * String interiors are kept verbatim: a string's content is compiler-visible, and blanking it would make
   * every literal edit (`Text("A")` → `Text("B")`) compare equal.
   *
   * This walks the real lexer ([skipString]) rather than a line regex like the analyzer's `codeLines`:
   * calling a line inside a raw string a comment would declare a real edit null, and a save that silently
   * never lands looks like success. Nested block comments are handled.
   *
   * Returns `null` on any unterminated string or block comment (the ordinary state of a file
   * mid-keystroke): an unreadable file is not a file with no changes.
   */
  internal fun codeOnlyLinesOrNull(content: String): List<String>? {
    val out = StringBuilder(content.length)
    var i = 0
    val n = content.length
    while (i < n) {
      val c = content[i]
      when {
        c == '"' -> {
          val end = skipString(content, i) ?: return null
          out.append(content, i, end)
          i = end
        }
        c == '\'' -> {
          var q = i + 1
          while (q < n && content[q] != '\'') { if (content[q] == '\\') q++; q++ }
          if (q >= n) return null
          out.append(content, i, q + 1)
          i = q + 1
        }
        c == '/' && i + 1 < n && content[i + 1] == '/' -> {
          while (i < n && content[i] != '\n') i++
        }
        c == '/' && i + 1 < n && content[i + 1] == '*' -> {
          var depth = 1
          var j = i + 2
          while (j < n && depth > 0) {
            when {
              content.startsWith("/*", j) -> { depth++; j += 2 }
              content.startsWith("*/", j) -> { depth--; j += 2 }
              else -> { if (content[j] == '\n') out.append('\n'); j++ }
            }
          }
          if (depth != 0) return null
          i = j
        }
        else -> { out.append(c); i++ }
      }
    }
    return out.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
  }

  /**
   * Skips the string literal starting at [start] (`content[start] == '"'`), handling raw strings and
   * `${'$'}{…}` template expressions (whose interior may itself contain quotes and braces). Returns the
   * index just past the closing quote, or null if unterminated.
   */
  private fun skipString(content: String, start: Int): Int? {
    val n = content.length
    val raw = content.startsWith("\"\"\"", start)
    var i = start + if (raw) 3 else 1
    while (i < n) {
      val c = content[i]
      when {
        c == '\n' -> { if (!raw) return null; i++ }
        !raw && c == '\\' -> i += 2
        c == '$' && i + 1 < n && content[i + 1] == '{' -> {
          // Template expression: balance braces, recursing through any nested string.
          var depth = 0
          i++
          while (i < n) {
            val d = content[i]
            when {
              d == '\n' -> i++
              d == '{' -> { depth++; i++ }
              d == '}' -> { depth--; i++; if (depth == 0) break }
              d == '"' -> i = skipString(content, i) ?: return null
              d == '\'' -> {
                // Not `i += 2`: `'$'` (the standard escape idiom) is 3 chars; assuming 2 lands on the
                // closing quote and over-consumes the `}` that ends the template.
                var q = i + 1
                while (q < n && content[q] != '\'') { if (content[q] == '\\') q++; q++ }
                if (q >= n) return null
                i = q + 1
              }
              else -> i++
            }
          }
          if (depth != 0) return null
        }
        raw && content.startsWith("\"\"\"", i) -> return i + 3
        !raw && c == '"' -> return i + 1
        else -> i++
      }
    }
    return null
  }
}
