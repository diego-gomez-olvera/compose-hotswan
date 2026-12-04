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
 * Writes the exit-registrar manifest. When `ComposableThunkInjector` fills a `@HotSwanExitRegistrarFn`
 * registrar in the compiled module, its fully-qualified name is recorded in
 * `<module>/build/generated/hotswan-v2/exit-registrars.json`. A startup aggregator can use it to call
 * every module's registrar before `setContent`, so each module's `@ComposableThunk` targets are in the
 * shared `HotSwanExitRegistry` before any op-stream references them.
 *
 * Hand-rolled JSON, since kotlinx.serialization is not on the compiler-plugin classpath. The JVM
 * `JVMConfigurationKeys.OUTPUT_DIRECTORY` is null on a Kotlin/Native compile (it emits a klib, not a
 * class dir), so the file is anchored on the registrar's IR source path first and falls back to the
 * class-output dir; either way it lands under `<module>/build/...`.
 *
 * Schema: a JSON array of registrar fully-qualified names in sorted order:
 * ```json
 * [
 *   "com.skydoves.compose.hotswan.reload.HotSwanExitRegistrar.registerAll"
 * ]
 * ```
 */
internal object ExitRegistrarManifestWriter {

  /** The path tail, relative to the module's `build/` dir. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/exit-registrars.json"

  /**
   * Resolves `<module>/build/generated/hotswan-v2/exit-registrars.json`, or null when neither anchor is
   * available (the caller then skips the write).
   *
   *  - [sourceFilePath]: the registrar's IR source path (`.../<module>/src/<sourceSet>/.../X.kt`). The
   *    parent of the nearest `src` ancestor is the module root. Works on every backend.
   *  - [outputDirectory]: kotlinc's class-output dir, walked up to the nearest `build` ancestor (as in
   *    `SkipLogWriter` and `OpStreamManifestWriter`). JVM only.
   */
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
   * The registered-id sidecar, `<module>/build/generated/hotswan-v2/exit-registry-ids.json`: every id the
   * filled registrar emits a `register(...)` call for, bucketed by runtime registry.
   *
   * An op-stream names its callees by id, and a stream that references an id nothing registers is
   * rejected on device, which looks like a successful reload that changes nothing. Diffing these ids
   * against the ids in `op-stream-manifest.json` turns that into a build-time check. [RELATIVE_PATH]'s
   * array is unchanged, so its existing consumers are unaffected.
   *
   * Schema: buckets sorted by name, ids ascending (deterministic bytes):
   * ```json
   * { "exit": [-261232262, 12345], "fn": [...], "lambda": [...] }
   * ```
   */
  const val IDS_FILE_NAME: String = "exit-registry-ids.json"

  /**
   * The path tail relative to the module's `build/` dir. Mirrored by
   * `InterpreterCompilerGradlePlugin.EXIT_REGISTRY_IDS_MANIFEST_RELATIVE_PATH`, which declares it as a
   * compile output so a build-cache hit restores it (an undeclared side-effect file would vanish).
   */
  const val IDS_RELATIVE_PATH: String = "generated/hotswan-v2/$IDS_FILE_NAME"

  /** Render [fqNames] (sorted, de-duplicated) to a JSON array string. */
  fun render(fqNames: Collection<String>): String {
    val sorted = fqNames.toSortedSet()
    if (sorted.isEmpty()) return "[]\n"
    return sorted.joinToString(prefix = "[\n", postfix = "\n]\n", separator = ",\n") { "  ${jsonString(it)}" }
  }

  /** Renders the registered-id buckets ([IDS_RELATIVE_PATH]'s schema): buckets sorted, ids ascending. */
  fun renderIds(idsByRegistry: Map<String, Collection<Int>>): String {
    val buckets = idsByRegistry.filterValues { it.isNotEmpty() }.toSortedMap()
    if (buckets.isEmpty()) return "{}\n"
    return buckets.entries.joinToString(prefix = "{\n", postfix = "\n}\n", separator = ",\n") { (k, v) ->
      "  ${jsonString(k)}: ${v.toSortedSet().joinToString(prefix = "[", postfix = "]", separator = ", ")}"
    }
  }

  /** Write the JSON for [fqNames] to [outputFile], creating parent dirs. Returns the file written. */
  fun write(outputFile: File, fqNames: Collection<String>): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(render(fqNames))
    return outputFile
  }

  /** Write the registered-id buckets to [outputFile], creating parent dirs. Returns the file written. */
  fun writeIds(outputFile: File, idsByRegistry: Map<String, Collection<Int>>): File {
    outputFile.parentFile?.mkdirs()
    outputFile.writeText(renderIds(idsByRegistry))
    return outputFile
  }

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
