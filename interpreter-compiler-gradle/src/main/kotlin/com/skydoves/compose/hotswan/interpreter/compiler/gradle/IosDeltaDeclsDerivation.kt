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

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Which declarations a save's reload delta carries, derived rather than typed.
 *
 * The set is an app-module compile argument (the compiler has to generate `hotswanInstallDeltaV1()` into the klib the
 * delta is cached out of), so it must be fixed before the compile whose manifest would say what changed. Every input
 * here is an artifact the same compile produced on the previous save:
 *
 *  - `op-stream-manifest.json`'s `build.sources[] = {path, fp}`: the previous compile's record of every source file it
 *    read and that file's content fingerprint. Re-hashing those paths now finds the files the developer just saved (the
 *    same evidence [manifestProvenance] uses to answer "was your edit compiled into this?").
 *  - `op-stream-adapter-subjects.json`: the module's adapter-eligible subject keys, the set the routing gate checks
 *    against. Intersecting by bare fqName takes the parameter types from the manifest rather than parsing Kotlin types
 *    out of source.
 *
 * The set is per file, not per declaration. The routing gate needs `carried ⊇ modified`, where `modified` is the diff
 * against the last full delivery (a key stays in it until a full reload advances the baseline). Editing declaration A
 * and then declaration B in the same file would give a per-declaration set `{B}` against `modified = {A, B}` and be
 * refused; a per-file set carries both, and a larger entry costs little extra build time. It is not per module either:
 * the injector's refusal policy is all-or-nothing, so naming every subject of a module fails as soon as one of them
 * cannot be carried.
 *
 * Declarations the injector would still refuse are filtered out ([iosDeltaCarryRefusalOf]). Value composables are not
 * filtered for that reason alone: `ReloadableAdapterInjector.tryTransformValue` lifts a value composable's lowered body
 * into an `AdaptedBaseline`, so a declared non-`Unit` result gives the delta a body to install. A `@Composable val`
 * getter is admitted too; `declaredFqNamesOf` and `entryOwnerOf` resolve accessors when qualifying the module.
 *
 * The filter reads source text, so it can be wrong, and both directions fail closed:
 *  - too permissive (a declaration the injector refuses slips in): the compiler refuses the whole entry, the delta task
 *    reports "the reload delta imports no `HotSwanBlocks.installNative`", and the reload takes the full path;
 *  - too strict (a carryable composable is dropped): it is missing from `carried`, the routing gate names it, and the
 *    reload takes the full path.
 * Neither is a silent success or a wrong body at a right key.
 *
 * It is an over-approximation of the edit and may only ever be one: the routing gate catches an under-approximation.
 * A file added since the previous stamp is ignored on purpose: a new declaration has no `blockFor` site in the running
 * image, which the routing gate already refuses by name (warm-restart case).
 */
internal sealed interface IosDeltaDeclsDerivation {

  /** The subject keys to carry, sorted and distinct. Never empty. */
  data class Derived(val decls: List<String>) : IosDeltaDeclsDerivation

  /**
   * Nothing can be derived, and [reason] says why in the developer's terms. Always a fallback to the full leg, never a
   * silent success: the caller passes no declarations, so the compiler generates no install entry and
   * [iosReloadDeltaRefusal] declines by name.
   */
  data class Unavailable(val reason: String) : IosDeltaDeclsDerivation
}

/**
 * Derives the carried set for one module.
 *
 * @param manifestJson that module's previous `op-stream-manifest.json`, or null when it has none yet.
 * @param subjectKeys that module's `op-stream-adapter-subjects.json` contents.
 * @param readSource current text of a source path, or null when it cannot be read (deleted, unreadable, not UTF-8).
 *   A null is refused rather than skipped: the unreadable file may be the edited one.
 *
 * Pure.
 */
