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
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.messageCollector
import java.io.File

/**
 * Registers the pre-Compose IR passes, each behind its own option so a Kotlin/Native target can skip the call-site key
 * wrap (which breaks the K/N backend): [RememberSaveablePromoteExtension], [ComposeEntryRootWrapExtension],
 * [OpStreamManifestExtension], and, under `enabled`, [RememberSaveableTypedStateExtension] and
 * [CallSiteKeyInjectionExtension].
 */
@OptIn(ExperimentalCompilerApi::class)
public class InterpreterPreCompilerPluginRegistrar : CompilerPluginRegistrar() {

  override val supportsK2: Boolean = true
  override val pluginId: String = INTERPRETER_PRE_COMPILER_PLUGIN_ID

  override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
    // Passed to every pass: Kotlin 2.5 removed `IrPluginContext.messageCollector`, and the configuration's collector is
    // the one accessor every supported Kotlin line has. The opt-in marker exists from 2.4 and is source-only.
    @OptIn(MessageCollectorAccess::class)
    val messageCollector = configuration.messageCollector
    // Serializable `remember` to `rememberSaveable` promotion, for Kotlin/Native warm restarts. Off by default, so the
    // Android/JVM path never registers it.
    val promoteRememberSaveable =
      configuration.get(InterpreterPreCompilerConfigKeys.KEY_PROMOTE_REMEMBER_SAVEABLE, false)
    if (promoteRememberSaveable) {
      registerExtensionCompat(
        IrGenerationExtension.Companion,
        RememberSaveablePromoteExtension(
          typedState = configuration.get(InterpreterPreCompilerConfigKeys.KEY_TYPED_STATE, true),
          messageCollector = messageCollector,
        ),
      )
    }

    // Swaps `ComposeUIViewController { }` for `hotSwanComposeUIViewController { }`, wrapping the iOS entry content in
    // HotSwanReloadableRoot without source changes. Off by default; the Gradle plugin enables it for the iOS simulator.
    val injectIosReloadableRoot =
      configuration.get(InterpreterPreCompilerConfigKeys.KEY_INJECT_IOS_RELOADABLE_ROOT, false)
    if (injectIosReloadableRoot) {
      // Dependency modules' registrar fqNames, so the swapped entry also registers their EXIT targets.
      val crossModuleExitRegistrars =
        configuration.get(InterpreterPreCompilerConfigKeys.KEY_CROSS_MODULE_EXIT_REGISTRARS, emptyList())
      registerExtensionCompat(
        IrGenerationExtension.Companion,
        ComposeEntryRootWrapExtension(crossModuleExitRegistrars, messageCollector),
      )
    }

    // Op-stream manifest emission (read-only, off by default); anchors on the source path, falling back to the JVM
    // `OUTPUT_DIRECTORY` (null on Kotlin/Native).
    val emitOpStreamManifest =
      configuration.get(InterpreterPreCompilerConfigKeys.KEY_EMIT_OP_STREAM_MANIFEST, false)
    if (emitOpStreamManifest) {
      val outputDirectory = configuration.get(JVMConfigurationKeys.OUTPUT_DIRECTORY)
      val sidecarBuildDir = configuration.get(InterpreterPreCompilerConfigKeys.KEY_SIDECAR_BUILD_DIR)?.let(::File)
      val memo = if (configuration.get(InterpreterPreCompilerConfigKeys.KEY_MEMO_SLOTS, false)) {
        OpStreamProducer.MemoModel(arm = configuration.get(InterpreterPreCompilerConfigKeys.KEY_MEMO_REINIT_ARM, false))
      } else {
        null
      }
      val strongSkipping = ComposeStrongSkipping.read(configuration)
      val installed = configuration.get(InterpreterPreCompilerConfigKeys.KEY_INSTALLED_IDS)?.let(::readInstalledIds)
      registerExtensionCompat(
        IrGenerationExtension.Companion,
        OpStreamManifestExtension(
          outputDirectory,
          sidecarBuildDir,
          memo,
          groupKeys = configuration.get(InterpreterPreCompilerConfigKeys.KEY_GROUP_KEYS, false),
          wrapContent = configuration.get(InterpreterPreCompilerConfigKeys.KEY_WRAP_CONTENT, false),
          layoutKeys = configuration.get(InterpreterPreCompilerConfigKeys.KEY_LAYOUT_KEYS, false),
          inlineWrap = configuration.get(InterpreterPreCompilerConfigKeys.KEY_INLINE_WRAP, false),
          elementKeys = configuration.get(InterpreterPreCompilerConfigKeys.KEY_ELEMENT_KEYS, false),
          callGroups = configuration.get(InterpreterPreCompilerConfigKeys.KEY_CALL_GROUPS, false),
          effectGroups = configuration.get(InterpreterPreCompilerConfigKeys.KEY_EFFECT_GROUPS, false),
          literalReads = configuration.get(InterpreterPreCompilerConfigKeys.KEY_LITERAL_READS, false),
          installedIds = installed?.getOrNull(),
          installedIdsUnreadable = installed?.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" },
          strongSkipping = strongSkipping.on,
          strongSkippingUnreadable = strongSkipping.unreadable,
          messageCollector = messageCollector,
        ),
      )
    }

    // The `@Composable` call-site key-wrap pass, on by default.
    val enabled = configuration.get(InterpreterPreCompilerConfigKeys.KEY_ENABLED, true)
    if (enabled) {
      // Typed state first. The key-wrap pass leaves `rememberSaveable` and the `hotswanStateKey` this adds unwrapped
      // (`CallSiteKeyInjector.SKIP_WRAPPING`), so a typed key does not move when a call is inserted above it.
      if (configuration.get(InterpreterPreCompilerConfigKeys.KEY_TYPED_SAVEABLE, true)) {
        registerExtensionCompat(IrGenerationExtension.Companion, RememberSaveableTypedStateExtension())
      }
      // Must stay reflective: `ExtensionStorage.registerExtension` takes `ProjectExtensionDescriptor` on 2.3.21 and
      // `ExtensionPointDescriptor` on 2.4.10, so a direct call would fail with a ClassCastException on one of them.
      registerExtensionCompat(IrGenerationExtension.Companion, CallSiteKeyInjectionExtension())
    }
  }
}

/**
 * Calls `ExtensionStorage.registerExtension(descriptor, extension)` reflectively, resolved against the compiler that
 * loaded the plugin; the first parameter's type picks the overload.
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

/** The ids listed in [path]; a read failure is returned, and the save's own audit then sends new callees to the delta. */
internal fun readInstalledIds(path: String): Result<Set<Int>> = runCatching {
  File(path).readLines().mapNotNullTo(HashSet()) { line -> line.trim().takeIf { it.isNotEmpty() }?.toInt() }
}
