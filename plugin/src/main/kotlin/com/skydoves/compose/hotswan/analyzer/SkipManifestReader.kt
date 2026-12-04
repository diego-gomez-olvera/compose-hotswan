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

import java.io.File
import java.security.MessageDigest

/**
 * Reads the build-time refusal manifest that `ClassSplitter`'s fail-safe guard writes for a source file:
 * `<module>/build/generated/hotswan-v2/refused-classes/<Basename>-<digest>.refused`.
 *
 * It answers one question: for this source text, which classes declared in this file did the compiler
 * refuse to make hot-reloadable? `null` means nothing can be proven and the caller must stay silent; an
 * empty list means the compiler looked at the file and refused nothing.
 *
 * Every unprovable case returns `null`:
 *  - no module `build.gradle(.kts)` above the file, or no manifest directory (module never compiled with
 *    the plugin, `dispatchRewriteEnabled = false`, a custom `buildDir`, a cleaned tree);
 *  - no manifest for this path, or two that both claim it;
 *  - a symlinked checkout whose two spellings never meet. `fileNameFor` and [claimsSamePath] use
 *    `absoluteFile`, which does not resolve links. `canonicalPath` is not used: on macOS `/var` paths it
 *    makes the recorded full path stop claiming the file while a suffix-spelled manifest still claims it,
 *    so the two-claimant guard would pick the wrong one;
 *  - a header, `version` or `count` that does not parse, or a truncated file;
 *  - `sourceHash` differs from the hash of the caller's text. This covers a stale manifest, a
 *    build-cache-restored `compile<V>Kotlin` that never ran kotlinc, and a save that raced the build. The
 *    manifest is not a declared Gradle output, so this check is the only guard against describing code the
 *    compiler never saw.
 *
 * The constants mirror `SkipManifest` in `:interpreter-compiler`: the IDE plugin does not depend on the
 * compiler plugin, and a cross-side test pins them.
 */
internal object SkipManifestReader {

  /** Mirrors `SkipManifest.RELATIVE_DIR` in `:interpreter-compiler` (no shared module). */
  const val RELATIVE_DIR: String = "generated/hotswan-v2/refused-classes"
  const val FILE_SUFFIX: String = ".refused"
  const val HEADER: String = "# HotSwan v2 refused class manifest"
  const val SCHEMA_VERSION: Int = 1
  const val SOURCE_FIELD: String = "source"
  const val SOURCE_HASH_FIELD: String = "sourceHash"

  /** How far up from a source file we will look for the owning module's build script. */
  private const val MAX_MODULE_WALK_DEPTH = 40

  /** One refused declaration, as the manifest records it. */
  data class Refusal(
    val fqName: String,
    val reasonCode: String,
    val superClass: String,
    val why: String,
  ) {
    /**
     * The short name followed by [why], e.g. `HomeViewModel` and
     * `it extends androidx.lifecycle.ViewModel, …`.
     *
     * The package is dropped to keep the line short. A trailing segment that is not class-shaped (starts
     * with `<` or a lowercase letter, e.g. the method `a.b.PlayerExtKt.<get-mediaItems>` that
     * `INVALID_SIBLING_NAME` keys) keeps its owner so the user can still find it.
     */
    fun describe(): String = "${shortName()} — $why"

    private fun shortName(): String {
      val last = fqName.substringAfterLast('.')
      val classShaped = last.firstOrNull()?.isUpperCase() ?: false
      if (classShaped) return last
      val owner = fqName.dropLast(last.length + 1).substringAfterLast('.')
      return if (owner.isEmpty()) fqName else "$owner.$last"
    }
  }

  /**
   * The classes the compiler refused in [sourceFilePath] when it compiled exactly
   * [compiledText], or `null` when that cannot be proven. See the class doc.
   */
  fun refusalsFor(sourceFilePath: String, compiledText: String): List<Refusal>? = try {
    val dir = manifestDirFor(sourceFilePath)
    val manifest = dir?.let { locate(it, sourceFilePath) }
    manifest?.let { parse(it, sourceFilePath, sourceHash(compiledText)) }
  } catch (_: Exception) {
    null
  }

