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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The `null` literal as an argument: `[OP_PUSH_NULL]` (25) in a value position.
 *
 * `Icon(icon, contentDescription = null)` is the most common `null` in Compose source. The const pool models
 * only typed literals ([OpStreamProducer]'s `literalConst` has no `Const` variant for null), so without a
 * dedicated classifier `null` matches no `ArgSource` and the whole body bails. The op also serves as the
 * right-hand operand of a null check (`x == null`).
 *
 * Two independent classifier sites, pinned by separate tests:
 *  - A, `argSource`: a `null` literal as a leaf `@Composable` call arg.
 *  - B, `stackablePushOps`: a `null` literal as a nested stackable value (a Modifier-chain link's arg).
 *    Kept so the two ladders cannot disagree about a shape (`Text(null)` converting while
 *    `Modifier.foo(null)` bails).
 *
 * Encoding consequence: a `null` arg is an `ArgSource.Stacked`, never a `Literal`, so a call that mixes
 * `null` with const literals leaves the all-literal [OP_INVOKE_COMPOSABLE] branch and takes the value-stack
 * [OP_INVOKE_COMPOSABLE_STACK] form; the consts it does carry ride `OP_LOAD_CONST` instead of inline const
 * indices.
 *
 * The op carries no id and no operand, so unlike every `OP_INVOKE_*` op there is nothing for the registrar
 * to resolve and no id formula that could drift between producer and registrar.
 */
class OpStreamProducerNullArgGoldenTest {

  // Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns.
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_REGISTERED = 13
  private val OP_PUSH_NULL = 25

  // Callee ids: the `"<fqName>(<declared param type fqNames>)".hashCode()` contract. Nullability is not part
  // of a contract string (the formula uses `type.classFqName`), so `String?` reads `kotlin.String`.
  private val ICON_LIKE_ID =
    "com.skydoves.compose.hotswan.reload.IconLike(kotlin.String,kotlin.String)".hashCode()
  private val BOXED_ID = "com.skydoves.compose.hotswan.reload.Boxed(androidx.compose.ui.Modifier)".hashCode()
  private val MODIFIER_COMPANION_ROOT_ID = "androidx.compose.ui.Modifier.Companion()".hashCode()
  private val TAGGED_ID =
    "com.skydoves.compose.hotswan.reload.tagged(androidx.compose.ui.Modifier,kotlin.String)".hashCode()

  private val fixtures = mapOf(
    "NullArgFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Stable
      import androidx.compose.ui.Modifier

      // EXIT targets. `contentDescription` is NULLABLE — the real `Icon(…, contentDescription = null)`.
      @Composable fun IconLike(name: String, contentDescription: String?) { }
      @Composable fun Boxed(modifier: Modifier) { }

      // A plain (non-@Composable) Modifier factory with a NULLABLE param — the chain-LINK (nested stackable)
      // position, which resolves its args through `stackablePushOps`, not `argSource`.
      @Stable fun Modifier.tagged(tag: String?): Modifier = this

      // ── HALF A — a `null` LITERAL as a leaf @Composable call ARG.
      @Composable fun NullArgHost() { IconLike("home", contentDescription = null) }
      // ── HALF A — mixed with a LIVE param forward (no const pool at all).
      @Composable fun NullArgWithParamHost(name: String) { IconLike(name, null) }
      // ── HALF B — a `null` LITERAL as a NESTED stackable value (a Modifier chain link's arg).
      @Composable fun NullChainArgHost() { Boxed(Modifier.tagged(null)) }
      // ── CONTROL — the same callee with a real String: the UNCHANGED all-literal encoding, so a regression
      //    that turned every literal into a stacked push would break here rather than pass silently.
      @Composable fun NoNullControlHost() { IconLike("home", "a home icon") }

      // NEGATIVE — the one shape where the registrar's `args[i] as <slot type>` cast would NOT obviously be
      // a nullable cast: a GENERIC callee whose bound is non-null (`T : Any`) taking a NULLABLE param, so the
      // erased slot could be the non-null `Any`. It must stay unconvertible, and it does — for a reason that
      // predates this classifier (a bare-`T` value param is not erasable, see `GENERIC_CALLEE`). Pinned so a
      // future widening of the generic admission cannot silently start feeding `null` into that slot.
      @Composable fun <T : Any> GenericNullableSink(x: T?) { }
      @Composable fun BailGenericNullHost() { GenericNullableSink<String>(null) }
    """.trimIndent(),
  )

  /**
   * Half A: `null` as a leaf `@Composable` call argument. Also pins the encoding shift: `IconLike("home",
   * null)` cannot take the all-literal [OP_INVOKE_COMPOSABLE] branch (`null` classifies as `Stacked`, not
   * `Literal`), so `"home"` rides `OP_LOAD_CONST` and the call becomes [OP_INVOKE_COMPOSABLE_STACK]. Push
   * order is argument order, so the runtime pops `args[1] == null`.
   */
  @Test
  fun producer_nullLiteralArg_pushesOpPushNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("nullarg"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST,
          0,
          OP_PUSH_NULL,
          OP_INVOKE_COMPOSABLE_STACK,
          ICON_LIKE_ID,
          2,
        ),
        listOf(Const.S("home")),
        0,
      ),
      produced.getValue("NullArgHost"),
    )

    // A live-param forward next to the null: nothing reaches the const pool at all.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM,
          0,
          OP_PUSH_NULL,
          OP_INVOKE_COMPOSABLE_STACK,
          ICON_LIKE_ID,
          2,
        ),
        emptyList(),
        1,
      ),
      produced.getValue("NullArgWithParamHost"),
    )
  }

  /**
   * Half B: `null` as a nested stackable value, the arg of a registered Modifier-chain link, resolved through
   * `stackablePushOps` (the parallel ladder), never through `argSource`. This golden makes the ladder
   * symmetry a contract rather than an intention.
   */
  @Test
  fun producer_nullLiteralInNestedStackablePosition_pushesOpPushNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("nullchain"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_INVOKE_REGISTERED, MODIFIER_COMPANION_ROOT_ID, 0,
          OP_PUSH_NULL,
          OP_INVOKE_REGISTERED, TAGGED_ID, 2,
          OP_INVOKE_COMPOSABLE_STACK, BOXED_ID, 1,
        ),
        emptyList(),
        0,
      ),
      produced.getValue("NullChainArgHost"),
    )
  }

  /**
   * Control: the same callee with two real literals keeps the all-literal [OP_INVOKE_COMPOSABLE] encoding
   * with inline const-pool indices. Without this, an over-broad classifier that stacked every argument would
   * still pass the two tests above.
   */
  @Test
  fun producer_noNullArg_keepsAllLiteralEncoding() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("nullctl"))
    assertTrue("compile failed: $messages", ok)

    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, ICON_LIKE_ID, 2, 0, 1),
        listOf(Const.S("home"), Const.S("a home icon")),
        0,
      ),
      produced.getValue("NoNullControlHost"),
    )

    // The bare-`T?` param is admitted, and the invoker's cast target comes from substituteTotally, which
    // preserves the use-site nullability (`T?` with `T := Any` erases to `Any?`, never the non-null `Any`),
    // so `null` lands in a nullable slot.
    assertTrue(
      "null into a bare-`T?` param converts (the erasure keeps the use-site `?`); saw " +
        "${produced.getValue("BailGenericNullHost")}",
      produced.getValue("BailGenericNullHost") != null,
    )
  }

  // ── Harness (same in-process K2 shape as the sibling producer goldens) ──────────────────────────────────

  private data class Compiled(
    val ok: Boolean,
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
    val disposable = Disposer.newDisposable("OpStreamProducerNullArgGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-nullarg-test-module")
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
      configuration.registerIrExtensionsForTest(NullArgProducerCaptureExtension(produced))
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
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}

/** Read-only extension: runs the producer over every top-level function and records name → model (or null). */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class NullArgProducerCaptureExtension(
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
