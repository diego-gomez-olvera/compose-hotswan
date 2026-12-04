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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `curl … | sh` runs install.sh under macOS's `/bin/sh`, bash 3.2, which in a UTF-8 locale reads a non-ASCII byte
 * after `$NAME` as part of the name: `"$VERSION…"` stopped every macOS install with "unbound variable" (2.4.0).
 */
class InstallScriptTest {

  private val script: File = listOf(File("install.sh"), File("cli/install.sh")).first { it.isFile }

  @Test
  fun everyLineOutsideCommentsIsAscii() {
    val offending = script.readLines().withIndex()
      .filter { (_, line) -> !line.trimStart().startsWith("#") && line.any { it.code > 0x7F } }
      .map { (i, line) -> "${i + 1}: $line" }
    assertEquals("non-ASCII in install.sh outside comments", emptyList<String>(), offending)
  }

  @Test
  fun theScriptParses() {
    val check = ProcessBuilder("sh", "-n", script.absolutePath).redirectErrorStream(true).start()
    val output = check.inputStream.bufferedReader().readText()
    assertTrue(output, check.waitFor() == 0)
  }
}
