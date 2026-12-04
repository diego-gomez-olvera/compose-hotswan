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
 * The literal pass's frozen set as a sidecar: every top-level property a field initializer reads, with
 * the file declaring it and the files whose initializers read it.
 *
 * A read inside a field initializer is evaluated once and frozen in the field, so the pass leaves such a
 * property unwrapped everywhere ([LiteralWrapTransformer]'s `frozenByInitializer`); otherwise a literal
 * patch would move every other read of it but not the derived value. That decision needs the whole
 * module, but a resident unit compiles a few files against the rest as a library and cannot see readers
 * outside itself. So every compile writes the table, the installed build's copy is kept, and a unit
 * reads it back (`literalFrozenFrom`): a property with an installed reader outside the unit stays frozen.
 *
 * One line per property, tab-separated: the FQ name, the declaring file (`-` for one outside the compiled
 * files), then each reader. Sorted, so the bytes are build-stable. A property is identified by its FQ name
 * and its file, because two files of one package may each declare a private property of the same name.
 */
internal object LiteralFrozenTable {

  const val SCHEMA_VERSION: Int = 1

  /** Beside `literal-keys/`, under the same anchor. */
  const val FILE_NAME: String = "literal-frozen.txt"

  const val HEADER: String = "# HotSwan v2 literal frozen table"

  const val UNKNOWN_FILE: String = "-"

  data class Entry(val fqName: String, val declaringFile: String, val readers: Set<String>)

  fun render(entries: Collection<Entry>): String {
    val sorted = entries.sortedWith(compareBy({ it.fqName }, { it.declaringFile }))
    val sb = StringBuilder()
    sb.append(HEADER).append('\n')
    sb.append("version: ").append(SCHEMA_VERSION).append('\n')
    sb.append("count: ").append(sorted.size).append('\n')
    for (e in sorted) {
      sb.append(e.fqName).append('\t').append(e.declaringFile.ifEmpty { UNKNOWN_FILE })
      e.readers.sorted().forEach { sb.append('\t').append(it) }
      sb.append('\n')
    }
    return sb.toString()
  }

  /** The entries of [text], or `null` for text this schema did not write. */
  fun parse(text: String): List<Entry>? {
    val lines = text.lines()
    if (lines.getOrNull(0) != HEADER || lines.getOrNull(1) != "version: $SCHEMA_VERSION") return null
    val count = lines.getOrNull(2)?.removePrefix("count: ")?.toIntOrNull() ?: return null
    val entries = lines.drop(3).filter { it.isNotBlank() }.map { line ->
      val cells = line.split('\t')
      if (cells.size < 3) return null
      Entry(cells[0], cells[1].takeUnless { it == UNKNOWN_FILE }.orEmpty(), cells.drop(2).toSet())
    }
    if (entries.size != count) return null
    return entries
  }

  /**
   * Best effort, like the key manifest: a sidecar never breaks a build. Returns the reason it
   * could not be written, or `null`. A unit reading an older table then refuses by name, so the failure is
   * visible.
   */
  fun write(file: File, entries: Collection<Entry>): String? = runCatching {
    file.parentFile?.mkdirs()
    file.writeText(render(entries))
  }.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
}
