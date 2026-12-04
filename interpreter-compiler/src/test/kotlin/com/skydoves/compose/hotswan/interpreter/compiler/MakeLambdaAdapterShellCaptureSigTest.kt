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

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLClassLoader

/**
 * op-19 parity across the adapter shell: a capturing lambda must sign the same on both sides.
 *
 * The op-19 id is `"HotSwanLambda|<file>|<span>|<captureSig>".hashCode()`, and the producer
 * (`:interpreter-compiler-pre`, pre-Compose) and this pass (post-Compose) must derive it identically or the
 * producer's op-19 addresses a factory nobody registered and the whole stream is refused at install.
 *
 * [ReloadableAdapterInjector] runs first and rewrites every reloadable `@Composable`'s body into a baseline
 * `ComposableLambda` shell taking `a1..aN: Any?` (one erased slot per source value param), remapping each
 * param read to `a_i as <T>`. A lambda literal inside that body that captures an enclosing composable param
 * therefore reads, at this vantage, as `a1:kotlin.Any`, while the producer signs the same capture as
 * `x:kotlin.Int`. This pass must sign it with the source param, or every capturing lambda gets a different id
 * on the two sides (zero-capture lambdas are unaffected, since an empty signature cannot diverge).
 *
 * The in-process harness has no Compose plugin, so [ReloadableAdapterInjector] never adapts anything in it
 * (no test in this module reaches `adapted > 0`) and the shell cannot be produced the real way. What the
 * de-erasure keys on is the shell's IR shape (a `LOCAL_FUNCTION_FOR_LAMBDA` taking `a1..aN: Any?`,
 * `c: Composer`, `changed: Int`, nested in a Compose-lowered function with exactly `N` source value params),
 * and that shape is expressible directly in Kotlin source. `Host` below reproduces it exactly.
 */
class MakeLambdaAdapterShellCaptureSigTest {

  @get:Rule val tmp = TemporaryFolder()

  private val cmp = "`" + "\$composer" + "`"

  /** A real (storing) `HotSwanLambdaRegistry` stub so the test can read back the registered ids. */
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
   * `Host` is a Compose-lowered composable with one source value param (`x: Int`), whose body is the
   * adapter's baseline shell `(a1: Any?, c: Composer, changed: Int) -> Any?`. The shell's body holds the
   * lambda literal under test, capturing the erased slot `a1` exactly as a real adapted body does.
   *
   * `Plain` is the control: the identical lambda in an un-shelled composable, capturing the source param
   * directly. Its signature is unaffected by the de-erasure, so no existing id moves.
   */
  private val appFileName = "ShellScreen.kt"
  private val appSource = """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    object Sink {
      @JvmStatic var lastInt: Int = -1
    }
    @Composable fun Btn(onClick: () -> Unit, $cmp: Composer) { }
    @Composable fun Host(x: Int, $cmp: Composer) {
      val shell: (Any?, Composer, Int) -> Any? = { a1: Any?, c: Composer, changed: Int ->
        Btn({ Sink.lastInt = (a1 as Int) + 1 }, c)
        changed
      }
      shell(x, $cmp, 0)
    }
    @Composable fun Plain(y: Int, $cmp: Composer) { Btn({ Sink.lastInt = y + 2 }, $cmp) }
  """

  @Test fun `a capture of an adapter shell slot signs as the SOURCE param, matching the producer`() {
    val workDir = tmp.newFolder("mklambda-shell")
    val app = K2PluginCompiler.compile(
      workDir = workDir,
      moduleName = "app-shell",
      sources = runtimeSources + (appFileName to appSource),
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)

    val srcFile = File(File(workDir, "src"), appFileName)
    val src = srcFile.readText()
    val loader = URLClassLoader(arrayOf(app.classesDir.toURI().toURL()), javaClass.classLoader)
    invokeGeneratedRegistrar(app, loader)

    val registry = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanLambdaRegistry")

    @Suppress("UNCHECKED_CAST")
    val factories = registry.getMethod("getFactories").invoke(null) as Map<Int, Any>

    // The lambda literal inside the shell, `{ Sink.lastInt = (a1 as Int) + 1 }`, passed to `Btn(`.
    val shellSpan = "{ Sink.lastInt = (a1 as Int) + 1 }"
    require(src.contains(shellSpan)) { "shell lambda literal not found in the fixture" }

    // What the pre-Compose producer signs: the source param the erased slot stands for.
    val producerId = fp(srcFile.absolutePath, src, shellSpan, "x:kotlin.Int")
    // The erased-slot signature, which no op-19 ever addresses.
    val erasedId = fp(srcFile.absolutePath, src, shellSpan, "a1:kotlin.Any")

    assertNotNull(
      "the shell-slot capture must register under the PRODUCER's source-param signature `x:kotlin.Int` " +
        "(wanted $producerId; registered ids = ${factories.keys}). Signing it as the adapter's erased " +
        "`a1:kotlin.Any` slot puts the factory at an id no op-19 ever addresses, so every stream carrying " +
        "that lambda is refused at install — the whole capturing-lambda band was dead this way.",
      factories[producerId],
    )
    assertNull(
      "nothing may remain registered under the ERASED `a1:kotlin.Any` signature ($erasedId) — that id is " +
        "unreachable from any op-stream, so leaving it would be a silent dead registration",
      factories[erasedId],
    )

    // Control: an un-shelled composable's capture is untouched by the de-erasure (no existing id moves).
    require(src.contains("{ Sink.lastInt = y + 2 }")) { "control lambda literal not found in the fixture" }
    assertNotNull(
      "the control (un-shelled) capture must still sign as itself, `y:kotlin.Int`",
      factories[fp(srcFile.absolutePath, src, "{ Sink.lastInt = y + 2 }", "y:kotlin.Int")],
    )
  }

  /**
   * The shared op-19 formula via [MakeLambdaFingerprintOracle] (this module's one independent re-derivation),
   * so a drift in either compiler half is caught. [srcText] is needed because the key is only defined when the
   * span occurs exactly once in the file; the oracle fails loudly otherwise.
   */
  private fun fp(path: String, srcText: String, span: String, captureSig: String): Int =
    MakeLambdaFingerprintOracle.fingerprintOfSpan(path, srcText, span, captureSig)

  /** Find and call the FIR-synthesized `hotSwanGeneratedExitRegistrar_<hash>`, the module's startup hook. */
  private fun invokeGeneratedRegistrar(app: K2PluginCompiler.Result, loader: ClassLoader) {
    val registrarClass = app.emittedClassInternalNames()
      .firstOrNull { it.contains("eneratedExitRegistrar_") }
      ?: error("no generated registrar emitted; classes = ${app.emittedClassInternalNames()}")
    val cls = loader.loadClass(registrarClass.replace('/', '.'))
    val fn = cls.declaredMethods.firstOrNull {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") &&
        it.parameterCount == 0 &&
        java.lang.reflect.Modifier.isStatic(it.modifiers)
    } ?: error("registrar class $registrarClass has no zero-arg registrar method")
    fn.isAccessible = true
    fn.invoke(null)
  }
}
