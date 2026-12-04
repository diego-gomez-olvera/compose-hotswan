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
 * Invoking a `@Composable` lambda value that op 33 cannot address rides op 52: a receiver-scoped content param invoked
 * inside the content that supplies its scope (a screen scaffold's `content: @Composable ColumnScope.() -> Unit` called
 * inside its `Column`), and an arity-0 value held in a local or captured from an outer frame. Real Compose plugin.
 */
class OpStreamProducerContentValueGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    interface PaneScope
    object PaneScopeImpl : PaneScope
    @Composable fun Pane(content: @Composable PaneScope.() -> Unit) { PaneScopeImpl.content() }
    @Composable fun Wrapper(content: @Composable () -> Unit) { content() }
    @Composable fun Label(text: String) { }

    @Composable fun ScopedInvokeHost(title: String, content: @Composable PaneScope.() -> Unit) {
      Label(title)
      Pane { content() }
    }
    @Composable fun AliasedHost(content: @Composable () -> Unit) { val c = content; c() }
    @Composable fun CapturedHost(content: @Composable () -> Unit) { val c = content; Wrapper { c() } }
    @Composable fun TwoArgHost(content: @Composable (Int, Int) -> Unit) { content(1, 2) }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("content-value"),
      moduleName = "pre-content-value",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + r.producerExclusions.readText()
  }

  private fun streamOf(text: String, host: String, paramSig: String): String =
    Regex(
      "\\{[^{]*\"funKey\": ${"demo.$host($paramSig)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for $host in $text")

  private val label = "demo.Label(kotlin.String)".hashCode()
  private val pane = "demo.Pane(kotlin.Function3)".hashCode()
  private val wrapper = "demo.Wrapper(kotlin.Function2)".hashCode()

  @Test
  fun `a scoped content slot is invoked with the scope of the content around it`() {
    val text = manifestText()
    val host = streamOf(text, "ScopedInvokeHost", "kotlin.String,kotlin.Function3")
    assertTrue("the body calls Pane with its own content (op-18); stream: $host", host.contains("\"ops\": [8, 0, 9, $label, 1, 18, $pane, 0]"))
    assertTrue(
      "inside Pane's frame the scope is params[0] and `content` the shifted enclosing param 2; stream: $host",
      host.contains("{\"ops\": [8, 2, 8, 0, 52, 1], "),
    )
    val paneStream = streamOf(text, "Pane", "kotlin.Function3")
    assertTrue(
      "`PaneScopeImpl.content()`: the slot invoked with a registered singleton as its scope; stream: $paneStream",
      paneStream.contains("\"ops\": [8, 0, 13, ${"demo.PaneScopeImpl()".hashCode()}, 0, 52, 1]"),
    )
  }

  @Test
  fun `a content lambda held in a local or captured is invoked from its own value`() {
    val text = manifestText()
    assertTrue(
      "`val c = content; c()` stores the lambda and invokes the local, never a param index; ${streamOf(text, "AliasedHost", "kotlin.Function2")}",
      streamOf(text, "AliasedHost", "kotlin.Function2").contains("\"ops\": [8, 0, 15, 0, 16, 0, 52, 0]"),
    )
    val captured = streamOf(text, "CapturedHost", "kotlin.Function2")
    assertTrue(
      "`Wrapper { c() }` carries `c` as op-38's capture, invoked as the nested frame's params[1]; stream: $captured",
      captured.contains("\"ops\": [8, 0, 15, 0, 16, 0, 38, $wrapper, 0, 1]") && captured.contains("{\"ops\": [8, 1, 52, 0], "),
    )
  }

  @Test
  fun `a content slot of two arguments refuses, named as such`() {
    val text = manifestText()
    assertTrue(
      text.contains("invoking a `@Composable` lambda VALUE op-52 cannot carry: its content type takes 2 arguments"),
    )
  }
}