internal fun deriveIosDeltaDecls(
  manifestJson: String?,
  subjectKeys: List<String>,
  readSource: (String) -> String?,
): IosDeltaDeclsDerivation {
  if (manifestJson == null) {
    return IosDeltaDeclsDerivation.Unavailable(
      "this module has no instant-reload data yet, so nothing here knows which file you changed — " +
        "build the app once and save again",
    )
  }
  // Checked before anything is parsed out of the file: every guard below reasons about keys whose meaning a newer
  // writer may have changed. Only a schema newer than this build understands is refused; see [OpStreamManifestSchema].
  OpStreamManifestSchema.refusalFor(manifestJson)?.let { return IosDeltaDeclsDerivation.Unavailable(it) }
  val stamp = parseManifestStamp(manifestJson)
    ?: return IosDeltaDeclsDerivation.Unavailable(
      "this module's instant-reload data carries no build stamp, so nothing here knows which file you " +
        "changed",
    )
  if (stamp.status != MANIFEST_STAMP_STATUS_OK) {
    return IosDeltaDeclsDerivation.Unavailable(
      "the last compile could not produce complete instant-reload data (${stamp.status}), so the " +
        "file-level evidence a delta is chosen from is not trustworthy",
    )
  }
  if (stamp.sources.isEmpty()) {
    return IosDeltaDeclsDerivation.Unavailable(
      "this module's instant-reload data records no source files, so nothing here can tell which one " +
        "you changed",
    )
  }
  if (subjectKeys.isEmpty()) {
    return IosDeltaDeclsDerivation.Unavailable(
      "this module adapts no reloadable declaration, so a delta would have nothing to install over",
    )
  }
  val byBareName = subjectKeys.groupBy { it.substringBefore('(').trim() }
  val changed = ArrayList<String>()
  for (source in stamp.sources) {
    val text = readSource(source.path)
      ?: return IosDeltaDeclsDerivation.Unavailable(
        "${fileNameOf(source.path)} could not be read, and a file this cannot hash may be the one you " +
          "changed",
      )
    if (EmittedClassFingerprint.hash(text.toByteArray(Charsets.UTF_8)) != source.fp) {
      changed += source.path
    }
  }
  if (changed.isEmpty()) {
    return IosDeltaDeclsDerivation.Unavailable(
      "no source file changed since this module was last compiled",
    )
  }
  val decls = sortedSetOf<String>()
  val refused = LinkedHashMap<IosDeltaCarryRefusal, MutableSet<String>>()
  for (path in changed) {
    if (!path.endsWith(".kt")) continue
    val text = readSource(path) ?: continue
    val pkg = packageOf(text)
    for (decl in topLevelDeclarationsOf(text)) {
      val bare = if (pkg.isEmpty()) decl.name else "$pkg.${decl.name}"
      val keys = byBareName[bare] ?: continue
      val why = iosDeltaCarryRefusalOf(decl, keys)
      if (why == null) decls += keys else refused.getOrPut(why) { sortedSetOf() } += bare
    }
  }
  if (decls.isEmpty()) {
    val changedNames = changed.map(::fileNameOf).sorted().take(NAMED_REJECTION_LIMIT)
    return IosDeltaDeclsDerivation.Unavailable(
      if (refused.isEmpty()) {
        "the file(s) you changed ($changedNames) declare no reloadable composable a delta could carry"
      } else {
        "the reloadable declaration(s) in the file(s) you changed ($changedNames) cannot ride a delta: " +
          refused.entries.joinToString("; ") { (why, names) ->
            why.explain(names.take(NAMED_REJECTION_LIMIT))
          }
      },
    )
  }
  return IosDeltaDeclsDerivation.Derived(decls.toList())
}

/**
 * Why a top-level declaration the adapter did adapt still cannot ride a delta.
 *
 * Each constant mirrors a refusal `DeltaInstallEntryInjector` makes on the compiler side, applied one step earlier so
 * the whole entry is not built and then discarded. Both fail closed: the declaration is left out of `carried`, the
 * routing gate names it, and the reload takes the full leg.
 */
internal enum class IosDeltaCarryRefusal {

  /**
   * `fun <T> Foo(…)`: its extracted body mentions a type parameter declared outside the body, and a delta is compiled
   * as a separate image where that parameter does not exist. Because the policy is all-or-nothing, admitting one such
   * declaration would cost the whole delta of the file it sits in.
   */
  TYPE_PARAMETER {
    override fun explain(names: List<String>): String =
      "$names declare a type parameter of their own, which the extracted body would reference and a " +
        "delta — compiled as a separate image — has no declaration of"
  },

  /**
   * A value composable past `HotSwanBlocks.consultValue`'s cast band.
   *
   * `installNative` would accept the body and `commitBlock` would publish it, so the delta would ack `delta-installed`;
   * but `consultValue` is the only reader of a value key, its cast table stops at [IOS_DELTA_MAX_CONSULT_PARAMS], and
   * its `else` arm returns null, so the compiled baseline would run and the edit would not be on screen despite being
   * reported as applied.
   *
   * Unreachable while `ReloadableAdapterInjector.tryTransformValue`'s own bound holds (it declines above the same band
   * before a subject key is published). Kept for the same reason `DeltaInstallEntryInjector.admissionRefusalOf` keeps
   * its duplicate of that bound: the two checks live in modules that cannot see each other.
   */
  VALUE_BAND {
    override fun explain(names: List<String>): String =
      "$names return a value and take more than $IOS_DELTA_MAX_CONSULT_PARAMS parameter(s), which is " +
        "past the band `HotSwanBlocks.consultValue` — the only reader of an installed value body — casts"
  },
  ;

  /** The refusal as a developer reads it, naming [names]. */
  abstract fun explain(names: List<String>): String
}

/**
 * The top-level declarations the device does not have: what a delta must carry rather than import.
 *
 * A delta references the promoted file-locals its copied bodies name and assumes the installed image exports them
 * (`DeltaFileLocalPromotion`'s mangling relies on that). That fails for anything the edit added, and the image would
 * fail to `dlopen` on the first missing symbol.
 *
 * Computed without the device, so it can reach a compile that runs long before the reload task: [manifestJson] is the
 * baseline the caller resolved (`.fullbaseline` by preference, a copy of the manifest taken when a full reload last
 * advanced what the device runs), and the source texts are on disk. A declaration parsed out of a changed file and
 * absent from that manifest's `reloadableDecls` is one the running image cannot supply.
 *
 * Returns unmangled fully qualified names, because the promotion pass has not run when the host computes this and the
 * compiler strips `$hs$<hex>` before matching. Bare names, never subject keys: the consumer resolves an `IrProperty`,
 * which has no parameter list.
 *
 * Empty whenever anything is unknown (no manifest, no changed file, an unreadable source). An empty set is the safe
 * default: naming a declaration the device does have would make the delta carry a second copy of a value the app
 * already holds. Pure.
 */
