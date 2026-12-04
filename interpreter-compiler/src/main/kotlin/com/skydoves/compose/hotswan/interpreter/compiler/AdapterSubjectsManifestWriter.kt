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

/**
 * Writes `build/generated/hotswan-v2/op-stream-adapter-subjects.json`: the subject keys of the
 * composables [ReloadableAdapterInjector] turned into `HotSwanBlocks.blockFor` sites, as a sorted
 * JSON array of keys byte-identical to the producer's `reloadableDecls[].key`. The iOS fast-path
 * gate (`HotReloadIosTask.fastReloadGate`) only uses the socket path for composables the producer
 * covers and this file lists; a covered composable without a site would otherwise receive a push
 * that renders nothing.
 *
 * Hand-rolled JSON (no kotlinx.serialization on the plugin classpath). Anchored on a source path
 * (the module root is the parent of `src`), falling back to the class-output dir, which is null on
 * Kotlin/Native.
 *
 * The exclusion sidecar `op-stream-adapter-exclusions.json` ([writeExclusions]) records why each
 * declined candidate was declined. It is a separate file because both readers of the subjects file
 * (`HotReloadIosTask.parseAdapterSubjects`, `IosPhase1PreGate.parseAdapterSubjectKeys`) expect a
 * bare array of keys:
 * ```json
 * {
 *   "schemaVersion": 2,
 *   "adapterRuntimeAvailable": true,
 *   "mode": "blanket",
 *   "candidates": 89,
 *   "adapted": 40,
 *   "count": 49,
 *   "reasonHistogram": { "BODY_HAS_ADAPTER_RUNTIME": 30, "NON_UNIT_RETURN": 12 },
 *   "excluded": [
 *     {
 *       "key": "com.app.HomeKt.Home()" | null,
 *       "fqName": "com.app.HomeKt.Home",
 *       "reason": "COMPOSABLE_DEFAULT_GROUP",
 *       "detail": "...",
 *       "sourceFile": ".../Home.kt" | null,
 *       "callers": ["..."]
 *     }
 *   ]
 * }
 * ```
 */
internal object AdapterSubjectsManifestWriter {

  /** Path tail relative to the module's `build/` dir, beside `op-stream-manifest.json`. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-adapter-subjects.json"

  /** The exclusion sidecar's path tail, a sibling of [RELATIVE_PATH] (see the class KDoc). */
  const val EXCLUSIONS_RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-adapter-exclusions.json"

  /**
   * The file-local promotion sidecar's path tail, another sibling of [RELATIVE_PATH]. The host
   * diffs the promotion set against a baseline: a change means a delta could not link against the
   * device's image.
   */
  const val PROMOTION_RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-promotion-set.json"

  /** Bump only on an incompatible change to the exclusion schema; added fields need no bump. */
  const val EXCLUSIONS_SCHEMA_VERSION: Int = 2

  /**
   * Resolves the subjects file under the module's `build/`, or null (the write is then skipped):
   * from [sourceFilePath]'s `src` ancestor, else from [outputDirectory] (JVM only).
   */
  fun outputFileFor(sourceFilePath: String?, outputDirectory: File?): File? =
    resolveUnderModuleBuildDir(sourceFilePath, outputDirectory, RELATIVE_PATH)

  /**
   * Resolves the exclusion sidecar with the same dual anchor as [outputFileFor], so both files land
   * in the same directory on every backend.
   */
  fun exclusionsOutputFileFor(sourceFilePath: String?, outputDirectory: File?): File? =
    resolveUnderModuleBuildDir(sourceFilePath, outputDirectory, EXCLUSIONS_RELATIVE_PATH)

  /** [PROMOTION_RELATIVE_PATH]'s resolved file, by the same anchoring rule as the other two. */
  fun promotionOutputFileFor(sourceFilePath: String?, outputDirectory: File?): File? =
    resolveUnderModuleBuildDir(sourceFilePath, outputDirectory, PROMOTION_RELATIVE_PATH)

