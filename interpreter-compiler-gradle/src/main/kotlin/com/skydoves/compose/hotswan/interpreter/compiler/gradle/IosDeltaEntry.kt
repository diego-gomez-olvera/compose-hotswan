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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

/**
 * The three-way contract for a reload delta's install entry: the compiler that generates it, the `konanc`
 * invocation that must select it, and the runtime that resolves it by `dlsym`.
 *
 * A reload delta is one `-p dynamic_cache` image and the runtime loads exactly one image, so the edited body and the
 * entry that installs it must live in the same compilation unit. `DeltaInstallEntryInjector` fills the entry's body
 * with the lowered `@Composable` lambda deep-copied under the entry, one
 * `HotSwanBlocks.installNative(funKey, body, arity)` per carried declaration, so the entry's own file carries the
 * edited code and its undefined symbols are only cross-image API (`androidx.compose.runtime.*`, `kotlin.*`,
 * `HotSwanBlocks#installNative`, the app's parameter types). That is why [KLIB_FILE_PATH], not the edited `.kt`, is
 * what `-Xfile-to-cache` names.
 *
 * A plugin-generated FIR file has no file on disk. `Fir2IrConverter` gives it a `NaiveSourceBasedFileEntryImpl`, and
 * for `createTopLevelFunction(..., containingFileName = "hotswanInstallDeltaV1")` in package
 * `com.skydoves.compose.hotswan.reload.delta` the klib records the package-qualified relative path
 *
 * ```
 * com/skydoves/compose/hotswan/reload/delta/hotswanInstallDeltaV1.kt
 * ```
 *
 * (as read from a klib's `ir/fileEntries.knf`), not the bare name `PsiSourceFile.name` would give.
 *
 * Kotlin/Native compares `-Xfile-to-cache` against that recorded string by equality
 * (`CacheDeserializationStrategy.SingleFile.contains(filePath) = filePath == this.filePath`), and
 * `CacheSupportKt.getFileFqNames` throws "No file with path … is found in klib …" when nothing matches. So a wrong
 * constant here is a loud build failure, never a silently entry-less delta.
 *
 * Exactly one file is named. Repeating `-Xfile-to-cache` does not merge files into one image: `konanc` writes one
 * sub-cache (one dylib) per named file. Two images is not a shape the runtime accepts, and an entry image that
 * reached the edited body through the flat namespace would bind to the baseline copy still loaded from the app
 * cache, which is silently stale.
 *
 * The other shape that yields one loadable image, the whole app module as a dynamic cache written into `reload/`,
 * is far slower and larger, slower even than the framework relink the delta path exists to avoid.
 */
internal object IosDeltaEntry {

  /** The package `FirDeltaEntryGenerationExtension` generates the entry into. */
  const val PACKAGE: String = "com.skydoves.compose.hotswan.reload.delta"

  /** The entry's simple name. Versioned, so a shape change becomes a `dlsym` miss, not a misread. */
  const val FUNCTION: String = "hotswanInstallDeltaV1"

  /**
   * The path the app module's klib records for the generated entry file: what `-Xfile-to-cache` must be given,
   * byte for byte.
   */
  const val KLIB_FILE_PATH: String = "com/skydoves/compose/hotswan/reload/delta/$FUNCTION.kt"

  /**
   * The Kotlin/Native mangling the runtime `dlsym`s (`HotSwanNativeDelta.ENTRY_SYMBOL`). Asserted against the produced
   * image with `nm -gU`, because a successful build says nothing about whether the export is there, and an image
   * without it is refused at load, on the device.
   */
  const val MANGLED_SYMBOL: String = "kfun:$PACKAGE#$FUNCTION(){}kotlin.Int"

  /** `nm -gU` renders a C symbol with a leading underscore. */
  const val NM_SYMBOL: String = "_$MANGLED_SYMBOL"

  /**
   * What an entry that really installs something must import: the `HotSwanBlocks.installNative` call every carried
   * declaration compiles into, seen in the delta's undefined-symbol table.
   *
   * The export check above proves the entry is reachable, but cannot tell an entry that installs declarations from one
   * whose body is `return 0`; the latter is what the compiler emits when it refuses to carry a declaration
   * (`DeltaInstallEntryInjector`), since an `ERROR` there would fail the app module's own compile.
   *
   * Matched on a prefix, not the full mangling: the plugin binds `installNative`'s arguments by name so a runtime that
   * gains a parameter is a refusal rather than a cross-wire, and a signature-exact match would turn that refusal into
   * an unexplained pass.
   */
  const val NM_INSTALL_NATIVE_PREFIX: String =
    "_kfun:com.skydoves.compose.hotswan.reload.HotSwanBlocks#installNative("

  /**
   * Kotlin/Native's partial-linkage stub, the mark of a silently broken delta.
   *
   * A body that calls a same-file `private @Composable` (the `XxxScreen` calling `private XxxScreenContent` idiom)
   * produces a delta that builds, exports the entry, relocates, signs and passes every other check, because the
   * compiler replaced the call with `throwIrLinkageError` and baked the diagnosis into the image ("Function '…' can
   * not be called: No function found for symbol '[ File '…/hotswanInstallDeltaV1.kt' <- … ]'"). Its presence is
   * evidence about the shipped image rather than the source, like [NM_SYMBOL], and a backstop for anything the
   * compiler-side predicate misses.
   */
  const val NM_LINKAGE_STUB_MARK: String = "#throwIrLinkageError("

