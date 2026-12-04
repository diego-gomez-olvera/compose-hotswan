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

import java.io.File

/**
 * Writes `op-stream-producer-exclusions.json`, the reasons each uncovered composable has no op-stream. A sibling file
 * rather than a field in `op-stream-manifest.json`, whose independently shipped readers could fail closed on a new
 * field.
 *
 * ```json
 * {
 *   "schemaVersion": 1, "subjects": 93, "covered": 10, "count": 83,
 *   "reasonHistogram": { "NON_COMPOSABLE_CALL": 41, "ARG_UNSUPPORTED": 19 },
 *   "soleBlockerHistogram": { "NON_COMPOSABLE_CALL": 12, "ARG_UNSUPPORTED": 7 },
 *   "excluded": [
 *     { "key": "com.app.HomeKt.Home()", "fqName": "com.app.HomeKt.Home", "reason": "ARG_UNSUPPORTED", "detail": "...",
 *       "sourceFile": ".../Home.kt", "blockers": [ {"reason": "...", "detail": "...", "line": 42} ] }
 *   ]
 * }
 * ```
 *
 * `reasonHistogram` counts first blockers; `soleBlockerHistogram` counts bodies whose only blocker code is that one, an
 * estimate of what supporting a construct would convert. It can over-count (a statement stops at its first blocker) and
 * under-count (a rolled-back `val` makes later reads report spurious `ARG_UNSUPPORTED`).
 */
internal object ProducerExclusionsWriter {

  /** The path relative to the module's `build/` dir, next to `op-stream-manifest.json`. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/op-stream-producer-exclusions.json"

  /** Bump only on an incompatible schema change; new fields do not need a bump. */
  const val SCHEMA_VERSION: Int = 1

  /** The sidecar path next to the manifest, using [OpStreamManifestWriter.outputFileFor]'s anchors; null when none resolves. */
  fun outputFileFor(sourceFilePath: String?, outputDirectory: File?): File? {
    if (sourceFilePath != null && sourceFilePath.isNotBlank()) {
      var dir: File? = File(sourceFilePath).absoluteFile.parentFile
      while (dir != null) {
        if (dir.name == "src") {
          val moduleRoot = dir.parentFile
          if (moduleRoot != null) return File(File(moduleRoot, "build"), RELATIVE_PATH)
        }
        dir = dir.parentFile
      }
    }
    if (outputDirectory != null) {
      var dir: File? = outputDirectory.absoluteFile
      while (dir != null) {
        if (dir.name == "build") return File(dir, RELATIVE_PATH)
        dir = dir.parentFile
      }
    }
    return null
  }

  /**
   * Whether [sourceFilePath] has a `src` ancestor. Filter on this before picking a module file: a generated file cannot
   * anchor the walk, and an unanchored write would leave a previous build's sidecar on disk.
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

  /** Renders the sidecar with records de-duplicated and sorted, so the output is reproducible. */
  fun renderExclusions(
    records: List<ProducerExclusionRecord>,
    subjectCount: Int,
    coveredCount: Int,
  ): String {
    val sorted = records.distinct().sortedWith(
      compareBy({ it.fqName }, { it.key }, { it.reasonCode.code }),
    )
    val histogram = sorted.groupingBy { it.reasonCode.code }.eachCount()
      .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    // Distinct by code: supporting a construct removes every instance of its code in a body.
    val soleHistogram = sorted
      .mapNotNull { r -> r.blockers.map { it.reasonCode.code }.distinct().singleOrNull() }
      .groupingBy { it }.eachCount()
      .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })

    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
    sb.append("  \"subjects\": ").append(subjectCount).append(",\n")
    sb.append("  \"covered\": ").append(coveredCount).append(",\n")
    sb.append("  \"count\": ").append(sorted.size).append(",\n")
    appendHistogram(sb, "reasonHistogram", histogram)
    appendHistogram(sb, "soleBlockerHistogram", soleHistogram)
    sb.append("  \"excluded\": [")
    if (sorted.isEmpty()) {
      sb.append("]\n}\n")
      return sb.toString()
    }
    sb.append('\n')
    sorted.forEachIndexed { i, r ->
      sb.append("    {\n")
      sb.append("      \"key\": ").append(jsonString(r.key)).append(",\n")
      sb.append("      \"fqName\": ").append(jsonString(r.fqName)).append(",\n")
      sb.append("      \"reason\": ").append(jsonString(r.reasonCode.code)).append(",\n")
      sb.append("      \"detail\": ").append(jsonString(r.detail)).append(",\n")
      sb.append("      \"sourceFile\": ").append(jsonStringOrNull(r.sourceFile)).append(",\n")
      sb.append("      \"blockers\": [")
      if (r.blockers.isEmpty()) {
        sb.append("]\n")
      } else {
        sb.append('\n')
        r.blockers.forEachIndexed { j, b ->
          sb.append("        {\"reason\": ").append(jsonString(b.reasonCode.code))
          sb.append(", \"detail\": ").append(jsonString(b.detail))
          sb.append(", \"line\": ").append(b.sourceLine ?: "null").append("}")
          sb.append(if (j == r.blockers.lastIndex) "\n" else ",\n")
        }
        sb.append("      ]\n")
      }
      sb.append("    }")
      sb.append(if (i == sorted.lastIndex) "\n" else ",\n")
    }
    sb.append("  ]\n}\n")
    return sb.toString()
  }

  /** Writes [renderExclusions]' JSON to [outputFile], creating parent dirs, and returns the file. */
  fun writeExclusions(
    outputFile: File,
    records: List<ProducerExclusionRecord>,
    subjectCount: Int,
    coveredCount: Int,
  ): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(renderExclusions(records, subjectCount, coveredCount))
    return outputFile
  }

  private fun appendHistogram(sb: StringBuilder, name: String, entries: List<Map.Entry<String, Int>>) {
    sb.append("  ").append(jsonString(name)).append(": {")
    if (entries.isEmpty()) {
      sb.append("},\n")
      return
    }
    sb.append('\n')
    entries.forEachIndexed { i, (code, n) ->
      sb.append("    ").append(jsonString(code)).append(": ").append(n)
      sb.append(if (i == entries.lastIndex) "\n" else ",\n")
    }
    sb.append("  },\n")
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