internal fun deriveIosDeltaAbsentDecls(
  manifestJson: String?,
  readSource: (String) -> String?,
): List<String> {
  if (manifestJson == null) return emptyList()
  val stamp = parseManifestStamp(manifestJson) ?: return emptyList()
  if (stamp.status != MANIFEST_STAMP_STATUS_OK || stamp.sources.isEmpty()) return emptyList()
  // The device's set, by bare name: `reloadableDecls[].key` carries a parameter list for a function and none for a
  // property, and the consumer only asks about the latter.
  val onDevice = parseReloadableDecls(manifestJson)
    .mapTo(HashSet()) { it.key.substringBefore('(').trim() }
  if (onDevice.isEmpty()) return emptyList()
  // Which file a name was declared in, across the whole module. `reloadableDecls[].key` is `pkg.Name` with no file,
  // while the promoted symbol a delta imports is `Name$hs$<sha256 of the file path>`, because two files of one package
  // may each declare the same top-level `private`. So "the baseline knows this name" does not mean "the device exports
  // the symbol this file's copy compiles to". Every file is read anyway (to hash it), so a name declared in more than
  // one file is treated as absent. That errs safely: the compiler only carries what the entry's bodies actually
  // reference.
  val declaredIn = HashMap<String, MutableSet<String>>()
  val textOf = HashMap<String, String>()
  for (source in stamp.sources) {
    if (!source.path.endsWith(".kt")) continue
    val text = readSource(source.path) ?: continue
    textOf[source.path] = text
    val pkg = packageOf(text)
    for (decl in topLevelDeclarationsOf(text)) {
      val simple = decl.name.removeSurrounding("<get-", ">")
      val bare = if (pkg.isEmpty()) simple else "$pkg.$simple"
      declaredIn.getOrPut(bare) { HashSet() } += source.path
    }
  }
  val absent = sortedSetOf<String>()
  for (source in stamp.sources) {
    if (!source.path.endsWith(".kt")) continue
    val text = textOf[source.path] ?: continue
    // Only a file that changed can have added anything; an unchanged one is already described by the manifest.
    if (EmittedClassFingerprint.hash(text.toByteArray(Charsets.UTF_8)) == source.fp) continue
    val pkg = packageOf(text)
    for (decl in topLevelDeclarationsOf(text)) {
      // `topLevelDeclarationsOf` spells a property as a subject key does (`<get-Name>`), while both sides of this
      // comparison use the plain name: `reloadableDecls[].key` carries it unadorned, and the consumer resolves an
      // `IrProperty`, whose `fqNameWhenAvailable` is the property's own name.
      val simple = decl.name.removeSurrounding("<get-", ">")
      val bare = if (pkg.isEmpty()) simple else "$pkg.$simple"
      val ambiguous = (declaredIn[bare]?.size ?: 0) > 1
      if (bare !in onDevice || ambiguous) absent += bare
    }
  }
  return absent.toList()
}

/**
 * Separates a value composable a delta can carry from a declaration it cannot: null when [decl]'s [keys] may be
 * derived, otherwise the refusal.
 *
 *  - A value composable in `op-stream-adapter-subjects.json` went through `tryTransformValue`, which records an
 *    `AdaptedBaseline` from the lowered body before splicing the prologue, so it has a body to carry, bounded by the
 *    `consultValue` band.
 *  - A type-parameterised declaration is in that manifest too (it is socket-reloadable) but has no body that can
 *    travel; the injector refuses it, and under the all-or-nothing policy that costs its whole file.
 *
 * [keys] is every subject key sharing [decl]'s bare fqName, because matching an overload would mean parsing Kotlin
 * types out of source. So a bare name with both a carryable and a refused overload admits both, which fails closed at
 * the compiler. Pure.
 */
internal fun iosDeltaCarryRefusalOf(
  decl: IosTopLevelDeclaration,
  keys: List<String>,
): IosDeltaCarryRefusal? = when {
  decl.declaresTypeParameters -> IosDeltaCarryRefusal.TYPE_PARAMETER
  decl.returnsValue && keys.any { iosDeltaSubjectParamCount(it) > IOS_DELTA_MAX_CONSULT_PARAMS } ->
    IosDeltaCarryRefusal.VALUE_BAND
  else -> null
}

/**
 * `HotSwanBlocks.consultValue`'s cast band, duplicated from `DeltaInstallEntryInjector.MAX_CONSULT_PARAMS` because
 * `interpreter-compiler-gradle` and `interpreter-compiler` cannot see each other (the same reason the `-P` codec exists
 * twice; see [IosDeltaEntry.encodeOptionValue]). A test that reads the compiler module's source pins the two literals
 * against each other.
 */
internal const val IOS_DELTA_MAX_CONSULT_PARAMS: Int = 6

/**
 * How many value parameters [subjectKey] names: `Foo(a.B,c.D)` gives 2, `<get-X>()` gives 0. Counts commas at paren and
 * angle depth 0 inside the outermost parameter list, so a generic or function type cannot inflate the count. Pure.
 */
