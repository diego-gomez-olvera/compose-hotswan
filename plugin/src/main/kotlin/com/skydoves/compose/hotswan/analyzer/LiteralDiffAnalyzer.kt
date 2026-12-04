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
package com.skydoves.compose.hotswan.analyzer

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiManager
import java.io.File

/** A line holding a remember/cache/mutableStateOf-style call; a literal edit on it cannot take the fast path. */
private val REMEMBER_LIKE_LINE_PATTERN = Regex(
  """\b(?:remember|rememberSaveable|rememberCoroutineScope|rememberUpdatedState|rememberInfiniteTransition|cache|mutableStateOf|mutableStateListOf|mutableStateMapOf|derivedStateOf|produceState)\s*[({]""",
)

/**
 * Top-level Kotlin property declaration (file-scope `val`/`var`, optionally `const`, optionally with a visibility
 * modifier) starting at column 0; function-local `val`s are indented and do not match.
 *
 * A top-level initializer runs once in `<clinit>` and its result is cached in a static field, so patching the
 * literal map would not reach a reader of that field. `LiteralWrapTransformer` rewrites the reads and refuses a
 * property whose value a field initializer reads, but that decision needs resolved types and whole-module
 * visibility, which the key manifest records and this regex cannot see. So this pattern is the answer only when
 * no manifest is available; see the admission block in `extractLiteralChanges`.
 */
private val TOP_LEVEL_PROPERTY_PATTERN = Regex(
  """^(?:public\s+|private\s+|internal\s+|protected\s+)?(?:const\s+)?(?:val|var)\s+\w+\b""",
)

/**
 * Matches `/res/drawable*` folders (`res/drawable/`, `res/drawable-hdpi/`, `res/drawable-v24/`,
 * `res/drawable-night/`, ...). `analyzeResourceXmlDiff` rejects drawable XML edits from the literal-patch fast
 * path: a drawable needs a `Painter` rebuild on the device, which this channel cannot deliver.
 */
private val DRAWABLE_PATH_PATTERN = Regex("""/res/drawable[^/]*/""")

/**
 * Matches an Android dimen unit suffix (`dp`/`dip`/`sp`/`px`/`pt`/`mm`/`in`) at the end of the string,
 * case-insensitively. Used by `parseDimenXmlValue` to strip the unit before float parsing.
 */
private val DIMEN_UNIT_SUFFIX = Regex("""(?i)(?:dp|dip|sp|px|pt|mm|in)\s*$""")

/**
 * Detects literal-only changes in Kotlin source files.
 *
 * When a file is saved, this compares the old and new source text to determine whether only literal constants
 * changed (strings, numbers, booleans). If so, the IDE skips the Gradle compile and sends literal patches
 * directly to the device. The analysis is text-based for speed: it identifies changed lines and checks that the
 * changes are confined to literal tokens.
 */
object LiteralDiffAnalyzer {

  data class LiteralChange(
    val key: String,          // "{fileName}:{charOffset}"
    val newValue: String,     // serialized value
    val type: String,         // "string", "int", "float", "long", "double", "boolean"
  )

  data class AnalysisResult(
    val isLiteralOnly: Boolean,
    val changes: List<LiteralChange> = emptyList(),
    /**
     * Why the fast path was declined, or `null` when it was not.
     *
     * Logged so "literal patching is off for this module" and "this edit was not literal-only" are
     * distinguishable from outside the process. Short kebab-case codes on purpose, so they can be extracted
     * from `idea.log` into a histogram.
     */
    val declineReason: String? = null,
    /** What [declineReason] refers to, for the log line, when the code alone cannot say it. */
    val declineDetail: String? = null,
  )

  // Every manifest directory known this session: the priming walk's, plus the module of each file analyzed.
  private val manifestDirs: MutableSet<File> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  // Diff baseline: updated after every literal patch; used to detect what changed.
  private val fileDiffBaseline = java.util.concurrent.ConcurrentHashMap<String, String>()
  // Compile baseline: updated only after a Gradle compile; used to compute charOffset keys that must match the
  // bytecode. Literal patches do not recompile, so it stays frozen.
  private val fileCompileBaseline = java.util.concurrent.ConcurrentHashMap<String, String>()

  // Files seeded from a previous session's record: whether the app still holds that session's patches is
  // unknown until one save of the file has been pushed, so that save restates them (see [restated]).
  private val restatePending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  // What [analyze] saw of a save the structural reload may take: the diff baseline before it (what the app was last
  // sent, restored when that reload does not land) and the text it hands the reload (the baselines once it lands,
  // never a fresh disk read, which a save during the reload could have moved).
  private val diffBeforeSave = java.util.concurrent.ConcurrentHashMap<String, String>()
  private val textOfSave = java.util.concurrent.ConcurrentHashMap<String, String>()

  // Files a reload delivered compiled bodies of from a text this analyzer cannot vouch for: the offsets their
  // literal keys refer to are unknown until a structural reload of the file lands.
  private val compileUnknown: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /**
   * Analyzes changed files to detect whether only literal values changed.
   *
   * @param changedFiles paths of the modified files
   * @param project IntelliJ project for PSI access
   * @return the result, with the literal changes when the edit is literal-only
   */
  fun analyze(changedFiles: List<String>, project: Project): AnalysisResult {
    val allChanges = mutableListOf<LiteralChange>()

    for (filePath in changedFiles) {
      val oldContent = fileDiffBaseline[filePath]
      val compileContent = fileCompileBaseline[filePath]
      val vFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
        .findFileByPath(filePath) ?: return AnalysisResult(false, declineReason = "file-not-in-vfs")
      val newContent = try {
        String(vFile.contentsToByteArray(), Charsets.UTF_8)
      } catch (_: Exception) {
        return AnalysisResult(false, declineReason = "file-unreadable")
      }

      if (filePath in compileUnknown) {
        diffBeforeSave[filePath] = oldContent ?: newContent
        textOfSave[filePath] = newContent
        fileDiffBaseline[filePath] = newContent
        return AnalysisResult(
          false,
          declineReason = "compile-moved",
          declineDetail = "a reload delivered this file's compiled bodies from a text the literal path cannot vouch for",
        )
      }

      if (oldContent == null) {
        // First time seeing this file: cache both baselines and skip.
        fileDiffBaseline[filePath] = newContent
        fileCompileBaseline[filePath] = newContent
        // Not a rejection of the edit: there is no baseline to diff against yet. Reported distinctly so a
        // histogram cannot read a cold start as a refusal.
        return AnalysisResult(false, declineReason = "baseline-seeded")
      }

      val result = if (filePath.endsWith(".xml") && filePath.contains("/res/")) {
        // Resource keys are not gated by the manifest: a `res:*` edit has no Gradle fallback
        // (`HotSwanService.onResourcesChanged` can only say "rebuild and reinstall"), so a refusal would take
        // away the user's only route.
        analyzeResourceXmlDiff(filePath, oldContent, newContent)
      } else {
        // Keys are computed from the compile baseline so they match the bytecode, and the manifest of which keys
        // name a real wrapper is checked against the same text. `null` means nothing is known, and no key is
        // filtered.
        val knownKeys = knownKeysForBaseline(filePath, oldContent, compileContent)
        LiteralKeyManifestReader.manifestDirFor(filePath)?.let { manifestDirs += LiteralKeyManifestReader.withScopes(it) }
        val sinceLastPush = analyzeFileDiff(filePath, oldContent, newContent, compileContent, knownKeys)
        val analyzed = if (compileContent != null && filePath in restatePending) {
          restated(sinceLastPush, analyzeFileDiff(filePath, compileContent, newContent, compileContent, knownKeys))
        } else {
          sinceLastPush
        }
        ambiguousKeyGuard(filePath, analyzed, manifestDirs)
      }
      diffBeforeSave[filePath] = oldContent
      textOfSave[filePath] = newContent
      if (!result.isLiteralOnly) {
        // The next save diffs against this one, but the compile baseline moves only when the structural reload
        // lands ([structuralReloadLanded]): until then the app runs the last compile, and a failed compile never runs.
        fileDiffBaseline[filePath] = newContent
        // Report the refusing analyzer's own reason; the baseline has been seen here, so this is not a cold start.
        return AnalysisResult(false, declineReason = result.declineReason, declineDetail = result.declineDetail)
      }

      allChanges.addAll(result.changes)
      // Only the diff baseline moves; the compile baseline stays frozen (no recompile).
      fileDiffBaseline[filePath] = newContent
    }

    return if (allChanges.isEmpty()) {
      AnalysisResult(false, declineReason = "no-change") // No changes at all
    } else {
      AnalysisResult(true, allChanges)
    }
  }