  /**
   * The one line shown to the user for [changedFiles], or `null` when nothing is proven.
   *
   * A line is produced only when the compiler, on the exact text now on disk, recorded a refusal in a file
   * the user just changed. A healthy reload edits a `@Composable` file whose manifest lists no refusals,
   * and a file HotSwan never compiled reads as `null`, so neither produces a notice.
   *
   * [only], when set, keeps of the refusals a reload could compare (the ones with a fingerprint beside the manifest) the
   * ones it said its edit changed ([refusedEditsIn]); an edit beside a refused declaration leaves it out. A refusal it
   * could not compare is named as before. [readText] is injected so the decision is a pure function in tests.
   */
  fun refusalNoticeFor(
    changedFiles: List<String>,
    only: Set<String>? = null,
    readText: (String) -> String?,
  ): String? {
    val all = ArrayList<Refusal>()
    val seen = HashSet<String>()
    for (path in changedFiles) {
      val text = try {
        readText(path)
      } catch (_: Exception) {
        null
      } ?: continue
      val refusals = refusalsFor(path, text) ?: continue
      val compared = if (only == null) emptySet() else fingerprintedNamesFor(path)
      // The same file can arrive twice (Android and Desktop legs, or a symlinked root), so dedupe. Key on
      // the whole row, not the name: a KMP `expect/actual` pair puts `demo.Vm` in two source sets.
      refusals.filter { only == null || it.fqName !in compared || it.fqName in only }
        .filter { seen.add("${it.fqName} ${it.reasonCode} ${it.superClass}") }
        .forEach { all.add(it) }
    }
    if (all.isEmpty()) return null
    // "declaration", not "class": `INVALID_SIBLING_NAME` records a property accessor
    // (`a.b.PlayerExtKt.<get-mediaItems>`) and a facade skip records the synthetic `<File>Kt`.
    val subject =
      if (all.size == 1) "1 declaration you just edited is" else "${all.size} declarations you just edited are"
    // The tool window's `JLabel` renderer truncates the end, so the count, consequence and remedy come
    // before the names, and the names are capped. The two marker tokens are what make
    // `HotSwanService.classifyLogColor` render this amber; severity must not depend on the wording, since
    // half of it is the user's own names.
    //
    // "any hot-reloadable code in the same file is unaffected" rather than "everything else reloads":
    // file-facade refusals cover every top-level function in the file, and nested/local classes,
    // interfaces and enums are refused without a record (`SkipReasonCode.reportedToUser`).
    val head = "$subject $NOTICE_MARK_2 — $NOTICE_MARK " +
      (if (all.size == 1) "it" else "them") +
      " at compile time, so this edit needs a rebuild (any hot-reloadable code in the " +
      "same file is unaffected):"
    val shown = all.take(NOTICE_NAME_CAP).joinToString("; ") { it.describe() }
    val more = all.size - NOTICE_NAME_CAP
    return if (more > 0) "$head $shown; and $more more" else "$head $shown"
  }

  /**
   * The declarations a reload's `hotswan: refused-edits=` lines name: the refused ones whose code the edit changed
   * (#41). Empty when every line says 0, and `null` when there is no line (a Gradle plugin that predates
   * the check), a line says `unchecked`, or a line compared fewer modules than the reload built: then
   * [refusalNoticeFor] keeps naming every refusal in the changed files, as before.
   */
  fun refusedEditsIn(output: String): Set<String>? {
    val lines = output.lineSequence().map { it.trim() }.filter { it.startsWith(REFUSED_EDITS_HEAD) }.toList()
    if (lines.isEmpty()) return null
    val names = HashSet<String>()
    for (line in lines) {
      val head = Regex("""^${Regex.escape(REFUSED_EDITS_HEAD)}(\d+) modules=(\d+)/(\d+)""").find(line) ?: return null
      val (count, compared, modules) = head.destructured
      if (compared != modules) return null
      if (count.toInt() == 0) continue
      line.substringAfter('[', "").substringBefore(']', "").split("; ").filter { it.isNotBlank() }.forEach { names += it }
    }
    return names
  }

  /** The names the compiler fingerprinted for [sourceFilePath] (`<manifest>.fp`), the ones a reload can compare. */
  private fun fingerprintedNamesFor(sourceFilePath: String): Set<String> = try {
    val manifest = manifestDirFor(sourceFilePath)?.let { locate(it, sourceFilePath) }
    File(manifest!!.path + FINGERPRINT_SUFFIX).takeIf { it.isFile }?.readLines().orEmpty()
      .mapNotNull { it.substringBefore('\t', "").ifBlank { null } }.toSet()
  } catch (_: Exception) {
    emptySet()
  }

  /** The compiler plugin's `SkipManifest.FINGERPRINT_SUFFIX`. */
  internal const val FINGERPRINT_SUFFIX: String = ".fp"

  /** The Gradle plugin's `HotReloadMarkers.REFUSED_EDITS_HEAD`. */
  internal const val REFUSED_EDITS_HEAD: String = "hotswan: refused-edits="

  /** How many refused classes the notice names before it says "and N more". */
  internal const val NOTICE_NAME_CAP: Int = 3

  /**
   * Identifies a refusal notice to `classifyLogColor`, which otherwise derives severity from message text.
   *
   * The notice quotes the user's class name and supertype FQN, so a package containing `error`
   * (`com.foo.error.BaseVm`) or a class named `Error` would otherwise paint this informational amber line
   * red. Kept free of em dashes, which can be mangled in transit (see `stripMarkerSeparator`).
   */
  internal const val NOTICE_MARK: String = "HotSwan skipped"

  /**
   * Second half of the marker, checked together with [NOTICE_MARK]. `classifyLogColor` sees every Gradle
   * stdout line containing `HotSwan` (`HotReloadService.selectGradleLinesForToolWindow`), so a one-token
   * check could un-redden an unrelated future line. No other message carries either token.
   */
  internal const val NOTICE_MARK_2: String = "NOT hot-reloadable"

