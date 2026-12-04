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

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/** Configuration keys [InterpreterPreCompilerCommandLineProcessor] fills and [InterpreterPreCompilerPluginRegistrar] reads. */
public object InterpreterPreCompilerConfigKeys {
  /** Switch for the `@Composable` call-site key-wrap pass ([CallSiteKeyInjectionExtension]). Default `true`. */
  public val KEY_ENABLED: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("enabled")

  /** Enables the `remember` to `rememberSaveable` promote pass ([RememberSaveablePromoteExtension]). Default `false`. */
  public val KEY_PROMOTE_REMEMBER_SAVEABLE: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("promoteRememberSaveable")

  /**
   * Enables the iOS entry wrap pass ([ComposeEntryRootWrapExtension]), which swaps `ComposeUIViewController { }` for
   * `hotSwanComposeUIViewController { }`. Default `false`.
   */
  public val KEY_INJECT_IOS_RELOADABLE_ROOT: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("injectIosReloadableRoot")

  /** Enables op-stream manifest emission ([OpStreamManifestExtension]); read-only. Default `false`. */
  public val KEY_EMIT_OP_STREAM_MANIFEST: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("emitOpStreamManifest")

  /**
   * The dependency modules' `@HotSwanExitRegistrarFn` registrar fqNames, aggregated by the Gradle plugin from their
   * `exit-registrars.json`, which [ComposeEntryRootWrapExtension] calls at the swapped entry. Semicolon-separated on the
   * command line; empty by default.
   */
  public val KEY_CROSS_MODULE_EXIT_REGISTRARS: CompilerConfigurationKey<List<String>> =
    CompilerConfigurationKey<List<String>>("crossModuleExitRegistrars")

  /**
   * Replaces the module's `build/` for every sidecar this plugin writes. Set by the resident one-file compile, which
   * compiles the module's real files and must not overwrite the module's own manifest.
   */
  public val KEY_SIDECAR_BUILD_DIR: CompilerConfigurationKey<String> =
    CompilerConfigurationKey<String>("sidecarBuildDir")

  /** Accounts for Compose's lambda-memoization slots in the op-streams ([OpStreamProducer.MemoModel]). Default `false`. */
  public val KEY_MEMO_SLOTS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("memoSlots")

  /** The adapter arms each lambda cache site with a memo re-init slot; must match the main plugin's option. */
  public val KEY_MEMO_REINIT_ARM: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("memoReinitArm")

  /** Keys converted bodies' groups and names them (`@HotSwanGroupKeys`) for the compiled body. Needs [KEY_MEMO_SLOTS]. */
  public val KEY_GROUP_KEYS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("groupKeys")

  /** Builds every non-inline content as a `ComposableLambdaImpl` (op 54), in a group of its own like compiled code. */
  public val KEY_WRAP_CONTENT: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("wrapContent")

  /** Salts every group key with the group's own-slot layout, so moved slots re-create the group instead of shifting. */
  public val KEY_LAYOUT_KEYS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("layoutKeys")

  /** Brackets each inline callee's content in a layout-keyed group on both bodies (needs memoSlots and memoReinitArm). */
  public val KEY_INLINE_WRAP: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("inlineWrap")

  /**
   * Whether a promoted state's type is part of its identity (default `true`). `false` writes fingerprint `0`, so flipping
   * it resets a state once.
   */
  public val KEY_TYPED_STATE: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("typedState")

  /** Adds the state type to keyless user `rememberSaveable` calls ([RememberSaveableTypedStateTransformer]). Default `true`. */
  public val KEY_TYPED_SAVEABLE: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("typedSaveable")

  /** Keys a composable conditional's arms by their condition instead of their ordinal. */
  public val KEY_ELEMENT_KEYS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("elementKeys")

  /** Runs each compiled call that writes into its caller's group in a group named by the call. */
  public val KEY_CALL_GROUPS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("callGroups")