  /**
   * Which text the key manifest must be proven against: the compile baseline.
   *
   * The diff baseline advances on every literal patch while the compile baseline stays frozen at the last Gradle
   * compile, and [analyzeFileDiff] computes its keys from `compileContent ?: oldContent`. Hashing any other text
   * would make the manifest describe a different text than the keys were derived from, and the hash check would
   * silently disable it.
   *
   * `internal` so a test can drive exactly this choice; it is otherwise reachable only through [analyze], which
   * needs a live IntelliJ `Project`.
   */
  internal fun knownKeysForBaseline(
    filePath: String,
    oldContent: String,
    compileContent: String?,
  ): Set<String>? = LiteralKeyManifestReader.knownKeysFor(filePath, compileContent ?: oldContent)

  /**
   * [result], or a decline when one of its keys is also a literal key of another source file.
   *
   * A key is `<basename>:<offset>` and the overlay a patch lands in is one map per app process, so a shared key
   * would be patched in both files while the render confirm counted the other file's read as this one's. The
   * structural reload carries such an edit from source instead. A guard rather than a new key format across the
   * compiler, the IDE and three runtimes, because such collisions are rare (two copies of one file).
   */
  internal fun ambiguousKeyGuard(
    filePath: String,
    result: AnalysisResult,
    manifestDirs: Iterable<File>,
  ): AnalysisResult {
    if (!result.isLiteralOnly || result.changes.isEmpty()) return result
    val keys = result.changes.mapTo(HashSet()) { it.key }
    val shared = LiteralKeyManifestReader.otherClaimants(filePath, keys, manifestDirs)
    val (key, others) = shared.entries.firstOrNull() ?: return result
    val more = if (shared.size > 1) " (and ${shared.size - 1} more shared key(s))" else ""
    return AnalysisResult(
      false,
      declineReason = "ambiguous-literal-key",
      declineDetail = "$key is also a literal key in ${others.joinToString()}$more",
    )
  }

  /**
   * The first save of a file seeded from a previous session's record.
   *
   * The app may still hold that session's patches, or none of them if it relaunched, and nothing here can tell
   * which. [sinceLastPush] alone is right in the first case and leaves every earlier literal stale in the second;
   * [sinceCompile] alone is right in the second and misses a literal reverted to its compiled value over a live
   * patch in the first. The union is right in both, because every key either side adds carries the new text's
   * value. [sinceCompile] also decides admission: the device runs the compile, so an edit that is not a literal
   * edit over it is structural whatever the pushed text says.
   */
  internal fun restated(sinceLastPush: AnalysisResult, sinceCompile: AnalysisResult): AnalysisResult {
    if (!sinceCompile.isLiteralOnly && sinceCompile.declineReason !in NO_LITERAL_DIFFERENCE) {
      return if (sinceLastPush.isLiteralOnly) {
        sinceCompile.copy(declineDetail = "literal-only since the last push, but not over the compiled text")
      } else {
        sinceCompile
      }
    }
    if (!sinceLastPush.isLiteralOnly && sinceLastPush.declineReason !in NO_LITERAL_DIFFERENCE) return sinceLastPush
    val union = LinkedHashMap<String, LiteralChange>()
    sinceCompile.changes.forEach { union[it.key] = it }
    sinceLastPush.changes.forEach { union.putIfAbsent(it.key, it) }
    return if (union.isEmpty()) sinceLastPush else AnalysisResult(true, union.values.toList())
  }

  /** Declines that mean "no literal differs", which a restate may still add keys to. Layout-only line moves are not one. */
  private val NO_LITERAL_DIFFERENCE = setOf("no-literal-change", "no-code-change")

  /**
   * A literal patch for [filePaths] was applied. A seeded file's restate is done, and [store] keeps what the next
   * session needs to seed each file whose disk text no longer hashes to its manifest. A file pushed back to its
   * compile text needs no record. Throws on an I/O failure; the baselines here are updated either way.
   */
  internal fun literalPatchApplied(filePaths: Collection<String>, store: LiteralBaselineStore?) {
    for (path in filePaths) {
      restatePending.remove(path)
      if (store == null) continue
      val compile = fileCompileBaseline[path] ?: continue
      val pushed = fileDiffBaseline[path] ?: continue
      if (compile == pushed) store.delete(path) else store.write(path, compile, pushed)
    }
  }

  /**
   * The files whose last push was a literal patch away from their compile: an instant push can carry their
   * declarations too (their text differs from the install), which a Gradle plugin that does not name the files it
   * installed leaves the IDE to assume.
   */
  fun overlaidFiles(): Set<String> = fileDiffBaseline.filterTo(LinkedHashMap()) { (path, pushed) ->
    fileCompileBaseline[path]?.let { it != pushed } == true
  }.keys

