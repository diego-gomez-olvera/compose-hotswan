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
 * **Op-18: receiver-scoped content goldens** (the `Box/Row/Column { … }` / `PreviewHelper { … }` shape, a
 * very common coverage blocker). Pins the whole producer half of the scope-as-params[0] contract, over the
 * real RowScope/Modifier/Alignment classpath stubs (so every id below is the real-world id the registrar
 * half bakes):
 *  - a scoped content lambda (`RowScope.() -> Unit`, the legacy-annotated vantage with a true extension
 *    receiver on the lambda; the CFN golden covers the K2-kind + SAM/value-param binder) emits
 *    `[18, calleeId, nestedIdx]`, the op-6 encoding under op 18;
 *  - the nested sub-stream's param space is `[scope] + outer params`: the scope receiver is
 *    `OP_LOAD_PARAM 0`, an outer live param forwards at 1+i, and nesting composes the shift (+1 per
 *    level); `valueParamCount` pins each level;
 *  - a scope-member call (`Modifier.align(Alignment.CenterVertically)`, a member extension with two
 *    receivers) emits the two-receiver op-13: dispatch (the scope, `OP_LOAD_PARAM 0`) then the Modifier
 *    extension receiver, `argCount = 2 + supplied`;
 *  - funKey parity: the scoped callee's content param renders `kotlin.Function3` in `stableKey`/funKey;
 *  - omitted defaulted args compose: an omitted defaulted other arg sentinels before the op-18 terminator;
 *    an omitted defaulted scoped content rides the leaf/stack form;
 *  - a forwarded scoped content stays bailed. (`Modifier.weight(1f)` converts: the Float const plus the
 *    curated `RowScope.weight` two-receiver op-13.)
 */
class OpStreamProducerScopedContentGoldenTest {

  // ── Opcodes: the exact ints `Interpreter.kt` (Kotlin/Native) assigns.
  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_PUSH_DEFAULT_OMITTED = 12
  private val OP_INVOKE_REGISTERED = 13
  private val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED = 18

  // ── funKeys: the post-lowering signature rule (a CF1/scoped content param renders `kotlin.Function3`).
  private val LABEL_ID = "com.skydoves.compose.hotswan.reload.Label(kotlin.String)".hashCode()
  private val PANE_ID = "com.skydoves.compose.hotswan.reload.Pane(androidx.compose.ui.Modifier)".hashCode()
  private val ROW_LIKE_KEY = "com.skydoves.compose.hotswan.reload.RowLike(kotlin.Function3)"
  private val ROW_LIKE_ID = ROW_LIKE_KEY.hashCode()
  private val ROW_LIKE_TITLED_ID =
    "com.skydoves.compose.hotswan.reload.RowLikeTitled(kotlin.String,kotlin.Function3)".hashCode()
  private val OPTIONAL_SCOPED_ID =
    "com.skydoves.compose.hotswan.reload.OptionalScoped(kotlin.String,kotlin.Function3)".hashCode()

  // ── op-13 contract ids over the real fq-names (the registrar's curated scope-member entries).
  private val MODIFIER_COMPANION_ID = "androidx.compose.ui.Modifier.Companion()".hashCode()
  private val CENTER_VERTICALLY_ID = "androidx.compose.ui.Alignment.Companion.CenterVertically()".hashCode()
  private val ROW_ALIGN_ID =
    "androidx.compose.foundation.layout.RowScope.align(androidx.compose.ui.Modifier,androidx.compose.ui.Alignment.Vertical)"
      .hashCode()
  private val ROW_WEIGHT_ID =
    "androidx.compose.foundation.layout.RowScope.weight(androidx.compose.ui.Modifier,kotlin.Float,kotlin.Boolean)"
      .hashCode()

