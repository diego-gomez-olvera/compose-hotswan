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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ## An op-19 registration must be the real lambda, never Compose's `remember` wrapper
 *
 * Compose's `ComposerLambdaMemoization` rewrites a non-composable lambda that appears inside a `@Composable` body
 * into `remember(caps) { <lambda> }`, and builds the synthesized `remember` calculation lambda with the wrapped
 * lambda's own start/end offsets and its captures. So the wrapper hashes to the same op-19 body fingerprint as the
 * lambda it wraps. Visiting outside-in with `putIfAbsent` would register the wrapper: a factory producing
 * `Function0<Function0<Unit>>` instead of the `onClick` itself. Erasure lets that through every static gate (the
 * id is registered, `validateOpStream` accepts, and the EXIT invoker's unchecked cast succeeds), so the reloaded
 * button silently does nothing.
 *
 * ### Why it needs the real plugin
 *
 * The defect is invisible to producer/injector parity checks: both halves agree, and Compose inserts an
 * identically fingerprinted node between them. It is equally invisible to every stub fixture in this module,
 * because a hand-written `androidx.compose.runtime` stub has no `ComposerLambdaMemoization`. Only
 * [RealComposeK2Compiler] (the real plugin, in the production `compose > hotswan` order) produces the wrapper.
 *
 * ### Why the assertions are behavioural, not bytecode greps
 *
 * The failure mode is erasure: every structural gate passes. So the test does the one thing erasure cannot fake:
 * it loads the emitted classes, runs the generated registrar, pulls the registered factory out of the registry and
 * invokes it, then asserts the observable side effect the user's button was supposed to have. With an outside-in
 * traversal the produced object is a function returning a function, `sink` never runs, and the assertion fails on
 * exactly the user-visible symptom.
 *
 * Reverting only the innermost-wins descent in `ComposableThunkInjector.visitFunctionExpression` (moving
 * `expression.acceptChildrenVoid(this)` back below the `putIfAbsent`) fails all three tests here.
 */
class RealComposeMemoizationWrapperTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * Two `onClick`s: one capturing the enclosing `id`, one zero-capture. `sunk` is the observable effect ("the
   * button did something"). `Button` is deliberately a plain `@Composable` taking a non-composable `() -> Unit`,
   * which is the shape that triggers memoization.
   */
  private val appFileName = "Screen.kt"
  private val appSource = """
    package demo

    import androidx.compose.runtime.Composable

    var sunk: Int = -1

    fun sink(n: Int) { sunk = n }

    @Composable fun Button(onClick: () -> Unit) { }

    @Composable fun CapturingScreen(id: Int) {
      Button(onClick = { sink(id) })
    }

    @Composable fun ZeroCaptureScreen() {
      Button(onClick = { sink(99) })
    }
  """

  private fun compile(): RealComposeK2Compiler.Result {
    val workDir = tmp.newFolder("memoization-wrapper")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "app-memo",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (appFileName to appSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    lastWorkDir = workDir
    return r
  }

  private lateinit var lastWorkDir: File

  // ── The pin ──────────────────────────────────────────────────────────────────────────────────────

  @Test fun `the CAPTURING lambda's registered factory produces the real onClick, not the remember wrapper`() {
    val r = compile()
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)

    val srcFile = File(File(lastWorkDir, "src"), appFileName)
    val src = srcFile.readText()
    val capturingFp = lambdaFingerprint(
      path = srcFile.absolutePath,
      srcText = src,
      hostFn = "CapturingScreen",
      afterMarker = "Button(",
      captureSig = "id:kotlin.Int",
    )
    assertTrue(
      "the capturing lambda must be registered under its span+captureSig fingerprint; registered ids " +
        "were ${registered.keys}",
      registered.containsKey(capturingFp),
    )

    // Run it: `factory(args)` must hand back the onClick, so invoking that must call `sink(7)`. A wrapper would
    // hand back `remember`'s calculation lambda instead, whose invocation returns the onClick rather than running
    // it, and `sunk` would stay untouched.
    val screenKt = loader.loadClass("demo.ScreenKt")
    screenKt.getMethod("setSunk", Int::class.javaPrimitiveType).invoke(null, -1)

    val produced = registered.getValue(capturingFp).invoke(arrayOf<Any?>(7))
    val outcome = invokeZeroArg(produced)

    assertEquals(
      "invoking the registered factory's product must RUN the user's onClick — a product that returns " +
        "another function instead is Compose's `remember` wrapper, i.e. a button that silently does nothing " +
        "(product was ${produced?.javaClass}, its invoke() returned ${outcome?.javaClass})",
      7,
      screenKt.getMethod("getSunk").invoke(null),
    )
    assertTrue(
      "the onClick's return must be Unit — a returned function is the erasure hole the defect rode through",
      outcome == null || outcome is Unit,
    )
  }

  @Test fun `no registered baseline-lambda factory may produce a function-returning-function`() {
    // The general net. It needs no fingerprint arithmetic, so it keeps holding if the id formula changes, and it
    // covers every lambda shape the fixture grows later.
    val r = compile()
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r, loader)
    assertEquals("both fixture lambdas must be registered", 2, registered.size)

    for ((id, factory) in registered) {
      val produced = factory.invoke(arrayOf<Any?>(7))
      val outcome = invokeZeroArg(produced)
      assertTrue(
        "op-19 id $id registered a factory whose product returns ANOTHER function " +
          "(${outcome?.javaClass}) — that is Compose's memoization wrapper, not the user's lambda",
        outcome == null || outcome !is Function0<*>,
      )
    }
  }

  @Test fun `the injector reports every wrapper it displaced, so a regression is visible in the build`() {
    // The count is the regression tripwire. It is also the harness's own proof that the real memoization ran: with
    // stubs it would be 0 and every assertion above would be vacuous. It is 2, not 1: Compose memoizes the
    // zero-capture lambda too (`remember { }` with no keys), so the wrapper collision is not limited to capturing
    // lambdas.
    val r = compile()
    val line = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }
    assertTrue(
      "the registrar log must report the displaced Compose-memoization wrappers; got: $line",
      "2 Compose-memoization wrapper(s) displaced by the real lambda" in line,
    )
  }

  // ── Helpers ──────────────────────────────────────────────────────────────────────────────────────

  /** Invoke a `kotlin.jvm.functions.Function0` reflectively (its `invoke` is erased to `()Object`). */
  private fun invokeZeroArg(target: Any?): Any? {
    val fn = target as? Function0<*>
      ?: error("the registered factory must produce a zero-arg function; got ${target?.javaClass}")
    return fn.invoke()
  }

  /**
   * The op-19 fingerprint of the single lambda literal in [hostFn]'s body, re-derived independently of production
   * from the emitted source's actual characters via [MakeLambdaFingerprintOracle], this module's one such
   * re-derivation: `"HotSwanLambda|<path>|<span>|<captureSig>".hashCode()`.
   */
  private fun lambdaFingerprint(
    path: String,
    srcText: String,
    hostFn: String,
    afterMarker: String,
    captureSig: String = "",
  ): Int = MakeLambdaFingerprintOracle.fingerprintOf(path, srcText, hostFn, afterMarker, captureSig)
}
