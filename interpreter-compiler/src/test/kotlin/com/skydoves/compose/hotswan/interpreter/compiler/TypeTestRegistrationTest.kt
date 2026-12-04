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
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The registrar half of the op-stream's type tests: every `is`, `!is` and `as?` in a composable body registers
 * `{ args -> args[0] is T }` under `"<classFq>.<is>()"` (`?` before the dot for a nullable `T`), the id
 * `OpStreamProducer.typeTestId` emits. A generic class is tested star-projected; a file-private class is not
 * registered, because the registrar's file cannot name it (the producer refuses the same test). Same two-stage real-K2
 * harness as [CtorArityLadderTest]; the invoker is found by what it does, an `INSTANCEOF` on the tested class.
 */
class TypeTestRegistrationTest {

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

    sealed class State {
      object Loading : State()
      class Content(val data: String) : State()
    }
    sealed class Res<out T> {
      class Ok<T>(val v: T) : Res<T>()
    }
    private class Hidden
    class Other
    fun sink(s: String?) {}

    @Composable
    fun Screen(state: State, r: Res<Int>, x: Any?, `${'$'}composer`: Composer) {
      if (state is State.Content) sink(state.data)
      if (state !is State.Loading) sink("ready")
      sink((state as? State.Content)?.data)
      if (r is Res.Ok) sink("ok")
      if (x is String?) sink("s")
      if (x is Hidden) sink("h")
      sink((x as? Other)?.toString())
    }

    // The tested type names the composable's own `T`, which the registrar's file cannot: tested star-projected.
    @Composable
    fun <T : Any> Gen(r: Res<T>, `${'$'}composer`: Composer) {
      if (r is Res.Ok) sink("ok")
    }
  """

  private fun compileApp(): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder("type-test-app"),
      moduleName = "app-ui",
      sources = runtimeSources + appSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )

  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  /** The generated `(Array<Any?>) -> Any?` invokers: the methods taking the `args` array, the user body excluded. */
  private fun invokers(r: K2PluginCompiler.Result): List<MethodNode> =
    r.emittedClassInternalNames()
      .mapNotNull { r.bytesOf(it) }
      .flatMap { ClassNode().also { n -> ClassReader(it).accept(n, 0) }.methods }
      .filter { m -> m.desc.contains("[Ljava/lang/Object;") && m.name != "Screen" }

  private fun MethodNode.instanceOfTargets(): List<String> =
    instructions.filterIsInstance<TypeInsnNode>().filter { it.opcode == Opcodes.INSTANCEOF }.map { it.desc }

  @Test fun `every is, not-is and safe cast in a composable body registers its type test under the producer id`() {
    val app = compileApp()
    assertTrue("app compile must succeed: ${app.errors}", app.exitOk)
    val text = app.emittedClassInternalNames().mapNotNull { app.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }
    for (id in listOf(
      "demo.State.Content.<is>()",
      "demo.State.Loading.<is>()",
      "demo.Res.Ok.<is>()",
      "kotlin.String?.<is>()",
      "demo.Other.<is>()",
    )) {
      assertTrue("$id must be registered", containsIntConstant(text, id.hashCode()))
    }
    assertFalse(
      "a file-private class is never registered: the registrar's file cannot name it",
      containsIntConstant(text, "demo.Hidden.<is>()".hashCode()),
    )
    val tested = invokers(app).flatMap { it.instanceOfTargets() }.toSet()
    assertEquals(
      "one invoker per tested class, each an INSTANCEOF of that class (the generic one erased)",
      setOf("demo/State${'$'}Content", "demo/State${'$'}Loading", "demo/Res${'$'}Ok", "java/lang/String", "demo/Other"),
      tested,
    )
  }
}
