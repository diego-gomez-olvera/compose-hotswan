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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [AccessorSiblingTest]'s callable-reference boundary, compiled on the ceiling Kotlin line.
 *
 * Kotlin 2.5's Fir2Ir builds every callable reference as an `IrRichFunctionReference` before the IR plugins run,
 * where 2.3 and 2.4 still hand them an `IrFunctionReference` (or an adapted block around one). A guard that only
 * matched the old node let every `::privateFun` holder into the sibling on 2.5: three methods more were rewritten
 * in the same source, with accessors and reference classes on the sibling that no device run has covered. Each
 * shape here must get the verdict [AccessorSiblingTest] pins on the catalog line, in both directions: kept native
 * where 2.4 keeps it native, siblinged where 2.4 siblings it.
 */
class CeilingAccessorSiblingTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """

  private fun compileOnCeiling(dir: String, source: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      ceiling = true,
      workDir = tmp.newFolder(dir),
      moduleName = dir,
      sources = mapOf("Interpreter.kt" to interpreterStub, "Vm.kt" to source),
      hotswanPluginOptions = listOf("dispatchRewriteEnabled=true", "instrumentObjects=true"),
    )
    assertTrue("compile of $dir must succeed: ${r.pluginLog}", r.exitOk && r.errors.isEmpty())
    return r
  }

  private fun siblingMethods(r: RealComposeK2Compiler.Result, internalName: String): List<String> {
    val bytes = requireNotNull(r.bytesOf(internalName)) {
      "$internalName was not emitted; emitted = ${r.emittedClassInternalNames()}"
    }
    return ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }.methods.map { it.name }
  }

  @Test fun `the fixtures are compiled by the ceiling Kotlin`() {
    val r = compileOnCeiling(
      "control",
      """
        package vm
        class DetailsViewModel { fun plain(n: Int): Int = n + 1 }
      """,
    )
    assertEquals(
      RealComposeK2Compiler.ceilingKotlinVersion().split('.').take(2).joinToString("."),
      RealComposeK2Compiler.metadataVersionOf(r, "vm/DetailsViewModel"),
    )
    assertTrue("a control method is siblinged", "plain" in siblingMethods(r, "vm/DetailsViewModel_INTERP"))
  }

  @Test fun `a direct reference to a PRIVATE fun keeps its holder native, in a class and in an object`() {
    val r = compileOnCeiling(
      "direct",
      """
        package vm
        class DetailsViewModel {
          private var loadedName: String? = null
          fun retry() { loadedName?.let(::fetch) }
          fun plain(n: Int): Int = n + 1
          private fun fetch(name: String) { loadedName = name }
        }
        object Loader {
          private var last: String? = null
          fun retry() { last?.let(::fetch) }
          private fun fetch(name: String) { last = name }
        }
      """,
    )
    val sibling = siblingMethods(r, "vm/DetailsViewModel_INTERP")
    assertTrue("`retry` holds ::fetch and must stay native: $sibling", "retry" !in sibling)
    assertTrue("an unrelated method is still siblinged: $sibling", "plain" in sibling)
    val objectSibling = r.bytesOf("vm/Loader_INTERP")?.let { siblingMethods(r, "vm/Loader_INTERP") }
    assertTrue("`Loader.retry` must stay native: $objectSibling", objectSibling == null || "retry" !in objectSibling)
  }

  @Test fun `SAM-converted references to a PRIVATE fun keep their holders native`() {
    val r = compileOnCeiling(
      "sam",
      """
        package vm
        import kotlinx.coroutines.CoroutineScope
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.launch
        fun interface Sink { fun put(v: Int) }
        fun register(s: Sink) {}
        fun interface Clicker { fun click(x: Int) }
        fun interface Loader { suspend fun load(x: Int) }
        class WarehouseOperator(private val scope: CoroutineScope, private val snapshots: Flow<Int>) {
          private var last = 0
          fun start() { scope.launch { snapshots.collect(::onSnapshot) } }
          suspend fun drain() { snapshots.collect(::onSnapshot) }
          fun coerced() { register(::count) }
          fun plain(n: Int): Int = n + last
          private fun onSnapshot(value: Int) { last = value }
          private fun count(value: Int): Int { last = value; return value }
        }
        class Screen {
          private fun log(x: Int): Boolean = x > 0
          private fun many(vararg x: Int) { println(x.size) }
          fun expr(): Clicker = Clicker(::log)
          fun block(): Clicker { return Clicker(::log) }
          fun local(): Clicker { val c: Clicker = Clicker(::log); return c }
          fun spread(): Clicker = Clicker(::many)
          fun suspending(): Loader = Loader(::log)
          val getter: Clicker get() = Clicker(::log)
          fun plain(n: Int): Int = n + 1
        }
      """,
    )
    val operator = siblingMethods(r, "vm/WarehouseOperator_INTERP")
    for (m in listOf("start", "drain", "coerced")) {
      assertTrue("`$m` holds a SAM-converted ::private reference and must stay native: $operator", m !in operator)
    }
    assertTrue("an unrelated method is still siblinged: $operator", "plain" in operator)
    val screen = siblingMethods(r, "vm/Screen_INTERP")
    for (m in listOf("expr", "block", "local", "spread", "suspending", "getGetter")) {
      assertTrue("`$m` builds a SAM over a ::private reference and must stay native: $screen", m !in screen)
    }
    assertTrue("an unrelated method is still siblinged: $screen", "plain" in screen)
  }

  @Test fun `adapted references without a SAM conversion, and non-private references, are still siblinged`() {
    val r = compileOnCeiling(
      "siblinged",
      """
        package vm
        import kotlinx.coroutines.flow.Flow
        import kotlinx.coroutines.flow.map
        fun consume(f: (Int) -> Unit) {}
        open class Screen(private val source: Flow<Int>) {
          private var last = 0
          fun ui(): Flow<String> = source.map(::toUi)
          fun coerced() { consume(::count) }
          fun defaulted() { consume(::withDefault) }
          fun callsPrivate(x: Int) { count(x) }
          fun refsProtected() { consume(::prot) }
          fun refsPublic() { consume(::open2) }
          private fun toUi(v: Int): String = v.toString()
          private fun count(value: Int): Int { last = value; return value }
          private fun withDefault(value: Int, extra: Int = 0) { last = value + extra }
          protected fun prot(v: Int) { last = v }
          fun open2(v: Int) { last = v }
        }
      """,
    )
    val sibling = siblingMethods(r, "vm/Screen_INTERP")
    for (m in listOf("ui", "coerced", "defaulted", "callsPrivate", "refsProtected", "refsPublic")) {
      assertTrue("$m is siblinged on the catalog line and must be here too: $sibling", m in sibling)
    }
  }
}
