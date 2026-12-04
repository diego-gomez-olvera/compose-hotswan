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
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * The `IrGenerationExtension` that runs [RememberSaveablePromoter] over every IR module, promoting serializable
 * `remember { calc }` to `rememberSaveable(init = calc)` so that state survives a Kotlin/Native warm-restart
 * reload.
 *
 * Registered by [InterpreterPreCompilerPluginRegistrar] only when the `promoteRememberSaveable` option is set
 * ([InterpreterPreCompilerConfigKeys.KEY_PROMOTE_REMEMBER_SAVEABLE]), independently of the key-wrap extension
 * ([CallSiteKeyInjectionExtension]). A Kotlin/Native target asks for promote only
 * (`promoteRememberSaveable=true`, `enabled=false`): the key-wrap pass breaks the K/N backend
 * (`NoSuchElementException: List is empty`), while this pass emits ordinary `rememberSaveable` IR.
 *
 * Must run before the Compose compiler's IR lowering (the Gradle `-Xcompiler-plugin-order` edge enforces it):
 * once Compose lowers `remember` to `composer.cache(...)` there is no call left to rewrite.
 */
public class RememberSaveablePromoteExtension(
  private val typedState: Boolean = true,
  /** The compile's diagnostics, from the registrar's configuration. */
  private val messageCollector: MessageCollector,
) : IrGenerationExtension {

  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    moduleFragment.transform(RememberSaveablePromoter(pluginContext, typedState, messageCollector), null)
  }
}
