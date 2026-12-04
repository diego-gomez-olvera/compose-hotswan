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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A source file containing a NUL byte is silently invisible to a recursive search.
 *
 * A literal NUL byte (for example around the body-fingerprint sentinel `COMPOSE_NOISE` in `ClassTable.kt`) makes
 * every content search that does binary detection classify the whole file as binary and skip it, with no error and
 * without even the "binary file matches" note: a recursive `rg` reports 0 hits for a symbol the file defines, while
 * `git grep` or `grep` on the explicit path finds it. The tools reached for first are the ones that fail, and they
 * fail in the direction of "this code does not exist".
 *
 * The byte is written as a Unicode escape instead. It compiles to the identical string, so the sentinel and every
 * body fingerprint derived from it are byte-for-byte unchanged. This test keeps it that way across the whole
 * first-party tree, not just the one file, because the next occurrence would be just as silent.
 *
 * Fails hard if it cannot find the repo root: a policy scan that finds nothing is indistinguishable from a policy
 * scan that passes.
 */
class SourceSearchabilityTest {

  @Test fun `no first-party source file contains a NUL byte`() {
    val root = repoRoot()
    val offenders = firstPartySources(root).filter { f -> f.readBytes().any { it == 0.toByte() } }
    assertEquals(
      "these files are silently unsearchable by `rg <dir>` and by every binary-detecting grep — " +
        "write the byte as a Unicode escape instead, which compiles to the same string: " +
        offenders.joinToString { it.relativeTo(root).path },
      emptyList<String>(),
      offenders.map { it.relativeTo(root).path },
    )
  }

  /**
   * Guards the guard, in both directions: the scan must reach a meaningful number of files, and it must reach the
   * specific file whose NUL byte is the reason this test exists.
   */
  @Test fun `the scan is not vacuous and covers the file that motivated it`() {
    val root = repoRoot()
    val files = firstPartySources(root)
    assertTrue("expected the scan to reach the whole tree, found ${files.size} file(s)", files.size > 300)
    assertTrue(
      "ClassTable.kt must be in scope — it is the file that carried the NUL",
      files.any { it.name == "ClassTable.kt" && it.path.contains("interpreter-runtime-core") },
    )
  }

  private companion object {
    /** `build/` is generated output. */
    val EXCLUDED = setOf(
      ".git",
      "build",
      ".gradle",
      ".idea",
      ".kotlin",
      "node_modules",
    )
    val EXTENSIONS = setOf("kt", "kts", "java", "sh", "py", "json", "xml", "properties", "toml", "md")

    fun repoRoot(): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        if (File(dir, "settings.gradle.kts").isFile && File(dir, "hotswan-ios").isDirectory) return dir
        dir = dir.parentFile
      }
      throw AssertionError("repo root not found from user.dir=${System.getProperty("user.dir")}")
    }

    fun firstPartySources(root: File): List<File> = root.walkTopDown()
      .onEnter { it.name !in EXCLUDED }
      .filter { it.isFile && it.extension in EXTENSIONS }
      .toList()
  }
}
