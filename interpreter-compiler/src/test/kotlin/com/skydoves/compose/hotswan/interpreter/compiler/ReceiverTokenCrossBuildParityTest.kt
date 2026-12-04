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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The funKey's receiver markers are one literal in three builds.
 *
 * The funKey formula is re-derived, never shared: `FunKey` here, `OpStreamProducer` in
 * `:interpreter-compiler-pre` (a separate compiler-plugin classpath), and `HotSwanRegistry` in
 * `hotswan-ios` (a separate Gradle build entirely, consumed through mavenLocal). Nothing at compile time
 * links the three, and a change to one of them alone gives a false "covered": the build reports the
 * composable as reloadable, the device rejects the install because the id resolves to nothing, and the
 * user's edit stays stale under a green build.
 *
 * Types cannot enforce that across a build boundary, so text does, as `RealComposeValueDeltaBaselineTest`
 * does to pin the `consultValue` arity band against the shipped runtime source. Two invariants:
 *
 *  1. the markers agree, byte for byte, in all three files;
 *  2. `^` stays reserved. The disjointness argument for the widened key is that no other id formula in this
 *     system can produce a token starting with `^`: not the op-13 registered-function id, not the op-14
 *     curated value-EXIT id `"<fq>(<receiverFq>)"` (whose collision with a naive widening is the reason this
 *     encoding exists), not the omitted-slot `@<indices>` suffix, not the `#`-marked masking ids. So every
 *     `^`-bearing string literal in the two producers of ids must be one of the markers. A future formula
 *     that helps itself to `^` fails here rather than on a device.
 */
class ReceiverTokenCrossBuildParityTest {

  private val extensionMarker = "^ext:"
  private val contextMarker = "^ctx:"

  @Test fun `all three builds spell the receiver markers identically`() {
    val funKey = repoFile(FUN_KEY_PATH)
    val producer = repoFile(PRODUCER_PATH)
    val runtime = repoFile(RUNTIME_PATH)

    assertEquals(
      "`:interpreter-compiler` must define the EXTENSION marker as `$extensionMarker`",
      extensionMarker,
      constantIn(funKey, "RECEIVER_TOKEN_EXTENSION"),
    )
    assertEquals(
      "`:interpreter-compiler` must define the CONTEXT marker as `$contextMarker`",
      contextMarker,
      constantIn(funKey, "RECEIVER_TOKEN_CONTEXT"),
    )
    assertEquals(
      "`:interpreter-compiler-pre` re-derives the formula and must spell the EXTENSION marker the same, " +
        "or a stream is produced under a key no adapter ever registered",
      extensionMarker,
      constantIn(producer, "RECEIVER_TOKEN_EXTENSION"),
    )
    assertEquals(
      "…and the CONTEXT marker the same",
      contextMarker,
      constantIn(producer, "RECEIVER_TOKEN_CONTEXT"),
    )
    assertEquals(
      "the Kotlin/Native runtime is a SEPARATE Gradle build consumed through mavenLocal — nothing but this " +
        "assertion holds its EXTENSION marker to the compiler's",
      extensionMarker,
      constantIn(runtime, "HOTSWAN_EXTENSION_RECEIVER_MARKER"),
    )
    assertEquals(
      "…and its CONTEXT marker",
      contextMarker,
      constantIn(runtime, "HOTSWAN_CONTEXT_PARAMETER_MARKER"),
    )
  }

  /**
   * The runtime's join is still `"<fqName>(<tokens joined by ','>)"`, which is what makes a marked token
   * compose into the same string the two compiler halves build. If the join ever changes shape, the marker
   * agreement above stops meaning the keys agree.
   */
  @Test fun `the runtime still joins the signature the way both compiler halves build it`() {
    val runtime = repoFile(RUNTIME_PATH)
    assertTrue(
      "the shipped `hotswanFunKey` must still be the comma join over `(`…`)`; it was:\n" +
        runtime.lines().filter { "hotswanFunKey" in it }.joinToString("\n"),
      """"${'$'}fqName(${'$'}{paramTypeFqNames.joinToString(",")})".hashCode()""" in runtime,
    )
    assertTrue(
      "…and the receiver tokens must be built from the marker constants rather than re-spelled inline, " +
        "so there is exactly one place per build to keep in step",
      "\"\$HOTSWAN_EXTENSION_RECEIVER_MARKER\$typeFqName\"" in runtime &&
        "\"\$HOTSWAN_CONTEXT_PARAMETER_MARKER\$typeFqName\"" in runtime,
    )
  }

