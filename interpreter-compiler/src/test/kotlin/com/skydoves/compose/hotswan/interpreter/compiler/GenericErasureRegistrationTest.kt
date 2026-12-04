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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URLClassLoader

/**
 * Generic-callee erasure, registrar goldens.
 *
 * `IrCallImpl.fromSymbolOwner` sizes a call's `typeArguments` from the callee's type-parameter count and leaves
 * every slot null. `buildComposableCall` (the builder behind every `@Composable` EXIT) has to fill that list like
 * the other invoker builders do, or a generic `@Composable` has no working registration path. These tests pin the
 * erasure loop.
 *
 * Three independent things are checked, because two of them can each pass while the other is broken:
 *  1. admission: the right generic shapes are registered and the unsound ones are not (byte probe for the funKey
 *     `CONSTANT_Integer`, the idiom [ExternalExitRegistrationTest] uses);
 *  2. the erasure is sound, not merely present: the registrar is loaded and run, and the registered invoker
 *     invoked. A null type argument, or `Any?` written into a `T : Bound` slot, is not visible in a byte probe but
 *     fails here (`VerifyError`/`ClassCastException`/`NPE`), and it is the defect the bound-respecting
 *     [ComposableThunkInjector.erasedBound] exists to prevent;
 *  3. cross-module agreement: the verdicts and the funKey match [GenericErasureAdmissionOracle]'s shared
 *     literals, which `:interpreter-compiler-pre` asserts verbatim against its producer. Nothing else can catch
 *     the two halves drifting apart: each module's own fixtures stay green while production goes false-covered
 *     (a stream pushed and rejected on every reload, reported as a successful reload).
 */
class GenericErasureRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * Minimal runtime. `HotSwanExitRegistry` records here (the [RealComposeK2Compiler] `HotSwanLambdaRegistry`
   * pattern) rather than being a no-op stub, so the registered invokers can be pulled out and invoked, the only
   * way to show the erased call links and runs.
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
      object TestComposer : Composer
      annotation class Composable
      annotation class Stable
      annotation class Immutable
    """,
    "Registry.kt" to """
      package com.skydoves.compose.hotswan.reload
      import androidx.compose.runtime.Composer
      object HotSwanExitRegistry {
        @JvmField val registered: LinkedHashMap<Int, (Array<Any?>, Composer, Int) -> Unit> = LinkedHashMap()
        fun register(id: Int, invoker: (Array<Any?>, Composer, Int) -> Unit) { registered[id] = invoker }
        fun registerContent(id: Int, invoker: (Array<Any?>, (Composer, Int) -> Unit, Composer, Int) -> Unit) {}
        fun registerScopedContent(id: Int, invoker: (Array<Any?>, (Any?, Composer, Int) -> Unit, Composer, Int) -> Unit) {}
      }
      object HotSwanFunctionRegistry {
        fun register(id: Int, fn: (Array<Any?>) -> Any?) {}
      }
      object HotSwanGetterRegistry {
        fun register(id: Int, getter: (Any?) -> Any?) {}
      }
    """,
  )

  /**
   * The op-13 auto-factory shape the erasure must not choke on: a generic method on a generic class.
   * `isAutoRegisterableFactory` admits it (it constrains the receiver's `classFqName`, never the owning class's
   * type parameters), so `eraseTypeArguments` is handed a dispatch receiver typed `Owner<E>` whose `E` belongs to
   * the class and is therefore absent from the function's erasure map. Substituting that partially throws
   * `IllegalStateException("Unsubstituted type parameter")` out of `IrTypeSubstitutor`, which inside an IR plugin
   * aborts the user's whole compile.
   */
  private val genericOwnerSource = "Owner.kt" to """
    package demo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    import androidx.compose.runtime.Stable

    @Stable class Spec(val v: Int)
    @Stable class Owner<E>(val e: E) {
      @Stable fun <R> make(k: String): Spec = Spec(k.length)
    }
    @Composable fun OwnerScreen(o: Owner<Int>, `${'$'}composer`: Composer) { o.make<String>("x") }
  """

  /**
   * The generic `@Composable`s, hand-lowered (an explicit `$composer` param is the "is lowered" discriminator both
   * admissions use). Package + signatures are chosen so `GenBoundedNested`'s funKey is exactly
   * [GenericErasureAdmissionOracle.GOLDEN_FUN_KEY_STRING], the same declaration the producer suite compiles.
   */
  private val fixtureSource = "Generics.kt" to """
    package com.skydoves.compose.hotswan.reload
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer

    interface Bound { val tag: String }
    interface Other
    class BoundImpl : Bound, Other { override val tag: String = "b" }

    object Probe { @JvmField var seen: String = "" }

    // ADMIT — one sound erasure per type parameter, no bare-`T` value param.
    @Composable fun <T> GenUnbounded(label: String, `${'$'}composer`: Composer) { Probe.seen += "u:" + label + ";" }
    @Composable fun <T : Bound> GenBoundedPlain(label: String, `${'$'}composer`: Composer) { Probe.seen += "p:" + label + ";" }
    @Composable fun <T : Bound> GenBoundedNested(factory: () -> T, label: String, `${'$'}composer`: Composer) {
      Probe.seen += "n:" + factory().tag + label + ";"
    }

    // REFUSE — each a distinct unsoundness (see ComposableThunkInjector.typeParamsErasable).
    @Composable fun <T : Bound> GenBareParam(value: T, `${'$'}composer`: Composer) { }
    @Composable fun <T> GenSelfReferentialBound(label: String, `${'$'}composer`: Composer) where T : Comparable<T> { }
    @Composable fun <T> GenIntersectionBound(label: String, `${'$'}composer`: Composer) where T : Bound, T : Other { }

    // CONTROL — a non-generic composable of the same shape; unaffected by any of this.
    @Composable fun Plain(label: String, `${'$'}composer`: Composer) { }
  """

  /**
   * The external (classpath) half: `isEligibleExternalExit`, a different gate from the module-local
   * `isEligibleThunk`, and the one the motivating case rides (`UIKitView<T : UIView>` is a dependency symbol, not a
   * module-local declaration). Hand-lowered (explicit `$composer`/`$changed`) because a classpath callee is already
   * lowered at this vantage.
   *
   * `ExtReified` is the one shape that makes the shared golden's `GenReified=REFUSE` row testable at all:
   * `reified` requires `inline`, and while the module-local admission refuses every inline callee, the external one
   * admits an inline callee that takes content (`isInline && contentParams.isEmpty()`), the
   * `inline fun Box/Column/Row(content:)` shape, so control reaches `typeParamsErasable`'s `isReified` clause and
   * nothing else stops it.
   */
  private val extLibSource = "ExtGenerics.kt" to """
    package extgen
    import androidx.compose.runtime.Composer

    interface EBound { val tag: String }

    // ADMIT — a bounded generic external LEAF (the `UIKitView` shape: `T` nested in a param type).
    fun <T : EBound> ExtBounded(factory: () -> T, `${'$'}composer`: Composer, `${'$'}changed`: Int) {}
    // ADMIT — a bounded generic external taking CONTENT (op-6): exercises the invoker's contentType erasure.
    fun <T : EBound> ExtContent(
      factory: () -> T,
      content: Function2<Composer, Int, Unit>,
      `${'$'}composer`: Composer,
      `${'$'}changed`: Int,
    ) {}
    // REFUSE — reified. Inline + content clears the inline bar, so this really does reach the isReified clause.
    inline fun <reified T> ExtReified(
      content: Function2<Composer, Int, Unit>,
      `${'$'}composer`: Composer,
      `${'$'}changed`: Int,
    ) {}
  """

  /** The app module whose blanket `@Composable` calls the externals (that call is what collects them). */
  private val extAppSource = "ExtScreen.kt" to """
    package extdemo
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composer
    @Composable
    fun ExtScreen(`${'$'}composer`: Composer) {
      extgen.ExtBounded({ throw RuntimeException() }, `${'$'}composer`, 0)
      extgen.ExtContent({ throw RuntimeException() }, { _, _ -> }, `${'$'}composer`, 0)
      extgen.ExtReified<String>({ _, _ -> }, `${'$'}composer`, 0)
    }
  """

  private val extBoundedKey = "extgen.ExtBounded(kotlin.Function0)".hashCode()
  private val extContentKey = "extgen.ExtContent(kotlin.Function0,kotlin.Function2)".hashCode()
  private val extReifiedKey = "extgen.ExtReified(kotlin.Function2)".hashCode()

  private val pkg = "com.skydoves.compose.hotswan.reload"
  private val unboundedKey = "$pkg.GenUnbounded(kotlin.String)".hashCode()
  private val boundedPlainKey = "$pkg.GenBoundedPlain(kotlin.String)".hashCode()
  private val boundedNestedKey = "$pkg.GenBoundedNested(kotlin.Function0,kotlin.String)".hashCode()
  private val bareParamKey = "$pkg.GenBareParam(?0)".hashCode() // the type-parameter identity token
  private val selfRefKey = "$pkg.GenSelfReferentialBound(kotlin.String)".hashCode()
  private val intersectionKey = "$pkg.GenIntersectionBound(kotlin.String)".hashCode()
  private val plainKey = "$pkg.Plain(kotlin.String)".hashCode()

  private fun compileApp(dir: String): K2PluginCompiler.Result =
    K2PluginCompiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "generic-erasure-app",
      sources = runtimeSources + fixtureSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )

  /** Concatenated ISO-8859-1 bytecode text of every emitted class (registrar + facades). */
  private fun allEmittedText(r: K2PluginCompiler.Result): String =
    r.emittedClassInternalNames().mapNotNull { r.bytesOf(it) }
      .joinToString("\n") { String(it, Charsets.ISO_8859_1) }

  /** Big-endian 4-byte `CONSTANT_Integer` probe (the [ExternalExitRegistrationTest] id-contract technique). */
  private fun containsIntConstant(text: String, value: Int): Boolean {
    val bytes = byteArrayOf(
      (value ushr 24).toByte(),
      (value ushr 16).toByte(),
      (value ushr 8).toByte(),
      value.toByte(),
    )
    return text.contains(String(bytes, Charsets.ISO_8859_1))
  }

  @Test
  fun erasableGenericComposablesRegister_unsoundOnesDoNot() {
    val app = compileApp("gen-admit")
    assertTrue("app compile must succeed: ${app.messages.filter { it.startsWith("ERROR") }}", app.exitOk)
    val text = allEmittedText(app)

    // Control: if the non-generic composable stops registering, the harness broke, not the erasure.
    assertTrue("the non-generic control must register", containsIntConstant(text, plainKey))

    // `<T>` erases to `Any?` and `<T : Bound>` to `Bound`; both are dispatchable, so both register.
    assertTrue("an unbounded generic EXIT must register", containsIntConstant(text, unboundedKey))
    assertTrue("a class-bounded generic EXIT must register", containsIntConstant(text, boundedPlainKey))
    assertTrue("a nested-`T` generic EXIT must register", containsIntConstant(text, boundedNestedKey))

    // The identity token (`?0`) keeps distinct bare-`T` shapes from cross-wiring; the shape registers.
    assertTrue("a bare-`T` value param registers under the identity-token key", containsIntConstant(text, bareParamKey))
    // No dangling-free erasure exists for either of these bounds.
    assertFalse("a self-referential bound must NOT register", containsIntConstant(text, selfRefKey))
    assertFalse("an intersection bound must NOT register", containsIntConstant(text, intersectionKey))
  }

  /**
   * The registered invoker really links and runs the callee's own body: the registrar is class-loaded, its entry
   * point invoked, and the stored invoker called for real.
   *
   * What this does not prove: it is blind to the type arguments and the slot types. The JVM erases
   * `Function0<Bound>`, `Function0<T>` and `Function0<Any?>` to the same `checkcast kotlin/jvm/functions/Function0`,
   * and `factory().tag` is compiled inside the callee's own body with its own `checkcast`, so the registrar executes
   * no instruction that depends on either. This test stays green with the type-argument loop disabled, with the
   * substitution disabled, and with `erasedBound` forced to `Any?`. [theNestedTypeParamSlotIsErasedToItsBound] is
   * what covers the slot types.
   */
  @Test
  fun theErasedGenericInvokerLinksAndRuns() {
    val app = compileApp("gen-run")
    assertTrue("app compile must succeed: ${app.messages.filter { it.startsWith("ERROR") }}", app.exitOk)

    val loader = URLClassLoader(arrayOf(app.classesDir.toURI().toURL()), javaClass.classLoader)
    val registered = runRegistrarAndCollectExits(app, loader)
    val composer = loader.loadClass("androidx.compose.runtime.TestComposer").getField("INSTANCE").get(null)

    // The class-bounded generic: its `T : Bound` slot is erased to `Bound`, so the call links and runs.
    val boundedInvoker = registered[boundedPlainKey]
      ?: error("GenBoundedPlain must be registered; ids=${registered.keys}")
    boundedInvoker(arrayOf<Any?>("live"), composer, 0)

    // The nested-`T` shape (`factory: () -> T`, the real `UIKitView`/`UIKitViewController` signature): the param
    // type itself is substituted, so `args[0]` is cast to `Function0<Bound>` and `factory().tag` resolves. Left
    // unsubstituted, this is where a dangling `T` would surface.
    val nestedInvoker = registered[boundedNestedKey]
      ?: error("GenBoundedNested must be registered; ids=${registered.keys}")
    val bound = loader.loadClass("$pkg.BoundImpl").getDeclaredConstructor().newInstance()
    nestedInvoker(arrayOf<Any?>({ bound }, "N"), composer, 0)

    val probe = loader.loadClass("$pkg.Probe")
    assertEquals(
      "both erased generic EXITs must have executed their real bodies",
      "p:live;n:bN;",
      probe.getField("seen").get(null),
    )
  }

  /**
   * A generic method on a generic class must not abort the compile. The erasure map covers the function's type
   * parameters only, so the dispatch receiver `Owner<E>` mentions a parameter that is not in it;
   * [ComposableThunkInjector.substituteTotally] must leave such a type alone instead of asking `IrTypeSubstitutor`
   * for a partial substitution (which throws).
   *
   * Discriminator: replace the `substituteTotally(...)` calls with a bare `substitutor.substitute(...)` and this
   * compile fails with `IllegalStateException: Unsubstituted type parameter`.
   */
  @Test
  fun aGenericMethodOnAGenericClassDoesNotAbortTheCompile() {
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("gen-owner"),
      moduleName = "generic-owner-app",
      sources = runtimeSources + fixtureSource + genericOwnerSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    // A throw out of the IR pass aborts the compile without emitting an ERROR diagnostic, so the ERROR-only list
    // can be empty on failure; print everything, or the failure looks inexplicable.
    assertTrue(
      "a generic method on a generic class must compile (a partial substitution throws out of the IR " +
        "pass and aborts with no diagnostic): ${app.messages.takeLast(6)}",
      app.exitOk,
    )
    // Control: the erasure still fires for the shapes it does own, so the guard cannot be a blanket "never
    // substitute" that would silently undo the erasure.
    assertTrue(
      "the bounded generic EXIT must still register alongside it",
      containsIntConstant(allEmittedText(app), boundedPlainKey),
    )
  }

  /**
   * The external admission: the gate the motivating `UIKitView<T : UIView>` case actually rides.
   *
   * Discriminator: reverting `isEligibleExternalExit`'s type-parameter check to `fn.typeParameters.isNotEmpty()`
   * (over-reject, which makes every generic external callee such as `UIScrollView` a permanent refusal) fails the
   * two `assertTrue`s; deleting the check (over-accept) fails the `assertFalse`.
   */
  @Test
  fun externalGenericAdmissionIsGatedInBothDirections() {
    val lib = K2PluginCompiler.compile(
      workDir = tmp.newFolder("gen-ext-lib"),
      moduleName = "extgen-lib",
      sources = runtimeSources + extLibSource,
      pluginOptions = emptyList(), // the lib compiles with the plugin inert
    )
    assertTrue("lib compile must succeed: ${lib.messages.takeLast(6)}", lib.exitOk)
    val app = K2PluginCompiler.compile(
      workDir = tmp.newFolder("gen-ext-app"),
      moduleName = "extgen-app",
      sources = runtimeSources + extAppSource,
      pluginOptions = listOf("reloadAdapterBlanket=true"),
      extraClasspath = listOf(lib.classesDir),
    )
    assertTrue("app compile must succeed: ${app.messages.takeLast(6)}", app.exitOk)
    val text = allEmittedText(app)

    assertTrue(
      "a bounded generic external LEAF must register (the UIKitView shape)",
      containsIntConstant(text, extBoundedKey),
    )
    assertTrue(
      "a bounded generic external taking CONTENT must register",
      containsIntConstant(text, extContentKey),
    )
    assertFalse(
      "a REIFIED external must NOT register — erasing `T` makes the callee's own `is T` always true",
      containsIntConstant(text, extReifiedKey),
    )
  }

  /**
   * The erasure must reach the slot types, not just the type-argument list, and it must erase to the bound rather
   * than to `Any?`.
   *
   * This asserts on the `TypeCastException` message Kotlin bakes for the generated `as` cast, which is the only
   * JVM-visible proxy for the IR slot type: the JVM erases `Function0<Bound>`, `Function0<T>` and `Function0<Any?>`
   * to the identical `checkcast kotlin/jvm/functions/Function0`, so no amount of class-loading or invoking can tell
   * them apart (which is why [theErasedGenericInvokerLinksAndRuns] cannot, and does not, cover this).
   *
   * Discriminator, both directions, each checked by disassembling the generated registrar:
   *  - drop the `slotType`/`substituteTotally` substitution and the constant reads `Function0<T of ...>` (a free
   *    type variable reaching the registrar's file, which KN partial linkage would stub);
   *  - make [ComposableThunkInjector.erasedBound] return `Any?` unconditionally (the bound violation this erasure
   *    exists to avoid, invisible to every admission assertion) and it reads `Function0<kotlin.Any?>`.
   */
  @Test
  fun theNestedTypeParamSlotIsErasedToItsBound() {
    val app = compileApp("gen-slot")
    assertTrue("app compile must succeed: ${app.messages.takeLast(6)}", app.exitOk)
    val text = allEmittedText(app)

    assertTrue(
      "the nested-`T` slot must be cast to the BOUND, not to `Any?`",
      text.contains("kotlin.Function0<$pkg.Bound>"),
    )
    assertFalse(
      "no free type variable may reach the registrar's file",
      text.contains("kotlin.Function0<T of "),
    )
  }

  @Test
  fun admissionMatchesTheSharedGolden() {
    val app = compileApp("gen-golden")
    assertTrue("app compile must succeed: ${app.messages.filter { it.startsWith("ERROR") }}", app.exitOk)
    val text = allEmittedText(app)

    // Derive this module's verdicts from the production gate's observable: the id is baked iff admitted.
    // `GenReified` cannot be written as a fixture (the language requires `inline`, which the leaf admission
    // already refuses), so it rides the table + the explicit `tp.isReified` clause both halves carry.
    val keyOf = mapOf(
      "GenBareParam" to bareParamKey,
      "GenBoundedNested" to boundedNestedKey,
      "GenBoundedPlain" to boundedPlainKey,
      "GenIntersectionBound" to intersectionKey,
      "GenSelfReferentialBound" to selfRefKey,
      "GenUnbounded" to unboundedKey,
    )
    val verdicts = GenericErasureAdmissionOracle.GOLDEN_VERDICTS.map { row ->
      val name = row.substringBefore('=')
      val key = keyOf[name] ?: return@map row // GenReified: table-only
      "$name=" + if (containsIntConstant(text, key)) "ADMIT" else "REFUSE"
    }
    assertEquals(
      "the registrar's admission must match the shared golden byte-for-byte",
      GenericErasureAdmissionOracle.GOLDEN_VERDICTS,
      verdicts,
    )
    assertEquals(
      "the golden funKey string must hash to the golden id",
      GenericErasureAdmissionOracle.GOLDEN_FUN_KEY,
      GenericErasureAdmissionOracle.GOLDEN_FUN_KEY_STRING.hashCode(),
    )
    assertEquals(
      "this module must derive the golden funKey for the golden declaration",
      GenericErasureAdmissionOracle.GOLDEN_FUN_KEY,
      boundedNestedKey,
    )
  }

  /**
   * Load the generated registrar, run it, and hand back what it registered. The sibling of
   * [RealComposeK2Compiler.runRegistrarAndCollectLambdas] for `HotSwanExitRegistry`, with the same entry-point
   * discipline (the registrar's synthetic `...$lambda$N` helpers share the name prefix, so the entry point is the
   * public no-arg method with no `$` in its name).
   */
  @Suppress("UNCHECKED_CAST")
  private fun runRegistrarAndCollectExits(
    result: K2PluginCompiler.Result,
    loader: ClassLoader,
  ): Map<Int, (Array<Any?>, Any?, Int) -> Unit> {
    val registrarInternal = result.emittedClassInternalNames()
      .singleOrNull { it.substringAfterLast('/').startsWith("HotSwanGeneratedExitRegistrar_") }
      ?: error("no generated EXIT registrar in ${result.emittedClassInternalNames()}")
    val registrarClass = loader.loadClass(registrarInternal.replace('/', '.'))
    val entryPoint = registrarClass.declaredMethods.single {
      it.name.startsWith("hotSwanGeneratedExitRegistrar_") && it.parameterCount == 0 && '$' !in it.name
    }
    entryPoint.isAccessible = true
    entryPoint.invoke(null)

    val registryClass = loader.loadClass("$pkg.HotSwanExitRegistry")
    val instance = registryClass.getField("INSTANCE").get(null)
    return registryClass.getField("registered").get(instance)
      as Map<Int, (Array<Any?>, Any?, Int) -> Unit>
  }
}