  /**
   * The literal keys this IDE's patches still hold in the app for [filePath]: what its last pushed text changed from
   * the compile it keyed them against, or null when that cannot be told. Read before [structuralReloadLanded] moves
   * the baselines. A key on a top-level property line is left out: an instant reload does not carry a property
   * getter, so the patch can be the only carrier of a value the source keeps.
   */
  fun patchedKeysBeforeSave(filePath: String): List<String>? {
    val compile = fileCompileBaseline[filePath] ?: return null
    val pushed = diffBeforeSave[filePath] ?: fileDiffBaseline[filePath] ?: return null
    if (pushed == compile) return emptyList()
    val diff = analyzeFileDiff(filePath, compile, pushed, compile, knownKeysForBaseline(filePath, compile, compile))
    if (!diff.isLiteralOnly) return null
    val lineStarts = ArrayList<Int>().apply {
      add(0)
      compile.forEachIndexed { i, c -> if (c == '\n') add(i + 1) }
    }
    return diff.changes.map { it.key }.filterNot { key ->
      val offset = key.substringAfterLast(':').toIntOrNull() ?: return@filterNot false
      val line = lineStarts.indexOfLast { it <= offset }.takeIf { it >= 0 } ?: return@filterNot false
      val text = compile.substring(lineStarts[line], lineStarts.getOrNull(line + 1)?.minus(1) ?: compile.length)
      TOP_LEVEL_PROPERTY_PATTERN.containsMatchIn(text.trim())
    }
  }

  /**
   * A save of [filePaths] starts: what an earlier save recorded is dropped, so a save [analyze] does not see (the
   * literal gate closed) never lands with another save's text.
   */
  fun beginSave(filePaths: Collection<String>) {
    for (path in filePaths) {
      diffBeforeSave.remove(path)
      textOfSave.remove(path)
    }
  }

  /**
   * The structural reload of [filePaths] landed. Each file's baselines become the text [analyze] handed it; a file
   * it never analyzed (the literal gate closed, say) is read now through [readNow].
   */
  fun structuralReloadLanded(filePaths: Collection<String>, readNow: (String) -> String?) {
    for (path in filePaths) {
      compileUnknown.remove(path)
      diffBeforeSave.remove(path)
      val compiled = textOfSave.remove(path) ?: readNow(path) ?: continue
      fileDiffBaseline[path] = compiled
      fileCompileBaseline[path] = compiled
      restatePending.remove(path)
    }
  }

  /**
   * The structural reload of [filePaths] did not land (a compile error, a failed or cancelled reload): the app still
   * runs its last compile and holds what it was last sent, so the diff baseline goes back to that and the compile
   * baseline stays. Otherwise a literal edit after a failed compile would be keyed against text the app never ran.
   */
  fun structuralReloadFailed(filePaths: Collection<String>) {
    for (path in filePaths) {
      textOfSave.remove(path)
      diffBeforeSave.remove(path)?.let { fileDiffBaseline[path] = it }
    }
  }

  /**
   * A reload delivered compiled bodies of the files in [claims], each with the hash of the text the compile read
   * (null when unknown). A delta carries every changed file's declarations, not only the saved ones, and a literal
   * key is an offset into the compiled text: a file whose last pushed text is that text gets it as its compile
   * baseline; any other file this analyzer has seen sends its literal edits through the structural reload until
   * one lands. [unnamed]: the reload named files it could not, so every file the literal path moved away from its
   * compile is unknown.
   */
  fun compileDelivered(claims: Map<String, String?>, unnamed: Boolean = false) {
    for ((path, hash) in claims) {
      val pushed = fileDiffBaseline[path] ?: continue
      if (hash != null && LiteralKeyManifestReader.sourceHash(pushed) == hash) {
        fileCompileBaseline[path] = pushed
        restatePending.remove(path)
        compileUnknown.remove(path)
      } else {
        compileUnknown += path
      }
    }
    if (unnamed) compileUnknown += overlaidFiles()
  }

  /** Whether [filePath]'s literal edits wait for a structural reload. A seam for tests. */
  internal fun compileUnknownFor(filePath: String): Boolean = filePath in compileUnknown

  /** Whether [filePath]'s next save restates a previous session's patches. A seam for tests. */
  internal fun restatePendingFor(filePath: String): Boolean = filePath in restatePending

  /** The compile baseline held for [filePath], or `null`. A seam for tests. */
  internal fun compileBaselineTextFor(filePath: String): String? = fileCompileBaseline[filePath]

  /**
   * Both baselines at [content], as a landed structural reload leaves them. The reload flow goes through
   * [structuralReloadLanded]; this is the tests' way to put a file there.
   */
  fun updateBaseline(filePath: String, content: String) {
    compileUnknown.remove(filePath)
    fileDiffBaseline[filePath] = content
    fileCompileBaseline[filePath] = content
    restatePending.remove(filePath)
  }

  /**
   * Analyzes a resource XML diff: value-only changes in string/integer/color/dimen resources under
   * `res/values{qualifier}/...xml` (the flat `<resources>` format).
   *
   * Key format: `"res:{type}:{resourceName}"`, matching the compiler-side `ResourceWrapTransformer` key shape. Types
   * pushed downstream:
   *   - `string`: `type="string"`, runtime `Interpreter.resourceString`.
   *   - `integer`: `type="int"`, runtime `Interpreter.resourceInt`.
   *   - `color`: `type="long"` (32-bit ARGB), runtime `Interpreter.resourceColor`; the IR-side wrap round-trips
   *     through `Color(Int)`.
   *   - `dimen`: `type="float"` (raw Float, dp units), runtime `Interpreter.resourceDp`; the IR-side wrap rebuilds
   *     `Dp(Float)`.
   *
   * Drawable XML (`/res/drawable{qualifier}/...xml`) is always declined: vector, shape and layer-list drawables
   * cannot be patched through a value map, and `painterResource(R.drawable.X)` is not wrapped by
   * `ResourceWrapTransformer`, so the edit takes the Gradle reload.
   *
   * `internal` so its decline codes can be pinned by a test; the function is pure and needs no project.
   */
  internal fun analyzeResourceXmlDiff(
    filePath: String,
    oldContent: String,
    newContent: String,
  ): AnalysisResult {
    // Drawable XML changes cannot be patched via the literal channel (they need a new Painter at runtime), so the
    // IDE falls back to the Gradle reload. Matches any folder under `/res/` whose name starts with `drawable`.
    if (DRAWABLE_PATH_PATTERN.containsMatchIn(filePath)) {
      return AnalysisResult(false, declineReason = "drawable-resource")
    }

    val fileName = filePath.substringAfterLast('/')
    val changes = mutableListOf<LiteralChange>()

    // Simple XML resource value extraction via regex
    val resourcePattern = Regex("""<(string|color|dimen|integer)\s+name="([^"]+)"[^>]*>([^<]*)</\1>""")

    val oldResources = resourcePattern.findAll(oldContent).associate { match ->
      val type = match.groupValues[1]
      val name = match.groupValues[2]
      val value = match.groupValues[3]
      "$type:$name" to Pair(value, type)
    }

    val newResources = resourcePattern.findAll(newContent).associate { match ->
      val type = match.groupValues[1]
      val name = match.groupValues[2]
      val value = match.groupValues[3]
      "$type:$name" to Pair(value, type)
    }

    // Check: same set of resource names (no additions/deletions)
    if (oldResources.keys != newResources.keys) {
      return AnalysisResult(false, declineReason = "resource-set-changed") // Structural resource change
    }

    // Find value changes
    for ((resKey, oldPair) in oldResources) {
      val newPair = newResources[resKey] ?: continue
      if (oldPair.first != newPair.first) {
        val (newRaw, type) = newPair
        // Parse the raw XML value into the typed form the runtime expects. A malformed color or dimen, or an
        // unsupported unit, declines the whole patch: one bad value would leave sibling values inconsistent.
        val (literalValue, literalType) = when (type) {
          "string" -> newRaw to "string"
          "integer" -> newRaw to "int"
          "color" -> {
            val argbLong = parseColorXmlValue(newRaw)
              ?: return AnalysisResult(false, declineReason = "color-unparseable")
            argbLong.toString() to "long"
          }
          "dimen" -> {
            val dpFloat = parseDimenXmlValue(newRaw)
              ?: return AnalysisResult(false, declineReason = "dimen-unparseable")
            dpFloat.toString() to "float"
          }
          else -> newRaw to "string"
        }
        changes.add(LiteralChange("res:$resKey", literalValue, literalType))
      }
    }

    return if (changes.isEmpty()) {
      AnalysisResult(false, declineReason = "no-literal-change-xml")
    } else {
      AnalysisResult(true, changes)
    }
  }

