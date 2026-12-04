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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.exportableApiProjectPaths
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The reload framework's ObjC exports, which domain-object state restore depends on.
 *
 * `HotSwanDomainCodecs`' rung 2 rebuilds an app-defined object by messaging its ObjC-exported class.
 * Kotlin/Native exports a framework's own module for free, so app-module route types already cross, but a
 * type declared in a dependency module (`:app:ui-components`, `:core`) is absent from the reload
 * framework's ObjC surface. The user cannot reach the framework binary the plugin creates, so the plugin
 * exports those modules itself.
 *
 * KGP validates every export against the compilation's `api` bucket (*"Following dependencies exported in
 * the ... binary are not specified as API dependencies"* fails the link), so getting the selection wrong
 * turns a working reload into a build failure. These tests pin that selection, plus the source-level wiring
 * a `ProjectBuilder` project (no KMP plugin on the test classpath) cannot reach.
 */
class IosReloadFrameworkExportTest {

  private fun rootWithModules(): Triple<Project, Project, Project> {
    val root = ProjectBuilder.builder().withName("root").build()
    val app = ProjectBuilder.builder().withName("shared").withParent(root).build()
    val core = ProjectBuilder.builder().withName("core").withParent(root).build()
    return Triple(root, app, core)
  }

  // == selection: api project deps only ==================================================================

  @Test fun `api project dependencies of the main compilation source sets are exported`() {
    val (root, app, core) = rootWithModules()
    val ui = ProjectBuilder.builder().withName("ui-components").withParent(root).build()
    app.configurations.create("commonMainApi")
    app.configurations.create("iosMainApi")
    app.dependencies.add("commonMainApi", core)
    app.dependencies.add("iosMainApi", ui)
    assertEquals(
      setOf(":core", ":ui-components"),
      exportableApiProjectPaths(app, listOf("commonMainApi", "iosMainApi")),
    )
  }

  @Test fun `an implementation dependency is never exported`() {
    val (root, app, core) = rootWithModules()
    val ui = ProjectBuilder.builder().withName("ui-components").withParent(root).build()
    app.configurations.create("commonMainApi")
    app.configurations.create("commonMainImplementation")
    app.dependencies.add("commonMainImplementation", core) // implementation-only
    app.dependencies.add("commonMainApi", ui)
    // Exporting an `implementation` dep would fail the link with KGP's "not specified as API
    // dependencies", turning a working reload into a broken build. Only the api bucket is ever
    // consulted, which is what the production caller passes.
    assertEquals(setOf(":ui-components"), exportableApiProjectPaths(app, listOf("commonMainApi")))
    // ...and the production caller derives those names from `KotlinSourceSet.apiConfigurationName`, never
    // from the implementation/compileOnly buckets; pinned against the source, since a `ProjectBuilder`
    // project cannot carry a real KMP compilation.
    val code = pluginCode()
    assertTrue("the api-config-name derivation must stay api-only", code.contains("it.apiConfigurationName"))
    assertFalse(code.contains("implementationConfigurationName"))
    assertFalse(code.contains("compileOnlyConfigurationName"))
    assertTrue(
      "the export must be fed by the api-only derivation",
      code.contains("exportableApiProjectPaths(project, mainCompilationApiConfigurationNames(nativeTarget))"),
    )
  }

  /**
   * The whole KMP hierarchy, not just the leaf source set.
   *
   * `compilation.allKotlinSourceSets` alone yields only `[iosSimulatorArm64MainApi]`, while a module's real
   * `api(...)` dependencies usually sit in `commonMainApi`. Without walking the `dependsOn` closure every
   * export would be silently skipped, so the walk is pinned.
   */
  @Test fun `the api configuration names walk the dependsOn closure`() {
    val code = pluginCode()
    val at = code.indexOf("internal fun mainCompilationApiConfigurationNames(")
    assertTrue("the derivation must exist", at > 0)
    val body = code.substring(at, minOf(at + 900, code.length))
    assertTrue("the KMP hierarchy IS the dependsOn graph", body.contains("sourceSet.dependsOn"))
    assertTrue("both entry points are walked", body.contains("allKotlinSourceSets") && body.contains("defaultSourceSet"))
    assertTrue("…and de-duplicated", body.contains("seen.add(sourceSet)"))
  }

  @Test fun `external module dependencies and the project itself are skipped`() {
    val (_, app, core) = rootWithModules()
    app.configurations.create("commonMainApi")
    app.dependencies.add("commonMainApi", "com.example:lib:1.0") // a Maven coordinate, not a project
    app.dependencies.add("commonMainApi", app) // a framework cannot export its own module
    app.dependencies.add("commonMainApi", core)
    assertEquals(setOf(":core"), exportableApiProjectPaths(app, listOf("commonMainApi")))
  }

  @Test fun `a missing configuration and an empty name list degrade to no exports`() {
    val (_, app, _) = rootWithModules()
    assertTrue(exportableApiProjectPaths(app, listOf("noSuchApi")).isEmpty())
    assertTrue(exportableApiProjectPaths(app, emptyList()).isEmpty())
  }

  @Test fun `the result is deterministic and de-duplicated`() {
    val (root, app, core) = rootWithModules()
    val ui = ProjectBuilder.builder().withName("ui-components").withParent(root).build()
    listOf("commonMainApi", "iosMainApi", "iosSimulatorArm64MainApi").forEach { app.configurations.create(it) }
    // The same module reached through several source sets: the shape every KMP hierarchy produces.
    app.dependencies.add("commonMainApi", ui)
    app.dependencies.add("iosMainApi", ui)
    app.dependencies.add("iosSimulatorArm64MainApi", core)
    val names = listOf("iosSimulatorArm64MainApi", "iosMainApi", "commonMainApi")
    assertEquals(listOf(":core", ":ui-components"), exportableApiProjectPaths(app, names).toList())
    // ...and independent of the order the source sets are visited in (a `Set<KotlinSourceSet>` has none).
    assertEquals(
      exportableApiProjectPaths(app, names),
      exportableApiProjectPaths(app, names.reversed()),
    )
  }

