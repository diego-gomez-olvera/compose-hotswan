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
 * Type tests in the op-stream: `x is Foo`, `x !is Foo` and `x as? Foo` ride a registered call to the type test the
 * registrar builds for `Foo` (`ComposableThunkInjector.autoTypeTestEntry`, id `"<classFq>.<is>()"`), `!is` adds op-21,
 * and `as?` keeps its operand in a slot and yields it or null through op-22. Real Compose plugin, so a sealed state's
 * `when (state) { is … }` and its smart casts reach the producer as they do in an app.
 */
class OpStreamProducerTypeTestGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    sealed class State {
      data object Loading : State()
      data class Content(val data: String) : State()
    }
    sealed class Res<out T : Any> {
      data class Ok<T : Any>(val v: T) : Res<T>()
    }
    private class Hidden
    class FocusReq
    @Composable fun Label(text: String) { }
    @Composable fun Effect(key: Any?, block: suspend FocusReq.() -> Unit) { }

    @Composable fun IsHost(state: State) { if (state is State.Content) Label(state.data) }
    @Composable fun NotIsHost(state: State) { if (state !is State.Loading) Label("ready") }
    @Composable fun SafeCastHost(state: State) { Label((state as? State.Content)?.data ?: "none") }
    @Composable fun WhenIsHost(state: State) {
      when (state) {
        is State.Content -> Label(state.data)
        State.Loading -> Label("wait")
      }
    }
    @Composable fun <T : Any> GenericIsHost(r: Res<T>) { if (r is Res.Ok) Label("ok") }
    @Composable fun EffectIsHost(state: State, onDone: () -> Unit) { Effect(state) { if (state is State.Content) onDone() } }
    @Composable fun HiddenIsHost(x: Any) { if (x is Hidden) Label("h") }
    @Composable fun Flag(on: Boolean) { }
    @Composable fun ArgIsHost(state: State) { Flag(state is State.Content) }
    @Composable fun NullableIsHost(x: Any?) { if (x is String?) Label("s") }
  """

  private fun manifestText(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("type-test"),
      moduleName = "pre-type-test",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val exclusions = r.opStreamManifest.parentFile.parentFile
      .walkTopDown().firstOrNull { it.name == "op-stream-producer-exclusions.json" }
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + (exclusions?.readText() ?: "(none)")
  }

  private fun streamOf(text: String, host: String, paramSig: String): String =
    Regex(
      "\\{[^{]*\"funKey\": ${"demo.$host($paramSig)".hashCode()}.*?(?=\\{[^{]*\"funKey\"|\"reloadableDecls\")",
      RegexOption.DOT_MATCHES_ALL,
    ).find(text)?.value ?: error("no stream for $host in $text")

  private val contentIs = "demo.State.Content.<is>()".hashCode()
  private val loadingIs = "demo.State.Loading.<is>()".hashCode()
  private val okIs = "demo.Res.Ok.<is>()".hashCode()
  private val dataGetter = "demo.State.Content.data".hashCode()
  private val loadingRead = "demo.State.Loading()".hashCode()
  private val label = "demo.Label(kotlin.String)".hashCode()

  @Test
  fun `is, not-is and a safe cast call the registered type test`() {
    val text = manifestText()
    val isHost = streamOf(text, "IsHost", "demo.State")
    assertTrue(
      "`state is State.Content` calls its type test; the smart-cast `state.data` reads `state` itself; stream: $isHost",
      isHost.contains("\"ops\": [8, 0, 13, $contentIs, 1, 29, ") &&
        isHost.contains("{\"ops\": [8, 0, 11, $dataGetter, 9, $label, 1], "),
    )
    val notIs = streamOf(text, "NotIsHost", "demo.State")
    assertTrue("`!is` negates the test with op-21; stream: $notIs", notIs.contains("\"ops\": [8, 0, 13, $loadingIs, 1, 21, 29, "))
    val safe = streamOf(text, "SafeCastHost", "demo.State")
    assertTrue(
      "`(state as? State.Content)?.data ?: \"none\"`: the operand in slot 0, op-22 yields it or null, then the safe " +
        "call and the elvis; stream: $safe",
      safe.contains("\"ops\": [8, 0, 15, 0, 16, 0, 13, $contentIs, 1, 22, 0, 1, 15, 1, 16, 1, 25, 23, 22, 2, 3, 26, 4, 9, $label, 1]") &&
        safe.contains("{\"ops\": [16, 0], ") && safe.contains("{\"ops\": [16, 1, 11, $dataGetter], "),
    )
    val arg = streamOf(text, "ArgIsHost", "demo.State")
    assertTrue("a type test as a composable's argument; stream: $arg", arg.contains("\"ops\": [8, 0, 13, $contentIs, 1, 9, "))
    val nullable = streamOf(text, "NullableIsHost", "kotlin.Any")
    assertTrue(
      "`is String?` has its own test, which also admits null; stream: $nullable",
      nullable.contains("\"ops\": [8, 0, 13, ${"kotlin.String?.<is>()".hashCode()}, 1, 29, "),
    )
    val generic = streamOf(text, "GenericIsHost", "demo.Res")
    assertTrue("a generic class is tested erased; stream: $generic", generic.contains("\"ops\": [8, 0, 13, $okIs, 1, 29, "))
  }

  @Test
  fun `a sealed when tests its is branch and compares its object branch`() {
    val text = manifestText()
    val whenHost = streamOf(text, "WhenIsHost", "demo.State")
    assertTrue(
      "the subject binds slot 0; `is State.Content` calls the test, `State.Loading` compares the singleton; stream: $whenHost",
      whenHost.contains("\"ops\": [8, 0, 15, 0, 16, 0, 13, $contentIs, 1, 29, ") &&
        whenHost.contains("\"ops\": [16, 0, 13, $loadingRead, 0, 23, 29, "),
    )
  }

  @Test
  fun `a type test in a data lambda's statement if`() {
    val text = manifestText()
    val effect = streamOf(text, "EffectIsHost", "demo.State,kotlin.Function0")
    assertTrue(
      "the suspend body tests its captured `state` (param 1) and calls `onDone` (param 2) in the arm; stream: $effect",
      effect.contains("\"ops\": [8, 1, 13, $contentIs, 1, 22, 0, 1, 44]") &&
        effect.contains("{\"ops\": [8, 2, 50, 0, 44, 25], "),
    )
  }

  @Test
  fun `a type test against a class the registrar cannot name refuses, named as such`() {
    val text = manifestText()
    assertTrue(
      "a file-private class has no registered test; $text",
      text.contains("deepest cause: type test against `demo.Hidden`, which the registrar cannot name"),
    )
  }
}