internal fun iosDeltaSubjectParamCount(subjectKey: String): Int {
  val open = subjectKey.indexOf('(').takeIf { it >= 0 } ?: return 0
  val close = matchingParen(subjectKey, open) ?: return 0
  val inner = subjectKey.substring(open + 1, close)
  if (inner.isBlank()) return 0
  var depth = 0
  var count = 1
  for (ch in inner) {
    when (ch) {
      '(', '<' -> depth++
      ')', '>' -> depth--
      ',' -> if (depth == 0) count++
    }
  }
  return count
}

/** A top-level `fun`/`val`/`var` as the derivation needs to see it. */
internal data class IosTopLevelDeclaration(
  /** How a subject key spells it: a function's own name, a property's `<get-Name>`. */
  val name: String,
  /**
   * It declares a return type other than `Unit`, i.e. the adapter took the value path for it
   * (`ReloadableAdapterInjector.tryTransformValue`). That path records an `AdaptedBaseline`, so this alone is not a
   * refusal; see [iosDeltaCarryRefusalOf].
   */
  val returnsValue: Boolean,
  /**
   * It declares type parameters of its own (`fun <T> Foo(…)`), which the extracted body would reference and a
   * separately compiled delta image has no declaration of. This is a refusal.
   */
  val declaresTypeParameters: Boolean = false,
)

/** The file's `package`, or `""` for the root package. Pure. */
internal fun packageOf(text: String): String =
  Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE).find(text)
    ?.groupValues?.get(1)?.replace("`", "").orEmpty()

/**
 * Every top-level declaration of [text], at column 0 only.
 *
 * Column 0 is the whole scope rule: a class member is not a subject key and cannot be a delta's target, and anchoring
 * on indentation avoids needing a Kotlin parser. A property contributes `<get-Name>` (how IR spells the accessor the
 * manifest records) rather than its bare name.
 *
 * `returnsValue` is decided by the first meaningful character after the parameter list closes: `:` (a declared type) or
 * `=` (an expression body, whose inferred type is not `Unit`), with `: Unit` read as Unit. A property is reported as a
 * getter, never as a value: its subject key is the accessor's, and `tryTransformValue` gives that accessor a baseline
 * like any other value composable.
 *
 * `declaresTypeParameters` is the `<…>` between `fun` and the name, captured rather than skipped. Pure.
 */
internal fun topLevelDeclarationsOf(text: String): List<IosTopLevelDeclaration> {
  val out = ArrayList<IosTopLevelDeclaration>()
  val stripped = stripModifiersAtColumnZero(text)
  val funHead = Regex("""^$MODIFIER_BLANK*fun\s*(<[^>\n]*>)?\s*(\w+)\s*\(""", RegexOption.MULTILINE)
  for (match in funHead.findAll(stripped)) {
    val open = match.range.last
    val close = matchingParen(stripped, open) ?: continue
    out += IosTopLevelDeclaration(
      name = match.groupValues[2],
      returnsValue = declaredReturnsValue(stripped, close),
      declaresTypeParameters = match.groupValues[1].isNotEmpty(),
    )
  }
  // `[:=]` or the end of the line, because a `@Composable val` is often written with neither: `private val
  // DayDateStyle` followed by an indented `@Composable get() = …`, whose type is inferred from the accessor.
  val propertyHead = Regex("""^$MODIFIER_BLANK*va[lr]\s+(\w+)\s*(?:[:=]|$)""", RegexOption.MULTILINE)
  for (match in propertyHead.findAll(stripped)) {
    out += IosTopLevelDeclaration("<get-${match.groupValues[1]}>", returnsValue = false)
  }
  return out
}

/**
 * What a stripped modifier leaves behind; not a space.
 *
 * The blanking must preserve length, because [matchingParen] and [declaredReturnsValue] index into the same string, and
 * it must stay distinguishable from indentation, because "at column 0" is the whole top-level rule: blanking to spaces
 * would make `private fun A()` and a class member's indented `fun A()` the same text.
 */
private const val MODIFIER_BLANK: String = "\u0000"

/**
 * Rewrites [text] so a top-level declaration's keyword sits at column 0 whatever modifiers precede it, and nothing else
 * moves.
 *
 * Folding every modifier permutation into the head regexes would silently under-match when a codebase uses one that was
 * not anticipated, and an under-match is invisible (the declaration is simply never carried). Blanking the modifier run
 * instead means an unknown modifier leaves the keyword indented, so it drops out of scope rather than matching wrongly.
 * Pure.
 */
private fun stripModifiersAtColumnZero(text: String): String {
  val modifiers = Regex(
    """^((?:public |private |internal |protected |expect |actual |inline |suspend |external |""" +
      """tailrec |operator |infix |const |lateinit |open |override )+)""",
    RegexOption.MULTILINE,
  )
  return modifiers.replace(text) { MODIFIER_BLANK.repeat(it.value.length) }
}

/** Index of the `)` closing the `(` at [open], or null when the text ends first. Pure. */
internal fun matchingParen(text: String, open: Int): Int? {
  var depth = 0
  var index = open
  while (index < text.length) {
    when (text[index]) {
      '(' -> depth++
      ')' -> {
        depth--
        if (depth == 0) return index
      }
    }
    index++
  }
  return null
}

