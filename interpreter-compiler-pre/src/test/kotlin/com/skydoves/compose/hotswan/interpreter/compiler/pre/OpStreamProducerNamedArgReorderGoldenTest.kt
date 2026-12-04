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
 * K2 named-argument reordering goldens. A call site whose named args are out of declared parameter order
 * compiles (K2) to an `IrBlock(origin = ARGUMENTS_REORDERING_FOR_CALL)` when hoisting is needed:
 * single-assignment tmp `val`s for the evaluation-order-sensitive (non-trivial) args in evaluation (source)
 * order, then the call reading the tmps in parameter order. A trivial const literal / immutable param read is
 * reused inline in the call with no tmp (pinned by these goldens against this harness's own K2 compile). The
 * block is not an [org.jetbrains.kotlin.ir.expressions.IrCall], so without dedicated handling the whole body
 * would bail. Proves:
 *  - a hoisted-tmp reordered call converts via the existing local ops: the tmp binds through `[15, slot]`
 *    (`OP_STORE_LOCAL`) and the call's tmp read resolves to `[16, slot]` (`OP_LOAD_LOCAL`), no new opcodes;
 *    evaluation order (tmps first, in source order) and parameter order (pop order) both hold;
 *  - const-only / param-only out-of-order named calls (which K2 emits with no block) take the unchanged
 *    encodings, byte-identical to positional calls, including inside nested content;
 *  - an arithmetic tmp initializer converts through the registered `kotlin.Int.plus` call.
 */
class OpStreamProducerNamedArgReorderGoldenTest {

  // Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns (as in the main golden test).
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_INVOKE_COMPOSABLE_CONTENT = 6
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_CONSUME_COMPOSITION_LOCAL = 10
  private val OP_INVOKE_GETTER = 11
  private val OP_INVOKE_REGISTERED = 13
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16

  // The registered-fn contract id for the stdlib arithmetic member (declared signature; the dispatch
  // receiver is not in the signature though it is pushed as args[0]).
  private val INT_PLUS_ID = "kotlin.Int.plus(kotlin.Int)".hashCode()

  // The `Modifier` companion root id + the `Modifier.pad(top, bottom)` extension-factory contract id
  // (extension receiver `Modifier` leads the signature, then the declared value params in declared order).
  private val MODIFIER_COMPANION_ROOT_ID = "androidx.compose.ui.Modifier.Companion()".hashCode()
  private val PAD_ID =
    "com.skydoves.compose.hotswan.reload.pad(androidx.compose.ui.Modifier,kotlin.Int,kotlin.Int)".hashCode()
  private val BOXED_ID = "com.skydoves.compose.hotswan.reload.Boxed(androidx.compose.ui.Modifier)".hashCode()

  // Callee ids: the same `"<fqName>(<sig>)".hashCode()` contract formula as every other golden.
  private val BADGE_ID = "com.skydoves.compose.hotswan.reload.Badge(kotlin.Int,kotlin.Boolean)".hashCode()
  private val UILABELED_ID = "com.skydoves.compose.hotswan.reload.UiLabeled(kotlin.Int,kotlin.String)".hashCode()
  private val CONTAINER_ID = "com.skydoves.compose.hotswan.reload.Container(kotlin.Function2)".hashCode()
  private val THEMED_TEXT_ID =
    "com.skydoves.compose.hotswan.reload.ThemedText(kotlin.String,com.skydoves.compose.hotswan.reload.TestStyle)"
      .hashCode()
  private val LOCAL_TEST_TYPOGRAPHY_ID = "com.skydoves.compose.hotswan.reload.LocalTestTypography".hashCode()
  private val GETTER_TYPOGRAPHY_H2_ID = "com.skydoves.compose.hotswan.reload.TestTypography.h2".hashCode()

  private val fixtures = mapOf(
    "ReorderFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.staticCompositionLocalOf
      import androidx.compose.runtime.Stable
      import androidx.compose.ui.Modifier

      // EXIT targets.
      @Composable fun Badge(count: Int, loud: Boolean) { }
      @Composable fun UiLabeled(count: Int, text: String) { }
      @Composable fun Container(content: @Composable () -> Unit) { content() }
      @Composable fun ThemedText(text: String, style: TestStyle) { }
      @Composable fun Boxed(modifier: Modifier) { }

      // A plain (non-@Composable) `@Stable` Modifier FACTORY with two params — a reordering block forms when
      // its named args are supplied out of declared order (`pad(bottom = …, top = …)`), the real-world
      // `.clickable(onClick = …, role = …)` / `.border(…)` shape as a MODIFIER-CHAIN LINK.
      @Stable fun Modifier.pad(top: Int, bottom: Int): Modifier = this

      // Theme fixtures (the app-theme object shape, as in the main golden test).
      class TestStyle(val label: String)
      class TestTypography(val h2: TestStyle)
      val LocalTestTypography = staticCompositionLocalOf { TestTypography(TestStyle("h2")) }
      object TestTheme {
        val typography: TestTypography @Composable get() = LocalTestTypography.current
      }

      // ── PRODUCE ──
      // literals out of declared order (count, loud declared; loud named first).
      @Composable fun ReorderedLiteralHost() { Badge(loud = true, count = 5) }
      // a live param + a literal, out of order (text named first; count declared first).
      @Composable fun ReorderedParamHost(name: String) { UiLabeled(text = name, count = 7) }
      // a theme-token chain tmp + a literal tmp, out of order (the real-screen `Text(style = …, text = …)`).
      @Composable fun ReorderedThemeHost() { ThemedText(style = TestTheme.typography.h2, text = "a") }
      // named args IN declared order — K2 emits NO reordering block → the legacy all-literal encoding.
      @Composable fun NamedInOrderHost() { Badge(count = 5, loud = true) }
      // the reordering block inside NESTED content (fresh slot space per sub-stream).
      @Composable fun ReorderedInContentHost() { Container { Badge(loud = true, count = 5) } }
      // ── VALUE-POSITION reorder: a Modifier-chain LINK whose named args are out of declared order with
      //    NON-TRIVIAL (hoisted) values (`Modifier.pad(bottom = b + 1, top = t + 1)`). The link compiles to an
      //    ARGUMENTS_REORDERING_FOR_CALL block in a VALUE (chain-receiver) position, which would otherwise
      //    bail as a `ROOT IrBlockImpl`. Each tmp binds through a local slot (in EVALUATION/source order:
      //    bottom then top), then the registered factory call reads them in PARAMETER order (top, bottom).
      @Composable fun ReorderedModifierLinkHost(t: Int, b: Int) {
        Boxed(modifier = Modifier.pad(bottom = b + 1, top = t + 1))
      }

      // ── an ARITHMETIC tmp initializer converts: `n + 1` is `kotlin.Int.plus`, an
      //    auto-registrable stdlib member factory (stable Int return), so the hoisted tmp rides the
      //    registered op-13 call instead of bailing the whole body.
      @Composable fun ReorderedArithmeticTmp(n: Int) { Badge(loud = true, count = n + 1) }

      // ── BAIL — an unsupported tmp initializer (a string-template concatenation, which the producer does
      //    not encode) must still BAIL the whole body.
      @Composable fun BailReorderedUnsupportedTmp(n: Int) { Badge(loud = true, count = "${'$'}n".length) }
    """.trimIndent(),
  )

  /**
   * The convertible reordered shapes, pinned to the K2 emission of this harness's own compile: K2
   * materializes the `ARGUMENTS_REORDERING_FOR_CALL` block only when an evaluation-order-sensitive
   * (non-trivial) argument needs hoisting; a const literal and a plain param/`val` read are reused directly
   * in the call's (parameter-order) argument list with no tmp. So:
   *  - const-only / param-only out-of-order named calls compile to no block at all → the all-literal /
   *    value-stack encodings, byte-identical to positional calls;
   *  - a non-trivial arg (here a theme-token chain) gets a tmp `val` → `[15, slot]` via the existing
   *    stored-local path, and the call's tmp read loads `[16, slot]`: the block conversion proper.
   */
  @Test
  fun producer_reorderedNamedArgs_convertViaLocalSlots() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("reorder"))
    assertTrue("compile failed: $messages", ok)

    // { Badge(loud = true, count = 5) }: both args are consts, so K2 emits no reordering block (constant
    // evaluation order is unobservable). The plain call converts through the all-literal encoding, in
    // parameter order, byte-identical to the positional `Badge(5, true)` golden.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1),
        listOf(Const.I(5), Const.B(true)),
        0,
      ),
      produced.getValue("ReorderedLiteralHost"),
    )

    // { UiLabeled(text = name, count = 7) }: a const + an immutable param read, still no block (both are
    // reusable without hoisting) → the value-stack mixed encoding, identical to the positional `DemoMixed`.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, UILABELED_ID, 2),
        listOf(Const.I(7)),
        1,
      ),
      produced.getValue("ReorderedParamHost"),
    )

    // { ThemedText(style = TestTheme.typography.h2, text = "a") }: the common `Text(style=…, text=…)` shape
    // and the block-exercising golden. The theme chain is non-trivial, so K2 hoists it into a tmp `val`
    // before the (later-in-source) literal is evaluated. The tmp binds through the stored-local path
    // (`[15, 0]`, ops only the reordering handler can emit for a bare call statement), then the call pushes
    // text ("a", inline const) and style (`[16, 0]` tmp read) in parameter order.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_CONSUME_COMPOSITION_LOCAL, LOCAL_TEST_TYPOGRAPHY_ID,
          OP_INVOKE_GETTER, GETTER_TYPOGRAPHY_H2_ID,
          OP_STORE_LOCAL, 0,
          OP_LOAD_CONST, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_COMPOSABLE_STACK, THEMED_TEXT_ID, 2,
        ),
        listOf(Const.S("a")),
        0,
      ),
      produced.getValue("ReorderedThemeHost"),
    )

    // { Badge(count = 5, loud = true) }: in-order named args, no block, the all-literal encoding.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1),
        listOf(Const.I(5), Const.B(true)),
        0,
      ),
      produced.getValue("NamedInOrderHost"),
    )

    // { Container { Badge(loud = true, count = 5) } }: the const-only reorder inside nested content also
    // converts (no block → the nested encoding, byte-identical to an in-order call).
    val expectedNested = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 0, 1),
      listOf(Const.I(5), Const.B(true)),
      0,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0),
        listOf(Const.Nested(expectedNested)),
        0,
      ),
      produced.getValue("ReorderedInContentHost"),
    )

    // { Boxed(modifier = Modifier.pad(bottom = b + 1, top = t + 1)) }: a modifier-chain link whose named args
    // are out of declared order with hoisted (non-trivial) values. K2 hoists the receiver (`Modifier`) too when
    // named args need reordering, so the block binds three tmps in evaluation (source) order (receiver → slot
    // 0, bottom (b+1) → slot 1, top (t+1) → slot 2), then the `pad` factory reads them in parameter order
    // (receiver = slot 0, top = slot 2, bottom = slot 1). `Boxed`'s single Modifier arg then rides the
    // value-stack EXIT. Params are (t, b) → t = param 0, b = param 1. Proves a reordered chain link converts
    // through the existing local-slot + registered-call ops.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          // tmp0 = Modifier receiver (source-order first)
          OP_INVOKE_REGISTERED, MODIFIER_COMPANION_ROOT_ID, 0, OP_STORE_LOCAL, 0,
          // tmp1 = b + 1  (bottom)
          OP_LOAD_PARAM, 1, OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, INT_PLUS_ID, 2, OP_STORE_LOCAL, 1,
          // tmp2 = t + 1  (top)
          OP_LOAD_PARAM, 0, OP_LOAD_CONST, 1, OP_INVOKE_REGISTERED, INT_PLUS_ID, 2, OP_STORE_LOCAL, 2,
          // Modifier.pad(receiver = tmp0, top = tmp2, bottom = tmp1): args in parameter order (receiver first).
          OP_LOAD_LOCAL, 0, OP_LOAD_LOCAL, 2, OP_LOAD_LOCAL, 1, OP_INVOKE_REGISTERED, PAD_ID, 3,
          // Boxed(modifier = <the chain>), the value-stack EXIT.
          OP_INVOKE_COMPOSABLE_STACK, BOXED_ID, 1,
        ),
        listOf(Const.I(1), Const.I(1)),
        2,
      ),
      produced.getValue("ReorderedModifierLinkHost"),
    )
  }

  @Test
  fun producer_reorderedNamedArgs_unsupportedTmpInitializer_stillBails() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("reorderbail"))
    assertTrue("compile failed: $messages", ok)
    assertTrue(
      "BailReorderedUnsupportedTmp should have been seen",
      produced.containsKey("BailReorderedUnsupportedTmp"),
    )
    assertNull(
      "an unsupported tmp initializer (an `if` expression) must BAIL the whole body",
      produced["BailReorderedUnsupportedTmp"],
    )
  }

  /**
   * An arithmetic tmp (`count = n + 1`) converts: the hoisted tmp's initializer is a `kotlin.Int.plus`
   * member call, auto-registrable (stdlib-stable Int return), so it rides
   * `[OP_INVOKE_REGISTERED, INT_PLUS_ID, 2]` (dispatch receiver `n` pushed first = args[0]) into the
   * stored-local slot, and the call reads it back in parameter order. Pins the id-formula parity: the
   * registrar registers `kotlin.Int.plus` under the same declared-signature string.
   */
  @Test
  fun producer_reorderedArithmeticTmp_convertsViaRegisteredIntPlus() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("reorderarith"))
    assertTrue("compile failed: $messages", ok)
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_REGISTERED, INT_PLUS_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_LOAD_CONST, 1,
          OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2,
        ),
        listOf(Const.I(1), Const.B(true)),
        1,
      ),
      produced.getValue("ReorderedArithmeticTmp"),
    )
  }

  // In-process K2 (FIR) JVM compiler: the same scaffold as OpStreamProducerGoldenTest.
  private data class Compiled(
    val success: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  private fun compileAndProduce(workDir: File): Compiled {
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

    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerNamedArgReorderGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-reorder-test-module")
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
      configuration.registerIrExtensionsForTest(ReorderProducerCaptureExtension(produced))
      val ok = compileForTest(configuration, disposable)
      return Compiled(ok, messages.toList(), produced.toMap())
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
    File("build/op-stream-producer-reorder-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  /** Read-only extension: runs the producer over every top-level function and records name → model (or null). */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private class ReorderProducerCaptureExtension(
    private val sink: MutableMap<String, OpStreamModel?>,
  ) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
      for (file in moduleFragment.files) {
        for (decl in file.declarations) {
          if (decl is IrSimpleFunction) {
            sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
          }
        }
      }
    }
  }
}
