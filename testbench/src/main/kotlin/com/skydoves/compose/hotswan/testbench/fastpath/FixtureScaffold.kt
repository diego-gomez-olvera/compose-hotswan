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
package com.skydoves.compose.hotswan.testbench.fastpath

/**
 * A second channel next to the tree: the fixture writes it and the oracles read it, which shows whether an installed
 * body ran even when the tree did not change. In the host's classloader, so base and delta share one field.
 */
public object FixtureSink {
  @JvmStatic
  public var line: String = ""
}

/** The sources generated around a fixture per session: the reload runtime and the composition host. */
internal object FixtureScaffold {

  /** The generated shim's simple name; the session drives this class reflectively. */
  const val HOST_CLASS: String = "TestbenchFastPathHost"

  /** The staged file name of the shim, so it can be excluded from the delta compile. */
  const val HOST_FILE: String = "__TestbenchFastPathHost.kt"

  /** The staged file name of the runtime, so it too is compiled once, into the base. */
  const val RUNTIME_FILE: String = "__HotSwanRuntime.kt"

  /**
   * A JVM stand-in for `hotswan-ios`'s `HotSwanBlocks` runtime, which this build cannot see. It keeps what matters:
   * `blockFor` reads the key's generation (how an install reaches the live composition), `installNative` bumps it and
   * enforces the arity ceiling, and every parameter name matches what `ReloadableAdapterInjector` and
   * `DeltaInstallEntryInjector` bind by name. Similar to `RealComposeK2Compiler`'s stub on purpose: neither module sees
   * the other's test sources.
   */
  val runtimeSource: String = """
    package com.skydoves.compose.hotswan.reload

    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.mutableStateOf

    annotation class ComposableThunk
    annotation class HotSwanExitRegistrarFn
    annotation class Reloadable
    object HotSwanDefaultOmitted

    object HotSwanExitRegistry {
      fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
      fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      fun registerScopedContent(id: Int, invoker: (Array<Any?>, (Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      fun registerMultiContent(id: Int, invoker: (Array<Any?>, Array<Any?>, Composer, Int) -> Unit) {}
      fun registerScoped2Content(id: Int, invoker: (Array<Any?>, (Any?, Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
    }

    object HotSwanValueExitRegistry {
      fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}
    }

    object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }

    object HotSwanLambdaRegistry {
      @JvmField val registered: LinkedHashMap<Int, (Array<Any?>) -> Any?> = LinkedHashMap()
      fun register(id: Int, factory: (Array<Any?>) -> Any?) { registered[id] = factory }
    }

    object HotSwanBlocks {
      @JvmField val installed: LinkedHashMap<Int, Any> = LinkedHashMap()
      @JvmField val generations: LinkedHashMap<Int, MutableState<Int>> = LinkedHashMap()
      @JvmField val recorded: ArrayList<Int> = ArrayList()
      @JvmField val nativeInstalls: ArrayList<Int> = ArrayList()

      fun genFor(key: Int): MutableState<Int> = generations.getOrPut(key) { mutableStateOf(0) }

      fun blockFor(key: Int, baseline: Any): Any {
        genFor(key).value // subscribe THIS key's generation to the composing scope
        return installed[key] ?: baseline
      }

      fun installBlock(key: Int, block: Any) {
        installed[key] = block
        genFor(key).value++
      }

      fun installNative(key: Int, block: Any, valueParamCount: Int = 1, gated: Boolean = true): Boolean {
        if (valueParamCount > 18) return false
        nativeInstalls.add(key)
        installBlock(key, block)
        return true
      }

      fun recordComposition(key: Int, composer: Composer) { recorded.add(key) }

      @Suppress("UNCHECKED_CAST")
      fun consultValue(key: Int, args: Array<Any?>, c: Any): Array<Any?>? {
        genFor(key).value
        val block = installed[key] ?: return null
        val composer = c as Composer
        val r = when (args.size) {
          0 -> (block as (Composer, Int) -> Any?)(composer, 0)
          1 -> (block as (Any?, Composer, Int) -> Any?)(args[0], composer, 0)
          2 -> (block as (Any?, Any?, Composer, Int) -> Any?)(args[0], args[1], composer, 0)
          else -> return null
        }
        return arrayOf(r)
      }
    }
  """.trimIndent()

