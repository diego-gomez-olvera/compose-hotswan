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
 * A local `@Composable` lambda value, `val c = @Composable { … }`, rides op-53: its body as a content sub-stream over the
 * frame's params and its own captures, `cached` when it reads anything declared outside it (Compose's capture test, so
 * the slot `rememberComposableLambda` writes is reproduced exactly where it is written), stored in a local that op-52
 * and op-38's captures reach. Real Compose plugin; each stream is pinned exact.
 */
class OpStreamProducerLocalComposableLambdaGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.compositionLocalOf
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    interface PaneScope
    object PaneScopeImpl : PaneScope
    val LocalName = compositionLocalOf { "n" }
    val LocalItems = compositionLocalOf { listOf("a") }
    @Composable fun Pane(content: @Composable PaneScope.() -> Unit) { PaneScopeImpl.content() }
    @Composable fun Wrapper(content: @Composable () -> Unit) { content() }
    @Composable fun Label(text: String) { }

    @Composable fun CaptureParamHost(label: String) {
      val c = @Composable { Label(label) }
      c()
    }
    @Composable fun FreeHost(label: String) {
      val c = @Composable { Label(LocalName.current) }
      c()
    }
    @Composable fun FreeWithInnerLambdaHost() {
      val c = @Composable { LocalItems.current.forEach { Label(it) } }
      c()
    }
    @Composable fun NestedCaptureHost(seed: String) {
      val shown = seed
      val c = @Composable {
        val inner = shown
        Wrapper { Label(inner) }
      }
      c()
    }
    @Composable fun CaptureLocalHost(seed: String) {
      val shown = seed
      val c = @Composable { Label(shown) }
      c()
      c()
    }
    @Composable fun CapturedByContentHost(label: String) {
      val c = @Composable { Label(label) }
      Wrapper { c() }
    }
    @Composable fun TwoLambdasHost(label: String) {
      val a = @Composable { Label("a") }
      val b = @Composable { Label(label) }
      b()
      a()
    }
    @Composable fun DelegateReadHost() {
      val t by remember { mutableStateOf("t") }
      val c = @Composable { Label(t) }
      c()
    }
    @Composable fun ExitHost(flag: Boolean) {
      val c = @Composable c@{
        Label("a")
        if (flag) return@c
        Label("b")
      }
      c()
    }
    @Composable fun ScopedLocalHost() {
      val s: @Composable PaneScope.() -> Unit = { Label("s") }
      Pane { s() }
    }
    @Composable fun ValueLambdaHost() {
      val v = @Composable { LocalName.current }
      Label(v())
    }
    @Composable fun VarLambdaHost() {
      var c = @Composable { Label("x") }
      c()
    }
    @Composable fun FailingBodyHost() {
      val c = @Composable {
        var shown = "x"
        Label(shown)
      }
      c()
    }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("local-lambda"),
      moduleName = "pre-local-lambda",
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
  private val wrapper = "demo.Wrapper(kotlin.Function2)".hashCode()
  private fun key(ordinal: Int) = "HotSwanLambda|$ordinal".hashCode()

  @Test
  fun `a lambda that reads a param is cached, its body reading the param from the frame`() {
    val host = streamOf(manifestText(), "CaptureParamHost", "kotlin.String")
    assertTrue(
      "declared, stored, then invoked from the local; stream: $host",
      host.contains("\"ops\": [53, 0, 0, 1, ${key(0)}, 15, 0, 16, 0, 52, 0]"),
    )
    assertTrue("the body loads the frame's param 0; stream: $host", host.contains("{\"ops\": [8, 0, 9, $label, 1], "))
  }

  @Test
  fun `a lambda that reads nothing declared outside it is not cached`() {
    val host = streamOf(manifestText(), "FreeHost", "kotlin.String")
    assertTrue(
      "a composition-local read is no capture, so Compose hoists it and op-53 writes no slot; stream: $host",
      host.contains("\"ops\": [53, 0, 0, 0, ${key(0)}, 15, 0, 16, 0, 52, 0]"),
    )
  }

  @Test
  fun `a value an inner lambda declares is not a capture`() {
    val host = streamOf(manifestText(), "FreeWithInnerLambdaHost", "")
    assertTrue(
      "`it` belongs to the forEach inside the lambda, so the lambda captures nothing; stream: $host",
      host.contains("\"ops\": [53, 0, 0, 0, ${key(0)}, 15, 0, 16, 0, 52, 0]"),
    )
  }

  @Test
  fun `a capture inside the lambda's body is numbered past the lambda's own captures`() {
    val host = streamOf(manifestText(), "NestedCaptureHost", "kotlin.String")
    assertTrue(
      "`shown` is op-53's capture; stream: $host",
      host.contains("\"ops\": [8, 0, 15, 0, 16, 0, 53, 0, 1, 1, ${key(0)}, 15, 1, 16, 1, 52, 0]"),
    )
    assertTrue(
      "inside the body `shown` is params[1] and `inner` is Wrapper's capture; stream: $host",
      host.contains("{\"ops\": [8, 1, 15, 0, 16, 0, 38, $wrapper, 0, 1], "),
    )
    assertTrue(
      "Wrapper's content runs over `[seed, shown] + [inner]`, so `inner` is params[2], not op-53's capture at 1; " +
        "stream: $host",
      host.contains("{\"ops\": [8, 2, 9, $label, 1], "),
    )
  }

  @Test
  fun `a captured local is pushed under the op and read past the frame's params`() {
    val host = streamOf(manifestText(), "CaptureLocalHost", "kotlin.String")
    assertTrue(
      "`shown` in slot 0 is the capture; the lambda lands in slot 1 and is invoked twice; stream: $host",
      host.contains("\"ops\": [8, 0, 15, 0, 16, 0, 53, 0, 1, 1, ${key(0)}, 15, 1, 16, 1, 52, 0, 16, 1, 52, 0]"),
    )
    assertTrue("the capture follows the one param; stream: $host", host.contains("{\"ops\": [8, 1, 9, $label, 1], "))
  }

  @Test
  fun `a content lambda captures the local lambda and invokes it inside`() {
    val host = streamOf(manifestText(), "CapturedByContentHost", "kotlin.String")
    assertTrue(
      "op-38 carries `c` as its capture; stream: $host",
      host.contains("\"ops\": [53, 0, 0, 1, ${key(0)}, 15, 0, 16, 0, 38, $wrapper, 1, 1]"),
    )
    assertTrue("inside, `c` is params[1]; stream: $host", host.contains("{\"ops\": [8, 1, 52, 0], "))
  }

  @Test
  fun `each lambda takes its own key and its own cache decision`() {
    val host = streamOf(manifestText(), "TwoLambdasHost", "kotlin.String")
    assertTrue(
      "`a` is capture-free, `b` reads the param; stream: $host",
      host.contains("\"ops\": [53, 0, 0, 0, ${key(0)}, 15, 0, 53, 1, 0, 1, ${key(1)}, 15, 1, 16, 1, 52, 0, 16, 0, 52, 0]"),
    )
  }

  @Test
  fun `a delegated read is a capture through the local getter`() {
    val host = streamOf(manifestText(), "DelegateReadHost", "")
    assertTrue(
      "the delegate's State is captured, so the lambda is cached (Compose counts the getter's own capture); stream: $host",
      Regex("53, \\d+, 1, 1, ${key(0)}, 15, ").containsMatchIn(host),
    )
  }

  @Test
  fun `an early return inside the lambda ends only the lambda`() {
    val host = streamOf(manifestText(), "ExitHost", "kotlin.Boolean")
    assertTrue("the exit is op-51 inside the body; stream: $host", host.contains("{\"ops\": [51], "))
    assertTrue("the lambda reads `flag`, so it is cached; stream: $host", host.contains("53, 0, 0, 1, ${key(0)}, 15, 0"))
  }

  @Test
  fun `the shapes op-53 does not build refuse, named`() {
    val text = manifestText()
    for ((host, why) in listOf(
      "ScopedLocalHost" to "`val s = @Composable { … }`: it takes a receiver or arguments, and op-53 builds an arity-0 lambda",
      "ValueLambdaHost" to "`val v = @Composable { … }`: it returns a value, and op-53 builds a Unit lambda",
    )) {
      assertTrue("$host must say: $why\n$text", text.contains(why))
    }
    assertTrue("a `var` keeps LOCAL_VAR\n$text", text.contains("`var c` — a reassignable local has no single-assignment slot"))
    assertTrue(
      "a body that fails names its own cause, not the declaration\n$text",
      Regex("FailingBodyHost[^}]*\"reason\": \"LOCAL_VAR\", \"detail\": \"`var shown`").containsMatchIn(text),
    )
  }
}