  /** Groups effect calls too, under a key salted with their keys and block, so an edited block runs. */
  public val KEY_EFFECT_GROUPS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("effectGroups")

  /** Reads keyed literals through the patch overlay and reports the ones a stream still reads as constants. */
  public val KEY_LITERAL_READS: CompilerConfigurationKey<Boolean> =
    CompilerConfigurationKey<Boolean>("literalReads")

  /** A file listing the ids the installed app registered; a file-private callee outside it is expanded. */
  public val KEY_INSTALLED_IDS: CompilerConfigurationKey<String> =
    CompilerConfigurationKey<String>("installedIds")
}

/** Command-line processor for the pre-Compose IR passes; `pluginId` is [INTERPRETER_PRE_COMPILER_PLUGIN_ID]. */
@OptIn(ExperimentalCompilerApi::class)
public class InterpreterPreCompilerCommandLineProcessor : CommandLineProcessor {

  override val pluginId: String = INTERPRETER_PRE_COMPILER_PLUGIN_ID

  override val pluginOptions: Collection<AbstractCliOption> = listOf(
    CliOption(
      optionName = "sidecarBuildDir",
      valueDescription = "<absolute directory>",
      description = "Write every HotSwan sidecar under this directory instead of the module's build/ (default unset)",
      required = false,
    ),
    CliOption(
      optionName = "enabled",
      valueDescription = "<true|false>",
      description = "Enable pre-Compose @Composable call-site key injection",
      required = false,
    ),
    CliOption(
      optionName = "promoteRememberSaveable",
      valueDescription = "<true|false>",
      description = "Auto-promote serializable remember { } to rememberSaveable { } " +
        "(iOS warm-restart state preservation; default false)",
      required = false,
    ),
    CliOption(
      optionName = "injectIosReloadableRoot",
      valueDescription = "<true|false>",
      description = "Auto-swap iOS ComposeUIViewController { } to hotSwanComposeUIViewController { } " +
        "(wraps the entry content in HotSwanReloadableRoot; default false)",
      required = false,
    ),
    CliOption(
      optionName = "emitOpStreamManifest",
      valueDescription = "<true|false>",
      description = "Emit a funKey -> op-stream manifest (via the op-stream producer) to the module's " +
        "build output for eligible @Composables (read-only; reload compiles only; default false)",
      required = false,
    ),
    CliOption(
      optionName = "memoSlots",
      valueDescription = "<true|false>",
      description = "Pay Compose's lambda-memoization slots in the emitted op-streams (default false)",
      required = false,
    ),
    CliOption(
      optionName = "memoReinitArm",
      valueDescription = "<true|false>",
      description = "The main plugin arms lambda cache sites with a memo re-init slot on this compile (default false)",
      required = false,
    ),
    CliOption(
      optionName = "groupKeys",
      valueDescription = "<true|false>",
      description = "Key the converted bodies' groups and name them for the main plugin (needs memoSlots; default false)",
      required = false,
    ),
    CliOption(
      optionName = "wrapContent",
      valueDescription = "<true|false>",
      description = "Build every non-inline content as a ComposableLambdaImpl, in a group of its own (default false)",
      required = false,
    ),
    CliOption(
      optionName = "inlineWrap",
      valueDescription = "<true|false>",
      description = "Key a group around each inline callee's content by its layout, on both bodies (needs memoSlots)",
      required = false,
    ),
    CliOption(
      optionName = "elementKeys",
      valueDescription = "<true|false>",
      description = "Key each composable conditional's arms by their condition, not their ordinal (default false)",
      required = false,
    ),
    CliOption(
      optionName = "callGroups",
      valueDescription = "<true|false>",
      description = "Run each compiled call that writes into its caller's group in a group named by the call (default false)",
      required = false,
    ),
    CliOption(
      optionName = "effectGroups",
      valueDescription = "<true|false>",
      description = "With callGroups, group each effect call too, keyed by its block's source (default false)",
      required = false,
    ),
    CliOption(
      optionName = "literalReads",
      valueDescription = "<true|false>",
      description = "Read keyed literals through the patch overlay in the op-streams, as the literal wrap does (default false)",
      required = false,
    ),
    CliOption(
      optionName = "installedIds",
      valueDescription = "<absolute file>",
      description = "The ids the running app registered, one per line: a file-private callee outside them is expanded (default unset)",
      required = false,
    ),
    CliOption(
      optionName = "typedSaveable",
      valueDescription = "<true|false>",
      description = "Make a user rememberSaveable's state type part of its inputs and its key where the Android runtime is on the classpath (default true)",
      required = false,
    ),
    CliOption(
      optionName = "typedState",
      valueDescription = "<true|false>",
      description = "Make a promoted state's type part of its identity, its input and its saved value (default true)",
      required = false,
    ),
    CliOption(
      optionName = "layoutKeys",
      valueDescription = "<true|false>",
      description = "Salt every group key with that group's own-slot layout, group keys or not (default false)",
      required = false,
    ),
    CliOption(
      optionName = "crossModuleExitRegistrars",
      valueDescription = "<semicolon-separated fqNames>",
      description = "Cross-module EXIT-registry aggregation: the dependency modules' " +
        "@HotSwanExitRegistrarFn registrar fqNames (aggregated by the Gradle plugin from each dep's " +
        "exit-registrars.json) whose calls the iOS entry-root wrap pass injects at the swapped entry " +
        "so the shared HotSwanExitRegistry is populated for cross-module EXIT targets (default empty)",
      required = false,
    ),
  )

