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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **A suspend lambda that awaits is hoisted as compiled code.** op-42 interprets a suspend body and cannot carry one
 * that awaits, such as `LaunchedEffect { listState.scrollToItem(0) }` or any `collect { }`. op-19 never interprets:
 * it hoists the compiled lambda into the registrar, and the backend builds the copy's state machine like any other.
 * Pinned here: the lambda registers under the producer's fingerprint, and the registrar's file holds a real
 * `SuspendLambda` subclass for it (read with ASM), so the factory hands back a suspend lambda, not a plain function
 * wearing its signature.
 */
class SuspendLambdaHoistTest {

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
      @Target(
        AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER,
        AnnotationTarget.TYPE, AnnotationTarget.TYPE_PARAMETER, AnnotationTarget.PROPERTY,
      )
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
      object HotSwanFunctionRegistry { fun register(id: Int, fn: (Array<Any?>) -> Any?) {} }
      object HotSwanLambdaRegistry { fun register(id: Int, factory: (Array<Any?>) -> Any?) {} }
    """,
  )

  private val cmp = "`" + "\$composer" + "`"

  // `effect` has `LaunchedEffect`'s block shape: a suspend lambda with a receiver.
  private val appSource = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    class Scope
    suspend fun pause() { }
    fun globalFn() { }
    fun effect(block: suspend Scope.() -> Unit) { }
    @Composable fun AwaitHost($cmp: Composer) { effect({ pause(); globalFn() }) }
  """

  @Test fun `a suspend lambda that awaits registers under its fingerprint as a real suspend lambda`() {
    val workDir = tmp.newFolder("suspend-hoist")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-suspend",
      sources = runtimeSources + ("Screen.kt" to appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val srcFile = File(File(workDir, "src"), "Screen.kt")
    val fp = MakeLambdaFingerprintOracle.fingerprintOf(srcFile.absolutePath, srcFile.readText(), "AwaitHost", "effect(", "")
    val generated = app.emittedClassInternalNames().filter { it.startsWith("com/skydoves/compose/hotswan/reload/generated/") }
    val text = generated.joinToString("\n") { String(app.bytesOf(it)!!, Charsets.ISO_8859_1) }
    val id = byteArrayOf((fp ushr 24).toByte(), (fp ushr 16).toByte(), (fp ushr 8).toByte(), fp.toByte())
    assertTrue("the lambda registers under the producer's fingerprint $fp", text.contains(String(id, Charsets.ISO_8859_1)))
    val suspendLambdas = generated.map { name -> ClassNode().also { ClassReader(app.bytesOf(name)!!).accept(it, 0) } }
      .filter { it.superName == "kotlin/coroutines/jvm/internal/SuspendLambda" }
    assertTrue("the registrar's file holds the hoisted copy as a SuspendLambda; generated: $generated", suspendLambdas.isNotEmpty())
    // `suspend Scope.() -> Unit` is invoked as (receiver, continuation): a copy typed as a plain one-arg function would
    // be the wrong callable for `LaunchedEffect` to start.
    assertTrue(
      "the copy is callable as (Scope, Continuation); interfaces: ${suspendLambdas.map { it.interfaces }}",
      suspendLambdas.any { "kotlin/jvm/functions/Function2" in it.interfaces },
    )
  }
}
