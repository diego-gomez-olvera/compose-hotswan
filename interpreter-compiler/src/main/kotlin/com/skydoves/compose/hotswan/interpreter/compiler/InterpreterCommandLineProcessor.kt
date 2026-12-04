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

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/**
 * Bridges the Gradle-side `SubpluginOption`s emitted by
 * `InterpreterCompilerGradlePlugin.applyToCompilation` to the `CompilerConfiguration` read by
 * [InterpreterCompilerPluginRegistrar].
 *
 * Every option is optional: a raw kotlinc invocation that bypasses the Gradle plugin may not pass
 * any of them, so each key is defaulted at its read site. Notable options:
 *  - `dispatchRewriteEnabled` (default `false`): kill switch for the in-place dispatch rewrite. See
 *    [InterpreterExtension.dispatchRewriteEnabled].
 *  - `excludePatterns` (semicolon-separated FQN patterns): matching classes bypass the split
 *    entirely (no rewrite, no sibling), keeping them on the regular compiled path. See
 *    [InterpreterExtension.excludePatterns].
 */
@OptIn(ExperimentalCompilerApi::class)
public class InterpreterCommandLineProcessor : CommandLineProcessor {
  override val pluginId: String = INTERPRETER_COMPILER_PLUGIN_ID

  override val pluginOptions: Collection<CliOption> = listOf(
    CliOption(
      optionName = OPTION_DISPATCH_REWRITE_ENABLED,
      valueDescription = "<true|false>",
      description = "Enable in-place dispatch rewrite. Default false.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_EXCLUDE_PATTERNS,
      valueDescription = "<pattern1>,<pattern2>,…",
      description = "Comma-joined FQN patterns. " +
        "Matching classes bypass v2 split (no rewrite, no sibling emit).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_LITERAL_PATCHING,
      valueDescription = "<true|false>",
      description = "Wrap @Composable literal constants with Interpreter.literalXxx(...) " +
        "lookups so literal-only edits can be hot-patched without a recompile. Default false.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_INSTRUMENT_OBJECTS,
      valueDescription = "<true|false>",
      description = "Admit top-level Kotlin `object` declarations into the " +
        "_INTERP sibling instrumentation. Default false (OFF leaves the output byte-identical).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_KEEP_COMPILED_BODIES,
      valueDescription = "<true|false>",
      description = "Keep each rewritten method's compiled body reachable behind its dispatch stub, so it runs " +
        "where no dispatcher exists (Compose Preview). Default true.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_INJECT_M0_PROLOGUE,
      valueDescription = "<true|false>",
      description = "Kotlin/Native Compose hot reload: auto-inject the `HotSwanRegistry.consult(...)` " +
        "funKey prologue at the top of @Composable bodies. Default false (OFF ⇒ byte-identical output).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_INJECT_RELOAD_ADAPTER,
      valueDescription = "<true|false>",
      description = "Kotlin/Native Compose hot reload: auto-generate the registry-driven " +
        "reloadable-@Composable shape (blockFor + rememberComposableLambda adapter) for @Reloadable " +
        "composables. Default false (OFF ⇒ byte-identical output).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_RELOAD_ADAPTER_BLANKET,
      valueDescription = "<true|false>",
      description = "Kotlin/Native Compose hot reload, blanket targeting: activate the adapter for EVERY " +
        "eligible @Composable with NO @Reloadable marker required (excludes hand-written-adapter and " +
        "@ComposableThunk composables). Default false (OFF ⇒ marker-gated, byte-identical output).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_PROMOTE_FILE_LOCAL_REFS,
      valueDescription = "<true|false>",
      description = "iOS reload DELTA reach: move the top-level `private` declarations an adapted " +
        "composable's extracted body references to `internal` under a mangled name, so a delta image " +
        "can link them. Default false (OFF \u21d2 the module's IR is unchanged).",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_SIDECAR_BUILD_DIR,
      valueDescription = "<absolute directory>",
      description = "Write every HotSwan sidecar under this directory instead of the module's build/. Unset " +
        "(the default) keeps the source-path anchor, byte-identical.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_LITERAL_FROZEN_FROM,
      valueDescription = "<absolute file>",
      description = "A resident unit's copy of the installed build's literal frozen table: a property it names with " +
        "a reader outside the unit stays unwrapped, as the module compile left it. Unset (every module compile) changes nothing.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_LITERAL_KEYS_SCOPE,
      valueDescription = "<compile task name>",
      description = "Also write the literal-key manifests and the frozen table under literal-keys/<scope>/, a directory " +
        "the named compile declares as its own output, so a compile restored from the build cache restores its keys. " +
        "Unset keeps only the shared layout.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_MEMO_EVERY_CAPTURE,
      valueDescription = "<true|false>",
      description = "With the memo re-init arm, key every memoized lambda by each of its captures in " +
        "first-use order, adding the ones Compose marked static. Default true; false is the kill switch.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_DELTA_LITERAL_OVERLAY_DROP,
      valueDescription = "<true|false>",
      description = "iOS reload DELTA: drop, once each body is installed, the literal-overlay keys it " +
        "reads, so a patch made before the edit cannot shadow the recompiled default. Default true; false is " +
        "the kill switch and emits the entry without the drop.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_DELTA_ABSENT_DECLS,
      valueDescription = "<declKey1>;<declKey2>;\u2026",
      description = "iOS reload DELTA: the declarations the RUNNING app does not have, as the host " +
        "computed them from the device's baseline. A delta REFERENCES the promoted file-locals its " +
        "copied bodies name, assuming the running image exports them; one added by this edit cannot " +
        "be there, and the image fails to `dlopen`. Naming them here is what lets the pass carry a " +
        "definition instead of an import. Same encoding as deltaInstallDecls. Absent/empty \u21d2 " +
        "unchanged behaviour.",
      required = false,
      allowMultipleOccurrences = false,
    ),
    CliOption(
      optionName = OPTION_DELTA_INSTALL_DECLS,
      valueDescription = "<subjectKey1>;<subjectKey2>;…",
      description = "iOS reload DELTA: generate " +
        "`com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1(): Int`, which calls " +
        "`HotSwanBlocks.installNative(funKey, <lowered body>, valueParamCount)` once per NAMED " +
        "declaration and returns the number installed. Values are `\"<fqName>(<paramTypeFqNames>)\"` " +
        "subject keys, SEMICOLON-separated. Absent/empty ⇒ no entry is generated at all " +
        "(byte-identical output). The build driver — not the compiler — decides the set.",
      required = false,
      allowMultipleOccurrences = false,
    ),
  )

