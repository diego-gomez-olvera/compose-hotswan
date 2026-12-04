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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * K2 `ComposableFunction{N}` goldens. K2's Compose FIR plugin lowers a `@Composable (P1..Pn) -> R` parameter
 * type to the special function kind `androidx.compose.runtime.internal.ComposableFunction{N}`, not a
 * `kotlin.Function{N}` carrying a `@Composable` type annotation. An annotation-only `isComposableFunctionType`
 * is therefore never true on real K2 output, which would leave the whole op-6 content path (and every funKey
 * involving a content param) dead on real code while goldens whose stubs keep the annotated
 * `kotlin.Function{N}` shape stay green. These fixtures declare the exact K2 fq-names (see
 * `composestubs/ComposeInternalFunctionStubs.kt`) so the param types resolve byte-identically to a real
 * compile, and prove:
 *  - the content-path emission `[6, id, nestedIdx]` fires through a CFN-typed content param, with the same
 *    ops the annotated shape produces;
 *  - funKey parity: a `ComposableFunction0` param renders in `stableKey`/`calleeKey` as the post-lowering
 *    `kotlin.Function2` (`FunKey.kt`'s `composableFunKeyString` reads the already-lowered
 *    `type.classFqName`, and Compose's ComposerParamTransformer rewrites CF{N} → `Function{N+2}`), so the
 *    32-bit ids stay byte-identical across the pre/post/runtime halves; arities 0/1/2 pinned;
 *  - multi-param content, omitted defaulted args and stored locals work through CFN recognition;
 *  - op-18: CF1 content (the scoped `BoxScope.() -> Unit` shape and the single-arg item lambda; with these
 *    SAM stubs the binder is the lambda's value param, and the scoped golden test covers the true
 *    extension-receiver binder) converts via `OP_INVOKE_COMPOSABLE_CONTENT_SCOPED` with the binder at the
 *    nested stream's `params[0]` (the pinned contract);
 *  - forwarded content stays bailed.
 */
class OpStreamProducerCfnGoldenTest {

  // Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns (as in the main golden test).
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_CONTENT = 6
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_CONSUME_COMPOSITION_LOCAL = 10
  private val OP_INVOKE_GETTER = 11
  private val OP_PUSH_DEFAULT_OMITTED = 12
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED = 18

  // The funKey-parity contract strings: exactly what the post-lowering `composableFunKeyString`
  // (interpreter-compiler/…/FunKey.kt: `"<fqName>(<type.classFqName>,…)"`) computes after Compose's
  // ComposerParamTransformer has rewritten `ComposableFunction{N}` → `kotlin.Function{N+2}` (composer +
  // changed appended). A CFN param must therefore render as `kotlin.Function{N+2}` on the pre side or
  // every id diverges from the runtime `hotswanFunKey` / adapter-subject key.
  private val CONTAINER_K2_KEY = "com.skydoves.compose.hotswan.reload.ContainerK2(kotlin.Function2)"
  private val CONTAINER_K2_ID = CONTAINER_K2_KEY.hashCode()
  private val LABEL_ID = "com.skydoves.compose.hotswan.reload.Label(kotlin.String)".hashCode()
  private val TITLED_CARD_K2_ID =
    "com.skydoves.compose.hotswan.reload.TitledCardK2(kotlin.String,kotlin.Function2)".hashCode()
  private val FANCY_CARD_K2_ID =
    "com.skydoves.compose.hotswan.reload.FancyCardK2(kotlin.String,com.skydoves.compose.hotswan.reload.TestStyle,kotlin.Function2)"
      .hashCode()
  private val CARD_LIKE_K2_ID =
    "com.skydoves.compose.hotswan.reload.CardLikeK2(kotlin.String,kotlin.Function2)".hashCode()
  private val OPTIONAL_CONTENT_K2_ID =
    "com.skydoves.compose.hotswan.reload.OptionalContentK2(kotlin.String,kotlin.Function2)".hashCode()
  private val SCOPED_BOX_K2_ID = "com.skydoves.compose.hotswan.reload.ScopedBoxK2(kotlin.Function3)".hashCode()
  private val SCOPE_CONSUMER_ID =
    "com.skydoves.compose.hotswan.reload.ScopeConsumer(com.skydoves.compose.hotswan.reload.FakeScope)".hashCode()

  // Theme ids (fixture-module formulas, as in the main golden test).
  private val LOCAL_TEST_TYPOGRAPHY_ID = "com.skydoves.compose.hotswan.reload.LocalTestTypography".hashCode()
  private val GETTER_TYPOGRAPHY_H2_ID = "com.skydoves.compose.hotswan.reload.TestTypography.h2".hashCode()

  // Fixture param types are the real K2 classifiers (resolved from the classpath stub declaring the exact
  // `androidx.compose.runtime.internal.ComposableFunction{N}` fq-names), with no `@Composable` type
  // annotation on them, exactly as K2 emits.
  private val fixtures = mapOf(
    "CfnFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.internal.ComposableFunction0
      import androidx.compose.runtime.internal.ComposableFunction1
      import androidx.compose.runtime.internal.ComposableFunction2
      import androidx.compose.runtime.staticCompositionLocalOf

      // EXIT targets — content params carry the K2 `ComposableFunction{N}` classifiers.
      @Composable fun Label(text: String) { }
      @Composable fun ContainerK2(content: ComposableFunction0<Unit>) { }
      @Composable fun TitledCardK2(title: String, content: ComposableFunction0<Unit>) { }
      @Composable fun FancyCardK2(title: String, style: TestStyle, content: ComposableFunction0<Unit>) { }
      @Composable fun CardLikeK2(title: String = "", content: ComposableFunction0<Unit>) { }
      @Composable fun OptionalContentK2(tag: String, content: ComposableFunction0<Unit> = ComposableFunction0 { }) { }
      // Arity-1 shapes — the SCOPED content (`BoxScope.() -> Unit` — K2 counts the receiver, so it is CF1)
      // and the single-arg item lambda now CONVERT via op-18; CF2 (pane) stays the documented-gap BAIL.
      class FakeScope
      @Composable fun ScopedBoxK2(content: ComposableFunction1<FakeScope, Unit>) { }
      @Composable fun ScopeConsumer(s: FakeScope) { }
      @Composable fun PaneHostK2(pane: ComposableFunction2<Int, Boolean, Unit>) { }

      // Theme fixtures (the app-theme object shape, as in the main golden test).
      class TestStyle(val label: String)
      class TestTypography(val h2: TestStyle)
      val LocalTestTypography = staticCompositionLocalOf { TestTypography(TestStyle("h2")) }
      object TestTheme {
        val typography: TestTypography @Composable get() = LocalTestTypography.current
      }

      // ── PRODUCE — the op-6 content path + the omitted-default and theme-arg shapes, all through CFN recognition ──
      @Composable fun ContainerK2Host() { ContainerK2 { Label("Nested") } }
      @Composable fun TitledK2Host() { TitledCardK2("T") { Label("N") } }
      @Composable fun CardK2Host(title: String) { FancyCardK2(title, TestTheme.typography.h2) { Label("In") } }
      @Composable fun OmitOtherArgContentK2Host() { CardLikeK2 { Label("y") } }
      @Composable fun OmitContentK2Host() { OptionalContentK2("t") }
      @Composable fun LocalThenContentK2Host() { val t = "T"; TitledCardK2(t) { Label("N") } }

      // ── op-18 PRODUCE — CF1 content (the K2 SAM-stub vantage: the binder is the lambda's VALUE param) ──
      @Composable fun ScopedEmptyK2Host() { ScopedBoxK2 { _ -> } }
      @Composable fun ScopedBinderForwardK2Host() { ScopedBoxK2 { s -> ScopeConsumer(s) } }

      // ── arity-2 content converts via op-40 ──
      @Composable fun BailPaneContentK2() { PaneHostK2 { _, _ -> } }
      @Composable fun BailForwardedContentK2(content: ComposableFunction0<Unit>) { ContainerK2(content) }
    """.trimIndent(),
  )

  /**
   * The op-6 content path fires on the K2 param-type shape. Without CFN recognition the annotation-only check
   * never matches, so `contentParams` is empty and the call bails as an "unsupported arg". The produced
   * ops/consts are byte-identical to the annotated-shape `ContainerHost` golden; only the callee id differs (a
   * different fqName), and that id carries the funKey-parity point: `kotlin.Function2` in the signature, per
   * the post-lowering `composableFunKeyString` formula.
   */
  @Test
  fun producer_cfnContentPath_emitsOp6_withLoweredFunction2FunKey() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("cfncontent"))
    assertTrue("compile failed: $messages", ok)

    // { ContainerK2 { Label("Nested") } } → [6, CONTAINER_K2_ID, 0], consts [Nested([4, LABEL_ID, 1, 0])].
    val expectedNested = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("Nested")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_K2_ID, 0),
        listOf(Const.Nested(expectedNested)),
        0,
      ),
      out.produced.getValue("ContainerK2Host"),
    )

    // The dispatch id at ops[1] is the FunKey.kt-style computation over the post-lowering signature.
    val containerHostOps = out.produced.getValue("ContainerK2Host")!!.ops
    println("[CFN] content-callee funKey stableKey(ContainerK2) = ${out.stableKeys["ContainerK2"]}")
    println("[CFN] content-callee funKey funKeyFor(ContainerK2) = ${out.funKeys["ContainerK2"]}")
    assertEquals(CONTAINER_K2_ID, containerHostOps[1])

    // (literal other-arg) { TitledCardK2("T") { Label("N") } }: literal const pushed first (index 0), the
    // nested stream's const last (index 1), the same pinned pool order as the annotated-shape golden.
    val nestedN = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("N")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT, TITLED_CARD_K2_ID, 1),
        listOf(Const.S("T"), Const.Nested(nestedN)),
        0,
      ),
      out.produced.getValue("TitledK2Host"),
    )
  }

  /**
   * `stableKey`/`funKeyFor` render CF{N} as `kotlin.Function{N+2}`. The manifest `reloadableDecls[].key`
   * (= [OpStreamProducer.stableKey]) must be byte-identical to the post-lowering adapter-subject key
   * (`FunKey.kt`'s `composableFunKeyString` over the ComposerParamTransformer-rewritten types). Rendering a
   * CFN param as its raw `androidx.compose.runtime.internal.ComposableFunction{N}` fq-name would make every
   * content-taking composable's pre-side key/funKey diverge from the runtime/adapter halves, so the
   * covered∩adapter fast-path intersection could never match. Arities 0 (`Function2`), 1 (`Function3`),
   * 2 (`Function4`) pinned.
   */
  @Test
  fun producer_cfnParams_renderAsLoweredFunctionNPlus2_inStableKeyAndFunKey() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("cfnfunkey"))
    assertTrue("compile failed: $messages", ok)

    // CF0 content param → kotlin.Function2 (the `CONTAINER_ID`-style runtime key).
    assertEquals(CONTAINER_K2_KEY, out.stableKeys["ContainerK2"])
    assertEquals(CONTAINER_K2_ID, out.funKeys["ContainerK2"])
    // CF1 (incl. the receiver-scoped shape) → kotlin.Function3; CF2 → kotlin.Function4.
    assertEquals(
      "com.skydoves.compose.hotswan.reload.ScopedBoxK2(kotlin.Function3)",
      out.stableKeys["ScopedBoxK2"],
    )
    assertEquals(
      "com.skydoves.compose.hotswan.reload.PaneHostK2(kotlin.Function4)",
      out.stableKeys["PaneHostK2"],
    )
    // A host declaring a CFN param renders identically (the manifest key for a forwarded-content host).
    assertEquals(
      "com.skydoves.compose.hotswan.reload.BailForwardedContentK2(kotlin.Function2)",
      out.stableKeys["BailForwardedContentK2"],
    )
    // The 32-bit funKey is exactly the stableKey's hashCode (single derivation).
    assertEquals(CONTAINER_K2_KEY.hashCode(), out.funKeys["ContainerK2"])
  }

  /**
   * Multi-param content, omitted defaults and stored locals through CFN recognition. (a) multi-param
   * content: a live param + a stacked theme chain pushed in source-param order before the unchanged content
   * terminator; (b) an omitted-defaulted other arg (sentinel push) on a CFN content callee; (c) an omitted
   * defaulted CFN content lambda rides the leaf/stack form (sentinel in the content position, no nested
   * const); (d) a stored local read as a content-callee arg. All byte-identical to the annotated-shape
   * goldens modulo ids.
   */
  @Test
  fun producer_cfnMultiParamAndStoredLocalShapes_matchLegacyGoldens() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("cfnshapes"))
    assertTrue("compile failed: $messages", ok)

    // (a) { FancyCardK2(title, TestTheme.typography.h2) { Label("In") } }.
    // The nested count is the enclosing frame's arity (1), not 0: an arity-0 content sub-stream shares the
    // enclosing `params` array, which the runtime threads (`runOps(nested, params, c2)`) and
    // `validateOpStream` bounds by the same `valueParamCount`. The ops/consts are unchanged.
    // Wire-inert: the runtime `OpStream` carries no `valueParamCount` at all (it is threaded per funKey from
    // `HotSwanBlocks.install`), and `OpStreamReloadCodec`'s KDoc states a nested stream's count is decorative.
    val nestedIn = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("In")),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_INVOKE_COMPOSABLE_CONTENT, FANCY_CARD_K2_ID, 0,
        ),
        listOf(Const.Nested(nestedIn)),
        1,
      ),
      out.produced.getValue("CardK2Host"),
    )

    // (b) { CardLikeK2 { Label("y") } }: title omitted on a CFN content callee.
    val nestedY = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("y")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_CONTENT, CARD_LIKE_K2_ID, 0),
        listOf(Const.Nested(nestedY)),
        0,
      ),
      out.produced.getValue("OmitOtherArgContentK2Host"),
    )

    // (c) { OptionalContentK2("t") }: the omitted CFN content rides the leaf/stack form.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_STACK, OPTIONAL_CONTENT_K2_ID, 2),
        listOf(Const.S("t")),
        0,
      ),
      out.produced.getValue("OmitContentK2Host"),
    )

    // (d) { val t = "T"; TitledCardK2(t) { Label("N") } }: a stored local feeding a CFN content callee.
    val nestedN = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("N")),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0, OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_CONTENT, TITLED_CARD_K2_ID, 1,
        ),
        listOf(Const.S("T"), Const.Nested(nestedN)),
        0,
      ),
      out.produced.getValue("LocalThenContentK2Host"),
    )
  }

  /**
   * Op-18: CF1 content converts under the K2 param-type shape. With these SAM stubs the lambda's binder is
   * its single value param (a real K2 scoped lambda binds an extension receiver, covered by
   * `OpStreamProducerScopedContentGoldenTest`); either way the binder is the nested stream's `params[0]`
   * (the pinned contract), so a binder use forwards as `OP_LOAD_PARAM 0`.
   */
  @Test
  fun producer_cfnArity1Content_emitsOp18_withBinderAsParamsZero() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("cfnscoped"))
    assertTrue("compile failed: $messages", ok)

    // { ScopedBoxK2 { _ -> } }: an empty scoped body, nested = an empty stream in the [binder] space.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_BOX_K2_ID, 0),
        listOf(Const.Nested(OpStreamModel(intArrayOf(), emptyList(), 1))),
        0,
      ),
      out.produced.getValue("ScopedEmptyK2Host"),
    )

    // { ScopedBoxK2 { s -> ScopeConsumer(s) } }: the binder forwards from params[0] into a real EXIT.
    val nestedBinderForward = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, SCOPE_CONSUMER_ID, 1),
      emptyList(),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, SCOPED_BOX_K2_ID, 0),
        listOf(Const.Nested(nestedBinderForward)),
        0,
      ),
      out.produced.getValue("ScopedBinderForwardK2Host"),
    )
  }

  /**
   * Arity-2 content converts via op-40, and a forwarded content param (no literal body at this site) stays
   * bailed. Pinned so a future widening is a conscious contract change, not an accident.
   */
  @Test
  fun producer_cfnScopedItemAndForwardedContent_stayBailed() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("cfnbail"))
    assertTrue("compile failed: $messages", ok)

    // PaneHostK2's two-binder content rides op-40 (params' = [scope, item] + …). The forwarded content stays
    // the documented gap.
    assertTrue(
      "BailPaneContentK2 converts via op-40 now; saw ${out.produced["BailPaneContentK2"]}",
      out.produced["BailPaneContentK2"] != null,
    )
    assertTrue(
      "the op-40 terminator must appear",
      out.produced["BailPaneContentK2"]!!.ops.contains(40),
    )
    assertTrue("BailForwardedContentK2 seen", out.produced.containsKey("BailForwardedContentK2"))
    assertNull(
      "a FORWARDED content stays bailed (no body at this site)",
      out.produced["BailForwardedContentK2"],
    )
  }

  // In-process K2 (FIR) JVM compiler, like OpStreamProducerGoldenTest; additionally records each top-level
  // function's `stableKey`/`funKeyFor` (the funKey-parity subjects).
  private data class Compiled(
    val success: Boolean,
    val messages: List<String>,
    val out: Captured,
  )

  private class Captured {
    val produced = LinkedHashMap<String, OpStreamModel?>()
    val stableKeys = LinkedHashMap<String, String?>()
    val funKeys = LinkedHashMap<String, Int?>()
  }

  private fun compileAndProduce(workDir: File): Triple<Boolean, List<String>, Captured> {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val captured = Captured()
    val disposable = Disposer.newDisposable("OpStreamProducerCfnGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-cfn-test-module")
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
      configuration.registerIrExtensionsForTest(CfnProducerCaptureExtension(captured))
      val ok = compileForTest(configuration, disposable)
      return Triple(ok, messages.toList(), captured)
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-cfn-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  /** Read-only extension: records model + stableKey + funKey for every top-level function. */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private class CfnProducerCaptureExtension(
    private val sink: Captured,
  ) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
      for (file in moduleFragment.files) {
        for (decl in file.declarations) {
          if (decl is IrSimpleFunction) {
            val name = decl.name.asString()
            sink.produced[name] = OpStreamProducer.bodyToOpStream(decl)
            sink.stableKeys[name] = OpStreamProducer.stableKey(decl)
            sink.funKeys[name] = OpStreamProducer.funKeyFor(decl)
          }
        }
      }
    }
  }
}