/**
 * Whether the declaration whose parameter list closes at [close] declares a non-`Unit` result.
 *
 * Skips whitespace, line comments and block comments: a composable with a comment between its parameter list and a
 * `: Dp` return type is a value composable. Pure.
 */
internal fun declaredReturnsValue(text: String, close: Int): Boolean {
  var index = close + 1
  while (index < text.length) {
    val ch = text[index]
    when {
      ch.isWhitespace() -> index++
      ch == '/' && index + 1 < text.length && text[index + 1] == '/' -> {
        index = text.indexOf('\n', index).takeIf { it >= 0 } ?: text.length
      }
      ch == '/' && index + 1 < text.length && text[index + 1] == '*' -> {
        index = text.indexOf("*/", index).takeIf { it >= 0 }?.plus(2) ?: text.length
      }
      ch == '=' -> return true
      ch == ':' -> {
        val rest = text.substring(index + 1).trimStart()
        return !(rest.startsWith("Unit") && (rest.length == 4 || !rest[4].isLetterOrDigit()))
      }
      else -> return false
    }
  }
  return false
}

/** The last path segment of [path], for a message. Both separators, so a test fixture reads the same. */
private fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

/**
 * Suffix of the full-reload baseline manifest: a copy of `op-stream-manifest.json` taken when a full reload advanced
 * the device's baseline.
 *
 * The device admits a delta only if it carries every declaration that differs from what the app was last fully reloaded
 * with. The declarations in files changed since the last compile agree with that only on the first save after a full
 * reload: once an instant or delta save lands, the compile advances and the device's baseline does not, so every later
 * delta would name a subset of what it must carry and be refused. So the derivation compares against the manifest as it
 * stood at the last full reload. Over a long session that names more files than the current save touched, which is the
 * point: those are the declarations the device is still waiting for. Over-naming costs a larger delta; under-naming
 * costs the whole tier.
 */
internal const val FULL_BASELINE_MANIFEST_SUFFIX: String = ".fullbaseline"

/**
 * Suffix of the delta witness: a copy of `op-stream-manifest.json` taken before this invocation's Kotlin compile can
 * rewrite it.
 *
 * [deriveIosDeltaDecls] finds the changed declarations by comparing every source on disk against the fingerprints the
 * last compile recorded in `op-stream-manifest.json`. That manifest is an output of `compileKotlin<Target>` while the
 * derivation is an input to the same task's compiler arguments, so reading the live file races the compile: if the
 * compile wins, the fingerprints already describe the edit and nothing appears to have changed. Only the task that
 * takes the witness writes this file, and Gradle orders it before the compile, so the race is removed.
 */
internal const val DELTA_WITNESS_SUFFIX: String = ".deltawitness"

/**
 * Copies `op-stream-manifest.json` to its [DELTA_WITNESS_SUFFIX] sibling before the compile runs.
 *
 * Every property is `@Internal` and the task never goes up to date. Declaring the manifest as an input would be a
 * dependency cycle (it is the compile's own output), and declaring the witness as a tracked output would let Gradle
 * skip the copy on the run whose whole purpose is to take a fresh one. The cost of always running is one small file
 * copy.
 *
 * A missing manifest is not a failure: a module's first build has none, and the derivation says so. The stale witness
 * is deleted in that case, because a witness describing an earlier build would name declarations from a state the
 * device never had.
 */
@DisableCachingByDefault(because = "Snapshots a file the following compile rewrites; it must run every time and has no tracked output")
internal abstract class HotSwanIosDeltaWitnessTask : DefaultTask() {

  @get:Internal abstract val manifestFile: RegularFileProperty

  @get:Internal abstract val witnessFile: RegularFileProperty

  @TaskAction
  fun snapshot() {
    val manifest = manifestFile.asFile.orNull
    val witness = witnessFile.asFile.orNull ?: return
    if (manifest == null || !manifest.isFile) {
      witness.delete()
      return
    }
    runCatching {
      val bytes = manifest.readBytes()
      // What was copied, and when the copied file was last written: the question is one of ordering, and a hash alone
      // cannot say whether the file was already the post-compile state.
      logger.quiet(
        "HotSwan iOS: delta witness copied {} bytes, manifest mtime {}, content {}",
        bytes.size,
        manifest.lastModified(),
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
          .joinToString("") { b -> "%02x".format(b) }.take(12),
      )
      val temp = File(witness.parentFile, witness.name + ".tmp")
      temp.parentFile?.mkdirs()
      temp.writeBytes(bytes)
      witness.delete()
      if (!temp.renameTo(witness)) temp.delete()
    }
  }
}

/**
 * The base a delta is derived against, in order: the installed build after a relaunch ([iosRelaunchDeltaBaseOrNull]);
 * the full-reload baseline unless an Xcode build is newer than it ([iosXcodeBuildNewerThanBase]); the pre-compile
 * witness; the live manifest. Shared by both derivations, which name the install set and the carried set of one delta.
 */
