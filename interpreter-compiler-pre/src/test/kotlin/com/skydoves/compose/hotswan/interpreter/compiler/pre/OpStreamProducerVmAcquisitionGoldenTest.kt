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
 * **Golden for the curated vm-acquisition family (`VM_ACQUISITION_CALLEES`).** Same in-process K2 harness
 * as [OpStreamProducerAnimateAsStateGoldenTest]; the stubs (`composestubs/VmAcquisition*.kt`) declare the
 * real fq names, the real param order, and the real inline+reified shape, so the pinned ids are the
 * real-world contract ints. Pins:
 *  - each curated callee's all-omitted specialization: `[OP_INVOKE_COMPOSABLE_VALUE,
 *    hash("<fq><demo.DemoVm>()"), 0]` for androidx `viewModel`, koin `koinViewModel`, hilt `hiltViewModel`,
 *    and the Metro id, byte-identical (installed binaries key on it, so a formula drift would re-key them);
 *  - the supplied-arg specializations pin the **source-index basis of the id (and therefore of the
 *    registrar's `$default` mask complement)**: `key` is source index 1 on `viewModel` but source index 2
 *    on `koinViewModel`; a lowered-index or param-name basis would move these ints and silently construct
 *    a different VM on the registrar half;
 *  - the non-curated control (`my.fake.viewModel`, byte-shape-identical) bails: the curated table is the
 *    admission, never the shape;
 *  - inline+reified is rejected by the zero-arg `(#fn)` classifier (its non-reified gate), so the family
 *    reaches this path, pinned implicitly by every id above being the `<t>(idx)` form, never `(#fn)`.
 */
class OpStreamProducerVmAcquisitionGoldenTest {

  // ── Opcodes: the exact runtime-contract ints.
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_COMPOSABLE_VALUE = 14
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16

  // ── op-14 ids: `"<fq><t1[,t2]>(<supplied source indices ascending>)"`, the registrar mirror.
  private val LC_ALL_OMITTED_ID =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm>()".hashCode()
  private val LC_KEY_SUPPLIED_ID =
    "androidx.lifecycle.viewmodel.compose.viewModel<demo.DemoVm>(1)".hashCode()
  private val KOIN_ALL_OMITTED_ID =
    "org.koin.compose.viewmodel.koinViewModel<demo.DemoVm>()".hashCode()
  private val KOIN_KEY_SUPPLIED_ID =
    "org.koin.compose.viewmodel.koinViewModel<demo.DemoVm>(2)".hashCode()
  private val HILT_ALL_OMITTED_ID =
    "androidx.hilt.navigation.compose.hiltViewModel<demo.DemoVm>()".hashCode()
  private val METRO_ALL_OMITTED_ID =
    "dev.zacsweers.metrox.viewmodel.metroViewModel<demo.DemoVm>()".hashCode()

  // ── The sink exit the acquired vm flows into.
  private val UI_VM_ID = "demo.UiVm(demo.DemoVm)".hashCode()

  private val fixtures = mapOf(
    "VmFixtures.kt" to """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.hilt.navigation.compose.hiltViewModel
      import androidx.lifecycle.ViewModel
      import androidx.lifecycle.viewmodel.compose.viewModel
      import dev.zacsweers.metrox.viewmodel.metroViewModel
      import org.koin.compose.viewmodel.koinViewModel

      class DemoVm : ViewModel()

      @Composable fun UiVm(v: DemoVm) { }

      // ── ALL-OMITTED specializations, one per curated family ──
      @Composable fun LcAllOmitted() {
        val vm = viewModel<DemoVm>()
        UiVm(vm)
      }
      @Composable fun KoinAllOmitted() {
        val vm = koinViewModel<DemoVm>()
        UiVm(vm)
      }
      @Composable fun HiltAllOmitted() {
        val vm = hiltViewModel<DemoVm>()
        UiVm(vm)
      }
      @Composable fun MetroAllOmitted() {
        val vm = metroViewModel<DemoVm>()
        UiVm(vm)
      }

      // ── SUPPLIED-index pins: `key` sits at SOURCE index 1 on viewModel, SOURCE index 2 on koinViewModel ──
      @Composable fun LcKeySupplied(key: String) {
        val vm = viewModel<DemoVm>(key = key)
        UiVm(vm)
      }
      @Composable fun KoinKeySupplied(key: String) {
        val vm = koinViewModel<DemoVm>(key = key)
        UiVm(vm)
      }

      // ── the NON-curated control: byte-shape-identical, wrong package → the whole body must BAIL ──
      @Composable fun ForeignBails() {
        val vm = my.fake.viewModel<DemoVm>()
        UiVm(vm)
      }

      // ── the PRIVATE-type-arg control: the registrar bakes the concrete VM type into its generated
      //    FILE, so a file-private VM class (a `private class MarkdownViewModel`) has a
      //    file-LOCAL klib signature there — both halves must decline, or the framework link fails.
      //    The tail statement is a PARAM FORWARD (definitely convertible), so the vm-acquisition gate is
      //    the ONLY possible bail cause — `UiVm(DemoVm())` would bail on its own (a ctor arg of a
      //    non-@Stable class fails the ctor admission) and mask a gate regression.
      private class PrivateVm : ViewModel()
      @Composable fun PrivateVmBails(other: DemoVm) {
        val vm = viewModel<PrivateVm>()
        UiVm(other)
      }

      // ── the NESTED-generic private control: a VISIBLE head classifier over a file-private nested
      //    type arg. The registrar bakes the FULL IrType (nested args included) into its generated file,
      //    so the visibility walk must recurse — a head-only gate admitted this shape and broke the
      //    BASELINE framework link (file-local klib signature inside the generated registrar). Same
      //    convertible-tail discipline as PrivateVmBails.
      class WrapVm<T> : ViewModel()
      private class PrivateThing
      @Composable fun NestedPrivateTypeArgBails(other: DemoVm) {
        val vm = viewModel<WrapVm<PrivateThing>>()
        UiVm(other)
      }

      // ── the positive control: a fully-VISIBLE nested generic still specializes (the recursive walk
      //    must not over-reject; the id folds only the head classifier — `<demo.WrapVm>`).
      @Composable fun UiVmWrap(v: WrapVm<DemoVm>) { }
      @Composable fun NestedVisibleTypeArgConverts() {
        val vm = viewModel<WrapVm<DemoVm>>()
        UiVmWrap(vm)
      }
    """.trimIndent(),
  )

  private val compiled: Compiled by lazy {
    compileAndProduce(freshWorkDir("vm-acquisition")).also {
      val errors = it.messages.filter { m -> m.startsWith("ERROR:") }
      assertTrue("compile had errors: $errors", errors.isEmpty())
      assertTrue("compile failed: ${it.messages}", it.success)
    }
  }
  private val produced: Map<String, OpStreamModel?> get() = compiled.produced

  /** `[…supplied pushes…, 14, id, argCount, STORE 0]` then the `UiVm(vm)`-shaped read, one model per family. */
  private fun acquisitionModel(
    id: Int,
    suppliedPush: IntArray,
    argCount: Int,
    vpc: Int,
    sinkId: Int = UI_VM_ID,
  ) = OpStreamModel(
    suppliedPush +
      intArrayOf(
        OP_INVOKE_COMPOSABLE_VALUE, id, argCount,
        OP_STORE_LOCAL, 0,
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_COMPOSABLE_STACK, sinkId, 1,
      ),
    emptyList(),
    vpc,
  )

  @Test
  fun producer_allOmittedSpecializations_matchGoldens() {
    assertEquals(
      acquisitionModel(LC_ALL_OMITTED_ID, intArrayOf(), 0, 0),
      produced.getValue("LcAllOmitted"),
    )
    assertEquals(
      acquisitionModel(KOIN_ALL_OMITTED_ID, intArrayOf(), 0, 0),
      produced.getValue("KoinAllOmitted"),
    )
    assertEquals(
      acquisitionModel(HILT_ALL_OMITTED_ID, intArrayOf(), 0, 0),
      produced.getValue("HiltAllOmitted"),
    )
    // The Metro id stays byte-identical (installed binaries key on it; a drift re-keys them).
    assertEquals(
      acquisitionModel(METRO_ALL_OMITTED_ID, intArrayOf(), 0, 0),
      produced.getValue("MetroAllOmitted"),
    )
  }

  @Test
  fun producer_suppliedIndexIsTheSourceIndex_perOverloadGoldens() {
    // viewModel: (viewModelStoreOwner=0, key=1, factory=2, extras=3) → `(1)`.
    assertEquals(
      acquisitionModel(LC_KEY_SUPPLIED_ID, intArrayOf(OP_LOAD_PARAM, 0), 1, 1),
      produced.getValue("LcKeySupplied"),
    )
    // koinViewModel: (qualifier=0, viewModelStoreOwner=1, key=2, extras=3, scope=4, parameters=5) → `(2)`.
    assertEquals(
      acquisitionModel(KOIN_KEY_SUPPLIED_ID, intArrayOf(OP_LOAD_PARAM, 0), 1, 1),
      produced.getValue("KoinKeySupplied"),
    )
  }

  @Test
  fun producer_nonCuratedPackage_bails() {
    assertTrue("ForeignBails missing from produced map (compile issue?)", produced.containsKey("ForeignBails"))
    assertNull(
      "a byte-shape-identical acquisition fn in a NON-curated package must BAIL — the curated table, " +
        "not the shape, is the admission (a shape match alone would be false-covered)",
      produced["ForeignBails"],
    )
  }

  @Test
  fun producer_privateTypeArg_bails() {
    assertTrue("PrivateVmBails missing from produced map (compile issue?)", produced.containsKey("PrivateVmBails"))
    assertNull(
      "a FILE-PRIVATE VM type argument must BAIL on the producer half too — the registrar declines it " +
        "(baking it into the generated file breaks klib serialization at the framework link), so emitting " +
        "the id would be false-covered",
      produced["PrivateVmBails"],
    )
  }

  @Test
  fun producer_nestedPrivateTypeArg_bails() {
    assertTrue(
      "NestedPrivateTypeArgBails missing from produced map (compile issue?)",
      produced.containsKey("NestedPrivateTypeArgBails"),
    )
    assertNull(
      "a NESTED file-private classifier inside a visible type arg (`viewModel<WrapVm<PrivateThing>>()`) " +
        "must BAIL — the registrar bakes the FULL IrType into its generated file, so the nested " +
        "file-local klib signature breaks the BASELINE framework link exactly like the top-level private " +
        "case one level down; the visibility walk must recurse over IrSimpleType.arguments",
      produced["NestedPrivateTypeArgBails"],
    )
  }

  @Test
  fun producer_nestedVisibleTypeArg_stillConverts() {
    // The recursive walk must not over-reject: every classifier in `WrapVm<DemoVm>` is visible, so the
    // per-site specialization stands, keyed by the head classifier (`<demo.WrapVm>`).
    assertEquals(
      acquisitionModel(
        "androidx.lifecycle.viewmodel.compose.viewModel<demo.WrapVm>()".hashCode(),
        intArrayOf(),
        0,
        0,
        sinkId = "demo.UiVmWrap(demo.WrapVm)".hashCode(),
      ),
      produced.getValue("NestedVisibleTypeArgConverts"),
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
    val disposable = Disposer.newDisposable("OpStreamProducerVmAcquisitionGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-producer-vm-test-module")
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
      configuration.registerIrExtensionsForTest(VmProducerCaptureExtension(produced))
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
private class VmProducerCaptureExtension(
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