  // == wiring: pinned against the plugin source (no KMP plugin on the test classpath) ====================

  @Test fun `the exports are wired onto the reload framework binary and nothing else`() {
    val code = pluginCode()
    assertTrue(
      "the reload-framework registration must call the export helper",
      code.contains("exportDependencyModulesOnReloadFramework(project, nativeTarget, binary)"),
    )
    // It must run on the binary the plugin itself creates, inside `registerIosReloadForTarget`, i.e.
    // only under `-PhotswanIosBaseName`, only for a reload. The consumer's own `shared.framework` is a
    // different risk class and is deliberately untouched.
    val registerAt = code.indexOf("private fun registerIosReloadForTarget(")
    val nextFunAt = code.indexOf("private fun exportDependencyModulesOnReloadFramework(")
    assertTrue(registerAt > 0 && nextFunAt > registerAt)
    assertTrue(
      "the export call must live inside registerIosReloadForTarget",
      code.substring(registerAt, nextFunAt).contains("exportDependencyModulesOnReloadFramework("),
    )
    // The deferral hook. `afterEvaluate` (directly or via `whenEvaluated`) is illegal from
    // `targets.configureEach` ("Project#afterEvaluate(Action) ... cannot be executed in the current
    // context") and would fail every `-PhotswanIosBaseName` invocation. The link task's own lazy
    // `configure` is both legal from here and late enough for `applyDefaultHierarchyTemplate()`.
    val bodyAt = code.indexOf("private fun exportDependencyModulesOnReloadFramework(")
    val body = code.substring(bodyAt, minOf(bodyAt + 1600, code.length))
    assertTrue("must defer to the link task's own configuration", body.contains("binary.linkTaskProvider.configure"))
    assertFalse("afterEvaluate throws out of targets.configureEach", body.contains("afterEvaluate"))
    assertFalse("…and so does whenEvaluated, which is afterEvaluate", body.contains("whenEvaluated"))
    assertTrue("must never fail the build", body.contains("runCatching"))
    assertTrue("must select via the api-only helper", body.contains("exportableApiProjectPaths("))
  }

  @Test fun `the fast leg tells the task whether a full reload exists in this build`() {
    val code = pluginCode()
    val fastAt = code.indexOf("private fun registerIosFastReloadForTarget(")
    assertTrue(fastAt > 0)
    val body = code.substring(fastAt, minOf(fastAt + 3000, code.length))
    assertTrue("the task must learn the full task's path", body.contains("task.fullReloadTaskPath.set("))
    assertTrue(
      "…and whether the full leg is registered — the SAME gate registerIosSimulatorReloadLeg uses",
      body.contains("task.fullReloadInThisBuild.set(") && body.contains("PROP_IOS_BASE_NAME"),
    )
    // The fast leg must stay link-free and config-cache-reusable: reading a Gradle property is a lazy
    // Provider, never a reason to configure the framework binary or the KN link task.
    assertFalse("the fast leg must not create a framework binary", body.contains("binaries.framework("))
    assertFalse("the fast leg must not depend on the link task", body.contains("linkTaskProvider"))
    assertFalse("the fast leg must not finalize the full task", body.contains("finalizedBy"))
  }

  @Test fun `the fallback branch logs what fastFallbackReport returns`() {
    val code = sourceCode("HotReloadIosTask.kt")
    assertTrue(
      "the FALLBACK branch must route through the pure report",
      code.contains("fastFallbackReport("),
    )
    // The fixed sentence must not be emitted directly by this branch: it is one branch of the report, not
    // an unconditional sentence. (The literal lives inside `fastFallbackReport` itself, which is why the
    // window is bounded by the branch's own `return`.)
    val branchAt = code.indexOf("FastDecision.FALLBACK ->")
    assertTrue("the FALLBACK branch must exist", branchAt > 0)
    val branch = code.substring(branchAt, code.indexOf("FastDecision.COPY", branchAt).takeIf { it > 0 } ?: code.length)
    assertTrue("it must call the pure report", branch.contains("fastFallbackReport("))
    assertFalse(
      "the branch must not hard-code the fall-back promise any more",
      branch.contains("falling back to the full reload"),
    )
    // ...and it must hand the report both signals, or the no-full-leg branch can never be selected.
    assertTrue(branch.contains("fullReloadInThisBuild"))
    assertTrue(branch.contains("fullReloadTaskPath"))
  }

  private fun pluginCode(): String = sourceCode("InterpreterCompilerGradlePlugin.kt")

  /**
   * The named plugin source's code, comments stripped, so a doc-comment quoting a symbol cannot
   * false-positive a wiring assertion. Self-contained on purpose: these pins must not depend on another
   * test class's internals.
   */
  private fun sourceCode(fileName: String): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$fileName"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, rel), File(dir, "interpreter-compiler-gradle/$rel"))) {
        if (candidate.isFile) return stripComments(candidate.readText())
      }
      dir = dir.parentFile
    }
    error("$fileName not found from user.dir=${System.getProperty("user.dir")}")
  }

  private fun stripComments(text: String): String = buildString {
    for (raw in text.lines()) {
      val trimmed = raw.trimStart()
      if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
      val slash = raw.indexOf("//")
      append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
      append('\n')
    }
  }
}
