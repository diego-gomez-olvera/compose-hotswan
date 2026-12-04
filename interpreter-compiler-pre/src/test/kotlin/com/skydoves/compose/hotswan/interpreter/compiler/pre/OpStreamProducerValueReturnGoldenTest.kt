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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Producer half of the value-returning block ABI (op-45); the runtime half is `ValueReturnInterpreterTest`.
 * The subjects are value-returning `@Composable` helpers (AnnotatedString/PaddingValues builders), which
 * otherwise bail as NON_UNIT_SUBJECT. What these pin:
 *
 *  1. a value subject with a convertible tail (`return if (flag) "on" else "off"`) converts, its stream
 *     ending in op-45, the top-level-only contract the runtime validates and an invariant the producer
 *     enforces (`returnsItsValue`): a value stream missing op-45 would install, return null and crash the
 *     caller's `return r[0] as T` while the manifest still calls the body covered;
 *  2. an expression body (`fun f() = 7`) converts the same way;
 *  3. a value subject whose tail does not convert bails whole (no partial stream), reporting the tail's own
 *     cause rather than NON_UNIT_SUBJECT.
 */
class OpStreamProducerValueReturnGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_RETURN = 45

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    class Opaque
    fun make(): Opaque = Opaque()

    // (1) a value subject with a value-if tail.
    @Composable fun ValueHelper(flag: Boolean): String { return if (flag) "on" else "off" }

    // (2) an expression body.
    @Composable fun ExprBody(): Int = 7

    // (3) a tail outside the value grammar (an unstable factory) — must bail whole.
    @Composable fun OpaqueTail(): Opaque { return make() }

    // (5) a PRIVATE enum's when-subject (the real-world menu-tile/ornament
    // shape: the enum arrives as a PARAM; each arm's condition is `subject == PrivateEnum.Entry`).
    private enum class Shade { Light, Dark }
    @Composable private fun PrivateEnumWhenHost(shade: Shade) {
      when (shade) {
        Shade.Light -> Label("light")
        Shade.Dark -> Label("dark")
      }
    }

    // (6) The VALUE-POSITION CONDITIONAL trio, from the NON_UNIT_COMPOSABLE bucket: the first two CONVERT
    // and the third does not, and the only difference is the `when` SUBJECT. Pinned because the exclusion
    // sidecar cannot show it — a body whose single top-level statement fails records ONE bail, so a body's
    // `stringResource` arg can hide the conditional gap underneath. The Unit twin of the third converts
    // (the ordinal-compare rewrite), so "value position" is the variable, not the enum.
    enum class Emotion { Negative, Positive }
    @Composable fun ValueIf(e: Emotion): String { return if (e == Emotion.Negative) "neg" else "other" }
    @Composable fun ValueWhenNoSubject(e: Emotion): String {
      return when { e == Emotion.Negative -> "neg"; else -> "other" }
    }
    @Composable fun ValueWhenSubject(e: Emotion): String {
      return when (e) { Emotion.Negative -> "neg"; else -> "other" }
    }

    // (4) the remember factory ops-encodes (op-46), no span-derived fp.
    @Composable fun Label(text: String) { }
    @Composable fun RememberHost() {
      val n = remember { mutableStateOf(7) }
      Label("x")
    }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("value-return"),
      moduleName = "pre-value-return",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // The exclusions sidecar is appended so a covered:false failure names its producer reason (same
    // attachment as the suspend-lambda golden).
    val exclusions = r.opStreamManifest.parentFile.parentFile
      .walkTopDown().firstOrNull { it.name == "op-stream-producer-exclusions.json" }
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + (exclusions?.readText() ?: "(none)")
  }

  @Test
  fun `a value subject with a convertible tail converts and its stream ends in op-45`() {
    val text = manifestText()
    assertTrue(
      "ValueHelper must be covered — the NON_UNIT_SUBJECT coverage; $text",
      Regex("\"key\": \"demo\\.ValueHelper\\(kotlin\\.Boolean\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.ValueHelper(kotlin.Boolean)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for ValueHelper in $text")
    assertTrue(
      "the TOP-LEVEL ops must END in op-45 (the runtime's top-level-only contract); stream: $stream",
      Regex("\"ops\": \\[[^\\]]*, $OP_RETURN\\]").containsMatchIn(stream),
    )
  }

  @Test
  fun `an expression body converts`() {
    val text = manifestText()
    assertTrue(
      "ExprBody must be covered; $text",
      Regex("\"key\": \"demo\\.ExprBody\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  @Test
  fun `a remember factory ops-encodes through op-46 — no span-derived fp in the stream`() {
    val text = manifestText()
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.RememberHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for RememberHost in $text")
    assertTrue(
      "the factory must ride op-46 (ops-encoded, needing no registered vocabulary), NOT the op-19 " +
        "registered fp; stream: $stream",
      Regex("\"ops\": \\[[^\\]]*\\b46, ").containsMatchIn(stream),
    )
    assertTrue(
      "no op-19 may remain in this stream; stream: $stream",
      !Regex("\"ops\": \\[[^\\]]*\\b19, ").containsMatchIn(stream),
    )
  }

  @Test
  fun `a private enum when-subject converts through the ordinal-compare rewrite`() {
    val text = manifestText()
    assertTrue(
      "PrivateEnumWhenHost must be covered — the file-private enum case; $text",
      Regex("\"key\": \"demo\\.PrivateEnumWhenHost\\(demo\\.Shade\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.PrivateEnumWhenHost(demo.Shade)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for PrivateEnumWhenHost in $text")
    assertTrue(
      "the universal kotlin.Enum.ordinal getter id must ride the stream; stream: $stream",
      stream.contains("kotlin.Enum.ordinal".hashCode().toString()),
    )
  }

  /**
   * The value-position conditional trio. A subject-ful `when` in a `return` lowers to K2's
   * `IrBlock(origin = WHEN) { val tmp0_subject = e; when { … } }` wrapped by the `return`, so the value path
   * binds the subject like the statement path does. The stream is checked for what op-45 (top-level only)
   * requires: its top level ends in op-45 and no branch carries one.
   */
  @Test
  fun `a value-position conditional converts, a subject-ful when included, and only its top level returns`() {
    val text = manifestText()
    for (fn in listOf("ValueIf", "ValueWhenNoSubject", "ValueWhenSubject")) {
      assertTrue(
        "$fn must be covered — the op-22 value path; $text",
        Regex("\"key\": \"demo\\.$fn\\(demo\\.Emotion\\)\"[^}]*\"covered\": true").containsMatchIn(text),
      )
    }
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.ValueWhenSubject(demo.Emotion)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for ValueWhenSubject in $text")
    val topOps = Regex("\"ops\": \\[([^\\]]*)\\]").find(stream)?.groupValues?.get(1).orEmpty()
    assertTrue(
      "the subject is bound (STORE_LOCAL) and the top level ends in op-45; stream: $stream",
      topOps.contains(", 15, ") && topOps.trimEnd().endsWith(", $OP_RETURN"),
    )
    val branchOps = Regex("\"stream\": \\{\"ops\": \\[([^\\]]*)\\]").findAll(stream).map { it.groupValues[1] }.toList()
    assertTrue("both arms are nested value streams; stream: $stream", branchOps.size == 2)
    assertTrue(
      "no branch carries an op-45 of its own; stream: $stream",
      branchOps.none { ops -> ops.split(",").map { it.trim() }.contains("$OP_RETURN") },
    )
  }

  @Test
  fun `a non-convertible tail still bails whole`() {
    val text = manifestText()
    assertTrue(
      "OpaqueTail must stay uncovered — no partial stream for a value subject",
      Regex("\"key\": \"demo\\.OpaqueTail\\(\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }
}
