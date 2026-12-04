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
 * **Op-18: scoped-content exit registration** (the `Box/Row/Column { … }` / `PreviewHelper { … }` shape).
 * A callee whose single content param is the lowered `Function3<ScopeT, Composer, Int, Unit>`
 * (`@Composable ScopeT.() -> Unit` / `@Composable (T) -> Unit`) must be registered via
 * `HotSwanExitRegistry.registerScopedContent`, never the plain-content map (its `Function2` slot would
 * mis-thread), for both a module-local blanket composable and an external called callee. An inline
 * external is admitted iff content-taking (the `inline fun Box` shape: the generated call is inlined by
 * the backend exactly like a source call), while an inline leaf external stays skipped; CF2+ content
 * (Function4) stays ineligible; and an older runtime without `registerScopedContent` skips the scoped
 * fills gracefully (leaf registrations untouched, never a build failure).
 *
 * Same two-stage real-K2 harness + bytecode `CONSTANT_Integer` probes as [ExternalExitRegistrationTest].
 */
class ScopedContentRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime with the op-18 scoped register hook. */
  private val runtimeSources = mapOf(
    "Runtime.kt" to """
      package com.skydoves.compose.hotswan.reload
      annotation class ComposableThunk
      annotation class HotSwanExitRegistrarFn
      object HotSwanDefaultOmitted
    """,
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerScopedContent(id: Int, invoker: (Array<Any?>, (Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
    """,
  )

  /** The older-runtime registry (no `registerScopedContent`): the graceful-degradation control. */
  private val olderRegistrySources = runtimeSources + mapOf(
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
    """,
  )

  /**
   * The "library" module: hand-lowered externals (an explicit `Composer` param = the lowered
   * discriminator; content pre-lowered to its `Function3` shape):
   *  - `Panel`: an eligible scoped-content external;
   *  - `BoxLike`: an eligible inline scoped-content external (the real `inline fun Box` shape,
   *    `$default`-carrying);
   *  - `InlineLeaf`: an inline leaf external (no content) → must stay skipped;
   *  - `PaneHost`: CF2 content (`Function4`) → ineligible.
   */
  private val libSource = "Ext.kt" to """
    package ext
    import androidx.compose.runtime.Composer
    class PanelScope
    fun Panel(content: (PanelScope, Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}
    inline fun BoxLike(text: String, content: (PanelScope, Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
    inline fun InlineLeaf(text: String, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}
    fun PaneHost(content: (PanelScope, Int, Composer, Int) -> Unit, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}
  """

  /** The "app" module: a module-local scoped-content blanket composable + calls to the externals. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    @Composable
    fun LocalCard(content: (ext.PanelScope, Composer, Int) -> Unit, `${'$'}composer`: Composer) {}
    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      LocalCard({ _, _, _ -> }, `${'$'}composer`)
      ext.Panel({ _, _, _ -> }, `${'$'}composer`, 0)
      ext.BoxLike("hi", { _, _, _ -> }, `${'$'}composer`, 0, 0)
      ext.InlineLeaf("x", `${'$'}composer`, 0)
      ext.PaneHost({ _, _, _, _ -> }, `${'$'}composer`, 0)
    }
  """

  // Scoped content renders `kotlin.Function3` in the funKey signature (the post-lowering rule).
  private val localCardKey = "demo.LocalCard(kotlin.Function3)".hashCode()
  private val panelKey = "ext.Panel(kotlin.Function3)".hashCode()
  private val boxLikeKey = "ext.BoxLike(kotlin.String,kotlin.Function3)".hashCode()
  private val inlineLeafKey = "ext.InlineLeaf(kotlin.String)".hashCode()
  private val paneHostKey = "ext.PaneHost(kotlin.Function4)".hashCode()

  private fun compileLib(dir: String, sources: Map<String, String>): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "ext-lib",
      sources = sources,
      pluginOptions = emptyList(),
    )

  private fun compileApp(
    dir: String,
    lib: K2PluginCompiler.Result,
    sources: Map<String, String>,
  ): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "app-ui",
      sources = sources,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
      extraClasspath = listOf(lib.classesDir),
    )

  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  @Test fun `scoped-content callees register via registerScopedContent - local, external, and inline-with-content`() {
    val lib = compileLib("sc-lib", runtimeSources + libSource)
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("sc-app", lib, runtimeSources + appSource)
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    // The registrar binds the scoped register hook at all (method-name constant present).
    assertTrue("the registrar must call registerScopedContent", text.contains("registerScopedContent"))
    // The module-local scoped-content blanket composable registers under its Function3-signature funKey.
    assertTrue("LocalCard (module-local scoped) must be registered", containsIntConstant(text, localCardKey))
    // The external scoped-content callee registers too (external admission, widened to scoped content).
    assertTrue("Panel (external scoped) must be registered", containsIntConstant(text, panelKey))
    // An inline external is admitted when content-taking (the `inline fun Box` shape, `$default`-masked).
    assertTrue("BoxLike (inline + scoped content) must be registered", containsIntConstant(text, boxLikeKey))
    // An inline leaf external stays skipped.
    assertFalse("InlineLeaf (inline, no content) must stay skipped", containsIntConstant(text, inlineLeafKey))
    // CF2+ content (Function4) has no thread-able slot → ineligible.
    assertFalse("PaneHost (Function4 content) must stay skipped", containsIntConstant(text, paneHostKey))
  }

  @Test fun `older runtime without registerScopedContent skips scoped fills gracefully`() {
    val lib = compileLib("sc-old-lib", olderRegistrySources + libSource)
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp("sc-old-app", lib, olderRegistrySources + appSource)
    assertTrue("app compile must succeed (graceful skip, never a failure): ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    // No scoped hook on the classpath ⇒ no scoped registrations (their streams install-reject, baseline
    // kept), and they are not mis-routed into the plain-content map either.
    assertFalse("LocalCard must NOT register on an older runtime", containsIntConstant(text, localCardKey))
    assertFalse("Panel must NOT register on an older runtime", containsIntConstant(text, panelKey))
    assertFalse("BoxLike must NOT register on an older runtime", containsIntConstant(text, boxLikeKey))
  }
}
