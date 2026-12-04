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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLClassLoader

/**
 * OP_MAKE_LAMBDA capture rebinding, verified by executing the compiler's own output.
 *
 * The other MAKE_LAMBDA tests inspect emitted constants; this one compiles a module with the real plugin,
 * loads the emitted classes, runs the generated `@HotSwanExitRegistrarFn` registrar, and then invokes the
 * baseline factory it registered for a capturing `onClick = { … }`. That is the only way to check the
 * property the design rests on:
 *
 *  > the returned lambda closes over the values passed to the factory at reload time (`args[i]`), not over
 *  > whatever the enclosing composable happened to hold when the registrar ran.
 *
 * It calls the same factory twice with different captures and observes two different effects. A body
 * hoisted without rebinding would reference the enclosing declaration and fail to compile (dangling symbol /
 * codegen crash), and a baked value would make the second call repeat the first.
 *
 * The IR synthesis under test is backend-agnostic (the same rebuild feeds JVM codegen and the KLIB
 * serializer), so executing it on the JVM pins the contract; the Kotlin/Native half is gated separately by
 * `linkDebugFrameworkIosSimulatorArm64` (a KN compile is not runnable in this in-process harness).
 */
class MakeLambdaCaptureRebindTest {

  @get:Rule val tmp = TemporaryFolder()

  private val cmp = "`" + "\$composer" + "`"

  /**
   * A storing `HotSwanLambdaRegistry` stub: unlike the no-op stubs the constant-probing tests use, this one
   * keeps the factories so the test can call them. `Sink` is the observation channel the reconstructed
   * lambda writes into.
   */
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
      object HotSwanLambdaRegistry {
        @JvmStatic val factories: MutableMap<Int, (Array<Any?>) -> Any?> = LinkedHashMap()
        fun register(id: Int, factory: (Array<Any?>) -> Any?) { factories[id] = factory }
      }
    """,
  )

  /**
   * `CapHost` closes over the enclosing param `x`, the common `onClick = { viewModel.select(id) }` shape.
   * `TwoCapHost` closes over two values, pinning the order contract (first read ⇒ `args[0]`) with two
   * different types so a swap is observable. `WriteHost`'s lambda writes a captured `var`, which no by-value
   * capture can carry, so it must be dropped rather than hoisted with a dangling symbol.
   */
  private val appFileName = "CapScreen.kt"
  private val appSource = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    object Sink {
      @JvmStatic var lastInt: Int = -1
      @JvmStatic var lastPair: String = ""
    }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun CapHost(x: Int, $cmp: Composer) { Btn({ Sink.lastInt = x }, $cmp) }
    @Composable fun TwoCapHost(a: String, b: Int, $cmp: Composer) { Btn({ Sink.lastPair = a + "/" + b }, $cmp) }
    @Composable fun WriteHost($cmp: Composer) {
      var n = 0
      Btn({ n = 7 }, $cmp)
    }
  """

