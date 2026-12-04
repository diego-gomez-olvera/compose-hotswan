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

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

/**
 * Entry point of the interpreter compiler plugin for Kotlin 2.x's `CompilerPluginRegistrar` SPI. The
 * JVM finds it through
 * `META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar`.
 *
 * `supportsK2 = true` opts into the K2 (FIR) frontend, which [InterpreterFirExtensionRegistrar] needs.
 * Registers the FIR extension and [InterpreterIrGenerationExtension], both configured from the options
 * parsed by [InterpreterCommandLineProcessor].
 */
@OptIn(ExperimentalCompilerApi::class)
public class InterpreterCompilerPluginRegistrar : CompilerPluginRegistrar() {
  override val supportsK2: Boolean = true
  override val pluginId: String = INTERPRETER_COMPILER_PLUGIN_ID

  override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
    // `dispatchRewriteEnabled` is a kill switch for the IR body rewrite in `generate(...)`.
    val dispatchRewriteEnabled = configuration.get(
      InterpreterCommandLineProcessor.KEY_DISPATCH_REWRITE_ENABLED,
      false,
    )
    val excludePatterns = configuration.get(
      InterpreterCommandLineProcessor.KEY_EXCLUDE_PATTERNS,
      emptyList(),
    )
    val literalPatchingEnabled = configuration.get(
      InterpreterCommandLineProcessor.KEY_LITERAL_PATCHING,
      false,
    )
    val instrumentObjects = configuration.get(
      InterpreterCommandLineProcessor.KEY_INSTRUMENT_OBJECTS,
      false,
    )
    val keepCompiledBodies = configuration.get(
      InterpreterCommandLineProcessor.KEY_KEEP_COMPILED_BODIES,
      true,
    )
    // Kotlin/Native Compose hot-reload prologue. Default false: no consumer changes.
    val injectM0Prologue = configuration.get(
      InterpreterCommandLineProcessor.KEY_INJECT_M0_PROLOGUE,
      false,
    )
    // Kotlin/Native reload adapter (registry-driven reloadable @Composable). Default false.
    val injectReloadAdapter = configuration.get(
      InterpreterCommandLineProcessor.KEY_INJECT_RELOAD_ADAPTER,
      false,
    )
    // Blanket targeting for the adapter (no @Reloadable marker required). Default false.
    val reloadAdapterBlanket = configuration.get(
      InterpreterCommandLineProcessor.KEY_RELOAD_ADAPTER_BLANKET,
      false,
    )
    // The reload delta's declaration set. Empty on every non-delta build, so nothing is declared or filled
    // and the compile is unchanged.
    val deltaInstallDecls = configuration.get(
      InterpreterCommandLineProcessor.KEY_DELTA_INSTALL_DECLS,
      emptyList(),
    )
    // What the device cannot supply; see [InterpreterCommandLineProcessor.OPTION_DELTA_ABSENT_DECLS].
    // Empty unless this is a delta the host has measured, in which case the compile is unchanged.
    val deltaAbsentDecls = configuration.get(
      InterpreterCommandLineProcessor.KEY_DELTA_ABSENT_DECLS,
      emptyList(),
    )
    // The reload delta's reach. Default false (every build other than an iOS-simulator dynamic-cache one),
    // so [DeltaFileLocalPromotion] never runs and no declaration moves.
    val promoteFileLocalRefs = configuration.get(
      InterpreterCommandLineProcessor.KEY_PROMOTE_FILE_LOCAL_REFS,
      false,
    )
    // On unless the kill switch disables it; see [ReloadableAdapterInjector]'s memo keys.
    val memoEveryCapture = configuration.get(InterpreterCommandLineProcessor.KEY_MEMO_EVERY_CAPTURE, true)
    // On unless the kill switch disables it; see [DeltaInstallEntryInjector]'s literal-overlay drop.
    val deltaLiteralOverlayDrop = configuration.get(
      InterpreterCommandLineProcessor.KEY_DELTA_LITERAL_OVERLAY_DROP,
      true,
    )
    // Registration must stay reflective ([registerExtensionCompat]): Kotlin 2.4 re-parented the plugin SPI
    // from `ProjectExtensionDescriptor` to `ExtensionPointDescriptor`, so a direct `registerExtension(ext)`
    // bakes in one compiler's descriptor type and fails on the other (2.3.x and 2.4.x).
    //
    // The FIR side synthesizes a per-module exit registrar under the same gate that activates the adapter
    // IR passes (`injectReloadAdapter || reloadAdapterBlanket`); when off it generates nothing.
    registerExtensionCompat(
      FirExtensionRegistrarAdapter.Companion,
      InterpreterFirExtensionRegistrar(
        exitRegistrarSynthesisEnabled = injectReloadAdapter || reloadAdapterBlanket,
        exitRegistrarBlanket = reloadAdapterBlanket,
        // The compilation module name keeps synthesized registrar names unique across modules: under
        // KMP/HMPP the per-source-set FIR session names (`<commonMain>`...) repeat across Gradle modules.
        // JVM sets `CommonConfigurationKeys.MODULE_NAME`; Kotlin/Native does not and carries the KGP
        // `-module-name` (the unique klib name) under `KonanConfigKeys.MODULE_NAME` instead.
        compilationModuleName = configuration.get(CommonConfigurationKeys.MODULE_NAME)
          ?: nativeModuleName(configuration),
        deltaInstallDecls = deltaInstallDecls,
      ),
    )
    // Anchor for `skipped-patterns.json`: the class output dir lives under `<module>/build/...`, and
    // SkipLogWriter walks up to `build/`.
    val outputDirectory = configuration.get(JVMConfigurationKeys.OUTPUT_DIRECTORY)
    // Kotlin 2.5 removed `IrPluginContext.messageCollector`; the configuration's collector is the one accessor every
    // supported Kotlin line has. The opt-in marker exists from 2.4 and is source-only.

