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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The roots this module's tests write under `build/` are the roots its test task clears at the start of each run
 * (`testScratchRoots` in `build.gradle.kts`). A root missing from that list fills up again, unnoticed until spotless
 * walks it and hundreds of thousands of files have piled up.
 */
class TestScratchRootsTest {

  @Test fun `every build root a test writes is one the test task clears, and nothing else is`() {
    val module = File(System.getProperty("user.dir"))
    val written = File(module, "src/test/kotlin").walkTopDown().filter { it.extension == "kt" }
      .flatMap { WRITE.findAll(it.readText()).map { m -> m.groupValues[1] } }
      .toSortedSet()
    val script = File(module, "build.gradle.kts").readText()
    val cleared = LIST.find(script)?.groupValues?.get(1)
      ?.let { body -> QUOTED.findAll(body).map { it.groupValues[1] }.toSortedSet() }
      ?: error("no testScratchRoots list in build.gradle.kts")
    assertEquals(written, cleared)
  }

  private companion object {
    /** A single-argument `File("build/<root>`: the module's own build dir, where the scratch output goes. */
    val WRITE = Regex("""File\("build/([A-Za-z0-9_.-]+)""")
    val LIST = Regex("""val testScratchRoots = listOf\(([^)]*)\)""")
    val QUOTED = Regex(""""([^"]+)"""")
  }
}
