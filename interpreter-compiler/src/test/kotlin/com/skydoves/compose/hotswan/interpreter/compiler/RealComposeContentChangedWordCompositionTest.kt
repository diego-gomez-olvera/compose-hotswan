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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The generated EXIT invoker's `$changed` word, checked in a real `Recomposer`'s slot table.
 *
 * [ContentChangedWordTest] pins the literal this pass bakes into the generated EXIT invoker. What matters is
 * what the callee then does, and the callee is Compose's codegen, not ours. So this test never inspects a
 * `$changed` word at all. It composes the same callee twice as siblings in one real composition (once from a
 * compiled call site, once through the generated invoker) and reads the callee's own group slots back out of
 * the live `CompositionData`.
 *
 * With `$changed = 0` from the invoker, the callee's `else if ($changed and <slot mask> == 0)` guard is true,
 * so it runs `changedInstance(content)` and that call writes one extra slot (the interpreter's raw content
 * lambda) into the callee's own group, at index 1, i.e. before the callee's own `remember`. No gate on our side
 * can see that displacement, because every gate compares the edited composable's slots, not its callee's, and
 * it cannot be compensated for either: the slot is written by the callee into the callee's own group after our
 * call has already returned.
 *
 * With the correct word the two paths are equal, down to the slot types. The remaining asymmetry between them
 * is the content region, which is inherent (a compiled call site passes a `ComposableLambdaImpl` with its own
 * restart scope, the interpreter passes a raw lambda that opens no group), so this test scopes itself to the
 * callee's own slots, the quantity that can diverge.
 *
 * The callee's group is found by identity (the `remember`ed token it records), never by a hard-coded group
 * key, so it stays correct if Compose renumbers anything.
 */
class RealComposeContentChangedWordCompositionTest {

  @get:Rule val tmp = TemporaryFolder()

  private var harnessClass: Class<*>? = null

  @After fun disposeComposition() {
    harnessClass?.let { it.getField("INSTANCE").get(null).let { h -> it.getMethod("dispose").invoke(h) } }
    harnessClass = null
  }

