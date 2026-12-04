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
 * Golden test for the Flow-receiver arg-carrying collect exits (`FLOW_ARG_VALUE_EXITS`): the `animate*AsState`
 * spec-variant approach applied to the cold-Flow overloads. Same in-process K2 harness as
 * [OpStreamProducerAnimateAsStateGoldenTest]; the stubs mirror the real declarations. Pins:
 *  - `val v by flow.collectAsStateWithLifecycle(0.5f)` → `[receiver push][initial push][14, id, 2]` with
 *    id `"androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?0)"`:
 *    `initialValue: T` is the fn's first type parameter, so the token is `?0`;
 *  - `val s by flow.collectAsState(initial = seed)` → id
 *    `"androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.Flow,?1)"`: `initial: R` references the
 *    second type parameter (`<T : R, R>`), so the token is `?1` (the `?<idx>` identity rule; a shared `"?"` would
 *    cross-wire real overloads);
 *  - a supplied non-curated trailing param (`minActiveState`) declines: the all-masked invoker would silently
 *    drop it.
 */
class OpStreamProducerFlowArgValueExitGoldenTest {

  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_GETTER = 11
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16

  private val WL_FLOW_ID =
    "androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?0)".hashCode()
  private val CA_FLOW_ID =
    "androidx.compose.runtime.collectAsState(kotlinx.coroutines.flow.Flow,?1)".hashCode()
  private val STATE_VALUE_GETTER_ID = "androidx.compose.runtime.State.value".hashCode()
  private val UI_FLOAT_ID = "demo.UiFloat(kotlin.Float)".hashCode()
  private val UI_TEXT_ID = "demo.UiText(kotlin.String)".hashCode()

  private val fixtures = mapOf(
    "FlowArgFixtures.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.collectAsState
      import androidx.compose.runtime.getValue
      import androidx.lifecycle.Lifecycle
      import androidx.lifecycle.compose.collectAsStateWithLifecycle
      import kotlinx.coroutines.flow.Flow

      @Composable fun UiFloat(v: Float) { }
      @Composable fun UiText(t: String) { }

      // ── the `by`-delegate shapes (the DELEGATED_LOCAL cold-Flow case) ──
      @Composable fun LifecycleInitial(flow: Flow<Float>) {
        val v by flow.collectAsStateWithLifecycle(0.5f)
        UiFloat(v)
      }
      @Composable fun CollectInitial(flow: Flow<String>, seed: String) {
        val s by flow.collectAsState(initial = seed)
        UiText(s)
      }

      // ── the CONTROL: a supplied non-curated trailing param must BAIL (it would be dropped) ──
      @Composable fun BailMinActive(flow: Flow<Float>) {
        val v by flow.collectAsStateWithLifecycle(0.5f, minActiveState = Lifecycle.State.RESUMED)
        UiFloat(v)
      }

      // ── the OVERLOAD-COLLISION control: the required-`lifecycle` Flow overload produces the SAME id
      //    string as the curated defaulted one, so a site resolving to it must be REFUSED by the
      //    trailing-declared-type pin — emitting the shared id would claim a registration pinned to the
      //    OTHER declaration (false-covered / wrong-overload NPE).
      @Composable fun BailRequiredLifecycleOverload(flow: Flow<Float>, lc: Lifecycle) {
        val v by flow.collectAsStateWithLifecycle(0.5f, lc)
        UiFloat(v)
      }
    """.trimIndent(),
  )

  private val compiled: Compiled by lazy {
    compileAndProduce(freshWorkDir("flow-arg")).also {
      val errors = it.messages.filter { m -> m.startsWith("ERROR:") }
      assertTrue("compile had errors: $errors", errors.isEmpty())
      assertTrue("compile failed: ${it.messages}", it.success)
    }
  }
  private val produced: Map<String, OpStreamModel?> get() = compiled.produced

  @Test
  fun producer_flowInitialDelegates_matchGoldens() {
    // LifecycleInitial: [8 flow, 7 0.5f, 14 idWL 2, STORE 0] + read hop into UiFloat.
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_LOAD_CONST, 0,
          OP_INVOKE_COMPOSABLE_VALUE, WL_FLOW_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_FLOAT_ID, 1,
        ),
        listOf(Const.F(0.5f)),
        1,
      ),
      produced.getValue("LifecycleInitial"),
    )
    // CollectInitial: [8 flow, 8 seed, 14 idCA 2, STORE 0] + read hop into UiText (the `?1` token).
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0,
          OP_LOAD_PARAM, 1,
          OP_INVOKE_COMPOSABLE_VALUE, CA_FLOW_ID, 2,
          OP_STORE_LOCAL, 0,
          OP_LOAD_LOCAL, 0,
          OP_INVOKE_GETTER, STATE_VALUE_GETTER_ID,
          OP_INVOKE_COMPOSABLE_STACK, UI_TEXT_ID, 1,
        ),
        emptyList(),
        2,
      ),
      produced.getValue("CollectInitial"),
    )
  }

  @Test
  fun producer_suppliedMinActiveState_bails() {
    assertTrue("BailMinActive missing from produced map (compile issue?)", produced.containsKey("BailMinActive"))
    assertNull(
      "a supplied non-curated trailing param (minActiveState) must BAIL — the all-masked invoker would " +
        "silently drop it, which is a WRONG conversion, not a coverage loss",
      produced["BailMinActive"],
    )
  }

  @Test
  fun producer_requiredLifecycleOverload_isRefused() {
    assertTrue(
      "BailRequiredLifecycleOverload missing from produced map (compile issue?)",
      produced.containsKey("BailRequiredLifecycleOverload"),
    )
    assertNull(
      "a site resolving to the required-`lifecycle` Flow overload must be REFUSED — its id string is " +
        "byte-identical to the curated defaulted overload's " +
        "(`androidx.lifecycle.compose.collectAsStateWithLifecycle(kotlinx.coroutines.flow.Flow,?0)`), and " +
        "the registrar's spec pins that id to the DEFAULTED declaration only; the producer's " +
        "trailing-declared-type mirror is what keeps producer ⊆ registrar here",
      produced["BailRequiredLifecycleOverload"],
    )
  }

  // ─── In-process K2 (FIR) JVM compiler: the same self-contained harness as the Animate golden.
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
    val disposable = Disposer.newDisposable("OpStreamProducerFlowArgValueExitGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-flow-arg-test-module")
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
      configuration.registerIrExtensionsForTest(FlowArgProducerCaptureExtension(produced))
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
private class FlowArgProducerCaptureExtension(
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