  @Test fun `a capturing lambda's baseline factory closes over the CURRENT captures, not registration-time ones`() {
    val workDir = tmp.newFolder("mklambda-rebind")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-rebind",
      sources = runtimeSources + (appFileName to appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    // A dangling (un-rebound) capture in the hoisted body crashes JVM codegen, so a clean compile is itself
    // half the assertion.
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)

    val srcFile = File(File(workDir, "src"), appFileName)
    val src = srcFile.readText()
    val loader = URLClassLoader(arrayOf(app.classesDir.toURI().toURL()), javaClass.classLoader)

    // Run the generated registrar, as the startup aggregator does on the device.
    invokeGeneratedRegistrar(app, loader)

    val registry = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanLambdaRegistry")

    @Suppress("UNCHECKED_CAST")
    val factories = registry.getMethod("getFactories").invoke(null) as Map<Int, Any>
    val sink = loader.loadClass("demo.Sink")

    // ── One capture (`x: Int`) ────────────────────────────────────────────────────────────────────────────
    val capFp = lambdaFp(srcFile.absolutePath, src, "CapHost", "Btn(", captureSig = "x:kotlin.Int")
    val capFactory = factories[capFp]
    assertNotNull(
      "the capturing lambda must be registered under its span+captureSig fingerprint (registered ids: " +
        "${factories.keys}, wanted $capFp)",
      capFactory,
    )

    // Call the factory twice with different captures. Each call must produce a lambda bound to that call's
    // value: the by-value capture semantics op-19 relies on.
    invokeFactory(capFactory!!, arrayOf<Any?>(11))
    assertEquals("the reconstructed lambda must use the FIRST call's capture", 11, sink.getMethod("getLastInt").invoke(null))
    invokeFactory(capFactory, arrayOf<Any?>(22))
    assertEquals(
      "the SAME factory must rebind to the SECOND call's capture (nothing baked at registration)",
      22,
      sink.getMethod("getLastInt").invoke(null),
    )

    // ── Two captures: pins the order contract (first read ⇒ args[0]) ──────────────────────────────────────
    val twoFp = lambdaFp(
      srcFile.absolutePath,
      src,
      "TwoCapHost",
      "Btn(",
      captureSig = "a:kotlin.String,b:kotlin.Int",
    )
    val twoFactory = factories[twoFp]
    assertNotNull("the two-capture lambda must be registered under its ordered captureSig", twoFactory)
    invokeFactory(twoFactory!!, arrayOf<Any?>("hello", 5))
    assertEquals(
      "args[0] must bind the FIRST-READ free variable (`a`), args[1] the second (`b`)",
      "hello/5",
      sink.getMethod("getLastPair").invoke(null),
    )

    // ── A write to a captured value must be dropped, never hoisted ───────────────────────────────────────
    // `args[i]` is by value, so a write would silently target the copy. A body with no IrGetValue at all
    // must not read as zero-capture and be hoisted with a dangling IrSetValue symbol.
    val writeFp = lambdaFp(srcFile.absolutePath, src, "WriteHost", "Btn(", captureSig = "")
    assertNull(
      "a lambda writing back to a captured value must NOT be registered",
      factories[writeFp],
    )
  }

  /** Find and call the FIR-synthesized `hotSwanGeneratedExitRegistrar_<hash>`, the module's startup hook. */
  private fun invokeGeneratedRegistrar(app: K2PluginCompiler.Result, loader: ClassLoader) {
    // The JVM file-facade class capitalizes the generating function's name (`…GeneratedExitRegistrar_<hash>Kt`).
    val registrarClass = app.emittedClassInternalNames()
      .firstOrNull { it.contains("eneratedExitRegistrar_") }
      ?: error("no generated registrar emitted; classes = ${app.emittedClassInternalNames()}")
    val cls = loader.loadClass(registrarClass.replace('/', '.'))
    // Must be the zero-arg entry point: Kotlin also emits synthetic static `…$lambda$N(…)` helpers for the
    // registrar's own lambdas, and `declaredMethods` order is unspecified.
    val fn = cls.declaredMethods.firstOrNull {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") &&
        it.parameterCount == 0 &&
        java.lang.reflect.Modifier.isStatic(it.modifiers)
    } ?: error("registrar class $registrarClass has no zero-arg registrar method: ${cls.declaredMethods.toList()}")
    fn.isAccessible = true
    fn.invoke(null)
  }

  /** `factory.invoke(caps)` → the reconstructed `Function0`, then call it. */
  private fun invokeFactory(factory: Any, caps: Array<Any?>) {
    val produced = factory.javaClass.methods
      .first { it.name == "invoke" && it.parameterCount == 1 }
      .apply { isAccessible = true }
      .invoke(factory, caps)
    assertNotNull("the factory must produce a lambda", produced)
    produced!!.javaClass.methods
      .first { it.name == "invoke" && it.parameterCount == 0 }
      .apply { isAccessible = true }
      .invoke(produced)
  }

  /**
   * The op-19 fingerprint of the single lambda literal in [hostFn]'s body: the shared formula
   * `"HotSwanLambda|<path>|<span>|<captureSig>".hashCode()` re-derived from the emitted source via
   * [MakeLambdaFingerprintOracle] (this module's one independent re-derivation), so a drift in either
   * compiler half is caught.
   */
  private fun lambdaFp(
    path: String,
    srcText: String,
    hostFn: String,
    afterMarker: String,
    captureSig: String,
  ): Int = MakeLambdaFingerprintOracle.fingerprintOf(path, srcText, hostFn, afterMarker, captureSig)
}
