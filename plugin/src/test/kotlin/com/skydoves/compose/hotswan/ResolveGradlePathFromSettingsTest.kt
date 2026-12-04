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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-function tests for [resolveGradlePathFromSettings], the
 * settings.gradle(.kts)-driven module→Gradle-path resolver for projects whose
 * directory layout differs from their Gradle path layout (where a guess from
 * the directory fails with "project 'features' not found").
 */
class ResolveGradlePathFromSettingsTest {

  @Test fun `standard nested include maps dir to colon path`() {
    val s = """
      rootProject.name = "X"
      include(":feature:home")
      include(":core:designsystem")
    """.trimIndent()
    assertEquals(":feature:home", resolveGradlePathFromSettings(s, "feature/home"))
    assertEquals(":core:designsystem", resolveGradlePathFromSettings(s, "core/designsystem"))
  }

  @Test fun `parent-folder include helper resolves flat path`() {
    // gradle path :ui-weekly lives at features/ui-weekly (dir != path)
    val s = """
      rootProject.name = "ExampleApp"
      fun includeProject(moduleName: String, rootFolderName: String = "") { }
      includeProject(":app")
      includeProject(":ui-theme")
      includeProject(":ui-weekly", "features")
      includeProject(":sample-weekly", "sample")
    """.trimIndent()
    assertEquals(":ui-weekly", resolveGradlePathFromSettings(s, "features/ui-weekly"))
    assertEquals(":sample-weekly", resolveGradlePathFromSettings(s, "sample/sample-weekly"))
    assertEquals(":app", resolveGradlePathFromSettings(s, "app"))
    // the wrong directory-derived guess must not resolve
    assertNull(resolveGradlePathFromSettings(s, "features"))
  }

  @Test fun `explicit projectDir override wins`() {
    val s = """
      include(":legacy")
      project(":legacy").projectDir = file("modules/legacy-impl")
    """.trimIndent()
    assertEquals(":legacy", resolveGradlePathFromSettings(s, "modules/legacy-impl"))
  }

  @Test fun `multi-arg include`() {
    val s = """include(":a", ":b")"""
    assertEquals(":a", resolveGradlePathFromSettings(s, "a"))
    assertEquals(":b", resolveGradlePathFromSettings(s, "b"))
  }

  @Test fun `commented-out include is ignored`() {
    val s = """
      // include(":ghost")
      /* include(":blockghost") */
      include(":real")
    """.trimIndent()
    assertNull(resolveGradlePathFromSettings(s, "ghost"))
    assertNull(resolveGradlePathFromSettings(s, "blockghost"))
    assertEquals(":real", resolveGradlePathFromSettings(s, "real"))
  }

  @Test fun `a custom include helper taking a directory never yields an invalid path`() {
    // #29: `includeModule("feature/a")` registers `:feature-a` with `projectDir = file("feature/a")`
    // in its body. The scan cannot evaluate the body, and must not invent `:feature/a`, which Gradle can never
    // name (a project name cannot contain `/`); null hands the decision to the IDE's synced model.
    val s = """
      fun includeModule(path: String) {
        val name = ":" + path.replace("/", "-")
        include(name)
        project(name).projectDir = file(path)
      }
      include(":apps:androidApp")
      includeModule("feature/a")
      includeBuild("build-logic")
    """.trimIndent()
    assertNull(resolveGradlePathFromSettings(s, "feature/a"))
    assertNull("includeBuild is not a project", resolveGradlePathFromSettings(s, "build-logic"))
    assertEquals(":apps:androidApp", resolveGradlePathFromSettings(s, "apps/androidApp"))
  }

  @Test fun `a colon-less include still maps to its project`() {
    assertEquals(":app", resolveGradlePathFromSettings("""include("app")""", "app"))
    assertEquals(":app", resolveGradlePathFromSettings("include 'app'", "app"))
    // A colon-less helper keeps the reading it always had: first literal is the project, the rest parents.
    assertEquals(":ui-weekly", resolveGradlePathFromSettings("""includeProject("ui-weekly", "features")""", "features/ui-weekly"))
  }

  @Test fun `unknown dir returns null so caller falls back`() {
    assertNull(resolveGradlePathFromSettings("""include(":a")""", "totally/unknown"))
    assertNull(resolveGradlePathFromSettings("", "feature/home"))
  }
}