  /** `<owning module>/build/[RELATIVE_DIR]`, found by walking up to the nearest build script. */
  internal fun manifestDirFor(sourceFilePath: String): File? {
    var dir: File? = File(sourceFilePath).absoluteFile.parentFile
    var depth = 0
    while (dir != null && depth++ < MAX_MODULE_WALK_DEPTH) {
      val hasScript = File(dir, "build.gradle.kts").isFile || File(dir, "build.gradle").isFile
      if (hasScript) {
        val manifests = File(File(dir, "build"), RELATIVE_DIR)
        return if (manifests.isDirectory) manifests else null
      }
      dir = dir.parentFile
    }
    return null
  }

  /**
   * The manifest that claims [sourceFilePath], or `null`. Tries the direct filename first (one `stat`,
   * no directory listing, since this runs on every reload); scans only when the producer recorded a
   * differently spelled path, and then requires exactly one claimant.
   */
  private fun locate(dir: File, sourceFilePath: String): File? {
    val direct = File(dir, fileNameFor(sourceFilePath))
    if (direct.isFile) return direct
    val base = sourceFilePath.substringAfterLast('/').substringAfterLast('\\')
    val candidates = dir.listFiles()
      ?.filter { it.isFile && it.name.startsWith("$base-") && it.name.endsWith(FILE_SUFFIX) }
      ?.filter { claimsSamePath(it, sourceFilePath) }
      ?: return null
    return candidates.singleOrNull()
  }

  private fun claimsSamePath(manifest: File, sourceFilePath: String): Boolean {
    val recorded = manifest.useLines { lines ->
      lines.take(8).firstOrNull { it.startsWith("$SOURCE_FIELD: ") }
    }?.removePrefix("$SOURCE_FIELD: ") ?: return false
    val a = recorded.replace('\\', '/')
    val b = File(sourceFilePath).absolutePath.replace('\\', '/')
    return a == b || b.endsWith("/$a") || a.endsWith("/$b")
  }

  /**
   * Parse [manifest] and return its refusals only if it is well-formed, claims
   * [sourceFilePath], and was produced from the text whose hash is [expectedHash].
   */
  private fun parse(manifest: File, sourceFilePath: String, expectedHash: String): List<Refusal>? {
    // `count:` alone does not catch a half-written file: `writeText` truncates then writes, so a
    // concurrent reader can see a prefix whose last row is cut mid-column yet still has four columns.
    // The producer LF-terminates every row, so `lines().dropLast(1)` drops only an empty element from a
    // well-formed file, while in a truncated file it drops the unterminated row and the count check fails.
    val lines = manifest.readText().lines().dropLast(1)
    if (lines.size < 5) return null
    if (lines[0] != HEADER) return null
    if (lines[1] != "version: $SCHEMA_VERSION") return null
    if (!lines[2].startsWith("$SOURCE_FIELD: ")) return null
    if (lines[3] != "$SOURCE_HASH_FIELD: $expectedHash") return null
    val declared = lines[4].removePrefix("count: ").trim().toIntOrNull() ?: return null
    if (!claimsSamePath(manifest, sourceFilePath)) return null
    val rows = lines.drop(5).filter { it.isNotBlank() }
    // A truncated or half-written file must never read as "these are all the refusals".
    if (rows.size != declared) return null
    val parsed = rows.map { row ->
      val cols = row.split('\t')
      // A row that does not fit the schema rejects the whole manifest rather than being guessed at.
      if (cols.size != COLUMN_COUNT) return null
      Refusal(fqName = cols[0], reasonCode = cols[1], superClass = cols[2], why = cols[3])
    }
    return parsed
  }

  /** `fqName`, `reasonCode`, `superClass`, `why`; mirrors `SkipManifest.Refusal.render`. */
  private const val COLUMN_COUNT: Int = 4

  /**
   * Mirrors `SkipManifest.fileNameFor`: hashes the path string verbatim, as the producer hashed
   * `IrFile.fileEntry.name`.
   */
  internal fun fileNameFor(sourcePath: String): String {
    val base = sourcePath.substringAfterLast('/').substringAfterLast('\\')
    return "$base-${sha256Hex(sourcePath.toByteArray(Charsets.UTF_8)).take(12)}$FILE_SUFFIX"
  }

  /**
   * Mirrors `SkipManifest.sourceHash`. The two must agree byte for byte, or every lookup fails open and
   * the feature is silently inert.
   */
  internal fun sourceHash(text: String): String =
    sha256Hex(normalize(text).toByteArray(Charsets.UTF_8))

  internal fun normalize(text: String): String =
    text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

  private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
      val v = b.toInt() and 0xFF
      out.append("0123456789abcdef"[v ushr 4])
      out.append("0123456789abcdef"[v and 0x0F])
    }
    return out.toString()
  }
}
