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

import java.io.File
import java.security.MessageDigest

/**
 * The literal key manifest: for each source file, the keys [LiteralWrapTransformer] actually
 * wrapped. The IDE cannot predict which literals are wrapped (memoized lambdas are skipped after
 * the Compose lowering), so without this it would send patches that no wrapper reads.
 *
 * One file per source file, so incremental compiles do not erase other files' keys; files with no
 * keys get an empty manifest ("no wrappers" differs from "unknown"). Each manifest carries
 * [SOURCE_HASH_FIELD]; a consumer whose own hash differs must treat the file as unknown.
 *
 * ```
 * # HotSwan v2 literal key manifest
 * version: 1
 * source: /abs/path/to/HomeScreen.kt
 * sourceHash: 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08
 * count: 2
 * HomeScreen.kt:5626
 * HomeScreen.kt:8073
 * ```
 */
internal object LiteralKeyManifest {

  const val SCHEMA_VERSION: Int = 1

  /** The directory tail, relative to the module's `build/` dir. */
  const val RELATIVE_DIR: String = "generated/hotswan-v2/literal-keys"

  const val FILE_SUFFIX: String = ".keys"

  const val HEADER: String = "# HotSwan v2 literal key manifest"
  const val VERSION_FIELD: String = "version"
  const val SOURCE_FIELD: String = "source"
  const val SOURCE_HASH_FIELD: String = "sourceHash"
  const val COUNT_FIELD: String = "count"

  /**
   * Resolves `<module>/build/[RELATIVE_DIR]` from kotlinc's class [outputDirectory]
   * (`<module>/build/tmp/kotlin-classes/<variant>` on AGP, `<module>/build/classes/kotlin/main` on
   * a plain JVM module) by walking up to the nearest ancestor named `build`. Same rule as
   * [SkipLogWriter.outputFileFor], so the IDE can find both from the module directory alone.
   */
  fun dirFor(outputDirectory: File): File {
    var dir: File? = outputDirectory.absoluteFile
    while (dir != null) {
      if (dir.name == "build") return File(dir, RELATIVE_DIR)
      dir = dir.parentFile
    }
    return File(outputDirectory.absoluteFile, RELATIVE_DIR)
  }

  /**
   * The same directory on any backend: from [outputDirectory] when present, else (Kotlin/Native)
   * from the source path. Null when neither resolves. Do not prefer the source path like
   * `AdapterSubjectsManifestWriter.outputFileFor`: on the JVM it can resolve a different module
   * root and move existing manifests (`LiteralKeyManifestTest`).
   */
  fun dirFor(sourceFilePath: String?, outputDirectory: File?): File? {
    if (outputDirectory != null) return dirFor(outputDirectory)
    if (sourceFilePath.isNullOrBlank()) return null
    val start = File(sourceFilePath).absoluteFile.parentFile

    // Look for `src` first, in a separate pass. A single walk that took whichever of `src` or
    // `build` came first would write into the user's source tree for a package segment named
    // `build` (`.../src/commonMain/kotlin/com/example/build/Foo.kt`). A real source always has a
    // `src` ancestor, so the `build` pass only runs for paths that have none.
    var dir: File? = start
    while (dir != null) {
      if (dir.name == "src") {
        val moduleRoot = dir.parentFile
        if (moduleRoot != null) return File(File(moduleRoot, "build"), RELATIVE_DIR)
      }
      dir = dir.parentFile
    }

    // No `src` ancestor: a generated source under `<module>/build/generated/compose/...`, where a
    // Compose Multiplatform module's resource collectors live. It is already inside the module's
    // build dir, so that directory is the answer.
    dir = start
    while (dir != null) {
      if (dir.name == "build") return File(dir, RELATIVE_DIR)
      dir = dir.parentFile
    }
    return null
  }

  /**
   * The first of [sourceFilePaths] that resolves, or `null` when none does.
   *
   * Do not just take the first path: `LiteralWrapTransformer.wrappedKeysByFile` is in IR visit
   * order, and on a Compose Multiplatform module the first entry can be a generated resource
   * collector under `<module>/build/generated/...` that does not resolve.
   * `AdapterSubjectsManifestWriter` tries every candidate for the same reason.
   */
  fun dirForAny(sourceFilePaths: Iterable<String>, outputDirectory: File?): File? {
    if (outputDirectory != null) return dirFor(outputDirectory)
    return sourceFilePaths.asSequence()
      .filter { it.isNotBlank() }
      .firstNotNullOfOrNull { dirFor(it, null) }
  }

