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
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * What the IDE last pushed for a source file, kept across IDE restarts.
 *
 * A literal patch never recompiles, so afterwards the file on disk no longer hashes to its key manifest
 * and the next session's priming cannot seed it from disk. That is exactly the file the user was iterating
 * on, and its first save would otherwise pay a structural reload. One record per literal-patched file
 * holds the two texts the analyzer needs: the compile baseline its keys were computed from, and the text
 * it last pushed. The caller trusts a record only while its compile text still hashes to the manifest,
 * the same gate a disk seed passes.
 *
 * Kept under the project's `.hotswan/`, which the bridge keeps out of git with its own `.gitignore`.
 * Written by rename, so a crash leaves the previous record or none, and each text carries its own
 * digest, so a damaged record reads as [Read.Unreadable] rather than as a baseline.
 */
internal class LiteralBaselineStore(private val dir: File) {

  class Record(val compileText: String, val pushedText: String)

  sealed interface Read {
    object Absent : Read
    class Unreadable(val reason: String) : Read
    class Found(val record: Record) : Read
  }

  fun write(sourcePath: String, compileText: String, pushedText: String) {
    val key = canonical(sourcePath)
    dir.mkdirs()
    val target = File(dir, fileNameFor(key))
    val tmp = File(dir, "${target.name}.tmp")
    tmp.writeText(
      buildString {
        append(HEADER).append('\n')
        append("version: ").append(VERSION).append('\n')
        append("source: ").append(key).append('\n')
        append("compileSha: ").append(sha256Hex(compileText)).append('\n')
        append("pushedSha: ").append(sha256Hex(pushedText)).append('\n')
        append("compileChars: ").append(compileText.length).append('\n')
        append(compileText).append(pushedText)
      },
    )
    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  }

  fun read(sourcePath: String): Read {
    val key = canonical(sourcePath)
    val file = File(dir, fileNameFor(key))
    if (!file.isFile) return Read.Absent
    val all = try {
      file.readText()
    } catch (e: Exception) {
      return Read.Unreadable("cannot read ${file.name}: ${e.message}")
    }
    var cursor = 0
    val head = ArrayList<String>(HEADER_LINES)
    repeat(HEADER_LINES) {
      val end = all.indexOf('\n', cursor)
      if (end < 0) return Read.Unreadable("${file.name} ends inside its header")
      head += all.substring(cursor, end)
      cursor = end + 1
    }
    if (head[0] != HEADER || head[1] != "version: $VERSION") return Read.Unreadable("${file.name} has another format")
    if (head[2] != "source: $key") return Read.Unreadable("${file.name} names another source")
    val compileChars = head[5].removePrefix("compileChars: ").toIntOrNull()
      ?: return Read.Unreadable("${file.name} has no text length")
    val payload = all.substring(cursor)
    if (compileChars < 0 || compileChars > payload.length) return Read.Unreadable("${file.name} is truncated")
    val compile = payload.substring(0, compileChars)
    val pushed = payload.substring(compileChars)
    if (head[3] != "compileSha: ${sha256Hex(compile)}" || head[4] != "pushedSha: ${sha256Hex(pushed)}") {
      return Read.Unreadable("${file.name} does not match its own digests")
    }
    return Read.Found(Record(compile, pushed))
  }

  fun delete(sourcePath: String) {
    File(dir, fileNameFor(canonical(sourcePath))).delete()
  }

  private fun canonical(path: String): String = try {
    File(path).canonicalPath
  } catch (_: Exception) {
    File(path).absolutePath
  }

  private fun fileNameFor(canonicalPath: String): String {
    val base = canonicalPath.substringAfterLast('/').substringAfterLast('\\')
    return "$base-${sha256Hex(canonicalPath).take(16)}$SUFFIX"
  }

  private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
      val v = b.toInt() and 0xFF
      out.append("0123456789abcdef"[v ushr 4])
      out.append("0123456789abcdef"[v and 0x0F])
    }
    return out.toString()
  }

  companion object {
    const val RELATIVE_DIR: String = ".hotswan/literal-baselines"
    private const val HEADER = "# HotSwan literal baseline"
    private const val VERSION = 1
    private const val HEADER_LINES = 6
    private const val SUFFIX = ".base"

    fun forProject(basePath: String): LiteralBaselineStore = LiteralBaselineStore(File(basePath, RELATIVE_DIR))
  }
}