internal fun iosDeltaBaseFile(parameters: IosDeltaDeclsValueSource.Params): File? {
  val manifestFile = parameters.manifestFile.asFile.orNull
  manifestFile?.let { live -> iosRelaunchDeltaBaseOrNull(live)?.let { return it } }
  val fullBaseline = parameters.fullBaselineFile.asFile.orNull?.takeIf { it.isFile }
  if (manifestFile != null && fullBaseline != null) iosXcodeBuildNewerThanBase(manifestFile, fullBaseline)?.let { return it }
  return sequenceOf(fullBaseline, parameters.witnessFile.asFile.orNull, manifestFile)
    .filterNotNull().firstOrNull { it.isFile }
}

/**
 * The last Xcode build's capture when it was taken after [base] was written, or `null` to keep [base].
 *
 * A base is the app process a seed or a full reload found. An Xcode build and install after it runs a new process on
 * that build, which [iosRelaunchDeltaBaseOrNull] cannot see (the install moved the image its origin names, and a seed
 * writes no origin). Derived against the old base, the first save's delta would carry as absent what the new install
 * already has: a second copy, which for a value with identity is a second state. The seed rewrites the base in that
 * save's reload task, after the compile has derived.
 *
 * A build that was not installed (a build alone) makes the delta under-carry instead: the app refuses it by name, or
 * its load names the missing symbol, and the full reload repairs it. That is the safer direction.
 * Kill switch: `-Dhotswan.test.iosXcodeDeltaBase=false`.
 */
internal fun iosXcodeBuildNewerThanBase(liveManifest: File, base: File): File? {
  if (System.getProperty("hotswan.test.iosXcodeDeltaBase") == "false") return null
  val capture = File(liveManifest.parentFile, liveManifest.name + XCODE_BUILD_SUFFIX)
  val taken = File(capture.parentFile, capture.name + PREBUILD_STAMP_SUFFIX)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return null
  val written = base.lastModified().takeIf { it > 0L } ?: return null
  return capture.takeIf { it.isFile && taken > written }
}

/**
 * The installed build's manifest when the app relaunched since the full reload that wrote the delta base, or `null` to
 * keep the base as it is.
 *
 * A relaunch takes the app back to its installed build, and with the launch witness on, the gate re-seeds from that
 * build ([baselineLaunchWitnessed], [iosBaselineSeedSource]). The delta must be derived against the same base, or it
 * carries none of what the relaunch reverted and the app refuses it. The gate's seed runs in the reload task, after
 * this compile, so this asks the same question earlier from files alone: the origin a full reload recorded
 * ([FullBaselineOrigin]), the container marker's mtime now, and the installed image's mtime, then the same seed
 * candidates.
 *
 * `null`, keeping the current base, whenever the answer is not known: the witness off (the gate then trusts the full
 * reload's shard, and the two must agree), no origin (a seed wrote the base, or the full reload could not tell), the
 * same launch, a container or image that is gone (a reinstall), or no candidate that proves the installed build.
 */
internal fun iosRelaunchDeltaBaseOrNull(liveManifest: File): File? {
  if (!iosBaselineLaunchWitnessEnabled()) return null
  val originFile = iosFullBaselineOriginFile(liveManifest).takeIf { it.isFile } ?: return null
  val origin = parseFullBaselineOrigin(runCatching { originFile.readText() }.getOrNull()) ?: return null
  val launchNow = iosContainerLaunchStamp(File(origin.documentsPath))
  if (launchNow <= 0L || launchNow == origin.launchStamp) return null
  val installedAt = File(origin.installedImagePath).takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L } ?: return null
  return iosBaselineSeedSource(liveManifest, installedAt)
}

/**
 * The derivation as Gradle sees it: a `ValueSource`, which is what keeps the configuration cache intact.
 *
 * A value source used only as a task input is obtained at execution time and does not invalidate the configuration
 * cache when its answer changes, while `providers.gradleProperty(...)` read during configuration invalidates it on
 * every different value (and, being project-wide, also drags dependency modules' compiles along). So this derivation is
 * not a property: it reads two files that are already outputs of the compile it feeds, at execution time, per module. A
 * module the developer did not touch derives the empty list from its unchanged sources, which keeps its compile up to
 * date.
 *
 * An [IosDeltaDeclsDerivation.Unavailable] reason is logged at `quiet`, so it reaches the IDE's `-q` invocation. The
 * decision itself is still the delta task's named refusal, which sees the empty list.
 */
