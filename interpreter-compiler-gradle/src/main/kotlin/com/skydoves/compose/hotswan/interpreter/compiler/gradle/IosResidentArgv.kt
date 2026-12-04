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

import org.gradle.api.Task
import java.io.File

/**
 * Records the konanc argv of the module's last real compile, for the resident one-file compile.
 *
 * The resident compile replays the module's own compile over a few files, so it needs exactly the flags, plugins,
 * plugin options and libraries Gradle passed. KGP renders them through the producer the Kotlin IDE import uses,
 * `KotlinCompilerArgumentsProducer.createCompilerArguments`, so this reads them from the task that just ran instead
 * of scraping a `--debug` log. That producer is KGP-internal (`InternalKotlinGradlePluginApi`) and the consumer's KGP
 * line is not the one this plugin compiles against, which is why every failure is a named skip.
 * Written after the compile, never an input to it, and declared one of its outputs: a FROM-CACHE hit runs no action,
 * so without the declaration the record would belong to another compile while the klib beside it is restored.
 *
 * Format: a header, `version`, `count`, then one argument per line with `\` and newline escaped.
 */
internal object IosResidentArgv {

  const val RELATIVE_PATH: String = "generated/hotswan-v2/resident-argv.txt"
  private const val HEADER = "# HotSwan resident argv"
  private const val VERSION = 1

  fun encode(argv: List<String>): String = buildString {
    append(HEADER).append('\n')
    append("version: ").append(VERSION).append('\n')
    append("count: ").append(argv.size).append('\n')
    for (arg in argv) append(arg.replace("\\", "\\\\").replace("\n", "\\n")).append('\n')
  }

  /** The arguments [text] holds, or `null` when it is not a complete record of this version. */
  fun decode(text: String): List<String>? {
    val lines = text.split('\n')
    if (lines.size < 3 || lines[0] != HEADER || lines[1] != "version: $VERSION") return null
    val count = lines[2].removePrefix("count: ").toIntOrNull() ?: return null
    // The record ends in a newline, so a complete one splits into count + 3 lines plus one empty tail.
    if (lines.size != count + 4 || lines.last().isNotEmpty()) return null
    return lines.subList(3, 3 + count).map(::unescape)
  }

  private fun unescape(line: String): String {
    val out = StringBuilder(line.length)
    var i = 0
    while (i < line.length) {
      val c = line[i]
      if (c == '\\' && i + 1 < line.length) {
        out.append(if (line[i + 1] == 'n') '\n' else line[i + 1])
        i += 2
      } else {
        out.append(c)
        i++
      }
    }
    return out.toString()
  }

  /**
   * Record [task]'s argv into [out]. Every failure is a named skip that removes any older record, so a resident
   * compile never replays flags from a build this one has replaced: the save then takes the Gradle compile.
   */
  @OptIn(org.jetbrains.kotlin.gradle.InternalKotlinGradlePluginApi::class)
  fun write(task: Task, out: File, info: (String) -> Unit) {
    val argv = try {
      val producer = task as? org.jetbrains.kotlin.gradle.plugin.KotlinCompilerArgumentsProducer
      if (producer == null) {
        out.delete()
        info("hotswan-ios: ${task.path} does not produce compiler arguments, so no resident argv was recorded")
        return
      }
      val arguments = producer.createCompilerArguments(
        org.jetbrains.kotlin.gradle.plugin.KotlinCompilerArgumentsProducer.CreateCompilerArgumentsContext.default,
      )
      org.jetbrains.kotlin.compilerRunner.ArgumentUtils.convertArgumentsToStringList(arguments)
    } catch (failure: Throwable) {
      // Throwable, not Exception: the consumer's Kotlin Gradle plugin is a different line from the one this plugin
      // compiles against, so the likely failure is a LinkageError.
      out.delete()
      info("hotswan-ios: no resident argv for ${task.path} (${failure.javaClass.simpleName}: ${failure.message})")
      return
    }
    val written = runCatching {
      out.parentFile?.mkdirs()
      val tmp = File(out.parentFile, "${out.name}.tmp")
      tmp.writeText(encode(argv))
      tmp.renameTo(out).also { if (!it) tmp.delete() }
    }
    if (written.getOrDefault(false) != true) {
      out.delete()
      info("hotswan-ios: the resident argv for ${task.path} could not be written to ${out.path} (${written.exceptionOrNull()})")
    }
  }

  fun read(file: File): List<String>? = runCatching { decode(file.readText()) }.getOrNull()
}