  override fun processOption(
    option: AbstractCliOption,
    value: String,
    configuration: CompilerConfiguration,
  ) {
    when (option.optionName) {
      "enabled" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_ENABLED, value.toBoolean())
      "promoteRememberSaveable" ->
        configuration.put(InterpreterPreCompilerConfigKeys.KEY_PROMOTE_REMEMBER_SAVEABLE, value.toBoolean())
      "injectIosReloadableRoot" ->
        configuration.put(InterpreterPreCompilerConfigKeys.KEY_INJECT_IOS_RELOADABLE_ROOT, value.toBoolean())
      "emitOpStreamManifest" ->
        configuration.put(InterpreterPreCompilerConfigKeys.KEY_EMIT_OP_STREAM_MANIFEST, value.toBoolean())
      "sidecarBuildDir" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_SIDECAR_BUILD_DIR, value)
      "memoSlots" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_MEMO_SLOTS, value.toBoolean())
      "memoReinitArm" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_MEMO_REINIT_ARM, value.toBoolean())
      "groupKeys" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_GROUP_KEYS, value.toBoolean())
      "wrapContent" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_WRAP_CONTENT, value.toBoolean())
      "layoutKeys" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_LAYOUT_KEYS, value.toBoolean())
      "inlineWrap" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_INLINE_WRAP, value.toBoolean())
      "typedState" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_TYPED_STATE, value.toBoolean())
      "typedSaveable" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_TYPED_SAVEABLE, value.toBoolean())
      "elementKeys" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_ELEMENT_KEYS, value.toBoolean())
      "callGroups" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_CALL_GROUPS, value.toBoolean())
      "effectGroups" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_EFFECT_GROUPS, value.toBoolean())
      "literalReads" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_LITERAL_READS, value.toBoolean())
      "installedIds" -> configuration.put(InterpreterPreCompilerConfigKeys.KEY_INSTALLED_IDS, value)
      "crossModuleExitRegistrars" ->
        configuration.put(
          InterpreterPreCompilerConfigKeys.KEY_CROSS_MODULE_EXIT_REGISTRARS,
          // Semicolon-separated: the Kotlin CLI splits `-P` values on commas. Commas are still accepted for direct use.
          value.split(';', ',').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }
  }
}
