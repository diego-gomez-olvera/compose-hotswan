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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The resident argv record: it must give back exactly the arguments, or nothing. */
class IosResidentArgvTest {

  private val argv = listOf(
    "-module-name",
    "ExampleApp.app:shared",
    "-Xfragment-sources=commonMain:/a path/with spaces/Screen.kt",
    "-P",
    "plugin:com.github.skydoves.compose.hotswan.compiler:deltaInstallDecls=a%2Cb;c",
    "C:\\windows\\path\\n-not-a-newline",
    "line one\nline two",
    "",
    "한글 ✓",
  )

  @Test fun `a record gives back every argument byte for byte`() {
    assertEquals(argv, IosResidentArgv.decode(IosResidentArgv.encode(argv)))
  }

  @Test fun `an empty argv round-trips`() {
    assertEquals(emptyList<String>(), IosResidentArgv.decode(IosResidentArgv.encode(emptyList())))
  }

  @Test fun `a truncated record is nothing, not a shorter argv`() {
    val text = IosResidentArgv.encode(argv)
    assertNull(IosResidentArgv.decode(text.substring(0, text.length - 12)))
    assertNull(IosResidentArgv.decode(text.dropLast(1)))
  }

  @Test fun `a record of another version is nothing`() {
    assertNull(IosResidentArgv.decode(IosResidentArgv.encode(argv).replace("version: 1", "version: 2")))
  }

  @Test fun `a record with an extra line is nothing`() {
    assertNull(IosResidentArgv.decode(IosResidentArgv.encode(argv) + "-extra\n"))
  }
}