  /**
   * Parses an Android color XML value (`#RGB`, `#ARGB`, `#RRGGBB`, `#AARRGGBB`) into a 32-bit ARGB `Long`, like
   * `android.graphics.Color.parseColor` for the leading-hash form (no named colors).
   *
   * - `#RGB` expands to `#FFRRGGBB` (each nibble doubled, alpha 0xFF).
   * - `#ARGB` expands to `#AARRGGBB`.
   * - `#RRGGBB` gets an `FF` alpha prefix.
   * - `#AARRGGBB` is used as-is.
   *
   * Returns `null` for malformed input (no `#` prefix, non-hex digits, unsupported length) or a `@color/foo`
   * reference, which would need resolution against the merged R table.
   */
  private fun parseColorXmlValue(raw: String): Long? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith('#')) return null
    val hex = trimmed.substring(1)
    val expanded = when (hex.length) {
      3 -> "FF" + hex.map { "$it$it" }.joinToString("")       // #RGB
      4 -> hex.map { "$it$it" }.joinToString("")              // #ARGB
      6 -> "FF$hex"                                            // #RRGGBB
      8 -> hex                                                 // #AARRGGBB
      else -> return null
    }
    // parseUnsignedLong handles ARGB values with alpha >= 0x80, which would set the sign bit of a signed parse.
    return runCatching { java.lang.Long.parseUnsignedLong(expanded, 16) }.getOrNull()
  }

  /**
   * Parses an Android dimen XML value (`16dp`, `12sp`, `8px`, `2pt`, `4mm`, `0.5in`, plain `12`) into a `Float` by
   * stripping the recognised unit suffix.
   *
   * Only `dp` is fully supported: `sp` and `px` are forwarded as raw floats and skip the density conversion on the
   * device.
   *
   * Returns `null` for unparseable input.
   */
  private fun parseDimenXmlValue(raw: String): Float? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val withoutUnit = DIMEN_UNIT_SUFFIX.replace(trimmed, "")
    return withoutUnit.toFloatOrNull()
  }

  /**
   * Fills the baselines from what the compiler last built, so the session's first save can take the fast path.
   *
   * The baselines are in memory, so on a cold IDE [analyze] takes its `oldContent == null` branch: it caches the new
   * text and declines, which costs the first save after every IDE start a full reload.
   *
   * The pre-edit text cannot be recovered at edit time, so it has to be there before the edit. Each key manifest
   * records its source path and that source's hash, so seeding reads the file back and checks it still hashes to
   * what the manifest claims. That check is the safety argument: a match proves the last compile was built from
   * exactly these bytes, which is what a compile baseline means while that compile is the one the device runs. (The
   * iOS link pre-warm compiles at session start without delivering, which is why [primeBaselines]'s records are
   * gated on the manifest instead of replacing it.) A file edited while the IDE was closed does not match and is
   * skipped, leaving one full reload.
   *
   * Uses `putIfAbsent`, never overwrite: a baseline already in the map came from this session and is newer than any
   * manifest on disk.
   *
   * @return how many files were seeded; 0 is normal for a project that has never been built.
   */
  fun seedBaselinesFromCompiledSources(projectBasePath: String): Int = primeBaselines(projectBasePath, null).total

  /** What [primeBaselines] seeded, from which source, and the records it could not use. */
  internal data class SeedReport(
    val fromDisk: Int,
    val fromRecords: Int,
    /** Records whose compile text no longer hashes to the manifest: the module was rebuilt since. */
    val staleRecords: Int,
    val unreadableRecords: List<String>,
  ) {
    val total: Int get() = fromDisk + fromRecords
  }

  /**
   * [seedBaselinesFromCompiledSources], plus the files a previous session literal-patched.
   *
   * Such a file no longer hashes to its manifest, because literal patches never recompile, so the disk cannot seed
   * it. [store]'s record can, under the same gate: its compile text must hash to what the manifest claims. A record
   * is consulted first even when the disk matches too, because only the record knows the app may still hold that
   * session's patches; the file is then marked so its first save restates them (see [restated]).
   */
  internal fun primeBaselines(projectBasePath: String, store: LiteralBaselineStore?): SeedReport {
    var fromDisk = 0
    var fromRecords = 0
    var staleRecords = 0
    val unreadableRecords = mutableListOf<String>()
    val base = File(projectBasePath)
    if (!base.isDirectory) return SeedReport(0, 0, 0, emptyList())
    for (dir in LiteralKeyManifestReader.manifestDirsUnder(base)) {
      manifestDirs += LiteralKeyManifestReader.withScopes(dir)
      val manifests = dir.listFiles()?.filter {
        it.isFile && it.name.endsWith(LiteralKeyManifestReader.FILE_SUFFIX)
      } ?: continue
      for (manifest in manifests) {
        val (sourcePath, recordedHash) = LiteralKeyManifestReader.claimOf(manifest) ?: continue
        val file = File(sourcePath)
        if (store != null && file.isFile) {
          val record = when (val read = store.read(sourcePath)) {
            is LiteralBaselineStore.Read.Found -> read.record
            is LiteralBaselineStore.Read.Unreadable -> null.also { unreadableRecords += read.reason }
            LiteralBaselineStore.Read.Absent -> null
          }
          if (record != null) {
            if (LiteralKeyManifestReader.sourceHash(record.compileText) == recordedHash) {
              seed(file, compileText = record.compileText, pushedText = record.pushedText, restate = true)
              fromRecords++
              continue
            }
            staleRecords++
          }
        }
        val text = try {
          if (file.isFile) file.readText() else null
        } catch (_: Exception) {
          null
        } ?: continue
        if (LiteralKeyManifestReader.sourceHash(text) != recordedHash) continue
        seed(file, compileText = text, pushedText = text, restate = false)
        fromDisk++
      }
    }
    return SeedReport(fromDisk, fromRecords, staleRecords, unreadableRecords)
  }

  private fun seed(file: File, compileText: String, pushedText: String, restate: Boolean) {
    // Both spellings: the manifest records the path the compiler saw, and the IDE keys these maps by the path VFS
    // hands it. They differ only where a symlink is involved, and seeding one spelling would then seed nothing.
    for (key in setOf(file.path, file.absolutePath, file.canonicalPathOrNull())) {
      if (key == null) continue
      // A baseline already here came from this session and is newer, so neither text nor mark replaces it.
      if (fileDiffBaseline.putIfAbsent(key, pushedText) != null) continue
      fileCompileBaseline.putIfAbsent(key, compileText)
      if (restate) restatePending += key
    }
  }

  private fun File.canonicalPathOrNull(): String? = try {
    canonicalPath
  } catch (_: Exception) {
    null
  }

  /** The diff baseline held for [filePath], or `null`. A seam for tests; the maps stay private. */
  internal fun baselineTextFor(filePath: String): String? = fileDiffBaseline[filePath]

  fun clearBaseline() {
    compileUnknown.clear()
    diffBeforeSave.clear()
    textOfSave.clear()
    fileDiffBaseline.clear()
    fileCompileBaseline.clear()
    restatePending.clear()
  }

  /**
   * Compares old and new file content line by line, checking that each changed line differs only in literal
   * tokens.
   *
   * `internal` so the characterization tests can drive the pure string-diff classification without an IDE or VFS
   * fixture: a misclassification here routes a non-literal edit through the literal fast path.
   */
  internal fun analyzeFileDiff(
    filePath: String,
    oldContent: String,
    newContent: String,
    compileContent: String? = null,
    /**
     * The complete set of literal keys the compiler stamped in this file, when `LiteralKeyManifestReader` could
     * prove the manifest describes the text [compileContent] holds. `null` means unproven, and every key is
     * accepted. Never pass an empty set to mean "unknown".
     */
    knownKeys: Set<String>? = null,
  ): AnalysisResult {
    val fileName = filePath.substringAfterLast('/')
    val oldLines = oldContent.lines()
    val newLines = newContent.lines()

    // The first decline in the function, so it masks every later reason. The loop below compares `oldLines[i]` to
    // `newLines[i]`, so an unequal line count would compare unrelated lines; that is a property of how the diff is
    // computed, not of the edit. Comparing the code lines (blank and comment-only lines removed) tells the cases
    // apart:
    //   - identical once stripped: only layout moved (`line-count-cosmetic`);
    //   - same count, different text: an index-aligned diff over the stripped lines could have worked
    //     (`line-count-changed-aligned`);
    //   - different count: code lines were added or removed (`line-count-changed`).
    if (oldLines.size != newLines.size) {
      // `codeLines` is the coarse fallback: the lexer answers `null` on a file it cannot scan (an unterminated
      // string mid-keystroke), and an unreadable file is not a file with no changes.
      val oldCode = codeLines(oldLines)
      val newCode = codeLines(newLines)
      val reason = when {
        oldCode == newCode -> "line-count-cosmetic"
        oldCode.size == newCode.size -> "line-count-changed-aligned"
        else -> "line-count-changed"
      }
      return AnalysisResult(false, declineReason = reason)
    }

    // Offsets are computed against the compile-time content, which matches the bytecode keys even after several
    // literal patches (they move the diff baseline but not the bytecode). The scan and the offset table must
    // index the same text.
    val compileSource = compileContent ?: oldContent
    val compileLines = compileSource.lines()

    // Pre-compute compile-time line offsets
    val compileLineOffsets = IntArray(compileLines.size)
    var offset = 0
    for (j in compileLines.indices) {
      compileLineOffsets[j] = offset
      // CRLF-aware: `lines()` strips both terminators, so the terminator is measured, not assumed; a flat `+ 1`
      // would shift every key after the first line on a `\r\n` file.
      offset += compileLines[j].length
      if (offset < compileSource.length) {
        offset += if (compileSource.startsWith("\r\n", offset)) 2 else 1
      }
    }

    // One scan of the compile text, because that is the text every offset below is computed against. `scan`
    // returns null when it cannot read the file coherently (unbalanced braces at EOF, an unterminated string), and
    // the whole file then fails closed: guessing past that risks a silently stale screen
    // (`anUnbalancedFileFailsClosed`). A parsed file's offsets are then judged one by one, and only for offsets
    // proven to be in the compile coordinate space (`anchorable`, below).
    val patchableOffsets = LiteralPatchRules.scan(compileSource)
      ?: return AnalysisResult(false, declineReason = "no-patchable-offsets")

    val changes = mutableListOf<LiteralChange>()

    // An edit the compiler would not notice at an unchanged line count (a comment edit, a trailing comma, a
    // re-indent). The line-count branch above names the case where the count changed (`line-count-cosmetic`);
    // this names the case where it did not. Placed here so it does not preempt `line-count-cosmetic` or
    // `no-literal-change`.
    //
    // It still declines: treating it as "nothing to do" would save the reload, but a misclassification would then
    // drop an edit with no error shown, indistinguishable from success.
    if (oldContent != newContent) {
      val oldCodeOnly = LiteralPatchRules.codeOnlyLinesOrNull(oldContent)
      val newCodeOnly = LiteralPatchRules.codeOnlyLinesOrNull(newContent)
      if (oldCodeOnly != null && newCodeOnly != null && oldCodeOnly == newCodeOnly) {
        return AnalysisResult(false, declineReason = "no-code-change")
      }
    }

    // Written by the callback below, read on the decline path. Single-threaded within one analyze() call.
    var lineDecline: String? = null
    for (i in oldLines.indices) {
      val oldLine = oldLines[i]
      val newLine = newLines[i]

      if (oldLine != newLine) {
        // Use the compile-time line offset for key computation.
        val compileLine = if (i < compileLines.size) compileLines[i] else oldLine
        val compileLineOffset = if (i < compileLineOffsets.size) compileLineOffsets[i] else 0
        // Line changed: extract what kind of change.
        val lineChanges =
          extractLiteralChanges(
            { lineDecline = it },
            fileName, i + 1, oldLine, newLine, compileLineOffset, compileLine, knownKeys,
            patchableOffsets,
          )
            // The generic code is only the fallback for a decline that named nothing, so a `return null` added
            // without a reason is still reported.
            ?: return AnalysisResult(false, declineReason = lineDecline ?: "non-literal-line-change")
        changes.addAll(lineChanges)
      }

    }

    return if (changes.isEmpty()) {
      AnalysisResult(false, declineReason = "no-literal-change")
    } else {
      AnalysisResult(true, changes)
    }
  }

  /**
   * Checks whether the difference between two lines is confined to literal tokens. Returns the literal changes,
   * or null when a non-literal change is detected.
   */
  private fun extractLiteralChanges(
    onDecline: (String) -> Unit,
    fileName: String,
    lineNumber: Int,
    oldLine: String,
    newLine: String,
    lineCharOffset: Int,
    compileLine: String = oldLine,
    knownKeys: Set<String>? = null,
    // The source-scope scan stands in for [knownKeys] when no manifest is present (a first build, a hash
    // mismatch, a producer that never ran). Both answer "does a wrapper exist for this key"; the manifest is the
    // compiler's own record, the scan a coarser re-derivation from source. Without either, a literal inside a
    // `remember {}` or outside a `@Composable` would get a key the device acknowledges but nothing reads.
    patchableOffsets: LiteralPatchRules.PatchableOffsets? = null,
  ): List<LiteralChange>? {
    val changes = mutableListOf<LiteralChange>()

    // A literal on a remember/cache/mutableStateOf-style line lives inside the cached init body, and the fast path
    // cannot invalidate that slot, so the old value would stay on screen. The full reload changes
    // RememberKeyTransformer's dataKey and Compose drops the slot.
    if (REMEMBER_LIKE_LINE_PATTERN.containsMatchIn(oldLine) ||
      REMEMBER_LIKE_LINE_PATTERN.containsMatchIn(newLine)
    ) {
      onDecline("remember-like-line")
      return null
    }

    // A top-level property declaration (`val`/`var` at file scope). Its initializer runs once in `<clinit>`, but
    // `LiteralWrapTransformer` rewrites the reads instead of the declaration (the declaring file's `getstatic`
    // sites, every other file's getter call, and the getter's own body for a separately compiled module), and
    // refuses the property outright when another field initializer reads it. That is per-property and needs
    // resolved types, so this line cannot re-derive it: the refusal stands only when there is no manifest to ask.
    // With one present, the per-key gate below decides, and a property the compiler refused has no key
    // (`TopLevelConstValGetterShapeTest`).
    if (knownKeys == null &&
      (
        TOP_LEVEL_PROPERTY_PATTERN.containsMatchIn(oldLine) ||
          TOP_LEVEL_PROPERTY_PATTERN.containsMatchIn(newLine)
        )
    ) {
      onDecline("top-level-property-no-manifest")
      return null
    }

    // Find the differing segments
    val oldTrimmed = oldLine.trimIndent()
    val newTrimmed = newLine.trimIndent()
    // A changed indent is not structural: the key the compiler stamped comes from the compile text, so `indent` is
    // anchored to the compile line and the same literal edit produces the same key whatever the diff baseline
    // looks like (`LiteralDiffWhitespaceTest`). The `compileIndent` / `gridAligned` / `compilerNeverWrapsLiteral`
    // checks below answer a different question: is this token the one the compiler wrapped?
    val indent = compileLine.length - compileLine.trimIndent().length

    // Try to match literal patterns
    val literalChanges = findLiteralDiffs(oldTrimmed, newTrimmed, onDecline)
    if (literalChanges == null) return null // non-literal diff; the reason came from onDecline

    // Whether a wrapper exists is decided by the compiled token, which is not necessarily the token on `oldLine`:
    // the diff baseline advances on every literal patch while the compile baseline stays frozen. The compile line
    // is tokenised once and aligned to the old line by index (positions drift once a patch changes a literal's
    // width; indices do not, because a literal-only edit never changes a line's token structure).
    val compileTrimmed = compileLine.trimIndent()
    val compileIndent = compileLine.length - compileTrimmed.length
    // Filtered the same way `findLiteralDiffs` filters: `change.oldTokenIndex` indexes the whitespace-free list.
    val compileTokens = tokenize(compileTrimmed).filterNot { it.isWhitespaceRun }
    val oldTokens = tokenize(oldTrimmed).filterNot { it.isWhitespaceRun }
    val gridAligned = compileTokens.size == oldTokens.size

    for (change in literalChanges) {
      // The compiled counterpart of the literal this change names, or null when it cannot be proven which token it
      // is; then nothing below fires. Every guard here fails open: an unprovable case must never become a refusal.
      val compiled = compileTokens.getOrNull(change.oldTokenIndex)?.takeIf {
        gridAligned && it.isLiteral && it.type == oldTokens[change.oldTokenIndex].type
      }

      // Refuse the fast path for a literal the compiler provably never wrapped. `applyLiteralPatch` counts map
      // writes, so the patch would report success over an unchanged screen and skip the Gradle fallback. The full
      // reload is what makes the edit land, and nothing is lost: with no wrapper the fast path could not apply it.
      if (compiled != null && compilerNeverWrapsLiteral(compiled.type, compiled.text)) {
        // Two fixed strings, never an interpolation of the type, so the frozen-set gate can enumerate every code.
        // The split matches the two distinct fixes: `literalBoolean`/`literalChar` are declared in the runtime
        // but emitted by no compiler pass, while an int/long 0 or 1 is a wrap-side skip rule in
        // `LiteralWrapTransformer`.
        onDecline(
          if (compiled.type == "boolean" || compiled.type == "char") {
            "compiler-never-wraps-flag"
          } else {
            "compiler-never-wraps-trivial-int"
          },
        )
        return null
      }

      // Key = fileName:charOffset, the offset the compiler stamped into the wrapper. It is anchored to the compile
      // line's own indent and token position whenever that mapping can be proven; otherwise the plain arithmetic
      // applies.
      //
      // `delta` is the offset of this change inside its token: 0 for a plain literal, the fragment offset for a
      // string template. A plain literal is always anchorable; a template fragment only when the compiled string
      // is identical to the old one, since otherwise an earlier fragment has drifted and `delta` measures the
      // wrong string.
      //
      // When the compile and old lines are identical (the common case) both computations agree; they differ once
      // a previous patch has widened a literal earlier on the line. (`lineCharOffset` is already the compile
      // line's char offset; see the caller.)
      val oldToken = compiled?.let { oldTokens[change.oldTokenIndex] }
      val delta = if (oldToken != null) change.positionInLine - oldToken.startPos else 0
      val anchorable = compiled != null && (delta == 0 || compiled.text == oldToken!!.text)
      val charOffset = if (anchorable) {
        lineCharOffset + compileIndent + compiled!!.startPos + delta
      } else {
        lineCharOffset + indent + change.positionInLine
      }
      val key = "$fileName:$charOffset"
      // Admission: does a wrapper for this key exist in the bytecode about to be patched?
      //
      // `knownKeys` is the compiler's own record. It is non-null only when the manifest provably describes the
      // text this key was computed from (schema, claimed path and source hash all check out), so a key it lists
      // has a wrapper in the artifact and a key it omits has none. It decides when present.
      //
      // `patchableOffsets` re-derives the decision from source when no manifest is available. It is coarse: a
      // scanner cannot resolve types, so it refuses whole shapes the compiler does wrap (a top-level
      // `val Accent = Color(0xFF6650A4)` read from a composable is inlined at the read site and keyed, but the
      // scanner sees `Ident(0xFF...)` at file scope). Applying it on top of a manifest could only add needless
      // full reloads.
      //
      // Both refusals are safe: with no wrapper the fast path could not have applied the key. The opposite error
      // is the costly one: `applyLiteralPatch` counts map writes, so a key with no wrapper still answers
      // `patched:1` and the user sees a successful literal reload over an unchanged screen.
      //
      // The scan is consulted only when `anchorable`, a per-offset judgement: it indexes the compile text, so its
      // verdict means something only for an offset proven to be in that coordinate space. A file the scanner could
      // not read at all already failed closed at the `scan` call in the caller.
      if (knownKeys != null) {
        if (key !in knownKeys) {
          onDecline("key-not-in-manifest")
          return null
        }
      } else if (anchorable && patchableOffsets != null && !patchableOffsets.isPatchable(charOffset)) {
        onDecline("offset-not-patchable")
        return null
      }

      changes.add(LiteralChange(key, change.newValue, change.type))
    }

    return changes
  }

  /**
   * Whether `LiteralWrapTransformer` provably leaves this compiled constant unwrapped.
   *
   * Mirrors the compiler's skip block:
   *
   * ```
   * when (value) {
   *   is Int  -> if (value == 0 || value == 1)   return expression
   *   is Long -> if (value == 0L || value == 1L) return expression
   *   is Boolean -> return expression
   *   is Char    -> return expression
   * }
   * val getter = when (value) { is String -> ...; is Int -> ...; is Long -> ...; is Float -> ...; is Double -> ... } ?: return expression
   * ```
   *
   * so `Interpreter.literalBoolean` / `literalChar` exist in the runtime but no compiler pass emits them, and int
   * or long 0 and 1 are never wrapped. This function is the IDE half of that contract.
   *
   * Only the compiled text may be passed in: whether a wrapper exists in the running bytecode was decided by the
   * constant kotlinc saw, not by the value being typed.
   *
   * Conservative: an unrecognised type answers `false` (fast path allowed), because a wrong `true` is a needless
   * full rebuild. `Byte`/`Short` constants are also never wrapped, but the tokenizer types them `int`, so they stay
   * on the permissive side.
   */
  private fun compilerNeverWrapsLiteral(type: String, compiledText: String): Boolean = when (type) {
    // `is Boolean -> return expression`, unconditionally: a boolean patch lands under a key no wrapper reads.
    "boolean" -> true
    // `is Char -> return expression`. The tokenizer emits no char tokens today; mirroring the rule keeps the two
    // sides in step if it ever does.
    "char" -> true
    "int", "long" -> {
      val value = if (compiledText.startsWith("0x") || compiledText.startsWith("0X")) {
        compiledText.drop(2).toLongOrNull(16)
      } else {
        compiledText.toLongOrNull()
      }
      value == 0L || value == 1L
    }
    else -> false
  }

  /**
   * The lines that carry code: blank and comment-only lines dropped, each trimmed.
   *
   * Textual and coarse on purpose: this runs on every save and only has to separate "a declaration moved" from
   * "whitespace moved", and a PSI parse would cost more than the reload it tries to save. A line inside a block
   * comment counts as code, which over-reports structure, the safe direction for a value that gates a fast path.
   */
  private fun codeLines(lines: List<String>): List<String> =
    lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }

  private data class LiteralDiff(
    val newValue: String,
    val type: String,
    val positionInLine: Int,
    /** Index of the old token this diff came from, used to find its compiled counterpart. */
    val oldTokenIndex: Int,
  )

  /**
   * Diffs string template fragments: splits by `$variable` patterns and compares only the fixed text parts.
   * Returns per-fragment diffs, or null if the structure changed.
   *
   * Example: "Hello $name! Test" has fragments ["Hello ", "! Test"]; changed to "Hello $name! Test2", fragment[1]
   * changed from "! Test" to "! Test2" at the fragment's char offset.
   */
  private fun diffStringTemplateFragments(
    oldStr: String,
    newStr: String,
    stringStartPos: Int,
  ): List<LiteralDiff>? {
    val oldFragments = splitTemplateFragments(oldStr)
    val newFragments = splitTemplateFragments(newStr)

    // Structure must match: same number of fragments, same $variable positions.
    if (oldFragments.size != newFragments.size) return null

    val diffs = mutableListOf<LiteralDiff>()
    var charPos = stringStartPos

    for (i in oldFragments.indices) {
      val oldFrag = oldFragments[i]
      val newFrag = newFragments[i]

      if (oldFrag.isVariable != newFrag.isVariable) return null // Structure changed
      if (oldFrag.isVariable) {
        if (oldFrag.text != newFrag.text) return null // Variable name changed = structural
        charPos += oldFrag.text.length
        continue
      }

      // Fixed text fragment
      if (oldFrag.text != newFrag.text) {
        // `oldTokenIndex` is filled in by the caller, the only place that knows which token of the line this is.
        diffs.add(LiteralDiff(newFrag.text, "string", charPos, oldTokenIndex = -1))
      }
      charPos += oldFrag.text.length
    }

    return diffs
  }

  private data class TemplateFragment(val text: String, val isVariable: Boolean)

  /**
   * Splits a string template into fixed text and `$variable` fragments:
   * "Hello $name! Test" becomes [("Hello ", false), ("$name", true), ("! Test", false)].
   */
  private fun splitTemplateFragments(template: String): List<TemplateFragment> {
    val fragments = mutableListOf<TemplateFragment>()
    var i = 0
    val sb = StringBuilder()

    while (i < template.length) {
      if (template[i] == '$' && i + 1 < template.length) {
        // Flush accumulated fixed text
        if (sb.isNotEmpty()) {
          fragments.add(TemplateFragment(sb.toString(), false))
          sb.clear()
        }

        // Parse $variable or ${expression}
        val start = i
        i++ // skip $
        if (i < template.length && template[i] == '{') {
          // ${expression}
          var depth = 1
          i++ // skip {
          while (i < template.length && depth > 0) {
            if (template[i] == '{') depth++
            if (template[i] == '}') depth--
            i++
          }
        } else {
          // $identifier
          while (i < template.length && (template[i].isLetterOrDigit() || template[i] == '_')) i++
        }
        fragments.add(TemplateFragment(template.substring(start, i), true))
      } else {
        sb.append(template[i])
        i++
      }
    }

    if (sb.isNotEmpty()) {
      fragments.add(TemplateFragment(sb.toString(), false))
    }

    return fragments
  }

  /**
   * Finds literal value differences between two trimmed lines. Returns null if any non-literal difference is found.
   *
   * [onDecline] receives the specific reason for each `return null`, so the decline histogram can tell the
   * mechanisms apart. A callback rather than a result type because the `null` contract is relied on at several call
   * sites.
   */
  private fun findLiteralDiffs(
    oldLine: String,
    newLine: String,
    onDecline: (String) -> Unit = {},
  ): List<LiteralDiff>? {
    val diffs = mutableListOf<LiteralDiff>()

    // Tokenize both lines and compare tokens; if only literal tokens differ, the change is literal-only.
    // Whitespace runs are filtered out: otherwise a trailing or interior space changes the token count and the
    // structural guard below rejects the whole line. The compiler never wraps whitespace.
    val oldTokens = tokenize(oldLine).filterNot { it.isWhitespaceRun }
    val newTokens = tokenize(newLine).filterNot { it.isWhitespaceRun }

    if (oldTokens.size != newTokens.size) {
      onDecline("token-count-differs")
      return null // Different structure
    }

    for (i in oldTokens.indices) {
      val old = oldTokens[i]
      val new = newTokens[i]

      if (old.text == new.text) continue

      // Token changed: check whether both are literals of the same type.
      if (old.isLiteral && new.isLiteral && old.type == new.type) {
        if (old.type == "string" && (old.text.contains('$') || new.text.contains('$'))) {
          // String template: split by $variable patterns and diff only the fixed fragments. The compiler wraps each
          // fragment as a separate IrConst, so each needs its own key.
          val fragmentDiffs = diffStringTemplateFragments(old.text, new.text, old.startPos + 1) // +1 for opening quote
          if (fragmentDiffs != null) {
            // Every fragment belongs to this string token; carry its index so the compiled counterpart can be
            // found even after an earlier patch shifted the line's positions.
            diffs.addAll(fragmentDiffs.map { it.copy(oldTokenIndex = i) })
          } else {
            onDecline("template-structure-changed")
            return null // Template structure changed (different $variable positions)
          }
        } else {
          diffs.add(LiteralDiff(new.text, new.type, old.startPos, i))
        }
      } else {
        // Two literals of different types are a distinct finding from an identifier changing: both getters exist
        // and the type is a wire field, so it is a candidate for widening, while an identifier change never is.
        onDecline(
          if (old.isLiteral && new.isLiteral) "literal-type-changed" else "non-literal-token-changed",
        )
        return null
      }
    }

    return diffs
  }

  private data class Token(val text: String, val isLiteral: Boolean, val type: String = "", val startPos: Int = 0) {
    /**
     * A run of pure whitespace. `findLiteralDiffs` drops these before aligning, because the compiler never wraps
     * whitespace and a trailing or interior space would otherwise look like a structural change.
     */
    val isWhitespaceRun: Boolean get() = !isLiteral && text.isNotEmpty() && text.isBlank()
  }

  /** Simple tokenizer that identifies literal tokens in a Kotlin line. */
  private fun tokenize(line: String): List<Token> {
    val tokens = mutableListOf<Token>()
    var i = 0

    while (i < line.length) {
      when {
        line[i].isWhitespace() -> {
          val start = i
          while (i < line.length && line[i].isWhitespace()) i++
          tokens.add(Token(line.substring(start, i), false, startPos = start))
        }
        line[i] == '"' -> {
          // String literal
          val start = i
          i++ // skip opening "
          while (i < line.length && line[i] != '"') {
            if (line[i] == '\\') i++ // skip escaped char
            i++
          }
          if (i < line.length) i++ // skip closing "
          val text = line.substring(start, i)
          // Extract content without quotes for the value
          val content = text.drop(1).dropLast(1)
          tokens.add(Token(content, true, "string", startPos = start))
        }
        // Hex literal must be checked before digit (0x starts with digit 0).
        line.startsWith("0x", i) || line.startsWith("0X", i) -> {
          val start = i
          i += 2
          while (i < line.length && (line[i].isDigit() || line[i] in "abcdefABCDEF_")) i++
          val hexStr = line.substring(start, i).replace("_", "")
          // Type: hex values above Int.MAX_VALUE are Long (e.g., Color(0xFF...)).
          val hexValue = try { java.lang.Long.decode(hexStr) } catch (_: Exception) { 0L }
          val hexType = if (hexValue > Int.MAX_VALUE || hexValue < Int.MIN_VALUE) "long" else "int"
          tokens.add(Token(hexStr, true, hexType, startPos = start))
        }
        // A digit starts a number literal only if the preceding character is not an identifier character
        // (letter, digit, underscore). Otherwise it belongs to the identifier (`text1`, `Material3`, `api21`),
        // which the `else ->` branch reads whole; splitting `text1` into `text` + `1` would turn a
        // `text1` -> `text2` property change into a bogus `int 1 -> 2` literal patch.
        (line[i].isDigit() || (line[i] == '-' && i + 1 < line.length && line[i + 1].isDigit())) &&
          (i == 0 || !(line[i - 1].isLetterOrDigit() || line[i - 1] == '_')) -> {
          // Number literal. Consume digits and underscores, then a '.' only when it is a decimal point (followed
          // by a digit), not a member access like `320.dp` / `16.sp`, where the literal is just `320`.
          val start = i
          if (line[i] == '-') i++
          while (i < line.length) {
            val c = line[i]
            if (c.isDigit() || c == '_') {
              i++
            } else if (c == '.' && i + 1 < line.length && line[i + 1].isDigit()) {
              i++
            } else {
              break
            }
          }
          val isDecimal = line.substring(start, i).contains('.')
          // A trailing numeric suffix (`f`/`F` float, `L` long; Kotlin has no `d`/`D`) counts only if not
          // immediately followed by another identifier character: `0.7f` has suffix `f`, but in `320.dp` the `d`
          // is followed by `p`, so it starts the next token.
          val suffix = if (
            i < line.length && line[i] in "fFL" &&
            (i + 1 >= line.length || !(line[i + 1].isLetterOrDigit() || line[i + 1] == '_'))
          ) {
            i++
            line[i - 1].toString()
          } else {
            ""
          }
          val type = when {
            suffix.equals("f", ignoreCase = true) -> "float"
            suffix == "L" -> "long"
            isDecimal -> "double"
            else -> "int"
          }
          // Value text without the suffix: the device parses it with `toLongOrNull` / `toIntOrNull`, neither of
          // which accepts a `123L` suffix.
          val text = line.substring(start, i - suffix.length)
          tokens.add(Token(text.replace("_", ""), true, type, startPos = start))
        }
        line.startsWith("true", i) && (i + 4 >= line.length || !line[i + 4].isLetterOrDigit()) -> {
          tokens.add(Token("true", true, "boolean", startPos = i))
          i += 4
        }
        line.startsWith("false", i) && (i + 5 >= line.length || !line[i + 5].isLetterOrDigit()) -> {
          tokens.add(Token("false", true, "boolean", startPos = i))
          i += 5
        }
        else -> {
          // Non-literal token (identifier, operator, etc.)
          val start = i
          if (line[i].isLetterOrDigit() || line[i] == '_') {
            while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_')) i++
          } else {
            i++
          }
          tokens.add(Token(line.substring(start, i), false, startPos = start))
        }
      }
    }

    return tokens
  }
}