  /**
   * The directory under [keysDir] that one compile owns, or null when [scope] is absent or not a
   * single path segment. It is declared as that compile's output, so a build-cache hit restores
   * what the compile wrote there.
   */
  fun scopedDir(keysDir: File, scope: String?): File? {
    val name = scope?.trim().orEmpty()
    if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name) return null
    return File(keysDir, name)
  }

  /**
   * `<basename>-<12 hex of SHA-256(sourcePath)>.keys`.
   *
   * The basename keeps the directory readable; the path digest keeps two same-named files in one
   * module (`src/demoDebug/.../Foo.kt` vs `src/main/.../Foo.kt`) from overwriting each other and
   * dropping one file's keys, which would turn into false refusals.
   */
  fun fileNameFor(sourcePath: String): String {
    val base = sourcePath.substringAfterLast('/').substringAfterLast('\\')
    return "$base-${sha256Hex(sourcePath.toByteArray(Charsets.UTF_8)).take(12)}$FILE_SUFFIX"
  }

  /**
   * The hash both sides compute over a source file's text, after dropping a leading BOM and
   * normalizing line endings, since the producer reads bytes from disk and the IDE decodes them
   * differently.
   */
  fun sourceHash(text: String): String =
    sha256Hex(normalize(text).toByteArray(Charsets.UTF_8))

  internal fun normalize(text: String): String =
    text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

  /** Renders one file's manifest. [keys] are sorted here so the output is build-stable. */
  fun render(sourcePath: String, sourceHash: String, keys: Collection<String>): String {
    val sorted = keys.toSortedSet()
    val sb = StringBuilder()
    sb.append(HEADER).append('\n')
    sb.append(VERSION_FIELD).append(": ").append(SCHEMA_VERSION).append('\n')
    sb.append(SOURCE_FIELD).append(": ").append(sourcePath).append('\n')
    sb.append(SOURCE_HASH_FIELD).append(": ").append(sourceHash).append('\n')
    sb.append(COUNT_FIELD).append(": ").append(sorted.size).append('\n')
    sorted.forEach { sb.append(it).append('\n') }
    return sb.toString()
  }

  /**
   * Writes one manifest per entry of [keysByFile] into [dir] and returns how many were written.
   * Unreadable sources are skipped and the directory is never cleaned. Manifests with the same
   * source hash are merged (several compilations of one source share `build/`), which can only
   * widen the accepted set.
   */
  fun writeAll(dir: File, keysByFile: Map<String, Set<String>>): Int {
    if (keysByFile.isEmpty()) return 0
    var written = 0
    for ((sourcePath, keys) in keysByFile) {
      val src = File(sourcePath)
      val bytes = try {
        if (!src.isFile) continue
        src.readBytes()
      } catch (_: Exception) {
        continue
      }
      val hash = sourceHash(String(bytes, Charsets.UTF_8))
      val target = File(dir, fileNameFor(sourcePath))
      val merged = keys + previousKeysAtSameHash(target, hash)
      try {
        target.parentFile?.mkdirs()
        target.writeText(render(sourcePath, hash, merged))
        written++
      } catch (_: Exception) {
        // Best effort: a diagnostic artifact must never break a build.
      }
    }
    return written
  }

  /** The keys an existing [manifest] records, but only if it describes the same source text. */
  private fun previousKeysAtSameHash(manifest: File, hash: String): Set<String> = try {
    if (!manifest.isFile) {
      emptySet()
    } else {
      val lines = manifest.readLines()
      val sameSchema = lines.getOrNull(1) == "$VERSION_FIELD: $SCHEMA_VERSION"
      val sameHash = lines.getOrNull(3) == "$SOURCE_HASH_FIELD: $hash"
      if (sameSchema && sameHash) lines.drop(5).filter { it.isNotBlank() }.toSet() else emptySet()
    }
  } catch (_: Exception) {
    emptySet()
  }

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
