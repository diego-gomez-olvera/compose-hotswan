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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #37: the IDE routes an edit by scanning build scripts, and a convention plugin it does not follow (an app
 * module applied through a precompiled script plugin, HotSwan applied by one) left a propagated library with no route
 * ("no hot-reload-enabled Gradle module") and an AGP-KMP library on a `hotReloadDebug` it does not have. Where the scan
 * has no answer, Gradle is asked, with the CLI's own discovery.
 */
class GradleDiscoveryTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  @Test fun `the IDE asks Gradle with the CLI's own discovery script`() {
    assertEquals(
      "the two copies describe a build alike only while they are the same script",
      repoFile("cli/src/main/resources/hotswan-cli/discovery.init.gradle").readText(),
      repoFile("plugin/src/main/resources/hotswan/discovery.init.gradle").readText(),
    )
    assertTrue(GradleDiscovery::class.java.getResource(GradleDiscovery.INIT_SCRIPT_RESOURCE) != null)
  }

  /** The reporter's layout: an app, a library applying HotSwan, a feature HotSwan reaches by propagation only. */
  private fun reporterBuild(root: File): List<DiscoveredModule> {
    fun dir(path: String) = File(root, path).apply { mkdirs() }
    val json = """
      {"schema":1,"gradleVersion":"9.3","rootDir":"${root.path}","projects":[
        {"path":":","dir":"${root.path}","plugins":[],"tasks":[]},
        {"path":":androidApp","dir":"${dir("androidApp").path}","plugins":["com.android.application","com.github.skydoves.compose.hotswan.compiler"],"tasks":["hotReloadDebug","installDebug"]},
        {"path":":ui:core","dir":"${dir("ui/core").path}","plugins":["com.android.kotlin.multiplatform.library","com.github.skydoves.compose.hotswan.compiler"],"tasks":[]},
        {"path":":feature:start","dir":"${dir("feature/start").path}","plugins":["com.android.kotlin.multiplatform.library","com.github.skydoves.compose.hotswan.compiler"],"tasks":[]},
        {"path":":core:model","dir":"${dir("core/model").path}","plugins":["org.jetbrains.kotlin.jvm"],"tasks":[]}
      ]}
    """.trimIndent()
    return GradleDiscovery.parse(json)
  }

  @Test fun `an Android edit anywhere routes to the one app module with a reload task`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    assertEquals(5, modules.size)
    fun route(file: String, owning: Boolean = false) = GradleDiscovery.route(modules, File(root, file).path, owning)
    assertEquals("a propagated-only feature", ":androidApp", route("feature/start/src/commonMain/kotlin/StartScreen.kt"))
    assertEquals("an AGP-KMP library, never its own hotReloadDebug", ":androidApp", route("ui/core/src/commonMain/kotlin/AppLogo.kt"))
    assertEquals("the app itself", ":androidApp", route("androidApp/src/main/kotlin/Main.kt"))
    assertEquals("a module HotSwan never reached still recompiles through the app", ":androidApp", route("core/model/src/main/kotlin/M.kt"))
  }

  @Test fun `Desktop and iOS reload the file's own module, only where HotSwan is applied`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    fun route(file: String) = GradleDiscovery.route(modules, File(root, file).path, preferOwningModule = true)
    assertEquals(":ui:core", route("ui/core/src/commonMain/kotlin/AppLogo.kt"))
    assertEquals("the deepest module wins over its parent directories", ":feature:start", route("feature/start/src/x/A.kt"))
    assertNull("no HotSwan there", route("core/model/src/main/kotlin/M.kt"))
  }

  @Test fun `two application modules leave the choice to the user`() {
    val root = tmp.newFolder("build")
    val second = DiscoveredModule(":wearApp", File(root, "wearApp"), listOf("com.android.application"), listOf("hotReloadDebug"))
    val modules = reporterBuild(root) + second
    assertNull(GradleDiscovery.route(modules, File(root, "ui/core/A.kt").path, preferOwningModule = false))
    assertEquals("an edit in an app module is that app's", ":wearApp", GradleDiscovery.route(modules, File(root, "wearApp/A.kt").path, false))
  }

  @Test fun `a build file change or an isolation switch makes the description stale`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    val script = File(root, "feature/start/build.gradle.kts").apply { writeText("plugins { }") }
    val before = GradleDiscovery.fingerprint(root, modules, isolatedProjects = false)
    assertEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = false))
    assertNotEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = true))
    script.writeText("plugins { id(\"x\") }")
    script.setLastModified(script.lastModified() + 2_000)
    assertNotEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = false))
  }

  @Test fun `the Tooling API launch reads exactly one task, help`() {
    // Every token without a leading `-` is a task there; an init script passed as two tokens made its path a task
    // and left `--init-script` without a value, which Gradle refused.
    val invocation = com.skydoves.compose.hotswan.device.toolingInvocationOf(
      listOf("gradlew") + GradleDiscovery.gradleArgs(File("/tmp/i.gradle"), File("/tmp/o.json"), isolatedProjects = true),
    )
    assertEquals(listOf("help"), invocation?.tasks)
    assertTrue(invocation!!.arguments.any { it.startsWith("--init-script=") })
  }

  @Test fun `the root project is never a target`() {
    val root = tmp.newFolder("single")
    val modules = listOf(DiscoveredModule(":", root, listOf("com.android.application"), listOf("hotReloadDebug")))
    assertNull(GradleDiscovery.route(modules, File(root, "src/main/kotlin/A.kt").path, preferOwningModule = false))
    assertNull(GradleDiscovery.route(modules, File(root, "src/main/kotlin/A.kt").path, preferOwningModule = true))
  }

  @Test fun `a convention plugin in an included build is part of the state`() {
    val root = tmp.newFolder("build")
    File(root, "settings.gradle.kts").writeText("pluginManagement { includeBuild(\"convention\") }\ninclude(\":app\")")
    val plugin = File(root, "convention/src/main/kotlin/com/x/build/AppConvention.kt").apply { parentFile.mkdirs(); writeText("a") }
    val before = GradleDiscovery.fingerprint(root, emptyList(), isolatedProjects = false)
    plugin.writeText("ab")
    assertNotEquals("a source package named `build` is source, not output", before, GradleDiscovery.fingerprint(root, emptyList(), isolatedProjects = false))
  }

  @Test fun `the run turns isolation off for itself and tells HotSwan when the build is isolated`() {
    val args = GradleDiscovery.gradleArgs(File("i.gradle"), File("o.json"), isolatedProjects = true)
    assertTrue(args.contains("-Dorg.gradle.unsafe.isolated-projects=false"))
    assertTrue(args.contains("-Photswan.cli.isolatedProjects=true"))
    assertEquals("help", args.last())
    assertFalse(GradleDiscovery.gradleArgs(File("i.gradle"), File("o.json"), isolatedProjects = false).any { "isolatedProjects=true" in it })
  }

  @Test fun `a Desktop-only miss never offers the setting that leg ignores`() {
    assertFalse(noReloadModuleMessage(desktopOnly = true).contains("Gradle module path"))
    assertTrue(noReloadModuleMessage(desktopOnly = false).contains("Gradle module path"))
  }

  @Test fun `every leg routes through the scan with Gradle's answer behind it`() {
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    val body = src.substringAfter("fun runForFiles(").substringBefore("val result = run(modules, desktopModules, iosModules")
    assertEquals(
      "the Android, Desktop and iOS legs: $body",
      3,
      Regex("""routeChangedFiles\(changedFiles, preferOwningModule = """).findAll(body).count(),
    )
    assertFalse("no leg may call the scan alone: $body", body.contains("hotReloadModuleGradlePathForFile("))
  }
}
