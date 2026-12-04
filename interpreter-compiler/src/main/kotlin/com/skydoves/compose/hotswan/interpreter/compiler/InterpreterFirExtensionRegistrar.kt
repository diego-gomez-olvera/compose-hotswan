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

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

/**
 * FIR-side extension registrar, so [InterpreterCompilerPluginRegistrar] needs only one
 * `FirExtensionRegistrarAdapter.registerExtension(this)` call:
 *  - [FirStubDeclarationGenerator]: emits nothing for user classes.
 *  - [FirExitRegistrarGenerationExtension]: the per-module exit registrar. Gated by
 *    [exitRegistrarSynthesisEnabled] (`injectReloadAdapter || reloadAdapterBlanket`); when off it generates
 *    nothing. [exitRegistrarBlanket] (the `reloadAdapterBlanket` flag) switches the qualifying marker from
 *    `@ComposableThunk` to any `@Composable`, so every UI module gets a registrar.
 *  - [FirDeltaEntryGenerationExtension]: the reload delta's install entry.
 */
internal class InterpreterFirExtensionRegistrar(
  private val exitRegistrarSynthesisEnabled: Boolean = false,
  private val exitRegistrarBlanket: Boolean = false,
  /** The compilation's `CommonConfigurationKeys.MODULE_NAME`, for registrar names unique across modules. */
  private val compilationModuleName: String? = null,
  /**
   * The `"<fqName>(<paramTypeFqNames>)"` subject keys this compile builds a reload delta for. Empty on
   * every non-delta build, in which case [FirDeltaEntryGenerationExtension] declares nothing. See
   * [DeltaInstallEntryInjector] for what the entry becomes and why the driver, not the compiler, picks
   * the set.
   */
  private val deltaInstallDecls: List<String> = emptyList(),
) : FirExtensionRegistrar() {
  override fun ExtensionRegistrarContext.configurePlugin() {
    +::FirStubDeclarationGenerator
    + { session: FirSession ->
      FirExitRegistrarGenerationExtension(
        session,
        exitRegistrarSynthesisEnabled,
        exitRegistrarBlanket,
        compilationModuleName,
      )
    }
    // The entry's name is fixed, so FIR only has to pick, deterministically and once per compile, which
    // source-set fragment declares it (two fragments of one KMP compile must not emit the same CallableId).
    // The election reads the whole set, not just its first element, so the shape of one key (such as a
    // `@Composable val`'s `pkg.<get-Name>()`) cannot elect an owner no fragment matches. The full subject
    // keys are matched at IR against real `IrType`s, where the fragments are already one module.
    val deltaEntryOwner = FirDeltaEntryGenerationExtension.entryOwnerOf(deltaInstallDecls)
    + { session: FirSession -> FirDeltaEntryGenerationExtension(session, deltaEntryOwner) }
  }
}
