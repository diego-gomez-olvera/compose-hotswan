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

import java.io.File
import java.security.MessageDigest

/**
 * Stamps what the installed build compiled with: every library and compiler plugin its command line names that can
 * change without moving.
 *
 * The recorded argv ([IosResidentArgv]) keeps paths, and two kinds are rewritten in place: a sibling module's klib (a
 * directory under its `build/`, which any compile of that module replaces) and a SNAPSHOT plugin jar in the local
 * Maven repository (republished over itself). A unit compiled against either compiles against code the running app
 * does not contain, and nothing downstream would notice: konanc checks no dependency cache against its klib. A path
 * under `.gradle/caches/modules-2` is named by its content's hash and the Kotlin/Native distribution is versioned by
 * directory, so neither is stamped.
 *
 * A stamp is the entry's size and mtime (every file's, under a directory), not a content hash. A klib rewritten with
 * the same bytes then reads as changed, which refuses resident saves until the next Xcode build retakes the snapshot:
 * the safe direction to be wrong in.
 */
internal object IosResidentInputs {

  const val FILE_NAME: String = "input-stamps.txt"
  private const val HEADER = "# HotSwan resident input stamps"

  /** The argv's `-library` values and `-Xplugin` jars that can change in place, in argv order. */
  fun stampedPaths(argv: List<String>): List<String> {
    val libraries = argv.indices.filter { argv[it] == "-library" && it + 1 < argv.size }.map { argv[it + 1] }
    val plugins = argv.filter { it.startsWith("-Xplugin=") }.flatMap { it.removePrefix("-Xplugin=").split(',') }
    return (libraries + plugins).filter { it.isNotBlank() && !isImmutable(it) }.distinct()
  }

  private fun isImmutable(path: String): Boolean {
    val p = path.replace('\\', '/')
    return "/.gradle/caches/modules-2/" in p || "/.konan/kotlin-native-" in p
  }

  /** The stamp of [file] now, or `null` when it is gone. */
  fun stampOf(file: File): String? {
    if (!file.exists()) return null
    val digest = MessageDigest.getInstance("SHA-256")
    if (file.isFile) {
      digest.update("${file.length()}:${file.lastModified()}".toByteArray())
    } else {
      file.walkTopDown().filter { it.isFile }.map { it.relativeTo(file).path.replace('\\', '/') to it }
        .sortedBy { it.first }
        .forEach { (rel, f) -> digest.update("$rel:${f.length()}:${f.lastModified()}\n".toByteArray()) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }.take(32)
  }

  fun stampsOf(argv: List<String>): Map<String, String> =
    stampedPaths(argv).associateWith { stampOf(File(it)) ?: MISSING }

  fun render(stamps: Map<String, String>): String =
    buildString {
      append(HEADER).append('\n')
      append("count: ").append(stamps.size).append('\n')
      stamps.forEach { (path, stamp) -> append(stamp).append('\t').append(path).append('\n') }
    }

  fun parse(text: String): Map<String, String>? {
    val lines = text.split('\n').filter { it.isNotEmpty() }
    if (lines.firstOrNull() != HEADER) return null
    val count = lines.getOrNull(1)?.removePrefix("count: ")?.toIntOrNull() ?: return null
    val entries = lines.drop(2).map { line ->
      val tab = line.indexOf('\t').takeIf { it > 0 } ?: return null
      line.substring(tab + 1) to line.substring(0, tab)
    }
    return if (entries.size == count) entries.toMap() else null
  }

  /** The first stamped path that is not what it was, or `null` when every one is. */
  fun changed(recorded: Map<String, String>): String? =
    recorded.entries.firstOrNull { (path, stamp) -> (stampOf(File(path)) ?: MISSING) != stamp }?.key

  private const val MISSING = "missing"
}
