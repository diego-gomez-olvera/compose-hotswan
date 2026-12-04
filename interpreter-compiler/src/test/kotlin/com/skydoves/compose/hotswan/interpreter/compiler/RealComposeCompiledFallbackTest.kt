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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Composables compiled by the real Compose plugin run through their compiled twins where no dispatcher exists
 * (#30), the way Android Studio's Compose Preview runs them.
 *
 * `CompiledBodyFallbackTest` covers plain Kotlin. A composable's twin holds a Compose-lowered body (restart
 * group, `$changed`/`$default` masks, an `updateScope` lambda that recomposes by calling the guarded function
 * again), so this composes it in the headless testbench composition, changes state, and recomposes, with a
 * runtime whose `dispatchReady` is always false and whose `dispatch` throws.
 */
class RealComposeCompiledFallbackTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    object Interpreter {
      @JvmField val asked: MutableList<String> = mutableListOf()
      @JvmStatic fun dispatchReady(internalName: String): Boolean { asked += internalName; return false }
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? =
        throw IllegalStateException("dispatched " + internalName + "." + nameAndDesc)
    }
  """.trimIndent()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.key
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness

    object Sink {
      @JvmField val lines: MutableList<String> = mutableListOf()
      @JvmField var count: MutableState<Int>? = null
    }

    @Composable fun Label(text: String, suffix: String = "!") { Sink.lines += text + suffix }

    @Composable fun Section(title: String, content: @Composable () -> Unit) {
      Label("<" + title + ">", suffix = "")
      content()
    }

    @Composable fun Screen(seed: Int) {
      val count = remember { mutableStateOf(seed) }
      Sink.count = count
      val doubled = remember(count.value) { count.value * 2 }
      Section("s") {
        Label("count=" + count.value)
        if (count.value % 2 == 0) Label("even", suffix = "") else Label("odd")
        for (i in 0 until 2) key(i) { Label("row" + i) }
      }
      Label("d=" + doubled)
    }

    object Harness {
      private val harness = ComposeHarness(render = { Sink.lines.joinToString(",") }) { Screen(3) }

      @JvmField val rendered: List<String> = harness.rendered

      fun start() {
        Sink.lines.clear()
        harness.start()
      }

      fun increment() {
        Sink.lines.clear()
        Sink.count!!.value += 1
        harness.settle()
        harness.snapshot()
      }

      fun dispose() {
        harness.dispose()
      }
    }
  """

  private val testbench = RealComposeK2Compiler.testbenchJars()

  @Test fun `composables run and recompose through their twins with no dispatcher`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("preview"),
      moduleName = "preview",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Screen.kt" to fixture),
      hotswanPluginOptions = listOf(
        "dispatchRewriteEnabled=true",
        // The stand-in runtime compiles with the plugin here; the real one never does.
        "excludePatterns=com.skydoves.compose.hotswan.interpreter.runtime.**",
      ),
      jvmTarget = "11",
      extraClasspath = testbench,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    val loader = RealComposeK2Compiler.classLoaderFor(r, extraClasspath = testbench)
    // Non-vacuity: the composables were rewritten and kept their compiled bodies in twins.
    val methods = loader.loadClass("demo.ScreenKt").declaredMethods.map { it.name }.toSet()
    for (name in listOf("Screen", "Section", "Label")) {
      assertTrue("`$name` has a twin: $methods", "$name\$hotswanCompiled" in methods)
    }

    val harness = loader.loadClass("demo.Harness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("start").invoke(instance)
    try {
      @Suppress("UNCHECKED_CAST")
      val rendered = harness.getField("rendered").get(instance) as List<String>
      assertEquals("<s>,count=3!,odd!,row0!,row1!,d=6!", rendered.last())

      // A state write recomposes through the restart scopes, which call the guarded functions again.
      harness.getMethod("increment").invoke(instance)
      val after = rendered.last()
      for (part in listOf("count=4!", "even", "d=8!")) assertTrue("recomposed output has `$part`: $after", part in after)

      @Suppress("UNCHECKED_CAST")
      val asked = loader.loadClass("com.skydoves.compose.hotswan.interpreter.runtime.Interpreter")
        .getField("asked").get(null) as List<String>
      assertTrue("every call asked the guard first: $asked", asked.isNotEmpty() && asked.all { it == "demo/ScreenKt" })
    } finally {
      harness.getMethod("dispose").invoke(instance)
    }
  }
}
