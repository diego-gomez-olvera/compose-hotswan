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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ## The registrar half of the zero-arg `@Composable` value-function exit
 *
 * The function twin of [ComposableGetterExitRegistrationTest]: `isSystemInDarkTheme()` /
 * `topInsetPadding()`-shaped callees have no property behind them, so the getter path's
 * `correspondingPropertySymbol ?: return null` would keep them out of the op-14 exit mechanism, leaving
 * "callee has no registrar id" as their `ARG_UNSUPPORTED` cause.
 *
 * ### The namespace-collision pin
 * `@Composable val mood` and `@Composable fun mood()` can legally coexist in one package: Kotlin
 * properties and functions are separate namespaces. The getter exit's id is `"demo.mood()"`; if the
 * function reused that formula, both would hash to one op-14 id and whichever invoker registered first
 * would serve both call shapes, a silent wrong-value call, worse than a false-covered stream (which at
 * least install-rejects). The function id is therefore `"demo.mood(#fn)"`, and the test compiles the
 * collision and asserts both register under distinct ids.
 *
 * Same real-Compose harness rationale as the getter test: the admission discriminator is the lowered
 * `$composer` param, which only exists after the genuine plugin runs.
 */
class ComposableZeroArgFnExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  // The id contract, re-derived verbatim from the producer's `composableZeroArgFnCallOps` string.
  private val topLevelFnExitId = "demo.themeFlag(#fn)".hashCode()
  private val objectMemberFnExitId = "demo.AppTheme.accent(#fn)".hashCode()
  private val collidingValExitId = "demo.mood()".hashCode()
  private val collidingFnExitId = "demo.mood(#fn)".hashCode()
  private val defaultedFnExitId = "demo.scaled(#fn)".hashCode()
  private val unitFnExitId = "demo.Banner(#fn)".hashCode()

  private val recordingRuntimeStub: Map<String, String> =
    RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}",
        "@JvmField val registered: LinkedHashMap<Int, Any> = LinkedHashMap()\n" +
          "        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) { registered[id] = invoker }",
      )
    }.also { patched ->
      assertNotEquals(
        "the recording swap must actually patch `HotSwanValueExitRegistry.register`",
        RealComposeK2Compiler.hotswanRuntimeStub,
        patched,
      )
    }

  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.ReadOnlyComposable
    import androidx.compose.runtime.compositionLocalOf

    class Colors(val primary: Int)
    val LocalColors = compositionLocalOf { Colors(0) }
    val LocalFlag = compositionLocalOf { false }

    // POSITIVE — the `isSystemInDarkTheme()` shape verbatim: top-level, zero-arg, value-returning.
    @Composable @ReadOnlyComposable fun themeFlag(): Boolean = LocalFlag.current

    // POSITIVE — the object-member twin.
    object AppTheme {
      @Composable @ReadOnlyComposable fun accent(): Colors = LocalColors.current
    }

    // THE NAMESPACE COLLISION — a val AND a fun named `mood` in one package. Legal Kotlin. Both must
    // register, under DISTINCT ids, or one call shape silently invokes the other's invoker.
    val mood: Colors @Composable @ReadOnlyComposable get() = LocalColors.current
    @Composable @ReadOnlyComposable fun mood(): Colors = LocalColors.current

    //  an ALL-DEFAULTED fn now REGISTERS (the invoker ${'$'}default-masks every param, so the callee
    // runs its own defaults natively — the `rememberScrollState()` shape). A call site SUPPLYING the arg
    // is still refused by the PRODUCER (the supplied value would be dropped); registration is per-symbol.
    @Composable fun scaled(f: Float = 1f): Colors { sink(f.toInt()); return LocalColors.current }

    //  a MODULE-SOURCE inline @Composable value fn must NOT register (external-only admission —
    // admitting one ICEd this very harness's backend; the external rememberCoroutineScope case is
    // e2e-verified on the KN link, which a JVM harness cannot fabricate).
    class ScopeHolder(val tag: Int)
    @Composable inline fun scopeLike(): ScopeHolder = ScopeHolder(7)

    // NEGATIVE — Unit-returning: an EXIT-statement composable, not a value source.
    @Composable fun Banner() { sink(1) }

    fun sink(n: Int) { }

    @Composable fun Screen() {
      sink(if (themeFlag()) 1 else 0)
      sink(AppTheme.accent().primary)
      sink(mood.primary)      // the property read
      sink(mood().primary)    // the function call — same name, different declaration
      sink(scaled(2f).primary)
      sink(scopeLike().tag)
      Banner()
    }
  """

  private fun compile(tag: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = "app-$tag",
      sources = recordingRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // `.current` is inline JVM-11 bytecode, the same constraint as the getter test.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Suppress("UNCHECKED_CAST")
  private fun registeredValueExitIds(r: RealComposeK2Compiler.Result): Set<Int> {
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registrarInternal = r.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
      ?: error("no generated EXIT registrar in ${r.emittedClassInternalNames()}")
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)
    return (registryClass.getField("registered").get(instance) as Map<Int, Any>).keys.toSet()
  }

  @Test fun `a zero-arg composable value function registers as an op-14 EXIT, top-level and object-member`() {
    val ids = registeredValueExitIds(compile("fn-exits"))
    assertTrue(
      "`themeFlag()` (the isSystemInDarkTheme shape) must register under $topLevelFnExitId; got $ids",
      topLevelFnExitId in ids,
    )
    assertTrue(
      "`AppTheme.accent()` must register under its object-owned id $objectMemberFnExitId; got $ids",
      objectMemberFnExitId in ids,
    )
  }

  @Test fun `the val-vs-fun namespace collision yields TWO registrations with DISTINCT ids`() {
    val ids = registeredValueExitIds(compile("collision"))
    assertNotEquals(
      "the id formulas themselves must be disjoint — if these are equal the wire contract collapses to " +
        "one shared id and a silent wrong-value call is possible",
      collidingValExitId,
      collidingFnExitId,
    )
    assertTrue("the PROPERTY `mood` must register under the getter id; got $ids", collidingValExitId in ids)
    assertTrue("the FUNCTION `mood()` must register under the (#fn) id; got $ids", collidingFnExitId in ids)
  }

  @Test fun `a MODULE-SOURCE inline composable value fn does NOT register`() {
    val ids = registeredValueExitIds(compile("inline-fn"))
    val inlineFnId = "demo.scopeLike(#fn)".hashCode()
    assertFalse(
      "module-source inline must stay OUT (the registrar-side JVM-ICE shape; external-only admission); " +
        "got $ids",
      inlineFnId in ids,
    )
  }

  @Test fun `a defaulted-param function and a Unit-returning composable are both declined`() {
    val ids = registeredValueExitIds(compile("negatives"))
    assertTrue(
      "an all-defaulted fn registers under the (#fn) id — the invoker " +
        "masks every param through ${'$'}default; got $ids",
      defaultedFnExitId in ids,
    )
    assertFalse(
      "`Banner()` returns Unit — an EXIT-statement composable, not a value source; got $ids",
      unitFnExitId in ids,
    )
  }
}