  /**
   * The composition host, compiled into the fixture's package (a `@Composable` call needs a lowered `$composer`) and driven
   * reflectively. Accessors return only primitives and strings across the classloader boundary. Compiled into the base
   * only, so the composition survives every cycle.
   */
  fun hostSource(fixturePackage: String, rootComposable: String): String = """
    package $fixturePackage

    import com.skydoves.compose.hotswan.testbench.Harness as ComposeHarness
    import com.skydoves.compose.hotswan.testbench.Mark
    import com.skydoves.compose.hotswan.testbench.Work
    import com.skydoves.compose.hotswan.testbench.fastpath.FixtureSink

    object $HOST_CLASS {
      private val harness = ComposeHarness(render = { FixtureSink.line }) { $rootComposable() }
      private var mark: Mark? = null
      private var swap: Work? = null
      private var work: Work? = null

      fun start() { harness.start() }

      /** Freeze every oracle's "before" reading. Must be called BEFORE the delta entry installs. */
      fun mark() { mark = harness.mark() }

      /**
       * PHASE 1 — settle to an OBSERVED fixed point and spend the mark on what the BLOCK SWAP
       * alone reached. Returns the pumps spent.
       */
      fun measureSwap(): Int {
        val pumps = harness.settle()
        swap = harness.workSince(mark!!)
        work = swap
        return pumps
      }

      /**
       * PHASE 2 — the product's own forced invalidation on top, re-spending the SAME mark so
       * [report] describes the whole cycle. Returns the force verdict.
       */
      fun forceAndMeasure(): String {
        val verdict = harness.forceRecompose()
        harness.settle()
        work = harness.workSince(mark!!)
        return verdict
      }

      fun swapTreeChanges(): List<String> = swap!!.tree.changes
      fun swapBodyRuns(): Int = swap!!.bodyRuns
      fun swapHappened(): Boolean = swap!!.happened
      fun swapReport(): String = swap!!.report()

      fun treeDump(): String = harness.treeDump()
      fun applierOps(): List<String> = harness.applier.ops.toList()
      fun pumpLog(): List<String> = harness.pumpLog.toList()
      fun report(): String = work!!.report()
      fun happened(): Boolean = work!!.happened
      fun bodyRuns(): Int = work!!.bodyRuns
      fun treeChanges(): List<String> = work!!.tree.changes
      fun unified(): String = work!!.tree.unified()
      fun groupDelta(): Int = work!!.groups.delta
      fun keyDelta(): String = work!!.groups.keyDelta.toString()
      fun stateReplaced(): Int = work!!.state.replaced.size
      /** The TYPE of every replaced slot — `replaced` is a count, and a count cannot be diagnosed. */
      fun stateReplacedTypes(): List<String> = work!!.state.replaced.map { it.second.type }
      fun stateRemoved(): Int = work!!.state.removed.size
      fun provenKept(): Int = work!!.state.provenKept.size
      fun renderedBefore(): String = work!!.renderedBefore
      fun renderedAfter(): String = work!!.renderedAfter

      /** The subject keys whose ADAPTER SHELL ran. Empty ⇒ the composition was never adapted at all. */
      fun shellsThatRan(): List<Int> =
        com.skydoves.compose.hotswan.reload.HotSwanBlocks.recorded.toList()

      /** The subject keys a delta entry has installed into this live process, in call order. */
      fun nativeInstalls(): List<Int> =
        com.skydoves.compose.hotswan.reload.HotSwanBlocks.nativeInstalls.toList()

      fun dispose() { harness.dispose() }
    }
  """.trimIndent()
}
