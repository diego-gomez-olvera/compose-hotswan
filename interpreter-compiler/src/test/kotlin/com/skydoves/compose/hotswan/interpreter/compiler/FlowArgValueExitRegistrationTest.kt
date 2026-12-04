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
 * The registrar half of the Flow-receiver arg-carrying collect exits.
 *
 * A call site of `Flow<T>.collectAsStateWithLifecycle(initialValue, …)` inside a lowered composable must
 * produce one `HotSwanValueExitRegistry` registration under the producer-mirrored id
 * `"<pkg>.<name>(kotlinx.coroutines.flow.Flow,<initialParamToken>)"`. What this pins:
 *  1. the token is the `?<idx>` bare-type-parameter identity (`?0`: `initialValue: T` is the fn's first
 *     type parameter), never a shared `"?"` (which would cross-wire overloads) and never argument-derived;
 *  2. overload disjointness: the pool holds the StateFlow receiver-only sibling and, as in the real
 *     lifecycle-runtime-compose topology, two cold-Flow overloads under one name: the curated defaulted
 *     one (`lifecycleOwner = …`) and the required-`lifecycle:` one, whose id string is byte-identical.
 *     The resolver must pick exactly the defaulted overload via the spec's trailing declared-param pin; a
 *     `singleOrNull` over the un-pinned pool would register nothing (ambiguity skip, so false-covered
 *     while the producer emits the id);
 *  3. a baseline calling only the required-`lifecycle` overload registers nothing. Registering that
 *     overload under the shared id would make a defaulted-overload edit site run the wrong overload with a
 *     dead-placeholder `Lifecycle` (its non-defaulted param cannot be `$default`-masked), an NPE in
 *     composition; the producer mirror refuses the same sites (parity);
 *  4. resolution requires the lowered symbol (`$composer` + a `$default` bridge for the maskable trailing
 *     params), as in [CuratedValueExitPoolTest].
 */
class FlowArgValueExitRegistrationTest {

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
    "Flow.kt" to """
      package kotlinx.coroutines.flow
      interface Flow<out T>
      interface StateFlow<out T> : Flow<T> { val value: T }
    """,
    // The real declared trailing-param types: the spec pin compares against these fqs, so the stubs must
    // carry them (an `Any?`-typed hand stub would be indistinguishable from a foreign overload).
    "Lifecycle.kt" to """
      package androidx.lifecycle
      class LifecycleOwner
      class Lifecycle {
        enum class State { INITIALIZED, CREATED, STARTED, RESUMED }
      }
    """,
  )

  /**
   * The hand-lowered lifecycle-compose trio: the StateFlow receiver-only sibling and the real cold-Flow
   * overload pair (the curated defaulted one plus the required-`lifecycle:` one), all `$composer`-carrying,
   * the real overload topology under one name. The two Flow overloads share the id string
   * `"…(kotlinx.coroutines.flow.Flow,?0)"`, which is exactly the collision the spec pin exists for.
   */
  private val libSources = mapOf(
    "LifecycleCompose.kt" to """
      package androidx.lifecycle.compose
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      import androidx.lifecycle.Lifecycle
      import androidx.lifecycle.LifecycleOwner
      import kotlin.coroutines.CoroutineContext
      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.StateFlow
      class StateLike
      @Composable
      fun <T> StateFlow<T>.collectAsStateWithLifecycle(
        lifecycleOwner: LifecycleOwner? = null,
        minActiveState: Lifecycle.State? = null,
        context: CoroutineContext? = null,
        `${'$'}composer`: Composer? = null,
        `${'$'}changed`: Int = 0,
        `${'$'}default`: Int = 0,
      ): StateLike = StateLike()
      @Composable
      fun <T> Flow<T>.collectAsStateWithLifecycle(
        initialValue: T,
        lifecycleOwner: LifecycleOwner? = null,
        minActiveState: Lifecycle.State? = null,
        context: CoroutineContext? = null,
        `${'$'}composer`: Composer? = null,
        `${'$'}changed`: Int = 0,
        `${'$'}default`: Int = 0,
      ): StateLike = StateLike()
      @Composable
      fun <T> Flow<T>.collectAsStateWithLifecycle(
        initialValue: T,
        lifecycle: Lifecycle,
        minActiveState: Lifecycle.State? = null,
        context: CoroutineContext? = null,
        `${'$'}composer`: Composer? = null,
        `${'$'}changed`: Int = 0,
        `${'$'}default`: Int = 0,
      ): StateLike = StateLike()
    """,
  )

  /** A hand-lowered composable calling both cold-Flow overloads (the pool-ambiguity shape). */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.lifecycle.Lifecycle
    import androidx.lifecycle.compose.collectAsStateWithLifecycle
    import kotlinx.coroutines.flow.Flow

    fun sink(s: Any?) {}

    @Composable
    fun Screen(flow: Flow<Float>, lc: Lifecycle, `${'$'}composer`: Composer) {
      sink(flow.collectAsStateWithLifecycle(0.5f))
      sink(flow.collectAsStateWithLifecycle(0.5f, lc))
    }
  """

  /** A hand-lowered composable calling only the required-`lifecycle` overload (the wrong-overload shape). */
  private val wrongOverloadOnlyAppSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.lifecycle.Lifecycle
    import androidx.lifecycle.compose.collectAsStateWithLifecycle
    import kotlinx.coroutines.flow.Flow

    fun sink(s: Any?) {}

    @Composable
    fun Screen(flow: Flow<Float>, lc: Lifecycle, `${'$'}composer`: Composer) {
      sink(flow.collectAsStateWithLifecycle(0.5f, lc))
    }
  """

  private val flowArgId =
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?0)".hashCode()
  private val sharedTokenWrongId =
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?)".hashCode()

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

  @Test fun `a baseline calling BOTH cold-Flow overloads registers exactly the defaulted one — no ambiguity skip`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("flow-arg"),
      moduleName = "app-ui",
      sources = runtimeSources + libSources + mapOf(appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.messages.takeLast(20)}", app.exitOk)
    val emitted = allEmittedText(app)

    assertTrue(
      "the Flow-arg exit must register under the `?0` bare-TP-token id ($flowArgId) even with BOTH " +
        "cold-Flow overloads in the pool — the spec's trailing declared-param pin selects the DEFAULTED " +
        "overload deterministically; an un-pinned `singleOrNull` ambiguity-skipped and registered NOTHING " +
        "while the producer still emitted this id (false-covered install-reject)",
      containsIntConstant(emitted, flowArgId),
    )
    assertFalse(
      "the shared-`?` token id must NOT appear — a plain `?` collapses real overloads onto one key " +
        "(a cross-wire between overloads)",
      containsIntConstant(emitted, sharedTokenWrongId),
    )
  }

  @Test fun `a baseline calling ONLY the required-lifecycle overload registers NOTHING under the shared id`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("flow-arg-wrong-only"),
      moduleName = "app-ui",
      sources = runtimeSources + libSources + mapOf(wrongOverloadOnlyAppSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.messages.takeLast(20)}", app.exitOk)
    val emitted = allEmittedText(app)

    assertFalse(
      "with only the required-`lifecycle` overload in the pool, NOTHING may register under the shared id " +
        "($flowArgId): un-pinned resolution registered THAT overload, so a defaulted-overload edit site " +
        "ran the wrong overload with a dead-placeholder Lifecycle (non-defaulted → not maskable) and " +
        "NPE'd in composition; the producer refuses the same sites, so skipping here is parity, not loss",
      containsIntConstant(emitted, flowArgId),
    )
  }
}
