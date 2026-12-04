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
 * Serializes the [SkipRecord]s collected by the fail-safe guard into stable, self-describing JSON that
 * tools can parse without knowing HotSwan internals. Hand-rolled because kotlinx.serialization is not on
 * the compiler-plugin classpath and the record shape is small and fixed.
 *
 * Schema (an object rather than a bare array, so consumers always see the count and version):
 * ```json
 * {
 *   "schemaVersion": 1,
 *   "count": <N>,
 *   "skipped": [
 *     {
 *       "fqClassName": "...",
 *       "reasonCode": "<a SkipReasonCode code, e.g. INVALID_IR>",
 *       "detail": "...",
 *       "sourceFile": "..." | null,
 *       "superClass": "..." | null,
 *       "stage": "extension" | "validation",
 *       "exceptionClass": "..." | null
 *     }
 *   ]
 * }
 * ```
 */
internal object SkipLogWriter {

  const val SCHEMA_VERSION: Int = 1

  /** The path tail, relative to the module's `build/` dir. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/skipped-patterns.json"

  /**
   * Resolves `<module>/build/generated/hotswan-v2/skipped-patterns.json` from kotlinc's [outputDirectory]
   * (`JVMConfigurationKeys.OUTPUT_DIRECTORY`, e.g. `<module>/build/tmp/kotlin-classes/<variant>` on AGP or
   * `<module>/build/classes/kotlin/main` on a JVM module) by walking up to the nearest `build` ancestor,
   * independent of the variant layout. Without a `build` ancestor the file goes under [outputDirectory],
   * so the diagnostic always lands somewhere deterministic.
   */
  fun outputFileFor(outputDirectory: File): File {
    var dir: File? = outputDirectory.absoluteFile
    while (dir != null) {
      if (dir.name == "build") return File(dir, RELATIVE_PATH)
      dir = dir.parentFile
    }
    return File(outputDirectory.absoluteFile, RELATIVE_PATH)
  }

  /** Renders [records] to the JSON schema above (deterministic field order). */
  fun render(records: List<SkipRecord>): String {
    val sb = StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
    sb.append("  \"count\": ").append(records.size).append(",\n")
    sb.append("  \"skipped\": [")
    if (records.isEmpty()) {
      sb.append("]\n}")
      return sb.toString()
    }
    sb.append('\n')
    records.forEachIndexed { i, r ->
      sb.append("    {\n")
      sb.append("      \"fqClassName\": ").append(jsonString(r.fqClassName)).append(",\n")
      sb.append("      \"reasonCode\": ").append(jsonString(r.reasonCode.code)).append(",\n")
      sb.append("      \"detail\": ").append(jsonString(r.detail)).append(",\n")
      sb.append("      \"sourceFile\": ").append(jsonStringOrNull(r.sourceFile)).append(",\n")
      sb.append("      \"superClass\": ").append(jsonStringOrNull(r.superClass)).append(",\n")
      sb.append("      \"stage\": ").append(jsonString(r.stage)).append(",\n")
      sb.append("      \"exceptionClass\": ").append(jsonStringOrNull(r.exceptionClass)).append('\n')
      sb.append("    }")
      sb.append(if (i == records.lastIndex) "\n" else ",\n")
    }
    sb.append("  ]\n}")
    return sb.toString()
  }

  /**
   * Writes the JSON for [records] to [outputFile], creating parent dirs, and returns the file. The caller
   * wraps this, since failing to write the diagnostic must never break the build.
   */
  fun write(outputFile: File, records: List<SkipRecord>): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(render(records))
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
        // Other control chars (including \b and \f) become \uXXXX below, which is always valid JSON.
        else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
      }
    }
    out.append('"')
    return out.toString()
  }
}
