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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ## The registrar half of the cross-module theme-accessor coverage
 *
 * The producer encodes `MaterialTheme.colorScheme` / `AppTheme.colors` (a `@Composable` property getter on an
 * `object`) as a zero-arg op-14 value EXIT keyed `"<owner fq>.<prop>()"`. An id the runtime has no invoker for
 * makes `validateOpStream` reject the stream at install, so the host would report a successful reload for a push
 * the device threw away. A covered stream the device refuses is worse than no coverage, which is why this test
 * asserts registration and not merely that the injector did not crash.
 *
 * ### Why the real Compose plugin is mandatory here
 * The admission discriminator is the `$composer` parameter: the only thing that distinguishes a lowered
 * composable accessor from a plain one, and the only reason the stored invoker can hand the accessor the block's
 * live composer. That parameter exists only after `ComposerParamTransformer` runs, so a hand-written stub cannot
 * express the subject: it would either fake `$composer` as a source parameter (proving nothing about the real
 * shape) or omit it (making every assertion vacuous). The harness loads the genuine plugin with the production
 * `compose>hotswan` ordering.
 *
 * ### The assertion is the registry, not a log line
 * `HotSwanValueExitRegistry` is swapped for a recording stub, the generated registrar is executed reflectively,
 * and the resulting map is read. A summary counter shows the injector decided to register; the map shows the
 * emitted code does.
 *
 * Reverting only `autoComposableGetterExitEntry` (or its `visitCall` collection hook) empties the registry and
 * fails `the composable theme accessor is registered as a zero-arg op-14 value EXIT`. The negatives stay green;
 * they never depended on it.
 */
class ComposableGetterExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The id contract, re-derived verbatim from the string the producer's `composableSingletonGetterOps` builds.
   * Independently written on both sides on purpose, so a drift in either half is a test failure rather than a
   * silent install-reject on a device.
   */
  private val appThemeColorsExitId = "demo.AppTheme.colors()".hashCode()
  private val appThemeTypographyExitId = "demo.AppTheme.typography()".hashCode()

  /**
   * The top-level `@Composable val` branch: id owned by the package, no dispatch receiver in the invoker. Theme
   * tokens such as shapes and typography are commonly top-level.
   */
  private val topLevelAccentExitId = "demo.appAccent()".hashCode()
  private val notASingletonColorsExitId = "demo.NotASingleton.colors()".hashCode()
  private val extensionAccessorExitId = "demo.themed()".hashCode()

  /**
   * The `HotSwanValueExitRegistry` stub records instead of discarding, so the test can read back what the
   * generated registrar actually stored. Everything else is the shared harness stub verbatim.
   */
  private val recordingRuntimeStub: Map<String, String> =
    RealComposeK2Compiler.hotswanRuntimeStub.mapValues { (_, text) ->
      text.replace(
        "fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) {}",
        "@JvmField val registered: LinkedHashMap<Int, Any> = LinkedHashMap()\n" +
          "        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Any?) { registered[id] = invoker }",
      )
    }.also { patched ->
      // If the shared stub's shape ever changes, fail loudly here rather than silently asserting on an
      // always-empty registry (an invariant-by-construction trap).
      assertNotEquals(
        "the recording swap must actually patch `HotSwanValueExitRegistry.register`",
        RealComposeK2Compiler.hotswanRuntimeStub,
        patched,
      )
    }

  /**
   * `object AppTheme` is the `MaterialTheme` shape: immutable `val`s whose getters are
   * `@Composable @ReadOnlyComposable` one-line aliases of a `CompositionLocal`. The negatives sit in the same file
   * so one compile covers admission and rejection under identical conditions.
   */
  private val source = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.ReadOnlyComposable
    import androidx.compose.runtime.compositionLocalOf

    class Colors(val primary: Int)
    class Typography(val h1: Int)

    val LocalColors = compositionLocalOf { Colors(0) }
    val LocalTypography = compositionLocalOf { Typography(0) }

    object AppTheme {
      val colors: Colors @Composable @ReadOnlyComposable get() = LocalColors.current
      val typography: Typography @Composable @ReadOnlyComposable get() = LocalTypography.current
    }

    // NEGATIVE — a `@Composable` getter on a plain CLASS: the receiver is not a discarded-safe singleton,
    // so the producer never emits the zero-arg op-14 for it and the registrar must not invent an invoker.
    class NotASingleton {
      val colors: Colors @Composable @ReadOnlyComposable get() = LocalColors.current
    }

    // NEGATIVE — an EXTENSION `@Composable val`: an extension receiver is a different arity contract.
    val String.themed: Colors @Composable @ReadOnlyComposable get() = LocalColors.current

    // The TOP-LEVEL container: no dispatch receiver at all, so the invoker calls it with just the composer.
    val appAccent: Colors @Composable @ReadOnlyComposable get() = LocalColors.current

    fun sink(n: Int) { }

    @Composable fun Screen(s: String, ns: NotASingleton) {
      sink(AppTheme.colors.primary)
      sink(AppTheme.typography.h1)
      sink(ns.colors.primary)
      sink(s.themed.primary)
      sink(appAccent.primary)
    }
  """

  /**
   * The accessor is read from a non-composable function only. The collection scope gate is
   * `composableDepth > 0` (the one place a producer op-stream can reference the id), so nothing may register
   * here.
   */
  private val outsideComposableSource = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.ReadOnlyComposable
    import androidx.compose.runtime.compositionLocalOf

    class Colors(val primary: Int)
    val LocalColors = compositionLocalOf { Colors(0) }

    object AppTheme {
      val colors: Colors @Composable @ReadOnlyComposable get() = LocalColors.current
    }

    fun sink(n: Int) { }

    @Composable fun Screen() { sink(1) }
  """

  private fun compile(tag: String, appSource: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(tag),
      moduleName = "app-$tag",
      sources = recordingRuntimeStub + ("Screen.kt" to appSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // The fixture reads `LocalColors.current`, and the shipped `CompositionLocal.current` getter is `inline`:
      // inlining its JVM-11 bytecode into the harness default (1.8) is a hard compile error. Keeping the real
      // `.current` matters: it is the actual body of every real theme accessor.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  /** Run the generated registrar, then read the recording `HotSwanValueExitRegistry.registered` map back. */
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

  @Test fun `the composable theme accessor is registered as a zero-arg op-14 value EXIT`() {
    val r = compile("theme", source)
    val ids = registeredValueExitIds(r)

    assertTrue(
      "`AppTheme.colors` must be registered under $appThemeColorsExitId — without it the producer's op-14 " +
        "stream install-rejects on device while the host reports success; registered ids were $ids",
      appThemeColorsExitId in ids,
    )
    assertTrue(
      "`AppTheme.typography` must get its OWN id ($appThemeTypographyExitId) — the id is per-PROPERTY, " +
        "not per-object; registered ids were $ids",
      appThemeTypographyExitId in ids,
    )
    assertTrue(
      "a TOP-LEVEL `@Composable val` must register under its PACKAGE-owned id ($topLevelAccentExitId) — " +
        "app theme accessors are very often exactly this shape; " +
        "registered ids were $ids",
      topLevelAccentExitId in ids,
    )
    // ...and the summary must say so. This counter is the only off-device signal on a real app build that the
    // cross-module theme accessors a module reads are covered end to end.
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }
    assertTrue(
      "the census must report all three composable getter EXITs — it was: $census",
      "3 composable getter EXIT(s)" in census,
    )
  }

  @Test fun `a non-singleton receiver and an extension accessor are both declined`() {
    val r = compile("negatives", source)
    val ids = registeredValueExitIds(r)

    assertFalse(
      "a `@Composable` getter on a plain class must NOT register: its receiver is an arbitrary expression " +
        "the zero-arg invoker has no way to reproduce; registered ids were $ids",
      notASingletonColorsExitId in ids,
    )
    assertFalse(
      "an EXTENSION `@Composable val` must NOT register: an extension receiver is a different arity " +
        "contract than the zero-arg op-14 the producer emits; registered ids were $ids",
      extensionAccessorExitId in ids,
    )
  }

  @Test fun `an accessor never read inside a composable body registers nothing`() {
    // The scope gate. Registering every `@Composable val` on the classpath would bloat the registrar for ids no
    // op-stream can ever reference, and the registrar's size is a real klib cost on the iOS leg.
    val r = compile("outside", outsideComposableSource)
    val ids = registeredValueExitIds(r)

    assertFalse(
      "an accessor with no call site inside a lowered composable must not be registered; ids were $ids",
      appThemeColorsExitId in ids,
    )
    val census = requireNotNull(r.registrarCensusLine) { "no registrar census in ${r.pluginLog}" }
    assertTrue(
      "the census must report zero composable getter EXITs — it was: $census",
      "0 composable getter EXIT(s)" in census,
    )
  }

  @Test fun `the registered invoker is the three-arg value-EXIT shape that threads a composer`() {
    // The op-14 runtime contract: `HotSwanValueExitRegistry.lookup(id)!!.invoke(args, composer, 0)`. A
    // wrong-arity invoker would pass every compile-time gate and then fail mid-composition, which this registry
    // exists to make impossible.
    val r = compile("shape", source)
    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val registrarInternal = r.emittedClassInternalNames()
      .single { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)
    val registryClass = loader.loadClass("com.skydoves.compose.hotswan.reload.HotSwanValueExitRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)

    @Suppress("UNCHECKED_CAST")
    val registered = registryClass.getField("registered").get(instance) as Map<Int, Any>
    val invoker = requireNotNull(registered[appThemeColorsExitId]) {
      "`AppTheme.colors` is not registered; ids were ${registered.keys}"
    }
    assertEquals(
      "the stored invoker must be a Function3<Array<Any?>, Composer, Int, Any?>; it was ${invoker.javaClass}",
      true,
      loader.loadClass("kotlin.jvm.functions.Function3").isInstance(invoker),
    )
  }
}
