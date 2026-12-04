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
 * External called-EXIT registration. The op-stream producer emits an EXIT op for any called `@Composable`,
 * including a cross-library one (`coil3.compose.AsyncImage`) that no module compile registers; without an
 * invoker the id resolves to nothing at dispatch and the interpreted body renders blank. So under blanket, a
 * module's registrar fill also registers an invoker for every eligible external lowered `@Composable` the
 * module's bodies call (the callee is on this classpath, the one place a lowered call to it can be generated).
 *
 * Two-stage real-K2 compiles ([K2PluginCompiler]): a "lib" module (plugin inert) provides hand-lowered
 * externals; an "app" module (blanket) calls them and must register exactly the eligible ones, under the
 * source-fqName funKey (climbing the JVM file-facade class), which is the producer's id contract.
 */
class ExternalExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime (registry + markers + Composer), the [ExitRegistrarSynthesisTest] set. */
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
    """,
  )

  /** The omitted-default sentinel; present ⇒ `$default`-carrying externals are mask-registrable. */
  private val sentinelSource = "DefaultOmitted.kt" to """
    package com.skydoves.compose.hotswan.reload
    object HotSwanDefaultOmitted
  """

  /**
   * The "library" module: hand-lowered externals in package `ext` (an explicit `Composer` param = the
   * lowered discriminator; `$changed`/`$default` as the Compose synthetics). One eligible leaf, one
   * eligible defaulted leaf, and the ineligible shapes (generic / un-lowered / non-Unit / member).
   */
  private val libSource = "Ext.kt" to """
    package ext
    import androidx.compose.runtime.Composer
    fun Chip(text: String, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}
    fun Card(title: String, count: Int, `${'$'}composer`: Composer, `${'$'}changed`: Int, `${'$'}default`: Int) {}
    fun <T> Generic(t: T, `${'$'}composer`: Composer) {}
    fun NotLowered(text: String) {}
    fun NonUnit(`${'$'}composer`: Composer): Int = 1
    object Holder { fun Member(`${'$'}composer`: Composer) {} }
  """

  /** The "app" module: a blanket `@Composable` whose body calls the externals. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      ext.Chip("hi", `${'$'}composer`, 0)
      ext.Card("t", 1, `${'$'}composer`, 0, 0)
      ext.Generic("g", `${'$'}composer`)
      ext.NotLowered("x")
      ext.NonUnit(`${'$'}composer`)
      ext.Holder.Member(`${'$'}composer`)
    }
  """

  private val chipKey = "ext.Chip(kotlin.String)".hashCode()
  private val chipFacadeKey = "ext.ExtKt.Chip(kotlin.String)".hashCode()
  private val cardKey = "ext.Card(kotlin.String,kotlin.Int)".hashCode()
  private val screenKey = "demo.Screen()".hashCode()

  private fun compileLib(dir: String, sources: Map<String, String>): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "ext-lib",
      sources = sources,
      pluginOptions = emptyList(), // the lib compiles with the plugin inert (flags off)
    )

  private fun compileApp(
    dir: String,
    lib: K2PluginCompiler.Result,
    sources: Map<String, String>,
    pluginOptions: List<String>,
  ): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "app-ui",
      sources = sources,
      pluginOptions = pluginOptions,
      extraClasspath = listOf(lib.classesDir),
    )

  /** Concatenated ISO-8859-1 bytecode text of every emitted class (registrar + facades). */
  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  /** Big-endian 4-byte `CONSTANT_Integer` probe (the [ExitRegistrarSynthesisTest] id-contract technique). */
  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  @Test fun `blanket registers eligible external called composables under the source-fqName funKey`() {
    val lib = compileLib("x1-lib", runtimeSources + sentinelSource + libSource)
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp(
      "x1-app",
      lib,
      runtimeSources + sentinelSource + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    // The eligible external leaf is registered under the source fqName key (facade class climbed), the
    // exact id the producer bakes into an OP_INVOKE_COMPOSABLE[_STACK] op.
    assertTrue("Chip must be registered under ext.Chip(kotlin.String)", containsIntConstant(text, chipKey))
    assertFalse(
      "Chip must NOT be keyed by the JVM facade-class fqName (the producer's contract is the source fqName)",
      containsIntConstant(text, chipFacadeKey),
    )
    // The `$default`-carrying external is registered too (the sentinel machinery is on this classpath, so
    // the stored invoker carries the runtime mask).
    assertTrue("Card (defaulted) must be registered under ext.Card(kotlin.String,kotlin.Int)", containsIntConstant(text, cardKey))
    // The module's own blanket registration is untouched alongside the externals.
    assertTrue("the module-own Screen must still be registered", containsIntConstant(text, screenKey))
    // The ineligible externals are not registered (quiet skips).
    // `ext.Generic(t: T)` is refused for its bare-`T` value param (`typeParamsErasable`), whose funKey
    // signature component is `?`, not the call site's `kotlin.String`. `"ext.Generic(?)"` is the real key
    // (`composableFunKeyString`'s unresolvable-class fallback); probing `"ext.Generic(kotlin.String)"`, an id
    // production never computes, could not fail even with the generic gate deleted.
    assertTrue(
      "a bare-`T` generic external registers under the identity token",
      containsIntConstant(text, "ext.Generic(?0)".hashCode()),
    )
    assertFalse("an un-lowered external must be skipped", containsIntConstant(text, "ext.NotLowered(kotlin.String)".hashCode()))
    assertFalse("a non-Unit external must be skipped", containsIntConstant(text, "ext.NonUnit()".hashCode()))
    assertFalse("a member external must be skipped", containsIntConstant(text, "ext.Holder.Member()".hashCode()))
  }

  @Test fun `defaulted external without the sentinel on the classpath is skipped - undefaulted one still registers`() {
    // Older runtime: no HotSwanDefaultOmitted ⇒ a `$default`-carrying external cannot be mask-served (an
    // omitted-arg sentinel would CCE at render), so Card is skipped (its stream then install-rejects,
    // baseline kept) while the no-default Chip still registers.
    val lib = compileLib("x1-nosent-lib", runtimeSources + libSource)
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    val app = compileApp(
      "x1-nosent-app",
      lib,
      runtimeSources + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    val text = allEmittedText(app)
    assertTrue("Chip (no defaults) must still be registered", containsIntConstant(text, chipKey))
    assertFalse("Card ($/default) must be skipped without the sentinel", containsIntConstant(text, cardKey))
  }

  @Test fun `marker mode does not register external called composables`() {
    val lib = compileLib("x1-marker-lib", runtimeSources + sentinelSource + libSource)
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)
    // injectReloadAdapter (marker mode, no blanket): external discovery is off.
    val app = compileApp(
      "x1-marker-app",
      lib,
      runtimeSources + sentinelSource + appSource,
      pluginOptions = listOf("injectReloadAdapter=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val text = allEmittedText(app)
    assertFalse("marker mode must NOT register external callees", containsIntConstant(text, chipKey))
    assertFalse("marker mode must NOT register external callees", containsIntConstant(text, cardKey))
  }
}
