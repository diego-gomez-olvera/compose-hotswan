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
 * Test support for the literal-diff suites.
 *
 * `LiteralDiffAnalyzer` models the compiler's composable/`remember`/annotation scopes
 * ([LiteralPatchRules]), so a bare one-line fixture no longer describes a patchable site: the compiler
 * emits no `Interpreter.literalXxx` wrapper outside a `@Composable` body. [wrap] puts a snippet where a
 * real UI literal lives, and closes whatever the snippet leaves open: [LiteralPatchRules.scan] fails
 * closed on an unbalanced file, which is right for a real save but would make a fragment untestable.
 */
internal object ComposableFixtures {

  /** Wrap [body] in a `@Composable fun`, balancing any brackets the snippet leaves open. */
  fun wrap(body: String): String = buildString {
    append("@Composable\n")
    append("fun Screen() {\n")
    append(body)
    append('\n')
    repeat(unclosed(body)) { append("}\n") }
    append("}\n")
  }

  /**
   * How many `{` [body] leaves open, ignoring anything inside a string literal or a `//` comment. Only
   * braces are counted: a fixture that left a `(` open would fail the scan loudly, which is what we want.
   * Deliberately simple: it only has to serve these fixtures, not parse Kotlin.
   */
  private fun unclosed(body: String): Int {
    var depth = 0
    var i = 0
    while (i < body.length) {
      when {
        body[i] == '/' && i + 1 < body.length && body[i + 1] == '/' ->
          while (i < body.length && body[i] != '\n') i++
        body[i] == '"' -> {
          i++
          while (i < body.length && body[i] != '"') {
            if (body[i] == '\\') i++
            i++
          }
          i++
        }
        body[i] == '{' -> { depth++; i++ }
        body[i] == '}' -> { depth--; i++ }
        else -> i++
      }
    }
    return maxOf(depth, 0)
  }
}
