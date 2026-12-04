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
package com.skydoves.compose.hotswan.device

import org.junit.Assert.assertEquals
import org.junit.Test

class AdbShellTest {

  @Test
  fun plainArgumentsAreUnchanged() {
    val command = listOf("/sdk/platform-tools/adb", "-s", "emulator-5554", "shell", "pm", "path", "com.example.app")
    assertEquals(command, AdbShell.quoted(command))
  }

  @Test
  fun onlyArgumentsAfterShellOfAnAdbCommandAreQuoted() {
    assertEquals(
      listOf("adb", "-s", "x;y", "shell", "input", "text", "'a;b'"),
      AdbShell.quoted(listOf("adb", "-s", "x;y", "shell", "input", "text", "a;b")),
    )
    val notAdb = listOf("sh", "-c", "shell", "a;b")
    assertEquals(notAdb, AdbShell.quoted(notAdb))
  }

  /** The device's shell is POSIX; a local `sh` reads the quoting back the same way. */
  @Test
  fun hostileArgumentsReachTheCommandVerbatim() {
    val hostile = listOf(
      "x; touch /tmp/hotswan-pwned",
      "\$(id)",
      "`id`",
      "com.example/.Main\$Inner",
      "it's",
      "two  spaces\tand tab",
      "a|b&c>d<e*f?g~h#i",
      "",
    )
    for (arg in hostile) {
      val process = ProcessBuilder("sh", "-c", "printf %s " + AdbShell.quote(arg)).redirectErrorStream(true).start()
      val read = process.inputStream.bufferedReader().readText()
      process.waitFor()
      assertEquals(arg, read)
    }
  }
}
