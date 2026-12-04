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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Curated value-exit resolution must tolerate an absent library.
 *
 * `CURATED_VALUE_EXITS` names callees across several optional libraries (lifecycle-compose, foundation-
 * interaction, and Decompose's `Value<T>.subscribeAsState`). A consumer classpath carrying none of them is
 * the common case, and `resolveCuratedValueExits` must degrade to a per-spec info log + skip, never a crash
 * or a phantom registration: registering an invoker against a missing symbol would either fail the compile
 * or emit an unlinkable reference, and the plugin must work with nothing else applied. What this pins:
 *  1. a blanket compile with no curated library on the classpath succeeds;
 *  2. no `subscribeAsState` id (nor any curated-exit id) is registered: absence is a skip, not a guess.
 */
class CuratedValueExitAbsenceTest {

  @get:Rule val tmp = TemporaryFolder()

  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
    """,
    "Composable.kt" to """
      package androidx.compose.runtime
      annotation class Composable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanValueExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}
      }
    """,
  )

  /** A plain composable module: no Decompose, no lifecycle-compose, no interaction on the classpath. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sink(s: Any?) {}
    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      sink("plain")
    }
  """

  private val subscribeAsStateId =
    "com.arkivanov.decompose.extensions.compose.subscribeAsState(com.arkivanov.decompose.value.Value)"
      .hashCode()
  private val collectAsStateWithLifecycleId =
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.StateFlow)".hashCode()

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  @Test fun `a classpath without any curated library compiles clean and registers no curated value EXIT`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("vx-absent"),
      moduleName = "app-ui",
      sources = runtimeSources + mapOf(appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue(
      "the blanket compile must SUCCEED with every curated library absent — resolution degrades to a " +
        "per-spec skip, never a failure: ${app.messages.takeLast(15)}",
      app.exitOk,
    )
    val emitted = allEmittedText(app)
    assertFalse(
      "no `subscribeAsState` registration may exist when Decompose is absent — a registration against a " +
        "missing symbol would be unlinkable",
      containsIntConstant(emitted, subscribeAsStateId),
    )
    assertFalse(
      "no `collectAsStateWithLifecycle` registration may exist when lifecycle-compose is absent",
      containsIntConstant(emitted, collectAsStateWithLifecycleId),
    )
  }
}
