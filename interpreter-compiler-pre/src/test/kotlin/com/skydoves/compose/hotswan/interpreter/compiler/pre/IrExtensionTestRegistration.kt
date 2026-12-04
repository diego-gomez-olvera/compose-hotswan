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
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration

/**
 * Registers [extensions] as `IrGenerationExtension`s in this configuration's extension storage, in the given
 * order (the compiler runs IR extensions in registration order, and several harnesses depend on that:
 * the promoter / entry-root wrapper mutate the tree, then the capture pass registered after them reads the
 * mutated result).
 *
 * The storage is where the K2 JVM pipeline looks them up (`getCompilerExtensions(configuration, descriptor)`),
 * so registering there before [compileForTest] is the whole job; no project exists yet at that point. The
 * configuration must come from `CompilerConfiguration.create()`, which seeds the storage.
 */
@OptIn(ExperimentalCompilerApi::class)
internal fun CompilerConfiguration.registerIrExtensionsForTest(vararg extensions: IrGenerationExtension) {
  val storage = extensionsStorage
    ?: error("Extensions storage is not registered: build the configuration with CompilerConfiguration.create()")
  with(storage) {
    for (extension in extensions) {
      IrGenerationExtension.registerExtension(extension)
    }
  }
}
