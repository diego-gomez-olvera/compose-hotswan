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

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Runs [ComposeEntryRootWrapper] over every IR module. Registered only with `injectIosReloadableRoot`, independently
 * of the key-wrap pass (which breaks the Kotlin/Native backend), and before Compose's IR lowering.
 *
 * A module only sees its own `@HotSwanExitRegistrarFn` registrars, so the Gradle plugin passes the dependencies' ones in
 * [crossModuleExitRegistrars]; without them a dependency's EXIT ids would be unregistered and calls into it would no-op.
 */
public class ComposeEntryRootWrapExtension(
  /** Dependency registrar fqNames ([InterpreterPreCompilerConfigKeys.KEY_CROSS_MODULE_EXIT_REGISTRARS]), called at the entry. */
  private val crossModuleExitRegistrars: List<String> = emptyList(),
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
) : IrGenerationExtension {

  @OptIn(UnsafeDuringIrConstructionAPI::class)
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    // This module's registrars, in sorted order.
    val ownRegistrars = moduleFragment.files
      .flatMap { it.declarations }
      .filterIsInstance<IrSimpleFunction>()
      .filter { fn -> fn.annotations.any { it.type.classFqName?.asString() == HOTSWAN_EXIT_REGISTRAR_FN_FQN } }
      .sortedBy { it.name.asString() }
    val ownFqNames = ownRegistrars.mapNotNull { it.fqNameWhenAvailable?.asString() }.toSet()

    // Dependency registrars, deduplicated and sorted. An unresolvable name is a real wiring fault (a stale manifest, an
    // excluded dependency) that would silently disable reloads into that module, so it is reported.
    val requestedCross = crossModuleExitRegistrars
      .asSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() && it !in ownFqNames }
      .distinct()
      .sorted()
      .toList()
    val unresolvedCross = mutableListOf<String>()
    val crossRegistrars = requestedCross
      .mapNotNull { fqName ->
        resolveTopLevelRegistrar(fqName, pluginContext).also { if (it == null) unresolvedCross += fqName }
      }
    if (unresolvedCross.isNotEmpty()) {
      // One line for the whole batch: a large multi-module app can aggregate dozens.
      runCatching {
        messageCollector.report(
          CompilerMessageSeverity.WARNING,
          "[HotSwan v2] ${unresolvedCross.size} of ${requestedCross.size} cross-module EXIT registrar(s) " +
            "could not be resolved on this compile's classpath and were dropped: " +
            "${unresolvedCross.joinToString(", ")}. Those dependency modules' @Composable EXIT targets are " +
            "NOT registered at the app entry, so hot-reloading anything that calls into them will silently " +
            "do nothing. A registrar must be a TOP-LEVEL zero-argument function; if the name looks stale, " +
            "a clean build of that dependency refreshes its `exit-registrars.json`.",
        )
      }
    }

    val exitRegistrars: List<IrSimpleFunctionSymbol> = ownRegistrars.map { it.symbol } + crossRegistrars
    moduleFragment.transform(ComposeEntryRootWrapper(pluginContext, exitRegistrars, messageCollector), null)
  }

  /**
   * Resolves [fqName] to its zero-parameter overload (the wrapper injects a no-argument call), or null when it does not
   * parse, is not on the classpath, or has no such overload.
   */
  @OptIn(UnsafeDuringIrConstructionAPI::class)
  private fun resolveTopLevelRegistrar(fqName: String, pluginContext: IrPluginContext): IrSimpleFunctionSymbol? {
    val callableId = parseTopLevelCallableId(fqName) ?: return null
    return pluginContext.referenceFunctions(callableId).firstOrNull { it.owner.parameters.isEmpty() }
  }

  internal companion object {
    /** Per-module EXIT-registrar marker; must match `ComposableThunkInjector.HOTSWAN_EXIT_REGISTRAR_FN_FQN`. */
    private const val HOTSWAN_EXIT_REGISTRAR_FN_FQN: String =
      "com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn"

    /**
     * Parses a top-level function's fqName into a [CallableId] (last segment is the name), or null when malformed.
     * Registrars are always top-level, so a nested name simply resolves to nothing.
     */
    internal fun parseTopLevelCallableId(fqName: String): CallableId? {
      val trimmed = fqName.trim()
      if (trimmed.isEmpty() || trimmed.startsWith('.') || trimmed.endsWith('.')) return null
      val lastDot = trimmed.lastIndexOf('.')
      val packageName = if (lastDot < 0) "" else trimmed.substring(0, lastDot)
      val callableName = trimmed.substring(lastDot + 1)
      if (callableName.isEmpty()) return null
      return CallableId(FqName(packageName), Name.identifier(callableName))
    }
  }
}