    @OptIn(MessageCollectorAccess::class)
    val messageCollector = configuration.messageCollector
    registerExtensionCompat(
      IrGenerationExtension.Companion,
      InterpreterIrGenerationExtension(
        dispatchRewriteEnabled = dispatchRewriteEnabled,
        excludePatterns = excludePatterns,
        literalPatchingEnabled = literalPatchingEnabled,
        outputDirectory = outputDirectory,
        instrumentObjects = instrumentObjects,
        injectM0Prologue = injectM0Prologue,
        injectReloadAdapter = injectReloadAdapter,
        reloadAdapterBlanket = reloadAdapterBlanket,
        deltaInstallDecls = deltaInstallDecls,
        deltaAbsentDecls = deltaAbsentDecls,
        promoteFileLocalRefs = promoteFileLocalRefs,
        deltaLiteralOverlayDrop = deltaLiteralOverlayDrop,
        memoEveryCapture = memoEveryCapture,
        sidecarBuildDir = configuration.get(InterpreterCommandLineProcessor.KEY_SIDECAR_BUILD_DIR)?.let { java.io.File(it) },
        literalFrozenFrom = configuration.get(InterpreterCommandLineProcessor.KEY_LITERAL_FROZEN_FROM)?.let { java.io.File(it) },
        literalKeysScope = configuration.get(InterpreterCommandLineProcessor.KEY_LITERAL_KEYS_SCOPE),
        keepCompiledBodies = keepCompiledBodies,
        messageCollector = messageCollector,
      ),
    )
  }
}

/**
 * The Kotlin/Native compilation's `-module-name` (the unique klib name passed by KGP), read reflectively
 * from `KonanConfigKeys.MODULE_NAME`, which exists only inside the native compiler process. Null on
 * non-native compiles or when unset; never fails registration.
 */
private fun nativeModuleName(configuration: CompilerConfiguration): String? = runCatching {
  val key = Class.forName("org.jetbrains.kotlin.backend.konan.KonanConfigKeys")
    .getField("MODULE_NAME").get(null)
  @Suppress("UNCHECKED_CAST")
  configuration.get(key as org.jetbrains.kotlin.config.CompilerConfigurationKey<String>)
}.getOrNull()

/**
 * Reflectively invokes `ExtensionStorage.registerExtension(descriptor, extension)` so the call resolves
 * against whichever Kotlin compiler loaded the plugin (2.3.x or 2.4.x). Kotlin 2.4.0 re-parented the SPI
 * base from `ProjectExtensionDescriptor` to `ExtensionPointDescriptor`, and a direct call bakes in a
 * version-specific `checkcast`. The first-parameter assignability check picks the right overload.
 */
@OptIn(ExperimentalCompilerApi::class)
internal fun CompilerPluginRegistrar.ExtensionStorage.registerExtensionCompat(
  descriptor: Any,
  extension: Any,
) {
  val method = this.javaClass.methods.firstOrNull {
    it.name == "registerExtension" &&
      it.parameterCount == 2 &&
      it.parameterTypes[0].isAssignableFrom(descriptor.javaClass)
  } ?: error(
    "ExtensionStorage.registerExtension(descriptor, ext) not found on ${this.javaClass.name} " +
      "for ${descriptor.javaClass.name} — unsupported Kotlin compiler API.",
  )
  method.isAccessible = true
  method.invoke(this, descriptor, extension)
}