  /**
   * The shipped stub with one change: `registerContent` records the invoker instead of discarding it. That is
   * the only way the fixture can reach the generated invoker: its registrar class name carries a module hash,
   * so the fixture cannot name it, but the registry it fills is a fixed symbol.
   */
  private val recordingRuntime: Map<String, String> = RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, v) ->
    v.replace(
      "fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}",
      "@JvmField val contentInvokers: LinkedHashMap<Int, Any> = LinkedHashMap()\n" +
        "        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) " +
        "{ contentInvokers[id] = invoker }",
    )
  }

  private val fixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.tooling.CompositionData
    import androidx.compose.runtime.tooling.CompositionGroup
    import com.skydoves.compose.hotswan.reload.ComposableThunk
    import com.skydoves.compose.hotswan.reload.HotSwanExitRegistry
    import kotlin.coroutines.EmptyCoroutineContext

    object Recorder {
      /** One `remember`ed token per Container instance, in composition order — the group IDENTITY probe. */
      @JvmField val tokens: ArrayList<Any> = ArrayList()
    }

    // The EXIT target under test: one memoized `@Composable` lambda parameter, and one own `remember` sitting
    // right behind the slot the extra `changedInstance(content)` write would take.
    @ComposableThunk
    @Composable
    fun Container(content: @Composable () -> Unit) {
      val token = remember { Any() }
      Recorder.tokens.add(token)
      content()
    }

    @Composable
    fun ProbeHost() {
      // 1. The COMPILED call site — the control. The compiler memoizes the lambda and supplies non-zero bits.
      Container { }
      // 2. The SAME callee through the generated invoker, which is the one call the runtime cannot influence:
      //    the `changed` argument passed here is the INVOKER's own, and it is unused on every path — the word
      //    the callee sees is the literal `ComposableThunkInjector.buildComposableCall` baked in.
      val invoker = HotSwanExitRegistry.contentInvokers.values.first()
      @Suppress("UNCHECKED_CAST")
      (invoker as (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit)(
        emptyArray(), { _, _ -> }, currentComposer, 0,
      )
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    // A headless REAL-Compose composition, in the FIXTURE because only the fixture compiles against the real
    // `androidx.compose.runtime`; the test drives it reflectively through the child class loader.
    object Harness {
      @JvmField var data: CompositionData? = null

      /** Every group's OWN slot values, in composition order — the raw values, so identity still works. */
      @JvmField val ownSlots: ArrayList<ArrayList<Any?>> = ArrayList()

      private var composition: ControlledComposition? = null

      fun start() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        c.setContent {
          data = currentComposer.compositionData
          ProbeHost()
        }
        collect(requireNotNull(data) { "no CompositionData captured" }.compositionGroups)
      }

      private fun collect(groups: Iterable<CompositionGroup>) {
        for (g in groups) {
          val slots = ArrayList<Any?>()
          for (s in g.data) slots.add(s)
          ownSlots.add(slots)
          collect(g.compositionGroups)
        }
      }

      fun dispose() {
        composition?.dispose()
        composition = null
      }
    }
  """

  /** Compile, run the generated registrar, compose once, and hand back the two Container groups' own slots. */
  private fun composeAndMeasure(): Pair<List<Any?>, List<Any?>> {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("changed-word-composition"),
      moduleName = "changedwordcomposition",
      sources = recordingRuntime + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("injectReloadAdapter=true"),
      // The fixture inlines `remember` from the shipped (JVM-11) Compose runtime.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    val loader = RealComposeK2Compiler.classLoaderFor(r)
    // Anti-vacuity #1: the registrar must exist and must have filled the content map, or the fixture's
    // `contentInvokers.values.first()` would throw and this test would be measuring nothing.
    val registrarInternal = r.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
      ?: error("no generated EXIT registrar in ${r.emittedClassInternalNames()}")
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    registrarClass.declaredMethods
      .single { it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name }
      .also { it.isAccessible = true }.invoke(null)

    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanExitRegistry")

    @Suppress("UNCHECKED_CAST")
    val invokers = registryClass.getField("contentInvokers")
      .get(registryClass.getField("INSTANCE").get(null)) as Map<Int, Any>
    assertEquals("exactly one content EXIT invoker must be registered, got $invokers", 1, invokers.size)

    val harness = loader.loadClass("demo.Harness").also { harnessClass = it }
    harness.getMethod("start").invoke(harness.getField("INSTANCE").get(null))

    val recorder = loader.loadClass("demo.Recorder")

    @Suppress("UNCHECKED_CAST")
    val tokens = recorder.getField("tokens").get(recorder.getField("INSTANCE").get(null)) as List<Any>
    // Anti-vacuity #2: both call sites must have actually run the callee body.
    assertEquals("both the compiled and the invoker call site must have composed Container: $tokens", 2, tokens.size)

    @Suppress("UNCHECKED_CAST")
    val groups = harness.getField("ownSlots").get(harness.getField("INSTANCE").get(null)) as List<List<Any?>>
    // The callee's group is the one holding its `remember`ed token: identity, never a group key.
    val compiled = groups.single { slots -> slots.any { it === tokens[0] } }
    val viaInvoker = groups.single { slots -> slots.any { it === tokens[1] } }
    return compiled to viaInvoker
  }

  private fun types(slots: List<Any?>): List<String> = slots.map { it?.javaClass?.simpleName ?: "null" }

  @Test fun `the callee's own slots are identical whether it is called compiled or through the invoker`() {
    val (compiled, viaInvoker) = composeAndMeasure()
    // The main assertion. With a wrong `$changed` word: compiled = [RecomposeScopeImpl, Object],
    // via the invoker = [RecomposeScopeImpl, Function2, Object].
    assertEquals(
      "the generated invoker must cost the callee NOTHING: forwarding `ParamState.Different` for the " +
        "memoized content parameter is what stops the callee running `changedInstance(content)` and writing " +
        "its extra own slot. compiled=${types(compiled)} viaInvoker=${types(viaInvoker)}",
      types(compiled),
      types(viaInvoker),
    )
  }

  @Test fun `the interpreter's raw content lambda never lands in the callee's own slots`() {
    val (compiled, viaInvoker) = composeAndMeasure()
    // The mechanism, stated directly rather than inferred from a count: the extra slot would hold the content
    // lambda itself, and it must be absent from both sides.
    assertTrue(
      "CONTROL: a compiled call site never stores the content lambda in the callee's own slots: " +
        types(compiled),
      compiled.none { it is Function2<*, *, *> },
    )
    assertTrue(
      "the invoker path must not store the content lambda in the callee's own slots either: " +
        types(viaInvoker),
      viaInvoker.none { it is Function2<*, *, *> },
    )
  }

  @Test fun `the callee's own remember keeps the same slot index on both paths`() {
    val (compiled, viaInvoker) = composeAndMeasure()
    // The functional cost, isolated: an extra slot would displace the callee's own `remember` by one. The same
    // index on both paths is what makes a compiled -> interpreted reload preserve it rather than re-initialise it.
    val compiledIndex = compiled.indexOfFirst { it != null && it.javaClass == Any::class.java }
    val invokerIndex = viaInvoker.indexOfFirst { it != null && it.javaClass == Any::class.java }
    assertTrue("the compiled callee must hold its `remember`ed token: ${types(compiled)}", compiledIndex >= 0)
    assertEquals(
      "the callee's own `remember` must sit at the SAME own-slot index on both paths — a shift by one is " +
        "exactly how the first compiled -> interpreted reload would reset it. " +
        "compiled=${types(compiled)} viaInvoker=${types(viaInvoker)}",
      compiledIndex,
      invokerIndex,
    )
  }
}
