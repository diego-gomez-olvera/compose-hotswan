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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Producer half of the suspend-lambda shim (op-42/43/44); the runtime half is
 * `SuspendLambdaInterpreterTest` on the Kotlin/Native runtime.
 *
 * Typical shape: `LaunchedEffect(Unit) { focusRequester.requestFocus(); focusRequested = true }`.
 * What these pin:
 *
 *  1. a fire-and-forget suspend body converts: the outer-local receiver rides the outer-slot capture,
 *     the Unit-returning callee is admitted in statement position only (`allowUnitReturn`; the
 *     stability gate is a value-position concern), and the result is discarded via op-44;
 *  2. a delegated-local write inside the body (`armed = true` on an outer `var … by remember`)
 *     captures the delegate slot (the live MutableState) and emits op-43 with the runtime-self-primed
 *     universal id, `"androidx.compose.runtime.MutableState.value=".hashCode()`, the formula all
 *     three renderers must agree on;
 *  3. a body that actually awaits (calls a suspend fn) never reaches a non-suspend op-13 bridge, which
 *     would run it wrong; op-19 hoists it as compiled code instead;
 *  4. a `try/catch` body is outside op-42's grammar and rides op-19 the same way.
 */
class OpStreamProducerSuspendLambdaGoldenTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val OP_SUSPEND = 42
  private val setterId = "androidx.compose.runtime.MutableState.value=".hashCode()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.getValue
    import androidx.compose.runtime.setValue
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Label(text: String) { }
    class FocusReq { fun request() { } }
    class Repo { suspend fun load() { } }
    @Composable fun Effect(key: Any?, block: suspend FocusReq.() -> Unit) { }

    // (1) fire-and-forget: outer-local capture + Unit-returning plain call, result POPped.
    @Composable fun FireAndForgetHost() {
      val req = remember { FocusReq() }
      Effect("k") { req.request() }
    }

    // (2) a delegated-local WRITE through the captured live MutableState (op-43, universal id).
    @Composable fun DelegateWriteHost() {
      var armed by remember { mutableStateOf(false) }
      Effect("k") { armed = true }
      Label("static")
    }

    // (3) an AWAITING body: never through a non-suspend op-13 bridge; op-19 hoists it as compiled code.
    @Composable fun AwaitingHost() {
      val repo = Repo()
      Effect("k") { repo.load() }
    }

    // (5) a search-bar core (remember stand-in for rememberSaveable — the harness classpath
    // carries no runtime-saveable jar) — var delegate +
    // composable-if arm +
    // LaunchedEffect(defaulted-Boolean-returning plain call; outer delegate write) + trailing content.
    class Direction private constructor(val v: Int) { companion object { val Enter = Direction(1) } }
    class Requester { fun request(direction: Direction = Direction.Enter): Boolean = true }
    @Composable fun SearchBarCore() {
      var requested by remember { mutableStateOf(false) }
      val requester = remember { Requester() }
      if (!requested) {
        Effect("k") {
          requester.request()
          requested = true
        }
      }
      Label("s")
    }

    // (5a) bisect: the defaulted-Boolean call alone (no if-arm).
    @Composable fun DefaultedCallHost() {
      val requester = remember { Requester() }
      Effect("k") { requester.request() }
    }

    // (5b) bisect: the if-arm alone (no defaulted call).
    @Composable fun IfArmHost() {
      var requested by remember { mutableStateOf(false) }
      if (!requested) {
        Effect("k") { requested = true }
      }
      Label("s")
    }

    // (5c) micro: Boolean return, NO default.
    class R2 { fun r(): Boolean = true }
    @Composable fun BoolNoDefaultHost() {
      val q = remember { R2() }
      Effect("k") { q.r() }
    }

    // (5d) micro: Unit return, WITH a trailing default.
    class R3 { fun r(x: Int = 1) { } }
    @Composable fun UnitDefaultHost() {
      val q = remember { R3() }
      Effect("k") { q.r() }
    }

    // (4) try/catch — outside op-42's grammar; op-19 hoists it as compiled code.
    @Composable fun TryCatchHost() {
      val req = remember { FocusReq() }
      Effect("k") {
        try {
          req.request()
        } catch (t: Throwable) {
        }
      }
    }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("suspend-lambda"),
      moduleName = "pre-suspend-lambda",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // The exclusions sidecar is appended so a covered:false failure names its producer reason.
    val exclusions = r.opStreamManifest.parentFile.parentFile
      .walkTopDown().firstOrNull { it.name == "op-stream-producer-exclusions.json" }
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + (exclusions?.readText() ?: "(none)")
  }

  @Test
  fun `a fire-and-forget suspend body converts through op-42 with the capture and the POPped unit call`() {
    val text = manifestText()
    assertTrue(
      "FireAndForgetHost must be covered — the fire-and-forget shape; $text",
      Regex("\"key\": \"demo\\.FireAndForgetHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.FireAndForgetHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for FireAndForgetHost in $text")
    assertTrue(
      "op-42 must appear with arity 1 (the receiver) and capCount 1 (the outer local); stream: $stream",
      Regex("$OP_SUSPEND, \\d+, 1, 1").containsMatchIn(stream),
    )
    assertTrue(
      "the Unit-returning `FocusReq.request()` must ride op-13 (statement admission); stream: $stream",
      stream.contains("demo.FocusReq.request()".hashCode().toString()),
    )
  }

  @Test
  fun `a delegated-local write inside the body captures the live State and emits the universal setter id`() {
    val text = manifestText()
    assertTrue(
      "DelegateWriteHost must be covered — the `focusRequested = true` family; $text",
      Regex("\"key\": \"demo\\.DelegateWriteHost\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.DelegateWriteHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for DelegateWriteHost in $text")
    assertTrue(
      "the universal MutableState.value= id ($setterId) must ride INSIDE the nested body (op-43); " +
        "a divergence here breaks the three-renderer formula; stream: $stream",
      stream.contains(setterId.toString()),
    )
    assertTrue("op-42 must carry the capture; stream: $stream", Regex("$OP_SUSPEND, \\d+, 1, 1").containsMatchIn(stream))
  }

  @Test
  fun `an awaiting body rides op-19 as compiled code, never a non-suspend op-13 bridge`() {
    val text = manifestText()
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.AwaitingHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for AwaitingHost in $text")
    assertTrue("the hoisted lambda takes `repo` as its one capture; stream: $stream", Regex("19, -?\\d+, 1\\b").containsMatchIn(stream))
    assertFalse(
      "`repo.load()` never rides op-13, whose invoker is not suspend; stream: $stream",
      stream.contains("demo.Repo.load()".hashCode().toString()),
    )
    assertFalse("nor op-42; stream: $stream", Regex("\\b$OP_SUSPEND, \\d+, \\d+, \\d+").containsMatchIn(stream))
  }

  @Test
  fun `a search-bar core converts end-to-end — saveable delegate, if-arm effect, defaulted call, write`() {
    val text = manifestText()
    assertTrue(
      "SearchBarCore must be covered — the search-bar acceptance shape; $text",
      Regex("\"key\": \"demo\\.SearchBarCore\\(\\)\"[^}]*\"covered\": true").containsMatchIn(text),
    )
  }

  @Test
  fun `a try-catch body is outside op-42's grammar and rides op-19 as compiled code`() {
    val text = manifestText()
    val stream = Regex(
      "\\{[^{]*\"funKey\": ${"demo.TryCatchHost()".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for TryCatchHost in $text")
    assertTrue("op-19 with `req` as its one capture; stream: $stream", Regex("19, -?\\d+, 1\\b").containsMatchIn(stream))
    assertFalse("not op-42; stream: $stream", Regex("\\b$OP_SUSPEND, \\d+, \\d+, \\d+").containsMatchIn(stream))
  }
}