internal abstract class IosDeltaDeclsValueSource :
  ValueSource<List<String>, IosDeltaDeclsValueSource.Params> {

  internal interface Params : ValueSourceParameters {
    /** This module's previous `op-stream-manifest.json`; the last-resort base. */
    val manifestFile: RegularFileProperty

    /**
     * The pre-compile copy of [manifestFile] (see [DELTA_WITNESS_SUFFIX]). Preferred over the live manifest, which this
     * build's own compile may already have rewritten.
     */
    val witnessFile: RegularFileProperty

    /**
     * The copy taken when a full reload last advanced the device's baseline (see [FULL_BASELINE_MANIFEST_SUFFIX]).
     * Preferred over both, because it is the base the device admits a delta against.
     */
    val fullBaselineFile: RegularFileProperty

    /** Its `op-stream-adapter-subjects.json` sibling. */
    val subjectsFile: RegularFileProperty

    /** The Gradle path, so a message says which module declined. */
    val projectPath: Property<String>
  }

  override fun obtain(): List<String> {
    // Order matters, and each fallback is a weaker claim:
    //  0. the installed build, when the app relaunched since the full reload that wrote (1);
    //  1. the full-reload baseline, the same base the device admits against;
    //  2. the pre-compile witness, the right base only for the first save after a full reload;
    //  3. the live manifest, which may already describe this very edit (an output of the compile this value feeds);
    //     the last resort, for a module's first build.
    val manifestSource = iosDeltaBaseFile(parameters)
    val manifest = manifestSource?.let { runCatching { it.readText() }.getOrNull() }
    // Names which copy answered, so a refusal can be traced to the evidence it was based on.
    Logging.getLogger(IosDeltaDeclsValueSource::class.java).quiet(
      "HotSwan iOS: delta evidence for {} read from {}",
      parameters.projectPath.get(),
      manifestSource?.name ?: "<nothing>",
    )
    val subjects = parameters.subjectsFile.asFile.orNull?.takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() }
      ?.let { runCatching { MiniJson.parse(it) }.getOrNull() as? List<*> }
      ?.filterIsInstance<String>()
      .orEmpty()
    return when (val derived = deriveIosDeltaDecls(manifest, subjects) { readSourceTextOrNull(it) }) {
      is IosDeltaDeclsDerivation.Derived -> derived.decls
      is IosDeltaDeclsDerivation.Unavailable -> {
        // `quiet`, not `lifecycle`: the IDE runs Gradle with `-q`, which drops everything below QUIET.
        Logging.getLogger(IosDeltaDeclsValueSource::class.java).quiet(
          // Scoped to this module: this value source runs for every module in the build, including ones the user did
          // not touch, so it must not pass a verdict on the save as a whole.
          "HotSwan iOS: no reload delta will be built for {} — {}. Nothing from this module rides a " +
            "delta on this save; another module may still carry one.",
          parameters.projectPath.getOrElse("?"),
          derived.reason,
        )
        emptyList()
      }
    }
  }
}

/**
 * One source file's text, or null when it is gone or unreadable. Top-level so both delta `ValueSource`s read a changed
 * file the same way: the install set and the carry set must never disagree about what the file says.
 */
internal fun readSourceTextOrNull(path: String): String? =
  File(path).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }

/**
 * Whether this compile may emit the delta install entry. A different question from whether this invocation must take a
 * fresh pre-compile witness ([iosDeltaAutoDerivationRequested]).
 *
 * A structural save runs phase 1 (`…Fast`) then phase 2 (the full leg), and both compile the same module from identical
 * sources. If they differed in the `deltaInstallDecls` / `deltaAbsentDecls` compiler-plugin options, Gradle would
 * correctly recompile the module a second time for the same edit. [reuseFastCompile] lets the full leg emit the same
 * options so its compile is up to date.
 *
 * The witness predicate must not widen with it: it also gates registration of `HotSwanIosDeltaWitnessTask`, and
 * widening it would make leg 2 take a fresh witness from leg 1's post-compile manifest, derive an empty set, emit no
 * options, and differ again. Leaving the witness fast-only means `.deltawitness` still holds leg 1's pre-edit copy when
 * leg 2 configures, so leg 2 derives the identical set.
 *
 * A property rather than the task name, because only the IDE knows a fast leg already compiled this module in this
 * save. A bare `./gradlew …hotswanReloadIosSimulatorArm64` has no leg-1 klib to reuse, and widening by task name would
 * make it pay for entry generation and ship a klib carrying a dead install entry. This is IDE-to-Gradle protocol, like
 * `-PhotswanIosBaseName` and `-PhotswanIosUdid`.
 *
 * Returns true when the IDE says the fast leg's compile can be reused or the fast task was requested, and
 * false otherwise. Pure.
 */
internal fun iosDeltaDeclsRequested(
  requestedTaskNames: List<String>,
  fastReloadTaskName: String,
  reuseFastCompile: Boolean,
): Boolean = reuseFastCompile ||
  iosDeltaAutoDerivationRequested(requestedTaskNames, fastReloadTaskName)

/**
 * Whether this Gradle invocation gets an auto-derived delta set: a pure predicate over the requested task names.
 *
 * Only an iOS fast reload. The compile task the derived argument lands on is in every graph, so without this an
 * ordinary app build (`embedAndSignAppleFrameworkForXcode`, `assemble`, a Gradle sync) would generate an install entry
 * into the klib that ships. It is checked against the request rather than the task graph because `freeCompilerArgs` is
 * configured before anyone knows whether the delta task will run. The full leg does not qualify: a delta produced there
 * would come after the relink it exists to replace.
 *
 * Names are matched by suffix, because the IDE requests a fully qualified path
 * (`:app:shared:hotswanReloadIosSimulatorArm64Fast`) while a terminal user may not. A requested name is trimmed and
 * nothing else: a Gradle path may contain a hyphen (`:app:ui-components:…`), so cutting at `-` would match nothing and
 * switch the derivation off for the whole build.
 *
 * Reading `startParameter.taskNames` during configuration costs nothing extra: the requested tasks are already part of
 * the configuration-cache key. Pure.
 */
