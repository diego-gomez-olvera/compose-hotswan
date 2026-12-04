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

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The curated value-exit candidate pool (`curatedValueExitPool`) prefers the module's own call sites.
 *
 * Every curated value-exit resolver (`collectAsState*` / `stringResource` / `painterResource` /
 * `animate*AsState`) verifies its target is lowered by requiring a `$composer` parameter. Resolved from the
 * classpath via `pluginContext.referenceFunctions`, a dependency `@Composable` arrives in its un-lowered
 * metadata shape (Compose's `$composer`/`$changed`/`$default` words are appended by an IR lowering and are not
 * part of the signature the linker resolves by), so the guard would reject the whole family, no value exit
 * would be registered, and any body containing one of those call sites would emit an op-14 against an
 * unregistered id, taking its entire op-stream down at install.
 *
 * The resolvers therefore take the module's own post-lowering call-site pool first (a symbol harvested there
 * is lowered by construction), and fall back to the classpath only when the module has no call site.
 *
 * A JVM jar's metadata is its declaration, so this harness cannot reproduce the metadata-vs-IR divergence
 * itself; that half is only observable on a real Kotlin/Native compile. What this test pins is the other half
 * of the contract, that the call-site pool is genuinely preferred, using the one divergence the harness can
 * express: an overload set. `animate*AsState` ships several overloads, and two of them can both satisfy the
 * spec's shape predicate; the classpath pool then hands the resolver two matches, its `singleOrNull` overload
 * discriminator returns null and nothing is registered. The call-site pool contains only the overload the
 * module actually calls, so it resolves.
 */
class CuratedValueExitPoolTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime: the markers, `Composer`, the exit registry, and the value-exit registry. */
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

  /**
   * The "animation library": two hand-lowered `animateFloatAsState` overloads that both satisfy the curated
   * spec's shape predicate (no receivers, first source param `kotlin.Float`, ≥2 source params, carrying both
   * a `$composer` and a `$default` word). Only one of them is ever called by the app.
   */
  private val libSources = mapOf(
    "Anim.kt" to """
      package androidx.compose.animation.core
      import androidx.compose.runtime.Composer
      class AnimState
      fun animateFloatAsState(
        targetValue: Float,
        animationSpec: Int,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): AnimState = AnimState()
      fun animateFloatAsState(
        targetValue: Float,
        label: String,
        `${'$'}composer`: Composer,
        `${'$'}changed`: Int,
        `${'$'}default`: Int,
      ): AnimState = AnimState()
    """,
  )

  /** The app calls exactly one of the two overloads. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    fun sink(s: Any?) {}
    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      sink(androidx.compose.animation.core.animateFloatAsState(1.0f, "tag", `${'$'}composer`, 0, 0))
    }
  """

  /** The op-14 id contract, mirrored from `ANIMATE_AS_STATE_EXITS`: `"<pkg>.<name>(<targetFq>)"`. */
  private val animateFloatId =
    "androidx.compose.animation.core.animateFloatAsState(kotlin.Float)".hashCode()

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

  @Test fun `a curated value EXIT resolves through the CALL SITE when the classpath overload set is ambiguous`() {
    val lib = K2PluginCompiler.compile(
      workDir = tmp.newFolder("vx-lib"),
      moduleName = "anim-lib",
      sources = runtimeSources + libSources,
      pluginOptions = emptyList(), // the lib compiles with the plugin inert
    )
    assertTrue("lib compile must succeed: ${lib.errors}", lib.exitOk)

    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("vx-app"),
      moduleName = "app-ui",
      sources = runtimeSources + mapOf(appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
      extraClasspath = listOf<File>(lib.classesDir),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)

    assertTrue(
      "the curated value EXIT must be registered from the CALL-SITE pool — the classpath pool holds two " +
        "shape-matching overloads, so its `singleOrNull` discriminator resolves nothing and the id would " +
        "be missing, rejecting every op-stream that references it",
      containsIntConstant(allEmittedText(app), animateFloatId),
    )
  }
}
