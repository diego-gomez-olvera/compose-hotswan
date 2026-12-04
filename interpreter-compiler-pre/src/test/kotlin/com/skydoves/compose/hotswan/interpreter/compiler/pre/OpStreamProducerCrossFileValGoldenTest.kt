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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The `cross-file-val` shape, measured against the producer instead of a hand-built stream.**
 *
 * The iOS parity leg's `cross-file-val` case assumes that the op-stream produced for the reading composable
 * is identical before and after an edit to a `val` in another file, with the value read on device through
 * the compiled getter. That leg uses a hand-built fixture (`ParityLeg.crossFileValStream()` supplies the same
 * `OpStream` instance as both `stream` and `baseStream`, and reads the title through a registered getter
 * exit) because it is Kotlin/Native and cannot run this JVM compiler plugin.
 *
 * This test runs the real [OpStreamProducer] over that shape: a top-level `val` in a second file (the
 * `TokensKt` facade), read by a `@Composable` in the first. [OpStreamProducer]'s `stableValInitializer`
 * gates the fold on the same **module**, not the same file, so the value is folded into the reader's const
 * pool and the two streams are not identical across the edit: the reader's model fingerprint moves, and the
 * delta carries the new value.
 *
 * Both fixtures use `Color(0xFF7BE38B)`, an initializer no host-side rule admits without a function
 * whitelist. No whitelist is involved on this side: the producer judges the initializer in IR.
 *
 * What this does not say: the host's `fastReloadGate` still marks the changed `val` declaration offending
 * (`key !in reloadable`, and a `val` can never be covered-and-adapted), so the fast path is still refused.
 * That refusal is the gate's, not the producer's, and the value is already in the pushed streams when it
 * happens.
 *
 * Same in-process K2 harness as the other producer goldens.
 */
class OpStreamProducerCrossFileValGoldenTest {

  private val OP_INVOKE_COMPOSABLE = 4

  private val VC_COLOR = 1

  private val LEAF_ID = "p.Leaf(kotlin.String,androidx.compose.ui.graphics.Color)".hashCode()

  /** The reader, in its own file: it never names a literal, only the second file's two `val`s. */
  private val readerSource = """
      package p
      import androidx.compose.runtime.Composable
      import androidx.compose.ui.graphics.Color

      @Composable fun Leaf(text: String, color: Color) { }

      // The `cross-file-val` shape: every value this body passes lives in Tokens.kt.
      @Composable fun CrossFileValHost() { Leaf(parityTitle, parityAccent) }
  """.trimIndent()

  /** `Tokens.kt` before the edit: the facade the reader reads through. */
  private val tokensBase = """
      package p
      import androidx.compose.ui.graphics.Color

      val parityTitle: String = "before"
      val parityAccent = Color(0xFF7BE38B)
  """.trimIndent()

  /** `Tokens.kt` after the edit; nothing else in the compilation moved. */
  private val tokensEdited = """
      package p
      import androidx.compose.ui.graphics.Color

      val parityTitle: String = "after"
      val parityAccent = Color(0xFF1B1F3B)
  """.trimIndent()

  /**
   * The reader's stream carries the second file's values as consts, and editing only that file moves them.
   *
   * Three assertions, and the third is the one the parity leg's assumption denies:
   *  1. before → `consts == [S("before"), VC_COLOR(0xFF7BE38B)]`;
   *  2. after  → `consts == [S("after"), VC_COLOR(0xFF1B1F3B)]`;
   *  3. the two models are not equal, so the reader re-derives, its manifest fingerprint moves, and the
   *     delta carries the edit.
   *
   * The ops are pinned too: `[OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1]` is byte-identical to the inline-literal
   * form, which is the point of the fold: a cross-file `val` reference costs the stream nothing.
   */
  @Test
  fun crossFileTopLevelValsFoldIntoTheReadersConstPoolAndMoveWithTheEdit() {
    val before = produceCrossFileValHost(tokensBase, "crossfileval-base")
    val after = produceCrossFileValHost(tokensEdited, "crossfileval-edited")

    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("before"), Const.ValueClass(VC_COLOR, 0xFF7BE38B)),
        0,
      ),
      before,
    )
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_INVOKE_COMPOSABLE, LEAF_ID, 2, 0, 1),
        listOf(Const.S("after"), Const.ValueClass(VC_COLOR, 0xFF1B1F3B)),
        0,
      ),
      after,
    )
    assertNotEquals(
      "the reading composable's op-stream must MOVE when a second file's top-level `val` is edited — " +
        "`parity-matrix.md` records the iOS `cross-file-val` refusal on the premise that it does not",
      before,
      after,
    )
  }

  // ── In-process K2 harness (same as the other producer goldens) ──

  /** Compile `Reader.kt` + the given `Tokens.kt` and return the model produced for `CrossFileValHost`. */
  private fun produceCrossFileValHost(tokens: String, workDirName: String): OpStreamModel {
    val workDir = freshWorkDir(workDirName)
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    File(srcDir, "Reader.kt").writeText(readerSource)
    File(srcDir, "Tokens.kt").writeText(tokens)

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(s: CompilerMessageSeverity, m: String, l: CompilerMessageSourceLocation?) {
        messages += "${s.name}: $m"
      }
    }
    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerCrossFileValGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-cross-file-val-test-module")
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
      configuration.registerIrExtensionsForTest(CrossFileValCaptureExtension(produced))
      val ok = compileForTest(configuration, disposable)
      assertTrue("compile failed: $messages", ok)
      val model = produced["CrossFileValHost"]
      assertNotNull(
        "the producer BAILED on `CrossFileValHost` — a bail is not evidence about the fold, it is an absence",
        model,
      )
      return model!!
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it) }.filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}

@OptIn(UnsafeDuringIrConstructionAPI::class)
private class CrossFileValCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl is IrSimpleFunction) sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
      }
    }
  }
}