  /**
   * Renders the promotion sidecar. [promoted] is null when a collision refused the promotion, which
   * is recorded rather than reported as an empty set. [bySource] lists the names by declaring file,
   * so a resident save can replace one file's promotions.
   */
  fun renderPromotion(promoted: List<String>?, collision: String?, bySource: Map<String, List<String>>? = null): String {
    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": 1,\n")
    sb.append("  \"refused\": ").append(promoted == null).append(",\n")
    sb.append("  \"collision\": ").append(jsonStringOrNull(collision)).append(",\n")
    sb.append("  \"count\": ").append(promoted?.size ?: 0).append(",\n")
    sb.append("  \"promoted\": [")
    val names = promoted.orEmpty().sorted()
    if (names.isEmpty()) {
      sb.append("]")
    } else {
      sb.append('\n')
      names.forEachIndexed { i, n ->
        sb.append("    ").append(jsonString(n)).append(if (i == names.lastIndex) "\n" else ",\n")
      }
      sb.append("  ]")
    }
    if (bySource != null) {
      sb.append(",\n  \"bySource\": {")
      val files = bySource.entries.sortedBy { it.key }
      if (files.isNotEmpty()) {
        sb.append('\n')
        files.forEachIndexed { i, (path, fileNames) ->
          sb.append("    ").append(jsonString(path)).append(": ")
          sb.append(fileNames.sorted().joinToString(prefix = "[", postfix = "]", separator = ", ") { jsonString(it) })
          sb.append(if (i == files.lastIndex) "\n" else ",\n")
        }
        sb.append("  ")
      }
      sb.append("}")
    }
    sb.append("\n}\n")
    return sb.toString()
  }

  /** Writes [renderPromotion]'s JSON to [outputFile], creating parent dirs. */
  fun writePromotion(
    outputFile: File,
    promoted: List<String>?,
    collision: String?,
    bySource: Map<String, List<String>>? = null,
  ): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(renderPromotion(promoted, collision, bySource))
    return outputFile
  }

  /**
   * `true` iff [sourceFilePath] has a `src` ancestor and so can anchor
   * [resolveUnderModuleBuildDir]. KMP modules often list generated files (no `src` ancestor) first,
   * and on Kotlin/Native there is no fallback, so callers should pick an anchorable path (or try
   * every candidate) and delete the file when none resolves: readers handle a missing sidecar, not
   * a stale one.
   */
  fun canAnchorModuleBuildDir(sourceFilePath: String?): Boolean {
    if (sourceFilePath == null || sourceFilePath.isBlank()) return false
    var dir: File? = File(sourceFilePath).absoluteFile.parentFile
    while (dir != null) {
      if (dir.name == "src") return dir.parentFile != null
      dir = dir.parentFile
    }
    return false
  }

  /** The shared dual-anchor walk (see [outputFileFor]) for an arbitrary [relativePath] tail. */
  private fun resolveUnderModuleBuildDir(
    sourceFilePath: String?,
    outputDirectory: File?,
    relativePath: String,
  ): File? {
    if (sourceFilePath != null && sourceFilePath.isNotBlank()) {
      var dir: File? = File(sourceFilePath).absoluteFile.parentFile
      while (dir != null) {
        if (dir.name == "src") {
          val moduleRoot = dir.parentFile
          if (moduleRoot != null) return File(File(moduleRoot, "build"), relativePath)
        }
        dir = dir.parentFile
      }
    }
    if (outputDirectory != null) {
      var dir: File? = outputDirectory.absoluteFile
      while (dir != null) {
        if (dir.name == "build") return File(dir, relativePath)
        dir = dir.parentFile
      }
    }
    return null
  }

  /** Renders [subjectKeys] (sorted, de-duplicated) as a JSON array. */
  fun render(subjectKeys: Collection<String>): String {
    val sorted = subjectKeys.toSortedSet()
    if (sorted.isEmpty()) return "[]\n"
    return sorted.joinToString(prefix = "[\n", postfix = "\n]\n", separator = ",\n") { "  ${jsonString(it)}" }
  }

  /** Writes the JSON for [subjectKeys] to [outputFile], creating parent dirs. Returns the file. */
  fun write(outputFile: File, subjectKeys: Collection<String>): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(render(subjectKeys))
    return outputFile
  }

  /**
   * Renders the exclusion sidecar (schema in the class KDoc), de-duplicated and sorted for
   * reproducible output.
   *
   * @param records one entry per declined adapter candidate.
   * @param candidateCount how many declarations the pass considered.
   * @param adaptedCount how many became `blockFor` subjects.
   * @param blanket the targeting mode; marker mode only targets `@Reloadable` composables.
   * @param runtimeAvailable false when the adapter runtime symbols are missing, so nothing was
   * adapted.
   */
  fun renderExclusions(
    records: List<AdapterExclusionRecord>,
    candidateCount: Int,
    adaptedCount: Int,
    blanket: Boolean,
    runtimeAvailable: Boolean,
  ): String {
    val sorted = records.distinct().sortedWith(
      compareBy({ it.fqName }, { it.key ?: "" }, { it.reasonCode.code }),
    )
    val histogram = sorted.groupingBy { it.reasonCode.code }.eachCount()
      .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": ").append(EXCLUSIONS_SCHEMA_VERSION).append(",\n")
    sb.append("  \"adapterRuntimeAvailable\": ").append(runtimeAvailable).append(",\n")
    sb.append("  \"mode\": ").append(jsonString(if (blanket) "blanket" else "marker")).append(",\n")
    sb.append("  \"candidates\": ").append(candidateCount).append(",\n")
    sb.append("  \"adapted\": ").append(adaptedCount).append(",\n")
    sb.append("  \"count\": ").append(sorted.size).append(",\n")
    sb.append("  \"reasonHistogram\": {")
    if (histogram.isEmpty()) {
      sb.append("},\n")
    } else {
      sb.append('\n')
      histogram.forEachIndexed { i, (code, n) ->
        sb.append("    ").append(jsonString(code)).append(": ").append(n)
        sb.append(if (i == histogram.lastIndex) "\n" else ",\n")
      }
      sb.append("  },\n")
    }
    sb.append("  \"excluded\": [")
    if (sorted.isEmpty()) {
      sb.append("]\n}\n")
      return sb.toString()
    }
    sb.append('\n')
    sorted.forEachIndexed { i, r ->
      sb.append("    {\n")
      sb.append("      \"key\": ").append(jsonStringOrNull(r.key)).append(",\n")
      sb.append("      \"fqName\": ").append(jsonString(r.fqName)).append(",\n")
      sb.append("      \"reason\": ").append(jsonString(r.reasonCode.code)).append(",\n")
      sb.append("      \"detail\": ").append(jsonString(r.detail)).append(",\n")
      sb.append("      \"sourceFile\": ").append(jsonStringOrNull(r.sourceFile)).append(",\n")
      // Sorted at the source ([AdapterExclusionRecord.callers]) so the file stays reproducible.
      sb.append("      \"callers\": [")
      r.callers.forEachIndexed { j, c ->
        sb.append(if (j == 0) "" else ", ").append(jsonString(c))
      }
      sb.append("]\n")
      sb.append("    }")
      sb.append(if (i == sorted.lastIndex) "\n" else ",\n")
    }
    sb.append("  ]\n}\n")
    return sb.toString()
  }

  /** Writes [renderExclusions]' JSON to [outputFile], creating parent dirs. Returns the file. */
  fun writeExclusions(
    outputFile: File,
    records: List<AdapterExclusionRecord>,
    candidateCount: Int,
    adaptedCount: Int,
    blanket: Boolean,
    runtimeAvailable: Boolean,
  ): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(
      renderExclusions(records, candidateCount, adaptedCount, blanket, runtimeAvailable),
    )
    return outputFile
  }

  private fun jsonStringOrNull(s: String?): String = if (s == null) "null" else jsonString(s)

  private fun jsonString(s: String): String {
    val out = StringBuilder(s.length + 2)
    out.append('"')
    for (c in s) {
      when (c) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
      }
    }
    out.append('"')
    return out.toString()
  }
}