  override fun processOption(
    option: AbstractCliOption,
    value: String,
    configuration: CompilerConfiguration,
  ) {
    when (option.optionName) {
      OPTION_DISPATCH_REWRITE_ENABLED -> {
        configuration.put(KEY_DISPATCH_REWRITE_ENABLED, value.toBoolean())
      }
      OPTION_EXCLUDE_PATTERNS -> {
        // Semicolon-separated; see [parseOptionListValue].
        configuration.put(KEY_EXCLUDE_PATTERNS, parseOptionListValue(value))
      }
      OPTION_LITERAL_PATCHING -> {
        configuration.put(KEY_LITERAL_PATCHING, value.toBoolean())
      }
      OPTION_INSTRUMENT_OBJECTS -> {
        configuration.put(KEY_INSTRUMENT_OBJECTS, value.toBoolean())
      }
      OPTION_KEEP_COMPILED_BODIES -> {
        configuration.put(KEY_KEEP_COMPILED_BODIES, value.toBoolean())
      }
      OPTION_INJECT_M0_PROLOGUE -> {
        configuration.put(KEY_INJECT_M0_PROLOGUE, value.toBoolean())
      }
      OPTION_INJECT_RELOAD_ADAPTER -> {
        configuration.put(KEY_INJECT_RELOAD_ADAPTER, value.toBoolean())
      }
      OPTION_RELOAD_ADAPTER_BLANKET -> {
        configuration.put(KEY_RELOAD_ADAPTER_BLANKET, value.toBoolean())
      }
      OPTION_PROMOTE_FILE_LOCAL_REFS -> {
        configuration.put(KEY_PROMOTE_FILE_LOCAL_REFS, value.toBoolean())
      }
      OPTION_SIDECAR_BUILD_DIR -> configuration.put(KEY_SIDECAR_BUILD_DIR, value)
      OPTION_LITERAL_FROZEN_FROM -> configuration.put(KEY_LITERAL_FROZEN_FROM, value)
      OPTION_LITERAL_KEYS_SCOPE -> configuration.put(KEY_LITERAL_KEYS_SCOPE, value)
      OPTION_MEMO_EVERY_CAPTURE -> {
        configuration.put(KEY_MEMO_EVERY_CAPTURE, value.toBoolean())
      }
      OPTION_DELTA_LITERAL_OVERLAY_DROP -> {
        configuration.put(KEY_DELTA_LITERAL_OVERLAY_DROP, value.toBoolean())
      }
      OPTION_DELTA_ABSENT_DECLS -> {
        configuration.put(KEY_DELTA_ABSENT_DECLS, parseDeltaInstallDecls(value))
      }
      OPTION_DELTA_INSTALL_DECLS -> {
        configuration.put(KEY_DELTA_INSTALL_DECLS, parseDeltaInstallDecls(value))
      }
      else -> super.processOption(option, value, configuration)
    }
  }

