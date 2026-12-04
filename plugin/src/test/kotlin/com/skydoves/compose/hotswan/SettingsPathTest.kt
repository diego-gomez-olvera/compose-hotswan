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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every path to HotSwan's settings page that the plugin tells a user is the one `plugin.xml` registers. The page is a
 * project configurable under Tools, so a message saying "Settings → Compose HotSwan" sends the user to a page that
 * does not exist.
 */
class SettingsPathTest {

  @Test fun `the page is where the messages say it is`() {
    val xml = repoFile("plugin/src/main/resources/META-INF/plugin.xml").readText()
    val page = Regex("""<projectConfigurable\s[^>]*?parentId="([^"]+)"[^>]*?displayName="([^"]+)"""").find(xml)
    assertTrue("plugin.xml still registers the page as a project configurable with a parent", page != null)
    val (parent, name) = page!!.destructured
    assertEquals("the messages say Tools; a new parent needs its display name here", "tools", parent)
    assertEquals("Compose HotSwan", name)
  }

  @Test fun `no message names the page without the Tools level`() {
    assertTrue("the positive control", MISSING_TOOLS.containsMatchIn("Set it in Settings > Compose HotSwan."))
    assertTrue("the positive control", MISSING_TOOLS.containsMatchIn("Override in Settings → Compose HotSwan → Build Variant."))
    // Every module's shipped sources, not only the IDE plugin's: a Gradle task's message (HotReloadIosTask, for
    // example) reaches the same reload log.
    val root = repoFile("settings.gradle.kts").parentFile
    val sources = root.listFiles().orEmpty().map { File(it, "src") }.filter { it.isDirectory }
      .flatMap { src -> src.listFiles().orEmpty().filter { it.name == "main" || it.name.endsWith("Main") } }
      .flatMap { main -> main.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    val scanned = sources.map { it.name }.toSet()
    assertTrue(
      "the scan reached the files that carried it ($scanned)",
      scanned.containsAll(listOf("HotSwanService.kt", "VariantMemo.kt", "PreviewLauncher.kt", "HotReloadIosTask.kt")),
    )
    val offenders = sources.flatMap { file ->
      file.readLines().withIndex().filter { MISSING_TOOLS.containsMatchIn(it.value) }
        .map { "${file.relativeTo(root)}:${it.index + 1}" }
    }
    assertEquals(emptyList<String>(), offenders)
  }

  private companion object {
    /** The page named straight after "Settings"; "Settings > Plugins > Compose HotSwan" is another page. */
    val MISSING_TOOLS = Regex("""Settings\s*[→>]\s*Compose HotSwan""")

    fun repoFile(relative: String): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, relative).takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }
  }
}
