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
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * The `IrGenerationExtension` that runs [CallSiteKeyInjector] over every IR module, wrapping each `@Composable`
 * call site in `key(stableKey) { call() }` so Compose's IR lowering emits a stable-keyed movable group (see
 * [CallSiteKeyInjector] for the rationale).
 *
 * Literals are not wrapped here: `LiteralWrapTransformer` in :interpreter-compiler already rewrites them to
 * `Interpreter.literalLong("file:offset", default)` calls, and a second pass would wrap them twice.
 */
public class CallSiteKeyInjectionExtension : IrGenerationExtension {

  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    val keyInjector = CallSiteKeyInjector(pluginContext)
    moduleFragment.transform(keyInjector, null)
  }
}
