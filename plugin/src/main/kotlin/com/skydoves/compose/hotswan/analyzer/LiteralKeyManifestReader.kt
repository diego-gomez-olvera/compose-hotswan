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
 * Reads the build-time literal key manifest that `LiteralWrapTransformer` writes for a source file:
 * `<module>/build/generated/hotswan-v2/literal-keys/<Basename>-<digest>.keys`.
 *
 * It answers one question: for this source text, is this the complete set of literal keys that name a
 * real `Interpreter.literalXxx` wrapper? `null` means nothing can be proven (not "no keys"), and the caller
 * must fall back to its manifest-less behaviour. Without a manifest, a phantom key gives a green "literal
 * hot reload" over an unchanged screen; refusing on a guess instead would push a patchable literal into a
 * full Gradle build. Every unprovable case returns `null`:
 *
 *  - no module `build.gradle(.kts)` above the file, or no manifest directory (module never compiled with
 *    the plugin, `literalPatching = false`, a custom `buildDir`, a cleaned tree);
 *  - no manifest for this path, or two that both claim it;
 *  - a header, `version` or `count` that does not parse;
 *  - [SOURCE_HASH_FIELD] differs from the hash of the baseline the caller keyed against: a stale manifest,
 *    a build-cache-restored `compileKotlin` that never ran kotlinc, or a save that raced the build.
 *
 * A non-null answer means the manifest describes the exact text the caller computed its keys from, the
 * only state in which "this key is absent" means "this key names no wrapper".
 */
internal object LiteralKeyManifestReader {

  /** Mirrors `LiteralKeyManifest.RELATIVE_DIR` in `:interpreter-compiler` (no shared module). */
  const val RELATIVE_DIR: String = "generated/hotswan-v2/literal-keys"
  const val FILE_SUFFIX: String = ".keys"
  const val HEADER: String = "# HotSwan v2 literal key manifest"
  const val SCHEMA_VERSION: Int = 1
  const val SOURCE_FIELD: String = "source"
  const val SOURCE_HASH_FIELD: String = "sourceHash"

  /** The lines ahead of a manifest's keys: [HEADER], `version`, `source`, `sourceHash`, `count`. */
  private const val HEADER_LINES = 5

  /** How far up from a source file we will look for the owning module's build script. */
  private const val MAX_MODULE_WALK_DEPTH = 40
  private const val MAX_MODULE_SCAN_DEPTH = 6
  private val SKIPPED_SCAN_DIRS = setOf("build", "node_modules", "Pods", "DerivedData")

  /**
   * The complete key set the compiler stamped in [sourceFilePath] when it compiled exactly
   * [compileBaseline], or `null` when that cannot be proven.
   *
   * Reads the shared directory and each compile's own scope under it, and keeps only the keys every copy
   * describing this text names. A scope restored by a build-cache hit may describe this text while the
   * shared copy describes another compile's, and two compiles of one text (Android and iOS) need not wrap
   * the same literals. A patch to a key the running app has no wrapper for still answers `patched:1` over
   * an unchanged screen, while leaving a key out only costs a structural reload.
   */
  fun knownKeysFor(sourceFilePath: String, compileBaseline: String): Set<String>? = try {
    val expected = sourceHash(compileBaseline)
    manifestDirFor(sourceFilePath)?.let(::withScopes).orEmpty()
      .mapNotNull { dir -> locate(dir, sourceFilePath)?.let { parse(it, sourceFilePath, expected) } }
      .reduceOrNull { a, b -> a intersect b }
  } catch (_: Exception) {
    null
  }