  /**
   * `^` is reserved to the receiver markers. Comments may discuss it (and `2^17` appears in the producer's
   * omitted-default arithmetic), so only string literals are inspected: those are what become ids.
   */
  @Test fun `no other id formula helps itself to the reserved marker character`() {
    for (path in listOf(FUN_KEY_PATH, PRODUCER_PATH, THUNK_INJECTOR_PATH, RUNTIME_PATH)) {
      val offending = stringLiteralsIn(repoFile(path))
        .filter { "^" in it }
        .filterNot { it == extensionMarker || it == contextMarker }
      assertEquals(
        "a string literal carrying `^` outside the two receiver markers breaks the disjointness the " +
          "widened funKey rests on — every other id formula in this system must stay unable to produce a " +
          "token that starts with it. In $path: $offending",
        emptyList<String>(),
        offending,
      )
    }
  }

  // ── Helpers ───────────────────────────────────────────────────────────────────────────────────────────

  /** The value of `const val <name>: String = "…"` in [text]. */
  private fun constantIn(text: String, name: String): String {
    val m = Regex("""val\s+$name\s*:\s*String\s*=\s*"([^"]*)"""").find(text)
      ?: throw AssertionError("no `val $name: String = \"…\"` found — it was renamed or removed")
    return m.groupValues[1]
  }

  /**
   * Every double-quoted single-line string literal in [text], with comments removed first: KDoc that
   * spells an example key (`"com.example.Foo(^ext:…)"`) is documentation, not an id formula.
   *
   * Deliberately crude: a Kotlin lexer here would be a second implementation to keep correct. It
   * over-approximates what counts as a literal, which is the safe direction for a "this character must not
   * appear" check, and under-approximates only by dropping comment text, which is the point.
   */
  private fun stringLiteralsIn(text: String): List<String> =
    Regex(""""((?:[^"\\\n]|\\.)*)"""").findAll(stripComments(text)).map { it.groupValues[1] }.toList()

  /**
   * [text] with block-comment spans and `//` line comments removed. A `//` is only treated as a comment when
   * the quotes before it on that line are balanced, so a `"https://…"` literal survives intact.
   */
  private fun stripComments(text: String): String {
    val withoutBlocks = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL).replace(text, "")
    return withoutBlocks.lines().joinToString("\n") { line ->
      var quotes = 0
      var i = 0
      while (i < line.length) {
        val c = line[i]
        when {
          c == '\\' -> i++
          c == '"' -> quotes++
          c == '/' && i + 1 < line.length && line[i + 1] == '/' && quotes % 2 == 0 ->
            return@joinToString line.substring(0, i)
        }
        i++
      }
      line
    }
  }

  /** A repo-relative source file, located by walking up from the test's working directory. */
  private fun repoFile(relativePath: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(dir, relativePath)
      if (candidate.isFile) return candidate.readText()
      dir = dir.parentFile
    }
    throw AssertionError("could not locate $relativePath from ${System.getProperty("user.dir")}")
  }

  private companion object {
    const val FUN_KEY_PATH =
      "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/FunKey.kt"
    const val THUNK_INJECTOR_PATH =
      "interpreter-compiler/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "ComposableThunkInjector.kt"
    const val PRODUCER_PATH =
      "interpreter-compiler-pre/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/" +
        "OpStreamProducer.kt"
    const val RUNTIME_PATH =
      "hotswan-ios/interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/hotswan/reload/" +
        "HotSwanRegistry.kt"
  }
}
