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
 * Registrar half of the vm-acquisition family (`VM_ACQUISITION_CALLEES`).
 *
 * Acquisition callees are a curated `(packageFq, callableName)` table: a call site of a curated callee
 * inside a lowered composable must produce one per-call-site specialized `HotSwanValueExitRegistry`
 * registration under the producer-mirrored id `"<fq><t1[,t2]>(<supplied source indices ascending>)"`. What
 * this pins (via the id ints in the emitted registrar bytecode, the same constant-pool approach as
 * [CuratedValueExitPoolTest]):
 *
 *  1. the all-omitted specialization registers under `"<fq><T>()"`;
 *  2. the supplied-index basis is the source param index (`key` = source index 1 of the real androidx
 *     `viewModel` param order), the same indices whose complement the invoker bakes into the `$default`
 *     mask, so this int moving means a silently different VM construction;
 *  3. a byte-shape-identical callee in a non-curated package registers nothing (the curated table is the
 *     admission, mirroring the producer side);
 *  4. the callee is consumed in its Compose-lowered shape (`$composer` present, omissions bridged by the
 *     `$default` word), which is how it resolves on Kotlin/Native.
 */
class VmAcquisitionRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** Minimal runtime: the markers, `Composer`, and the two registries the fill consults. */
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
   * The acquisition callees in their Compose-lowered shape (`$composer`/`$changed`/`$default` appended,
   * user-param defaults stripped into the callee's own `startDefaults`, hand-modelled here with inert
   * `= null` defaults so a source call site can omit): exactly how the real
   * `androidx.lifecycle.viewmodel.compose.viewModel` resolves on the Kotlin/Native leg, the one shape the
   * collection admits (a metadata-shape/composer-less resolution is a graceful skip). Non-inline: the inline
   * variant is native-gated (unset-arg omissions crash the JVM backend) and so is untestable in this
   * harness. Plus the byte-shape-identical non-curated control.
   */
  private val vmSources = mapOf(
    "LifecycleViewModelCompose.kt" to """
      package androidx.lifecycle.viewmodel.compose
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      @Composable
      fun <VM> viewModel(
        viewModelStoreOwner: Any? = null,
        key: String? = null,
        factory: Any? = null,
        extras: Any? = null,
        `${'$'}composer`: Composer? = null,
        `${'$'}changed`: Int = 0,
        `${'$'}default`: Int = 0,
      ): VM = throw UnsupportedOperationException(
        "stub ${'$'}viewModelStoreOwner ${'$'}key ${'$'}factory ${'$'}extras ${'$'}{`${'$'}composer`} " +
          "${'$'}{`${'$'}changed`} ${'$'}{`${'$'}default`}",
      )
    """,
    "FakeViewModelCompose.kt" to """
      package my.fake
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer
      @Composable
      fun <VM> viewModel(
        key: String? = null,
        `${'$'}composer`: Composer? = null,
        `${'$'}changed`: Int = 0,
        `${'$'}default`: Int = 0,
      ): VM = throw UnsupportedOperationException("stub ${'$'}key ${'$'}{`${'$'}composer`} ${'$'}{`${'$'}changed`} ${'$'}{`${'$'}default`}")
    """,
  )

  /** A hand-lowered composable (the `${'$'}composer` param is the collection-scope gate) calling all three. */
  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.lifecycle.viewmodel.compose.viewModel

    class DemoVm
    class DemoVm2
    class DemoVm3
    class WrapVm<T>
    class WrapOk<T>
    private class PrivateVm
    fun sink(s: Any?) {}

    @Composable
    fun Screen(`${'$'}composer`: Composer) {
      sink(viewModel<DemoVm>(key = "k"))
      sink(viewModel<DemoVm2>())
      sink(viewModel<PrivateVm>()) // a FILE-PRIVATE type arg — baking it breaks the klib link → decline
      // a NESTED file-private classifier under a VISIBLE head — the registrar bakes the FULL IrType,
      // so the visibility walk must recurse; a head-only gate admitted this and broke the baseline link.
      sink(viewModel<WrapVm<PrivateVm>>())
      // the nested-VISIBLE control: the recursive walk must not over-reject a fully-visible tree.
      sink(viewModel<WrapOk<DemoVm>>())
      sink(my.fake.viewModel<DemoVm>(key = "k"))
      // the KN-real shape: the lowering MATERIALIZES every omitted arg (all four supplied here) and the
      // SOURCE omissions survive only in the `${'$'}default` mask — 13 = 0b1101 = params 0,2,3 omitted, so
      // suppliedness must derive {1} (the producer's vantage), never {0,1,2,3} (argument-nullness).
      sink(
        viewModel<DemoVm3>(
          viewModelStoreOwner = null, key = "k", factory = null, extras = null,
          `${'$'}default` = 13,
        ),
      )
    }
  """

  // ── The producer-mirrored id contract, `"<fq><t1[,t2]>(<supplied source indices ascending>)"`.
  private val keySuppliedId =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm>(1)".hashCode()
  private val allOmittedId =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm2>()".hashCode()
  private val foreignId = "my.fake.viewModel<demo.DemoVm>(0)".hashCode()
  private val maskDerivedId =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm3>(1)".hashCode()
  private val maskIgnoredWrongId =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm3>(0,1,2,3)".hashCode()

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

  @Test fun `a curated vm-acquisition call site registers its per-site specialization — a non-curated one does not`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("vm-acq"),
      moduleName = "app-ui",
      sources = runtimeSources + vmSources + mapOf(appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.messages.takeLast(25)}", app.exitOk)
    val emitted = allEmittedText(app)

    assertTrue(
      "the SUPPLIED-key specialization must register under the SOURCE-index id `<demo.DemoVm>(1)` " +
        "($keySuppliedId) — `key` is source param 1 of the real androidx viewModel order; a lowered-index " +
        "or name basis moves this int and silently constructs a different VM",
      containsIntConstant(emitted, keySuppliedId),
    )
    assertTrue(
      "the ALL-OMITTED specialization must register under `<demo.DemoVm2>()` ($allOmittedId)",
      containsIntConstant(emitted, allOmittedId),
    )
    assertFalse(
      "a byte-shape-identical acquisition fn in a NON-curated package must register NOTHING — the curated " +
        "table is the admission; registering it would be a mechanism admission",
      containsIntConstant(emitted, foreignId),
    )
    assertFalse(
      "a FILE-PRIVATE VM type argument must register NOTHING — its klib IdSignature is file-local, so a " +
        "reference from the synthesized registrar file fails serialization at the framework link " +
        "(a private screen ViewModel is the common case)",
      containsIntConstant(
        emitted,
        "androidx.lifecycle.viewmodel.compose.viewModel<demo.PrivateVm>()".hashCode(),
      ),
    )
    // The nested-generic private case: `viewModel<WrapVm<PrivateVm>>()` has a visible head classifier, but
    // the invoker bakes the full IrType, and the nested file-local signature breaks the baseline framework
    // link, so the recursive visibility walk must register nothing for it…
    assertFalse(
      "a NESTED file-private classifier under a visible head (`WrapVm<PrivateVm>`) must register NOTHING " +
        "— the generated registrar bakes the full IrType, and the nested file-local klib signature breaks " +
        "the baseline framework link (the top-level private failure one level down)",
      containsIntConstant(
        emitted,
        "androidx.lifecycle.viewmodel.compose.viewModel<demo.WrapVm>()".hashCode(),
      ),
    )
    // …while a fully visible nested generic keeps its per-site specialization (no over-rejection).
    assertTrue(
      "a fully-visible nested generic (`WrapOk<DemoVm>`) must still register its specialization — the " +
        "recursive walk declines only trees that actually hide a non-visible classifier",
      containsIntConstant(
        emitted,
        "androidx.lifecycle.viewmodel.compose.viewModel<demo.WrapOk>()".hashCode(),
      ),
    )
    // The mask oracle: with every arg materialized (the Kotlin/Native lowering shape) and `$default` = 13,
    // suppliedness must come from the mask ({1}), never from argument-nullness ({0,1,2,3}); the latter keys a
    // specialization the producer never emits (split-brain id, rejected at install on device).
    assertTrue(
      "the mask-derived specialization `<demo.DemoVm3>(1)` ($maskDerivedId) must be registered — " +
        "suppliedness must be read from the \$default word, the only signal that survives arg " +
        "materialization",
      containsIntConstant(emitted, maskDerivedId),
    )
    assertFalse(
      "the argument-nullness id `<demo.DemoVm3>(0,1,2,3)` ($maskIgnoredWrongId) must NOT be registered — " +
        "it is the split-brain key the producer never emits",
      containsIntConstant(emitted, maskIgnoredWrongId),
    )
  }
}