  /**
   * `-P plugin:<id>:deltaAbsentDecls=<encoded>`: the declarations the device does not have, which the delta must carry
   * rather than import. Same encoding and empty-is-absent rule as [installDeclsOption].
   *
   * Emitted beside the install set, never instead of it: the two answer different questions (what the delta installs
   * vs what it must define) and neither is a subset of the other.
   */
  fun absentDeclsOption(pluginId: String, decls: List<String>): List<String> =
    if (decls.isEmpty()) {
      emptyList()
    } else {
      listOf("-P", "plugin:$pluginId:$ABSENT_OPTION_KEY=${encodeOptionValue(decls)}")
    }

  /**
   * The `-P plugin:<id>:deltaInstallDecls=…` payload for [decls]: the subject keys (`"<fqName>(<paramTypeFqNames>)"`)
   * this delta carries, in install order. Empty adds no option, so the compile is byte-identical to one without the
   * feature.
   *
   * The value must not contain a comma, and a subject key routinely does. `-P` is
   * `CommonCompilerArguments.pluginOptions`, whose `@Argument` uses the default `delimiter = ","`, so the compiler's
   * argument parser splits the value before any plugin sees it: a composable with two parameters
   * (`App(…AppGraph,kotlin.Function1)`) arrives as two fragments and fails with `wrong plugin option format: null`.
   * The split is a literal `String.split`, so neither `\,` nor quoting helps. Most screen-level composables take more
   * than one parameter, so the comma is escaped here and unescaped by the plugin ([encodeOptionValue] /
   * `InterpreterCommandLineProcessor.parseDeltaInstallDecls`).
   */
  fun installDeclsOption(pluginId: String, decls: List<String>): List<String> =
    if (decls.isEmpty()) {
      emptyList()
    } else {
      listOf("-P", "plugin:$pluginId:$OPTION_KEY=${encodeOptionValue(decls)}")
    }

  /**
   * [decls] as one comma-free `-P` value: keys joined with `;`, each with `%` and `,` percent-escaped.
   *
   * `%` is always escaped first so the encoding is total: a key that already contained `%2C` would otherwise decode
   * into a comma that was never there. `;` is the separator, and no Kotlin FQ name or type can contain one. Pure;
   * round-trip tested against [decodeOptionValue].
   */
  fun encodeOptionValue(decls: List<String>): String =
    decls.joinToString(";") { it.replace("%", "%25").replace(",", "%2C") }

  /**
   * The inverse of [encodeOptionValue], the same algorithm the compiler plugin runs, kept here so the round trip is
   * testable without a compiler on the classpath. Must stay in step with
   * `InterpreterCommandLineProcessor.parseDeltaInstallDecls`; `IosDeltaEntryTest` pins the two against each other.
   */
  fun decodeOptionValue(raw: String): List<String> =
    raw.split(';')
      .map { it.trim().replace("%2C", ",").replace("%25", "%") }
      .filter { it.isNotEmpty() }

  /** The compiler-plugin option key. Mirrors `InterpreterCommandLineProcessor.OPTION_DELTA_INSTALL_DECLS`. */
  const val OPTION_KEY: String = "deltaInstallDecls"

  /**
   * Must match `OPTION_DELTA_ABSENT_DECLS` in `:interpreter-compiler`: the set the delta must define because the
   * running image cannot supply it.
   */
  const val ABSENT_OPTION_KEY: String = "deltaAbsentDecls"

  /**
   * Splits a user-supplied `-PhotswanIosDeltaDecls` value into subject keys.
   *
   * `;` is the separator the compiler option itself uses, and a subject key cannot contain one. A blank entry is
   * dropped: it would make the FIR extension qualify no module and produce a delta with no entry.
   */
  fun parseDecls(raw: String?): List<String> =
    raw?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

  /**
   * What the app module's compile was actually told to carry, read back from the `freeCompilerArgs` it ran with (the
   * inverse of [installDeclsOption], decoding included).
   *
   * The set is derived, and deriving it a second time is not the same derivation: the compile rewrites the
   * `op-stream-manifest.json` the set is derived from, so a delta task deriving it after that compile sees a manifest
   * that matches the sources and concludes nothing changed. Reading the args asks the one place the set is decided.
   * It also covers the manual `-PhotswanIosDeltaDecls` path, which reaches the compile through the same option.
   *
   * Empty when the option is absent, the fail-closed direction: no entry was generated, so there is nothing to cache
   * out and [iosReloadDeltaRefusal] declines by name. Pure.
   */
  fun declsFromCompilerArgs(args: List<String>, pluginId: String): List<String> {
    val prefix = "plugin:$pluginId:$OPTION_KEY="
    val raw = args.lastOrNull { it.startsWith(prefix) }?.removePrefix(prefix) ?: return emptyList()
    return decodeOptionValue(raw)
  }
}