  internal companion object {
    /** Must match `OPTION_DISPATCH_REWRITE_ENABLED` in the Gradle plugin. */
    internal const val OPTION_DISPATCH_REWRITE_ENABLED: String = "dispatchRewriteEnabled"

    /** Must match `OPTION_EXCLUDE_PATTERNS` in the Gradle plugin. */
    internal const val OPTION_EXCLUDE_PATTERNS: String = "excludePatterns"

    /** Must match `OPTION_LITERAL_PATCHING` in the Gradle plugin. */
    internal const val OPTION_LITERAL_PATCHING: String = "literalPatching"

    // Keys use the `CompilerConfigurationKey(name)` constructor, never `.create(name)`: this class
    // is built against Kotlin 2.4, where `create` moved onto a `Companion` that does not exist in
    // 2.3.x, and 2.3.x consumers link this bytecode against their own compiler. Pinned by
    // `ConsumerFloorLinkageTest` and `Kotlin23xConsumerAbiTest`.

    /** Key for the resolved dispatch-rewrite kill switch. Defaulted to `false` at the read site. */
    internal val KEY_DISPATCH_REWRITE_ENABLED: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("dispatchRewriteEnabled")

    /**
     * Key for the resolved exclude pattern list. Defaulted to an empty list (nothing excluded) at
     * the read site.
     */
    internal val KEY_EXCLUDE_PATTERNS: CompilerConfigurationKey<List<String>> =
      CompilerConfigurationKey("excludePatterns")

    /** Key for the resolved literal-patch flag. Defaulted `false` at read site. */
    internal val KEY_LITERAL_PATCHING: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("literalPatching")

    /** Must match `OPTION_INSTRUMENT_OBJECTS` in the Gradle plugin. */
    internal const val OPTION_INSTRUMENT_OBJECTS: String = "instrumentObjects"

    /** Key for the resolved object-instrumentation flag. Defaulted `false` at read site. */
    internal val KEY_INSTRUMENT_OBJECTS: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("instrumentObjects")

    /** Must match `OPTION_KEEP_COMPILED_BODIES` in the Gradle plugin. */
    internal const val OPTION_KEEP_COMPILED_BODIES: String = "keepCompiledBodies"

    /** Key for the resolved keep-compiled-bodies flag. Defaulted `true` at read site. */
    internal val KEY_KEEP_COMPILED_BODIES: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("keepCompiledBodies")

    /** Must match `OPTION_INJECT_M0_PROLOGUE` in the Gradle plugin. */
    internal const val OPTION_INJECT_M0_PROLOGUE: String = "injectM0Prologue"

    /** Key for the resolved funKey-prologue injection flag. Defaulted `false` at read site. */
    internal val KEY_INJECT_M0_PROLOGUE: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("injectM0Prologue")

    /** Must match `OPTION_INJECT_RELOAD_ADAPTER` in the Gradle plugin. */
    internal const val OPTION_INJECT_RELOAD_ADAPTER: String = "injectReloadAdapter"

    /** Key for the resolved reloadable-adapter injection flag. Defaulted `false` at read site. */
    internal val KEY_INJECT_RELOAD_ADAPTER: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("injectReloadAdapter")

    /** Must match `OPTION_RELOAD_ADAPTER_BLANKET` in the Gradle plugin. */
    internal const val OPTION_RELOAD_ADAPTER_BLANKET: String = "reloadAdapterBlanket"

    /** Key for the resolved blanket-targeting flag. Defaulted `false` at read site. */
    internal val KEY_RELOAD_ADAPTER_BLANKET: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("reloadAdapterBlanket")

    /**
     * Must match `OPTION_PROMOTE_FILE_LOCAL_REFS` in the Gradle plugin. Emitted only for an
     * iOS-simulator dev build under `-PhotswanIosDynamicCache=true`; see [DeltaFileLocalPromotion]
     * for why the promoted names must come from the same settings as the image on the device.
     */
    internal const val OPTION_PROMOTE_FILE_LOCAL_REFS: String = "promoteFileLocalRefs"

    /** Key for the resolved file-local promotion flag. Defaulted `false` at read site. */
    internal val KEY_PROMOTE_FILE_LOCAL_REFS: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("promoteFileLocalRefs")

    /**
     * Must match `OPTION_DELTA_LITERAL_OVERLAY_DROP` in the Gradle plugin, which emits it only to
     * turn the drop off (`-PhotswanIosDeltaLiteralOverlayDrop=false`), so a default compile's
     * command line is unchanged.
     */
    internal const val OPTION_DELTA_LITERAL_OVERLAY_DROP: String = "deltaLiteralOverlayDrop"

    /**
     * Must match the Gradle plugin's resident compile. A directory that replaces the module's
     * `build/` for every sidecar: the resident one-file compile compiles the module's real files (a
     * promoted symbol's name hashes the source path), and without this its one-file view would
     * overwrite the module's own sidecars.
     */
    internal const val OPTION_SIDECAR_BUILD_DIR: String = "sidecarBuildDir"

    internal val KEY_SIDECAR_BUILD_DIR: CompilerConfigurationKey<String> = CompilerConfigurationKey("sidecarBuildDir")

    internal const val OPTION_LITERAL_FROZEN_FROM: String = "literalFrozenFrom"

    internal val KEY_LITERAL_FROZEN_FROM: CompilerConfigurationKey<String> = CompilerConfigurationKey("literalFrozenFrom")

    /** Must match the Gradle plugin, which passes each compile task's own name. */
    internal const val OPTION_LITERAL_KEYS_SCOPE: String = "literalKeysScope"

    internal val KEY_LITERAL_KEYS_SCOPE: CompilerConfigurationKey<String> = CompilerConfigurationKey("literalKeysScope")

    /**
     * Must match `OPTION_MEMO_EVERY_CAPTURE` in the Gradle plugin, which emits it only to turn the
     * keys off (the kill switch, or streams that pay no memoization slots), so a default compile's
     * command line is unchanged.
     */
    internal const val OPTION_MEMO_EVERY_CAPTURE: String = "memoEveryCapture"

    /** Key for the resolved every-capture flag. Defaulted `true` at read site. */
    internal val KEY_MEMO_EVERY_CAPTURE: CompilerConfigurationKey<Boolean> = CompilerConfigurationKey("memoEveryCapture")

    /** Key for the resolved overlay-drop flag. Defaulted `true` at read site. */
    internal val KEY_DELTA_LITERAL_OVERLAY_DROP: CompilerConfigurationKey<Boolean> =
      CompilerConfigurationKey("deltaLiteralOverlayDrop")

    /**
     * The declarations the device does not have. Distinct from [OPTION_DELTA_INSTALL_DECLS], which
     * names what the delta installs: this names what it must define. Neither set contains the
     * other: the install set is the subject keys found changed, while this one is whatever the
     * running image cannot supply.
     */
    internal const val OPTION_DELTA_ABSENT_DECLS: String = "deltaAbsentDecls"

    /** Key for [OPTION_DELTA_ABSENT_DECLS]. Defaulted to empty at the read site. */
    internal val KEY_DELTA_ABSENT_DECLS: CompilerConfigurationKey<List<String>> =
      CompilerConfigurationKey("deltaAbsentDecls")

    /**
     * Must match `OPTION_DELTA_INSTALL_DECLS` in the Gradle plugin: the reload-delta declaration
     * set. See [DeltaInstallEntryInjector] for what it generates and why the compiler is told this
     * set rather than deriving it.
     */
    internal const val OPTION_DELTA_INSTALL_DECLS: String = "deltaInstallDecls"

    /**
     * Key for the resolved delta declaration list. Defaulted to `emptyList()` at the read site, the
     * off state: no entry function is generated.
     */
    internal val KEY_DELTA_INSTALL_DECLS: CompilerConfigurationKey<List<String>> =
      CompilerConfigurationKey("deltaInstallDecls")

    /**
     * Decodes the delta declaration list with [parseOptionListValue]. Subject keys contain commas,
     * so the producer (`IosDeltaEntry.encodeOptionValue`) escapes them. Order is kept (the entry
     * installs in this order) and duplicates dropped (the entry's install count must not
     * overstate).
     */
    internal fun parseDeltaInstallDecls(value: String): List<String> = parseOptionListValue(value)

    /**
     * Decodes every list-valued plugin option: semicolon-separated, with `,` and `%`
     * percent-escaped. The Kotlin CLI splits the raw `-P plugin:<id>:<key>=...` value on commas
     * before `processOption` runs, so an unescaped comma fails with `wrong plugin option format`.
     * `%2C` is decoded before `%25`. Blank entries and duplicates are dropped; order is kept.
     */
    internal fun parseOptionListValue(value: String): List<String> =
      value.split(';')
        .map { it.trim().replace("%2C", ",").replace("%25", "%") }
        .filter { it.isNotEmpty() }
        .distinct()
  }
}
