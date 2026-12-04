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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.cli.common.diagnosticsCollector
import org.jetbrains.kotlin.cli.common.fir.FirDiagnosticsCompilerResultsReporter
import org.jetbrains.kotlin.cli.common.moduleChunk
import org.jetbrains.kotlin.cli.common.modules.ModuleBuilder
import org.jetbrains.kotlin.cli.common.modules.ModuleChunk
import org.jetbrains.kotlin.cli.pipeline.ConfigurationPipelineArtifact
import org.jetbrains.kotlin.cli.pipeline.PipelineStepException
import org.jetbrains.kotlin.cli.pipeline.executePhaseIsolatedWithActions
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmBackendPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFir2IrPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmFrontendPipelinePhase
import org.jetbrains.kotlin.cli.pipeline.jvm.JvmWriteOutputsPhase
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.moduleName
import org.jetbrains.kotlin.config.outputDirectory

/**
 * Compiles the Kotlin sources of [configuration] into its output directory, running the `IrGenerationExtension`s in
 * its extension storage, and returns `false` on a compilation error.
 *
 * Runs the K2 CLI's own JVM phases with the CLI's defaults (K2, light-tree parser). It replaces
 * `KotlinToJVMBytecodeCompiler.compileBunchOfSources`, which Kotlin 2.4.20 removed and which ran the K1 frontend, so an
 * extension now sees K2 IR, as in a consumer build. The phase that writes files FIR plugins generate is skipped: no
 * harness registers a FIR generator. Diagnostics reach the configuration's message collector the way the CLI
 * reports them.
 */
internal fun compileForTest(configuration: CompilerConfiguration, disposable: Disposable): Boolean {
  // The CLI sets this for every 2.x language version. Without it the JVM backend skips the K2-only lowerings, and
  // every call to a library top-level function fails in codegen ("Unhandled intrinsic").
  configuration.put(CommonConfigurationKeys.USE_FIR, true)
  // The CLI's default parser too, so the frontend reads the sources the way a consumer build does.
  configuration.put(CommonConfigurationKeys.USE_LIGHT_TREE, true)
  if (configuration.moduleChunk == null) {
    val output = configuration.outputDirectory?.path ?: "."
    configuration.moduleChunk =
      ModuleChunk(listOf(ModuleBuilder(configuration.moduleName ?: "test", output, "java-production")))
  }
  return try {
    val frontend = JvmFrontendPipelinePhase.executePhaseIsolatedWithActions(
      ConfigurationPipelineArtifact(configuration, disposable),
    )
    val fir2ir = frontend?.let { JvmFir2IrPipelinePhase.executePhaseIsolatedWithActions(it) }
    val backend = fir2ir?.let { JvmBackendPipelinePhase.executePhaseIsolatedWithActions(it) }
    backend?.let { JvmWriteOutputsPhase.executePhaseIsolatedWithActions(it) } != null
  } catch (_: PipelineStepException) {
    false
  } finally {
    FirDiagnosticsCompilerResultsReporter.reportToMessageCollector(configuration.diagnosticsCollector, configuration)
  }
}