internal fun iosDeltaAutoDerivationRequested(
  requestedTaskNames: List<String>,
  fastReloadTaskName: String,
): Boolean = requestedTaskNames.any {
  val name = it.trim()
  name == fastReloadTaskName || name.endsWith(":$fastReloadTaskName")
}

/**
 * The absent set as a `ValueSource`: the sibling of [IosDeltaDeclsValueSource], reading the same evidence and answering
 * "what can the running image not supply" rather than "what does the delta install".
 *
 * Shares [IosDeltaDeclsValueSource.Params] so the two can never disagree about which manifest is the device's; a
 * divergence would put the install set and the carry set on different baselines.
 *
 * A `ValueSource` rather than a configuration-time read: obtained at execution, so it does not invalidate the
 * configuration cache on every different value, while still reaching this compile's `@Input` args.
 */
internal abstract class IosDeltaAbsentDeclsValueSource :
  ValueSource<List<String>, IosDeltaDeclsValueSource.Params> {

  override fun obtain(): List<String> {
    // The same base [IosDeltaDeclsValueSource] derives against, or the two halves of one delta would disagree.
    val manifest = iosDeltaBaseFile(parameters)?.let { runCatching { it.readText() }.getOrNull() }
    val absent = deriveIosDeltaAbsentDecls(manifest) { readSourceTextOrNull(it) }
    if (absent.isNotEmpty()) {
      Logging.getLogger(IosDeltaAbsentDeclsValueSource::class.java).quiet(
        "HotSwan iOS: {} declaration(s) in {} are not in the build this simulator runs, so the delta " +
          "will carry them instead of importing them: {}",
        absent.size,
        parameters.projectPath.getOrElse("?"),
        absent.take(NAMED_REJECTION_LIMIT),
      )
    }
    return absent
  }
}

/**
 * [IosDeltaAbsentDeclsValueSource] wired to the same files [iosDeltaAutoDeclsProvider] reads.
 *
 * Not suppressed by a manual `-PhotswanIosDeltaDecls`, unlike the install set: naming the declarations to install says
 * nothing about which of them the device already has, and getting that wrong is a failed `dlopen` rather than a wider
 * carry.
 */
internal fun iosDeltaAbsentDeclsProvider(
  project: Project,
  autoDerivationEnabled: Boolean,
): Provider<List<String>> =
  if (!autoDerivationEnabled) {
    project.provider { emptyList() }
  } else {
    project.providers.of(IosDeltaAbsentDeclsValueSource::class.java) { spec ->
      spec.parameters.manifestFile.set(
        project.layout.buildDirectory.file(
          InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH,
        ),
      )
      spec.parameters.witnessFile.set(
        project.layout.buildDirectory.file(
          InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH + DELTA_WITNESS_SUFFIX,
        ),
      )
      spec.parameters.fullBaselineFile.set(
        project.layout.buildDirectory.file(
          InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH +
            FULL_BASELINE_MANIFEST_SUFFIX,
        ),
      )
      spec.parameters.subjectsFile.set(
        project.layout.buildDirectory.file("generated/hotswan-v2/$ADAPTER_SUBJECTS_FILE_NAME"),
      )
      spec.parameters.projectPath.set(project.path)
    }
  }

/**
 * The derived set as the compile receives it; empty whenever `-PhotswanIosDeltaDecls` is set or [autoDerivationEnabled]
 * is false.
 *
 * The manual value and the derived one reach the compile through different paths, and only one may be used. The manual
 * value is added eagerly through [InterpreterCompilerGradlePlugin.nativeHotReloadCompilerArgs] (including the
 * `-Xcompiler-plugin-order` edge that function only emits when something is on); this one is added lazily next to it.
 * Adding both would put `deltaInstallDecls` on the command line twice.
 *
 * There is deliberately no second provider handing this to the delta task: it reads the compile's own
 * `freeCompilerArgs` back through [IosDeltaEntry.declsFromCompilerArgs], because re-deriving after the compile would
 * see the rewritten manifest and find nothing changed.
 */
internal fun iosDeltaAutoDeclsProvider(
  project: Project,
  manualDecls: Provider<String>,
  autoDerivationEnabled: Boolean,
): Provider<List<String>> = manualDecls
  // A manual value suppresses the derivation rather than merely preceding it: a developer naming one declaration must
  // not silently also get every other declaration in that file.
  .map { emptyList<String>() }
  .orElse(
    if (!autoDerivationEnabled) {
      project.provider { emptyList() }
    } else {
      project.providers.of(IosDeltaDeclsValueSource::class.java) { spec ->
        spec.parameters.manifestFile.set(
          project.layout.buildDirectory.file(
            InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH,
          ),
        )
        spec.parameters.witnessFile.set(
          project.layout.buildDirectory.file(
            InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH + DELTA_WITNESS_SUFFIX,
          ),
        )
        spec.parameters.fullBaselineFile.set(
          project.layout.buildDirectory.file(
            InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH +
              FULL_BASELINE_MANIFEST_SUFFIX,
          ),
        )
        spec.parameters.subjectsFile.set(
          project.layout.buildDirectory.file("generated/hotswan-v2/$ADAPTER_SUBJECTS_FILE_NAME"),
        )
        spec.parameters.projectPath.set(project.path)
      }
    },
  )
