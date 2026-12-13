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
@file:OptIn(
  org.jetbrains.kotlin.K1Deprecation::class,
  org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
  org.jetbrains.kotlin.config.CompilerConfiguration.Internals::class,
)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.diagnostics.impl.DiagnosticsCollectorImpl
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.render
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The injected `key(...)` call's source offset must not track the user's edits.
 *
 * [CallSiteKeyInjector] wraps every `@Composable` call site in
 * `androidx.compose.runtime.key(stableKey) { call() }`. The Compose compiler lowers that to
 * `Composer.startMovableGroup(sourceKey, dataKey)`, where `dataKey` is our `stableKey` and
 * `sourceKey` is Compose's own hash of the `key(...)` call's position relative to the
 * enclosing function's start. Compose reuses a movable group only when the whole
 * `JoinedKey(sourceKey, dataKey)` matches; a moved `sourceKey` makes the `Pending` lookup miss,
 * so Compose removes the old group and inserts a new one, discarding every slot beneath it.
 * If the injected call carried the original call's offsets, adding one character to a string
 * literal earlier in the same function would move that `sourceKey` and reset state such as a
 * lazy grid's scroll position.
 *
 * These tests assert the invariant at the seam that produces it: every injected `key(...)` call
 * sits at relative offset 0 from its enclosing function, in both a baseline source and a source
 * with a character inserted ahead of the call. Reverting the injector to `call.startOffset` fails
 * both of them.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
class CallSiteKeyOffsetStabilityTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /** One injected `key(...)` call, described the way Compose's `sourceKey` sees it. */
  private data class InjectedKey(
    val enclosingFunction: String,
    val stableKey: Int,
    /** `keyCall.startOffset - enclosingFunction.startOffset`, which is what Compose hashes. */
    val relativeOffset: Int,
  )

  // ── The sources under test ────────────────────────────────────────────────
  //
  // `Child`/`Other` are separate top-level @Composables so the injector actually wraps their
  // call sites (it skips `key`/`remember`/effect APIs by name). `Screen` holds a string literal
  // before both calls: growing it is the edit that would move the key.

  private fun screenSource(literal: String): String =
    """
    package probe

    import androidx.compose.runtime.Composable

    @Composable fun Child(text: String) { println(text) }
    @Composable fun Other(text: String) { println(text) }

    @Composable
    fun Screen() {
      val header = "$literal"
      Child(header)
      Other(header)
      Child(header)
    }
    """.trimIndent()

  @Test
  fun `injected key call sits at relative offset 0 in every enclosing function`() {
    val injected = injectedKeysFor(screenSource("HEADER"))
    assertTrue(
      "the injector must actually wrap something, otherwise this gate is vacuous",
      injected.isNotEmpty(),
    )
    for (k in injected) {
      assertEquals(
        "injected key(...) in ${k.enclosingFunction} must be anchored to the enclosing " +
          "function's own start, so Compose's movable-group sourceKey cannot move",
        0,
        k.relativeOffset,
      )
    }
  }

  @Test
  fun `growing a literal ahead of the call sites leaves every injected key untouched`() {
    val before = injectedKeysFor(screenSource("HEADER"))
    val after = injectedKeysFor(screenSource("HEADER-THAT-IS-MUCH-LONGER"))

    assertTrue("baseline must inject something", before.isNotEmpty())
    assertEquals(
      "a one-literal edit must not change how many call sites are wrapped",
      before.size,
      after.size,
    )
    assertEquals(
      "every injected key(...) must be byte-identical across a length-changing literal edit — " +
        "Compose's startMovableGroup sourceKey is derived from these offsets, and a moved " +
        "sourceKey re-creates the group and destroys every slot beneath it",
      before,
      after,
    )
  }

  @Test
  fun `sibling call sites share the anchor but stay distinguishable by their stable key`() {
    val inScreen = injectedKeysFor(screenSource("HEADER")).filter { it.enclosingFunction == "Screen" }
    assertTrue("expected the three wrapped calls in Screen", inScreen.size >= 3)
    // The anchor is deliberately shared: uniqueness is carried entirely by `dataKey`, so this
    // pins the safety argument for anchoring: JoinedKey(sourceKey, dataKey) still separates them.
    assertEquals(
      "all injected keys in one function share one anchor",
      1,
      inScreen.map { it.relativeOffset }.distinct().size,
    )
    assertEquals(
      "…so their stable keys MUST all differ, or two sibling movable groups would collide",
      inScreen.size,
      inScreen.map { it.stableKey }.distinct().size,
    )
  }

  // ── Composable lambdas are composable scopes ───────────────────────
  //
  // `Holder`/`Slot` stand in for `Column`/`Row`/`Scaffold`: a composable taking a
  // `@Composable`-typed parameter. `repeatTwice` stands in for `forEach`/`with`/`let`:
  // an inline, non-composable lambda parameter, which Kotlin still lets you call a
  // composable from. That is the shape in which an `insideComposable || wasInsideComposable`
  // design differs observably, and `lambdas passed to NON-composable parameters are not
  // composable scopes` is the test that rejects it.

  private fun lambdaSource(literal: String): String =
    """
    package probe

    import androidx.compose.runtime.Composable

    @Composable fun Child(text: String) { println(text) }
    @Composable fun Other(text: String) { println(text) }
    @Composable fun Holder(content: @Composable () -> Unit) { content() }
    @Composable fun Slot(header: @Composable () -> Unit, body: @Composable () -> Unit) {
      header(); body()
    }
    inline fun repeatTwice(block: () -> Unit) { block(); block() }

    @Composable
    fun Screen(items: List<String>) {
      Holder {
        val inner = "$literal"
        Child(inner)
        Other(inner)
      }
      Slot(header = { Child("h") }, body = { Other("b") })
      items.forEach { repeatTwice { Child(it) } }
    }
    """.trimIndent()

  @Test
  fun `calls nested in a composable lambda are wrapped at all`() {
    val injected = injectedKeysFor(lambdaSource("HEADER"))
    val inLambdas = injected.filter { it.enclosingFunction == "<anonymous>" }
    // 4: Child+Other in Holder's content, Child in Slot's header, Other in Slot's body.
    assertEquals(
      "every call inside a lambda passed to a @Composable-typed parameter must be wrapped " +
        "(the pre-compiler runs before ComposableLambdaAnnotator, so these lambdas " +
        "carry no @Composable annotation of their own and must not be skipped)",
      4,
      inLambdas.size,
    )
  }

  @Test
  fun `lambdas passed to NON-composable parameters are not composable scopes`() {
    val injected = injectedKeysFor(lambdaSource("HEADER"))
    // `repeatTwice` is inline with a plain `() -> Unit` parameter, so Kotlin permits the
    // composable call inside it, but it is not a composable scope, and admitting it is the
    // over-propagation an `insideComposable || wasInsideComposable` rule causes. Detection must
    // be by parameter type, so this lambda contributes nothing.
    assertEquals(
      "a lambda passed to a non-@Composable parameter type must never become a wrap site",
      4,
      injected.count { it.enclosingFunction == "<anonymous>" },
    )
  }

  @Test
  fun `an injected key inside a lambda is anchored to the LAMBDA, not the outer composable`() {
    val injected = injectedKeysFor(lambdaSource("HEADER"))
    val inLambdas = injected.filter { it.enclosingFunction == "<anonymous>" }
    assertTrue("expected wrapped calls inside the lambdas", inLambdas.isNotEmpty())
    for (k in inLambdas) {
      assertEquals(
        "Compose hashes `startOffset - currentFunctionScope.function.startOffset`, and it " +
          "pushes a FunctionScope for the LAMBDA — so anchoring on the outer composable " +
          "would give a non-zero distance that moves with any edit between the two",
        0,
        k.relativeOffset,
      )
    }
  }

  @Test
  fun `growing a literal INSIDE a composable lambda leaves every injected key untouched`() {
    val before = injectedKeysFor(lambdaSource("HEADER"))
    val after = injectedKeysFor(lambdaSource("HEADER-THAT-IS-MUCH-LONGER"))
    assertTrue("baseline must inject something", before.isNotEmpty())
    assertEquals(
      "the offset anchoring must hold for lambda-nested call sites too: a length-changing literal ahead of " +
        "them inside the same lambda must not move a single injected key",
      before,
      after,
    )
  }

  @Test
  fun `sibling composable lambdas never produce colliding stable keys`() {
    val injected = injectedKeysFor(lambdaSource("HEADER"))
    val inLambdas = injected.filter { it.enclosingFunction == "<anonymous>" }
    // Compose's own `sourceKey` cannot separate these: every lambda is `<anonymous>` with the
    // same parent and the same signature, and the anchor puts all of them at relative offset 0.
    // `Slot`'s header and body both call a composable at the same position in their body, so
    // only the stable key we compute keeps their movable groups apart.
    assertEquals(
      "sibling lambdas must not share a dataKey — two movable groups with the same " +
        "JoinedKey would be matched interchangeably by Compose's Pending lookup",
      inLambdas.size,
      inLambdas.map { it.stableKey }.distinct().size,
    )
  }

  @Test
  fun `inserting a lambda-taking sibling leaves the later lambda's keys untouched`() {
    val baseline = lambdaSource("HEADER")
    val widened = baseline.replace(
      "\n  Slot(header",
      "\n  Holder { Other(\"inserted\") }\n  Slot(header",
    )
    assertTrue("the probe edit must actually apply, or this gate is vacuous", widened != baseline)
    val before = injectedKeysFor(baseline)
    val after = injectedKeysFor(widened)
    val keysIn = { ks: List<InjectedKey> -> ks.map { it.stableKey }.toSet() }
    // The scope of a composable lambda is keyed on the call site it was passed to
    // (`<callee>#<paramIndex>` + a per-site ordinal), not on the lambda's lexical index. So a
    // newly inserted `Holder { }` above `Slot(...)` cannot re-label anything inside `Slot`.
    val slotKeysBefore = keysIn(before) - keysIn(after)
    assertTrue(
      "inserting a Holder{} sibling must ADD keys, never re-label the ones already there; " +
        "lost keys were $slotKeysBefore",
      slotKeysBefore.isEmpty(),
    )
    assertEquals(
      "…and it must add exactly the ONE key the new call site introduces — `Other`. `Holder` " +
        "itself carries a @Composable lambda and is therefore never wrapped (see the " +
        "leaves-only gate below)",
      1,
      (keysIn(after) - keysIn(before)).size,
    )
  }

  @Test
  fun `a call that carries a Composable lambda is never wrapped`() {
    val injected = injectedKeysFor(lambdaSource("HEADER"))
    // `Holder`/`Slot` take @Composable-typed parameters. Wrapping them would re-parent the
    // user's lambda underneath our synthetic `key { }` lambda, and Compose derives a lambda's
    // durable key from its enclosing-declaration path (`DurableKeyVisitor`, sibling-duplication
    // counter included). A moved durable key renames `ComposableSingletons$<File>Kt.lambda$<key>`,
    // a static field on a class already loaded in ART, which cannot gain fields at reload time:
    // adding two `Text` siblings could then fail the reload with `NoSuchFieldError`. Keys belong
    // on the leaves.
    val wrappedCallees = injected.map { it.stableKey }
    assertTrue("the gate must not be vacuous", wrappedCallees.isNotEmpty())
    val holderKeys = injectedKeysFor(
      """
      package probe

      import androidx.compose.runtime.Composable

      @Composable fun Child(text: String) { println(text) }
      @Composable fun Holder(content: @Composable () -> Unit) { content() }

      @Composable
      fun Screen() {
        Holder { Child("a") }
      }
      """.trimIndent(),
    )
    assertEquals(
      "exactly one wrap — the leaf `Child`; the container `Holder` must be left alone",
      1,
      holderKeys.size,
    )
    assertEquals(
      "…and it must be the one inside the lambda",
      "<anonymous>",
      holderKeys.single().enclosingFunction,
    )
  }

  /**
   * The typed state's key reads the hash of the group it is called in. With a key group of its own it would be
   * counted among the other `hotswanStateKey` calls of its function, so a state inserted above another would move
   * every later key onto its neighbour's value.
   */
  @Test
  fun `the typed state's key call is never wrapped`() {
    val keys = injectedKeysFor(
      """
      package probe

      import androidx.compose.runtime.Composable

      @Composable fun Child(text: String) { println(text) }
      @Composable fun hotswanStateKey(slot: Int, fp: Int): String? = null

      @Composable
      fun Screen() {
        val key = hotswanStateKey(1, 2)
        Child("a" + key)
      }
      """.trimIndent(),
    )
    assertEquals("exactly one wrap, the leaf `Child`", 1, keys.size)
  }

  // ── Harness ───────────────────────────────────────────────────────────────

  /** One injected `key(...)` call: its own type, and the type argument it was given. */
  private data class InjectedKeyType(val callType: String, val typeArgument: String)

  private fun arrayResultSource(): String =
    """
    package probe

    import androidx.compose.runtime.Composable

    @Composable fun Child(text: String) { println(text) }
    @Composable fun labels(): Array<String> = arrayOf("first", "second")

    @Composable
    fun Screen(index: Int) {
      Child(labels()[index])
    }
    """.trimIndent()

  @Test
  fun `injected key call is typed as the call it wraps, not as key's type parameter`() {
    val injected = runInjector(arrayResultSource(), ::collectInjectedKeyTypes)
    assertTrue(
      "the array-returning call must be wrapped, otherwise this gate is vacuous",
      injected.any { it.typeArgument == "kotlin.Array<kotlin.String>" },
    )
    for (k in injected) {
      assertEquals(
        "an injected key(...) call must be typed as the call it wraps, not as key's type parameter",
        k.typeArgument,
        k.callType,
      )
    }
  }

  private fun collectInjectedKeyTypes(module: IrModuleFragment): List<InjectedKeyType> {
    val out = mutableListOf<InjectedKeyType>()
    module.transform(
      object : IrElementTransformerVoid() {
        override fun visitCall(expression: IrCall): IrExpression {
          if (expression.symbol.owner.name.asString() == "key") {
            out += InjectedKeyType(
              callType = expression.type.render(),
              typeArgument = expression.typeArguments.first()?.render().orEmpty(),
            )
          }
          return super.visitCall(expression)
        }
      },
      null,
    )
    return out
  }

  private fun injectedKeysFor(source: String): List<InjectedKey> = runInjector(source, ::collectInjectedKeys)

  /**
   * Compile [source] in-process with K2 and run the real [CallSiteKeyInjector] over the module,
   * then pass the transformed module to [inspect].
   */
  private fun <T> runInjector(source: String, inspect: (IrModuleFragment) -> List<T>): List<T> {
    val workDir = tmp.newFolder()
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    File(srcDir, "Probe.kt").writeText(source)

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val collected = mutableListOf<T>()
    // Kotlin 2.4: both of these are mandatory; see InProcessKotlinCompiler for the full derivation
    // (extensions moved onto the CompilerConfiguration; the diagnostics collector getter throws when
    // unset, and the throw surfaces as 'produced nothing').
    val extensions = CompilerPluginRegistrar.ExtensionStorage()
    val diagnostics = DiagnosticsCollectorImpl()
    val disposable = Disposer.newDisposable("CallSiteKeyOffsetStabilityTest")
    try {
      val configuration = CompilerConfiguration.create(diagnostics, collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "probe-module")
        extensionsStorage = extensions
        // Registered through production's own by-name reflective shim, so the probe wires the
        // extension exactly the way a consumer build does on both a 2.3.x and a 2.4.x compiler.
        extensions.registerExtensionCompat(
          IrGenerationExtension.Companion,
          object : IrGenerationExtension {
            override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
              // The production entry point, verbatim (CallSiteKeyInjectionExtension.generate).
              moduleFragment.transform(CallSiteKeyInjector(pluginContext), null)
              collected += inspect(moduleFragment)
            }
          },
        )
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }

      // The K2 frontend + our IR pass is all this test needs, and all it can have: the injected
      // `key(stableKey) { ... }` carries a `@Composable` lambda that only the Compose compiler
      // plugin knows how to lower, and that plugin is deliberately not registered here (the same
      // limit `:interpreter-compiler`'s harness documents). JVM codegen therefore throws after
      // our extension has already run and recorded, which is why the result is ignored and the
      // real check is `collected`, populated inside `generate` above. A frontend failure would
      // leave it empty, and every test asserts non-emptiness.
      runCatching { compileForTest(configuration, disposable) }
      check(collected.isNotEmpty()) {
        "the probe compile produced no injected key(...) calls — the frontend most likely " +
          "failed:\n${messages.joinToString("\n")}"
      }
    } finally {
      Disposer.dispose(disposable)
    }
    return collected
  }

  /**
   * Walk the transformed module with the same `IrElementTransformerVoid` API the injector
   * itself uses (recording only; every node is returned unchanged) and report each surviving
   * `androidx.compose.runtime.key(...)` call together with the enclosing named function it was
   * injected into.
   */
  private fun collectInjectedKeys(module: IrModuleFragment): List<InjectedKey> {
    val out = mutableListOf<InjectedKey>()
    module.transform(
      object : IrElementTransformerVoid() {
        private var current: IrSimpleFunction? = null

        override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
          val prev = current
          // Track the innermost function that came from source. That is what Compose's
          // `sourceKey()` measures against: `ComposableFunctionBodyTransformer` pushes a
          // `FunctionScope` for every function (user lambdas included) and hashes
          // `startOffset - currentFunctionScope.function.startOffset`. The only functions
          // skipped here are the injector's own synthetic `key { … }` lambdas, which carry
          // `SYNTHETIC_OFFSET` and never hold an injected key of their own.
          if (declaration.startOffset >= 0) current = declaration
          val r = super.visitSimpleFunction(declaration)
          current = prev
          return r
        }

        override fun visitCall(expression: IrCall): IrExpression {
          if (expression.symbol.owner.name.asString() == "key") {
            val fn = current
            if (fn != null) {
              out += InjectedKey(
                enclosingFunction = fn.name.asString(),
                stableKey = firstIntConstant(expression),
                relativeOffset = expression.startOffset - fn.startOffset,
              )
            }
          }
          return super.visitCall(expression)
        }
      },
      null,
    )
    return out
  }

  /** The `stableKey` the injector put in the `vararg keys` slot. */
  private fun firstIntConstant(call: IrCall): Int {
    var found = Int.MIN_VALUE
    call.transform(
      object : IrElementTransformerVoid() {
        override fun visitConst(expression: IrConst): IrExpression {
          val v = expression.value
          if (found == Int.MIN_VALUE && v is Int) found = v
          return super.visitConst(expression)
        }
      },
      null,
    )
    return found
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }
}