  /**
   * [dir] and the per-compile scopes under it: `literal-keys/<compile task>/` is a copy of that compile's
   * manifests declared as its output, so a build-cache hit restores it. The shared directory holds whatever
   * the last compile that actually ran wrote.
   *
   * [knownKeysFor] uses a scope only for the exact text it is asked about, where it narrows the shared
   * copy's keys or stands in for a shared copy another compile overwrote. [otherClaimants] can only
   * decline. Baseline seeding keeps to the shared directory: it decides which text the app runs, and a
   * scope left behind while `-PhotswanLiteralKeysScoped=false` could match a file reverted to older text.
   */
  fun withScopes(dir: File): List<File> =
    listOf(dir) + dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }

  /**
   * Every manifest directory under [projectBase], the input to baseline seeding.
   *
   * Walks modules, not files: a `build/` tree holds tens of thousands of entries and this runs at startup.
   * It descends only through source dirs, stops at [maxDepth], and checks one fixed path under each
   * directory. Generated-output and VCS directories are never entered.
   */
  fun manifestDirsUnder(projectBase: File, maxDepth: Int = MAX_MODULE_SCAN_DEPTH): List<File> {
    val found = mutableListOf<File>()
    fun visit(dir: File, depth: Int) {
      if (depth > maxDepth) return
      val manifests = File(File(dir, "build"), RELATIVE_DIR)
      if (manifests.isDirectory) found += manifests
      val children = dir.listFiles() ?: return
      for (child in children) {
        if (!child.isDirectory) continue
        if (child.name.startsWith(".")) continue
        if (child.name in SKIPPED_SCAN_DIRS) continue
        visit(child, depth + 1)
      }
    }
    visit(projectBase, 0)
    return found
  }

  /**
   * The source path and source hash [manifest] claims, or `null` if it is not a well-formed manifest.
   * Reads only the header; the key list can be hundreds of lines and does not affect the answer.
   */
  fun claimOf(manifest: File): Pair<String, String>? = try {
    val head = manifest.useLines { it.take(4).toList() }
    if (head.size < 4 || head[0] != HEADER || head[1] != "version: $SCHEMA_VERSION") {
      null
    } else {
      val source = head[2].removePrefix("$SOURCE_FIELD: ").takeIf { it != head[2] }
      val hash = head[3].removePrefix("$SOURCE_HASH_FIELD: ").takeIf { it != head[3] }
      if (source.isNullOrBlank() || hash.isNullOrBlank()) null else source to hash
    }
  } catch (_: Exception) {
    null
  }

  /**
   * The other source files whose manifest names one of [keys], per key.
   *
   * A key is `<basename>:<offset>` and the patch overlay is one map per app process, so a key two files
   * share is patched in both. Only a file with the same basename can share one, so only manifests whose
   * name starts with that basename are opened. One whose source file is gone or unreadable proves nothing.
   */
  fun otherClaimants(
    sourceFilePath: String,
    keys: Set<String>,
    manifestDirs: Iterable<File>,
  ): Map<String, Set<String>> {
    if (keys.isEmpty()) return emptyMap()
    val base = sourceFilePath.substringAfterLast('/').substringAfterLast('\\')
    val claimants = LinkedHashMap<String, MutableSet<String>>()
    for (dir in manifestDirs) {
      val manifests = dir.listFiles { f ->
        f.isFile && f.name.startsWith("$base-") && f.name.endsWith(FILE_SUFFIX)
      } ?: continue
      val owner = owningModuleOf(dir)
      for (manifest in manifests) {
        if (claimsSamePath(manifest, sourceFilePath)) continue
        val source = claimOf(manifest)?.first ?: continue
        if (!File(source).isFile) continue
        // A manifest names a file of the module whose build wrote it. One naming a file elsewhere was
        // restored by a build-cache hit from another checkout of this project, and that file is in no app
        // this build makes.
        if (!isFileOf(owner, source)) continue
        val named = runCatching { manifest.readLines().drop(HEADER_LINES) }.getOrNull() ?: continue
        for (key in named) if (key in keys) claimants.getOrPut(key) { LinkedHashSet() } += source
      }
    }
    return claimants
  }

  /** The module whose build wrote [manifestDir]: its nearest ancestor with a build script, or null. */
  internal fun owningModuleOf(manifestDir: File): File? {
    var dir: File? = manifestDir.absoluteFile
    var depth = 0
    while (dir != null && depth++ < MAX_MODULE_WALK_DEPTH) {
      if (File(dir, "build.gradle.kts").isFile || File(dir, "build.gradle").isFile) return dir
      dir = dir.parentFile
    }
    return null
  }

  /** Whether [source] lies in [module]; an unknown module keeps every file. */
  internal fun isFileOf(module: File?, source: String): Boolean {
    module ?: return true
    val root = runCatching { module.canonicalPath }.getOrElse { module.absolutePath }
    val path = runCatching { File(source).canonicalPath }.getOrElse { File(source).absolutePath }
    return path.startsWith(root + File.separator)
  }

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
   * The manifest that claims [sourceFilePath], or `null`.
   *
   * The fast path is a direct hit on [fileNameFor] (one `stat`, no directory listing, since this runs on
   * every save). The scan runs only when the producer recorded a differently spelled path, and requires
   * exactly one claimant: picking the wrong one of two would cause a false refusal.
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
   * Parses [manifest] and returns its keys only if it is well-formed, claims [sourceFilePath], and was
   * produced from the text whose hash is [expectedHash].
   */
  private fun parse(manifest: File, sourceFilePath: String, expectedHash: String): Set<String>? {
    val lines = manifest.readLines()
    if (lines.size < 5) return null
    if (lines[0] != HEADER) return null
    if (lines[1] != "version: $SCHEMA_VERSION") return null
    if (!lines[2].startsWith("$SOURCE_FIELD: ")) return null
    if (lines[3] != "$SOURCE_HASH_FIELD: $expectedHash") return null
    val declared = lines[4].removePrefix("count: ").trim().toIntOrNull() ?: return null
    if (!claimsSamePath(manifest, sourceFilePath)) return null
    val keys = lines.drop(5).filter { it.isNotBlank() }
    // A truncated or half-written file must never read as "these are all the keys".
    if (keys.size != declared) return null
    return keys.toSet()
  }

  /**
   * Mirrors `LiteralKeyManifest.fileNameFor`: hashes the path string verbatim, as the producer hashed
   * `IrFile.fileEntry.name`. A differently spelled path for the same file (a Windows `C:\` VFS path, a
   * symlinked root) misses this fast path and is found by [locate]'s scan instead.
   */
  internal fun fileNameFor(sourcePath: String): String {
    val base = sourcePath.substringAfterLast('/').substringAfterLast('\\')
    return "$base-${sha256Hex(sourcePath.toByteArray(Charsets.UTF_8)).take(12)}$FILE_SUFFIX"
  }

  /**
   * Mirrors `LiteralKeyManifest.sourceHash`. The two must agree byte for byte, or every lookup fails open
   * and the feature is silently inert; a test on each side hashes the same fixed text.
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