  private val fixtures = mapOf(
    "ScopedFixtures.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.foundation.layout.RowScope
      import androidx.compose.runtime.Composable
      import androidx.compose.ui.Alignment
      import androidx.compose.ui.Modifier

      // EXIT targets — the scoped-content callees (a TRUE receiver-scoped content param) + leaves.
      @Composable fun Label(text: String) { }
      @Composable fun Pane(m: Modifier) { }
      @Composable fun RowLike(content: @Composable RowScope.() -> Unit) { }
      @Composable fun RowLikeTitled(title: String = "", content: @Composable RowScope.() -> Unit) { }
      @Composable fun OptionalScoped(tag: String, content: @Composable RowScope.() -> Unit = {}) { }

      // ── PRODUCE — the op-18 path under the scope-as-params[0] contract ──
      @Composable fun ScopedRowHost() { RowLike { Label("in-row") } }
      @Composable fun ScopedAlignHost() { RowLike { Pane(Modifier.align(Alignment.CenterVertically)) } }
      @Composable fun ScopedOuterForwardHost(label: String) { RowLike { Label(label) } }
      @Composable fun ScopedNestedHost(label: String) { RowLike { RowLike { Label(label) } } }
      @Composable fun ScopedOmittedOtherArgHost() { RowLikeTitled { Label("t") } }
      @Composable fun OmitScopedContentHost() { OptionalScoped("t") }

      // ── BAIL — the pinned residual (a FORWARDED scoped content: no literal body at this site) ──
      @Composable fun BailForwardedScopedHost(content: @Composable RowScope.() -> Unit) { RowLike(content) }
      // ── PRODUCE — `Modifier.weight(1f)`: the Float-const encoding + the RowScope.weight curated factory
      //    convert this, the dominant scope-member shape ──
      @Composable fun WeightFloatHost() { RowLike { Pane(Modifier.weight(1f)) } }
    """.trimIndent(),
  )

  /** Scoped content emits op-18 with the nested stream in the shifted param space (vpc = 1 + outer). */
  @Test
  fun scopedContent_emitsOp18_withScopeAsParamsZero() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("scoped"))
    assertTrue("compile failed: $messages", ok)

    // { RowLike { Label("in-row") } }: the nested body sees [scope]; the literal stays a nested const.
    val nestedInRow = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("in-row")),
      1, // [scope]: the binder occupies index 0 even when unused
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
        listOf(Const.Nested(nestedInRow)),
        0,
      ),
      out.produced.getValue("ScopedRowHost"),
    )

    // { RowLike { Label(label) } }: an outer live param forwards at the shifted index 1.
    val nestedForward = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      emptyList(),
      2, // [scope, label]
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
        listOf(Const.Nested(nestedForward)),
        1,
      ),
      out.produced.getValue("ScopedOuterForwardHost"),
    )
  }

  /**
   * A scope-member call (`Modifier.align(Alignment.CenterVertically)`) inside the scoped body: the
   * two-receiver op-13. Dispatch = the scope (`OP_LOAD_PARAM 0`, the op-18 contract), extension = the
   * Modifier companion, then the singleton arg; `argCount = 3` (2 receivers + 1) under the real curated id.
   */
  @Test
  fun scopeMemberCall_emitsTwoReceiverOp13_overParamsZero() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("scopedmember"))
    assertTrue("compile failed: $messages", ok)

    val nestedAlign = OpStreamModel(
      intArrayOf(
        OP_LOAD_PARAM, 0, // dispatch receiver: the scope, from the op-18 prepended params[0]
        OP_INVOKE_REGISTERED, MODIFIER_COMPANION_ID, 0, // extension receiver: the Modifier companion root
        OP_INVOKE_REGISTERED, CENTER_VERTICALLY_ID, 0, // the Alignment.Vertical singleton arg
        OP_INVOKE_REGISTERED, ROW_ALIGN_ID, 3, // RowScope.align: 2 receivers + 1 arg
        OP_INVOKE_COMPOSABLE_STACK, PANE_ID, 1,
      ),
      emptyList(),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
        listOf(Const.Nested(nestedAlign)),
        0,
      ),
      out.produced.getValue("ScopedAlignHost"),
    )
  }

  /** Nesting composes the shift: an op-18 inside an op-18 sub-stream prepends its scope (+1 per level). */
  @Test
  fun nestedScopedContent_composesTheParamShift() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("scopednested"))
    assertTrue("compile failed: $messages", ok)

    // inner space = [innerScope, outerScope, label] → label at index 2.
    val inner = OpStreamModel(
      intArrayOf(OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
      emptyList(),
      3,
    )
    val mid = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
      listOf(Const.Nested(inner)),
      2, // [outerScope, label]
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
        listOf(Const.Nested(mid)),
        1,
      ),
      out.produced.getValue("ScopedNestedHost"),
    )
  }

  /** Omitted defaulted args compose with op-18: other args sentinel; an omitted scoped content rides leaf. */
  @Test
  fun earlierShapes_composeWithScopedContent() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("scopedearlier"))
    assertTrue("compile failed: $messages", ok)

    // { RowLikeTitled { Label("t") } }: title omitted → sentinel push, then the op-18 terminator.
    val nestedT = OpStreamModel(
      intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0),
      listOf(Const.S("t")),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_TITLED_ID, 0),
        listOf(Const.Nested(nestedT)),
        0,
      ),
      out.produced.getValue("ScopedOmittedOtherArgHost"),
    )

    // { OptionalScoped("t") }: the omitted defaulted scoped content rides the leaf/stack form (sentinel
    // in the content position, no nested const); its shape never matters on the omitted path.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_STACK, OPTIONAL_SCOPED_ID, 2),
        listOf(Const.S("t")),
        0,
      ),
      out.produced.getValue("OmitScopedContentHost"),
    )
  }

  /** funKey parity + the residual bails (forwarded scoped content), and a Float-literal member arg. */
  @Test
  fun funKeyParity_andResidualBailsPinned() {
    val (ok, messages, out) = compileAndProduce(freshWorkDir("scopedbail"))
    assertTrue("compile failed: $messages", ok)

    // The scoped callee's stableKey renders its content as the post-lowering `kotlin.Function3`.
    assertEquals(ROW_LIKE_KEY, out.stableKeys["RowLike"])
    assertEquals(ROW_LIKE_ID, out.funKeys["RowLike"])

    // A forwarded scoped content (no literal body at this site) stays bailed.
    assertNull(
      "a forwarded scoped content must BAIL, saw ${out.produced["BailForwardedScopedHost"]}",
      out.produced["BailForwardedScopedHost"],
    )
    // `Modifier.weight(1f)` converts: the Float literal rides the const pool (F const), and the scope-member
    // mechanism (two-receiver op-13 over the curated RowScope.weight) supplies the rest. `weight` has
    // `requiredCount = 1` (`fill = true` trailing default) → argCount 3 (scope dispatch + Modifier ext + 1f).
    val nestedWeight = OpStreamModel(
      intArrayOf(
        OP_LOAD_PARAM, 0, // dispatch receiver: the scope (op-18 prepended params[0])
        OP_INVOKE_REGISTERED, MODIFIER_COMPANION_ID, 0, // extension receiver: the Modifier companion root
        OP_LOAD_CONST, 0, // the Float literal 1f (rides the F const)
        OP_INVOKE_REGISTERED, ROW_WEIGHT_ID, 3, // RowScope.weight: 2 receivers + 1 arg (fill default absent)
        OP_INVOKE_COMPOSABLE_STACK, PANE_ID, 1,
      ),
      listOf(Const.F(1f)),
      1,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, ROW_LIKE_ID, 0),
        listOf(Const.Nested(nestedWeight)),
        0,
      ),
      out.produced.getValue("WeightFloatHost"),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler, mirroring OpStreamProducerCfnGoldenTest.
  // ─────────────────────────────────────────────────────────────────────────────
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
    val disposable = Disposer.newDisposable("OpStreamProducerScopedContentGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-scoped-test-module")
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
      configuration.registerIrExtensionsForTest(ScopedProducerCaptureExtension(captured))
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
    File("build/op-stream-producer-scoped-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }

  /** Read-only extension: records model + stableKey + funKey for every top-level function. */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private class ScopedProducerCaptureExtension(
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
