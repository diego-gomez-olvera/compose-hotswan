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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Discovery runs with isolation off and tells the HotSwan plugin when the real build is isolated, so the model lists
 * the modules that build reaches. The detection reads `gradle.properties` the way Gradle does: the user's file wins.
 */
class IsolatedProjectsDiscoveryTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun dirWith(properties: String?): File = tmp.newFolder().also { dir ->
    properties?.let { File(dir, "gradle.properties").writeText(it) }
  }

  @Test fun `the project's gradle properties turn it on`() {
    assertTrue(usesIsolatedProjects(dirWith("org.gradle.unsafe.isolated-projects=true\n"), userHome = dirWith(null)))
    assertFalse(usesIsolatedProjects(dirWith("org.gradle.caching=true\n"), userHome = dirWith(null)))
    assertFalse(usesIsolatedProjects(dirWith(null), userHome = dirWith(null)))
  }

  @Test fun `the user's gradle properties win over the project's`() {
    assertFalse(
      usesIsolatedProjects(dirWith("org.gradle.unsafe.isolated-projects=true\n"), userHome = dirWith("org.gradle.unsafe.isolated-projects=false\n")),
    )
    assertTrue(usesIsolatedProjects(dirWith(null), userHome = dirWith("org.gradle.unsafe.isolated-projects=true\n")))
  }

  /** Switching isolation in the user's own `gradle.properties` touches no project file, and must still re-discover. */
  @Test fun `the discovery cache key changes with the isolated mode`() {
    val root = dirWith("org.gradle.caching=true\n")
    assertTrue(Fingerprint.of(root, null, isolated = false) != Fingerprint.of(root, null, isolated = true))
    assertEquals(Fingerprint.of(root, null, isolated = true), Fingerprint.of(root, null, isolated = true))
  }

  @Test fun `the property name is the one the plugin reads`() {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/IsolatedProjects.kt")
        .takeIf { it.isFile }
      dir = dir.parentFile
    }
    val text = requireNotNull(source) { "IsolatedProjects.kt not found" }.readText()
    val pluginName = Regex("""const val DISCOVERY_PROPERTY: String = "([^"]+)"""").find(text)?.groupValues?.get(1)
    assertEquals(DISCOVERY_ISOLATED_PROPERTY, pluginName)
  }
}
