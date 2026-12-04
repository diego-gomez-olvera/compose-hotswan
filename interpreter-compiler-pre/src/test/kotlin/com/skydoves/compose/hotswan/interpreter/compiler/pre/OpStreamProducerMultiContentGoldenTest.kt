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
 * Producer half of multi-content calls through op 37 (runtime half: `MultiContentInterpreterTest` on the real
 * Kotlin/Native iOS-simulator runtime; registrar half in `ExitRegistrarSynthesisTest`'s multi-content case), for
 * callees like a header taking `(titleContent, searchContent)` or `BasicTooltipBox`. What these pin:
 *
 *  1. a call supplying two plain content literals converts, emitting `[37, id, 2, c1, c2]` with the nested consts
 *     in declared order;
 *  2. a leading non-content arg pushes before the op (the whole-stack convention, as for op 6);
 *  3. an omitted defaulted slot emits the -1 operand and a supplied one a nested const;
 *  4. a scoped slot among the contents converts with the shape-1 flag;
 *  5. the residuals still decline: an arity-2+ slot (no faithful encoding) and a forwarded content (no body at
 *     this site).
 */
class OpStreamProducerMultiContentGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_MULTI = 37

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Label(text: String) { }

    @Composable fun TwoSlots(top: @Composable () -> Unit, body: @Composable () -> Unit) { top(); body() }
    @Composable fun Host() { TwoSlots(top = { Label("t") }, body = { Label("b") }) }

    @Composable fun Titled(title: String, a: @Composable () -> Unit, b: @Composable () -> Unit) { a(); b() }
    @Composable fun ArgHost(t: String) { Titled(t, { Label("a") }, { Label("b") }) }

    // The MainHeaderTitleBar shape: DEFAULTED contents, the call site omitting one — the omitted slot
    // rides the -1 operand (sentinel; the invoker masks it through the callee's own ${'$'}default).
    @Composable fun TitleBar(
      title: String,
      startContent: @Composable () -> Unit = {},
      endContent: @Composable () -> Unit = {},
    ) { startContent(); endContent() }
    @Composable fun OmittedHost(t: String) { TitleBar(t, endContent = { Label("e") }) }

    // SCOPED slots among the contents — the REAL MainHeaderTitleBar shape (`RowScope.() -> Unit` ×2):
    // rides the shape-1 flag; the nested stream gets [binder] + enclosing (the op-18 contract).
    class ScopeLike
    @Composable fun Mixed(a: @Composable () -> Unit, b: @Composable ScopeLike.() -> Unit) { }
    @Composable fun MixedHost() { Mixed({ Label("a") }) { Label("b") } }

    // RESIDUAL — an ARITY-2+ slot (`ScopeT.(A) -> Unit`) has no faithful encoding.
    @Composable fun Arity2(a: @Composable () -> Unit, b: @Composable ScopeLike.(Int) -> Unit) { }
    @Composable fun Arity2Host() { Arity2({ Label("a") }) { _ -> Label("b") } }

    // RESIDUAL — a FORWARDED content has no body at this call site.
    @Composable fun FwdHost(c: @Composable () -> Unit) { TwoSlots(top = c, body = { Label("x") }) }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("multi-content"),
      moduleName = "pre-multi-content",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText()
  }

  @Test
  fun `two plain content literals convert through op-37 with declared-order nested consts`() {
    val text = manifestText()
    assertTrue(
      "Host must be covered — the two-content shape is the whole MULTIPLE_CONTENT_SLOTS bucket; $text",
      Regex("\"key\": \"demo\\.Host\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.Host()".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for Host in $text")
    val calleeId = "demo.TwoSlots(kotlin.Function2,kotlin.Function2)".hashCode()
    assertTrue(
      "the stream must carry [37, <TwoSlots key>, 2, 0, c1, 0, c2] (plain-slot pairs); stream: $stream",
      Regex("$OP_MULTI, -?\\d+, 2, 0, \\d+, 0, \\d+").containsMatchIn(stream),
    )
  }

  @Test
  fun `a leading non-content arg pushes before the multi op`() {
    val text = manifestText()
    assertTrue(
      "ArgHost must be covered",
      Regex("\"key\": \"demo\\.ArgHost\\(kotlin\\.String\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.ArgHost(kotlin.String)".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for ArgHost in $text")
    assertTrue(
      "the param forward (OP_LOAD_PARAM 8) must precede op-37; stream: $stream",
      Regex("8, 0[^\\d].*$OP_MULTI, ", RegexOption.DOT_MATCHES_ALL).containsMatchIn(stream),
    )
  }

  @Test
  fun `an omitted defaulted slot emits the -1 operand and the supplied one a nested const`() {
    val text = manifestText()
    assertTrue(
      "OmittedHost must be covered — the MainHeaderTitleBar shape (defaulted contents, one omitted)",
      Regex("\"key\": \"demo\\.OmittedHost\\(kotlin\\.String\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.OmittedHost(kotlin.String)".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for OmittedHost in $text")
    assertTrue(
      "the omitted startContent must ride const -1 and the supplied endContent a const index — " +
        "[37, id, 2, s, -1, s, c]; " +
        "stream: $stream",
      Regex("$OP_MULTI, -?\\d+, 2, \\d, -1, \\d, \\d+").containsMatchIn(stream),
    )
  }

  @Test
  fun `a scoped slot among the contents converts with the shape-1 flag`() {
    val text = manifestText()
    assertTrue(
      "MixedHost must be covered — the REAL MainHeaderTitleBar slots are RowScope.() -> Unit (shape 1)",
      Regex("\"key\": \"demo\\.MixedHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex("\\{[^{]*\"funKey\": ${"demo.MixedHost()".hashCode()}.*?\\]", RegexOption.DOT_MATCHES_ALL)
      .find(text)?.value ?: error("no stream for MixedHost in $text")
    assertTrue(
      "the slot pairs must flag plain=0 then scoped=1 — [37, id, 2, 0, c1, 1, c2]; stream: $stream",
      Regex("$OP_MULTI, -?\\d+, 2, 0, \\d+, 1, \\d+").containsMatchIn(stream),
    )
  }

  @Test
  fun `an arity-2plus slot still bails`() {
    val text = manifestText()
    assertTrue(
      "Arity2Host must stay uncovered — `ScopeT.(A) -> Unit` has no faithful encoding",
      Regex("\"key\": \"demo\\.Arity2Host\\(\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }

  @Test
  fun `a forwarded content still bails`() {
    val text = manifestText()
    assertTrue(
      "FwdHost must stay uncovered — a forwarded content has no body at this site",
      Regex("\"key\": \"demo\\.FwdHost\\(kotlin\\.Function2\\)\"[^}]*\"covered\": false").containsMatchIn(text),
    )
  }
}
