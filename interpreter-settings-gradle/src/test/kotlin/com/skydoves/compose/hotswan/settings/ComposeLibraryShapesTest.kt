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
package com.skydoves.compose.hotswan.settings

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [ComposeLibraryShapes] and [HotSwanSettingsPlugin.ApplyToComposeLibraries] against `testdata/compose-library-shapes.txt`,
 * the table the compiler plugin's own hand-off replays too.
 *
 * Gradle's own `PluginManager` runs the callbacks; the consumer plugin ids are registered for this JVM by
 * `src/test/resources/META-INF/gradle-plugins` over no-op stand-ins, so what is tested is the decision, not AGP or KGP.
 */
class ComposeLibraryShapesTest {

  @Test fun `every row of the shared table gets its verdict`() {
    val rows = shapeTable()
    assertTrue("arrange: the table must hold both verdicts, got ${rows.size} rows", rows.any { it.handed } && rows.any { !it.handed })
    val wrong = rows.filter { row ->
      val project = ProjectBuilder.builder().build()
      var handed = false
      ComposeLibraryShapes.whenComposeLibrary(project) { handed = true }
      row.pluginIds.forEach { project.pluginManager.apply(it) }
      handed != row.handed
    }
    assertEquals("rows whose verdict differs from the table", emptyList<ShapeRow>(), wrong)
  }

  @Test fun `the settings action applies the compiler plugin exactly once to a Compose library`() {
    // The AGP-8 KMP order that fires two shape callbacks: the plugin must still be applied once.
    val project = ProjectBuilder.builder().build()
    HotSwanSettingsPlugin.ApplyToComposeLibraries().execute(project)
    listOf(KMP, COMPOSE, ANDROID_LIBRARY).forEach { project.pluginManager.apply(it) }
    assertEquals(1, FakeHotSwanCompilerPlugin.applications(project))
  }

  @Test fun `the settings action leaves an application module and a non-Compose module alone`() {
    for (ids in listOf(listOf(ANDROID_APPLICATION, COMPOSE), listOf(ANDROID_LIBRARY))) {
      val project = ProjectBuilder.builder().build()
      HotSwanSettingsPlugin.ApplyToComposeLibraries().execute(project)
      ids.forEach { project.pluginManager.apply(it) }
      assertEquals("$ids", 0, FakeHotSwanCompilerPlugin.applications(project))
    }
  }

  @Test fun `a module that applies HotSwan itself is not applied a second time`() {
    val project = ProjectBuilder.builder().build()
    HotSwanSettingsPlugin.ApplyToComposeLibraries().execute(project)
    listOf(HotSwanSettings.COMPILER_PLUGIN_ID, ANDROID_LIBRARY, COMPOSE).forEach { project.pluginManager.apply(it) }
    assertEquals(1, FakeHotSwanCompilerPlugin.applications(project))
  }

  @Test fun `the missing-plugin remedy names the module, the plugin and the root declaration`() {
    val message = HotSwanSettings.missingCompilerPluginMessage(":feature:home")
    listOf(":feature:home", HotSwanSettings.COMPILER_PLUGIN_ID, "ROOT build.gradle.kts", "apply false").forEach {
      assertTrue("\"$it\" missing from: $message", it in message)
    }
  }

  internal data class ShapeRow(val handed: Boolean, val pluginIds: List<String>)

  private companion object {
    const val KMP = "org.jetbrains.kotlin.multiplatform"
    const val COMPOSE = "org.jetbrains.kotlin.plugin.compose"
    const val ANDROID_LIBRARY = "com.android.library"
    const val ANDROID_APPLICATION = "com.android.application"

    fun shapeTable(): List<ShapeRow> {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      var table: File? = null
      while (dir != null && table == null) {
        table = File(dir, "testdata/compose-library-shapes.txt").takeIf { it.isFile }
        dir = dir.parentFile
      }
      return (table ?: error("testdata/compose-library-shapes.txt not found above ${System.getProperty("user.dir")}"))
        .readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { line ->
          val cells = line.split(Regex("\\s+"))
          check(cells[0] == "1" || cells[0] == "0") { "a row must start with 1 or 0: $line" }
          ShapeRow(cells[0] == "1", cells.drop(1))
        }
    }
  }
}

// No-op stand-ins for the consumer plugins this module never has at test runtime, one class per id: Gradle
// dedups plugins by class, so a class shared by two ids would apply only under the first.
internal class FakeAndroidKmpLibraryPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

internal class FakeKotlinMultiplatformPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

internal class FakeKotlinJvmPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

internal class FakeComposeCompilerPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

/** AGP's library and application plugins both apply the `com.android.base` umbrella HotSwan reads. */
internal class FakeAndroidLibraryPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    target.pluginManager.apply("com.android.base")
  }
}

internal class FakeAndroidApplicationPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    target.pluginManager.apply("com.android.base")
  }
}

internal class FakeAndroidBasePlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

/** Stands in for the compiler plugin and counts how often a project was handed it. */
internal class FakeHotSwanCompilerPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    target.extensions.extraProperties.set(KEY, applications(target) + 1)
  }

  companion object {
    private const val KEY = "test.hotswan.compiler.applications"
    fun applications(project: Project): Int =
      if (project.extensions.extraProperties.has(KEY)) project.extensions.extraProperties.get(KEY) as Int else 0
  }
}
