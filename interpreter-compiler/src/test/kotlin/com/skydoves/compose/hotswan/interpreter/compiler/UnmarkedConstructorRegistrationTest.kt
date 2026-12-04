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
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The registrar half of unmarked-constructor registration. A constructor called in a composable body is
 * registered whether or not its class carries a stability marker, since the compiled body runs the same constructor at
 * the same point. A generic class, and a constructor taking a `@Composable` function (lowered here to
 * `Function2<Composer, Int, Unit>`), still register nothing. Invokers are found by what they construct, read with ASM.
 */
class UnmarkedConstructorRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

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
      annotation class Stable
      annotation class Immutable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) {}
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  private val appSource = "Screen.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Immutable

    @Immutable class Marked(val v: Int)
    data class Item(val title: String, val now: Boolean = false)
    class Holder<T>(val value: T)
    class Slot(val content: (Composer, Int) -> Unit)

    @Composable
    fun Screen(`${'$'}composer`: Composer, content: (Composer, Int) -> Unit) {
      Marked(1)
      Item("a")
      Holder(1)
      Slot(content)
    }
  """

  private fun constructingInvokers(r: K2PluginCompiler.Result, owner: String): Int =
    r.emittedClassInternalNames()
      .filterNot { it == owner }
      .mapNotNull { r.bytesOf(it) }
      .flatMap { ClassNode().also { n -> ClassReader(it).accept(n, 0) }.methods }
      .filter { it.desc.contains("[Ljava/lang/Object;") }
      .count { m ->
        m.instructions.any { insn ->
          insn is MethodInsnNode && insn.opcode == Opcodes.INVOKESPECIAL && insn.owner == owner && insn.name == "<init>"
        }
      }

  private fun containsIntConstant(text: String, value: Int): Boolean = text.contains(
    String(
      byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()),
      Charsets.ISO_8859_1,
    ),
  )

  @Test fun `an unmarked constructor registers, a generic or composable-typed one does not`() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("unmarked-ctor"),
      moduleName = "app-ui",
      sources = runtimeSources + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val text = app.emittedClassInternalNames().mapNotNull { app.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

    assertEquals("a marked class registers, as before", 1, constructingInvokers(app, "demo/Marked"))
    assertEquals("an unmarked data class registers", 1, constructingInvokers(app, "demo/Item"))
    assertTrue(
      "under the id the producer emits",
      containsIntConstant(text, "demo.Item.<init>(kotlin.String,kotlin.Boolean)".hashCode()),
    )
    assertEquals("a generic class does not", 0, constructingInvokers(app, "demo/Holder"))
    assertEquals("a constructor taking a composable function does not", 0, constructingInvokers(app, "demo/Slot"))
  }
}
