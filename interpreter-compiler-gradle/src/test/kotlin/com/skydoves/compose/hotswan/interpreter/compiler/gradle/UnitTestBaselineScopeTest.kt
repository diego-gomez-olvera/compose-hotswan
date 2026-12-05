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

import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #64: the unit tests of a module load the instrumented classes of every library on their runtime
 * classpath, so they need those libraries' baselines ([CrossModuleArtifacts.Channel.UNIT_TEST_BASELINE]). Without
 * them a library's coroutines ran as type defaults in a consumer's `test<Variant>UnitTest`.
 *
 * `java-library` projects stand in for Android libraries: what is under test is which published baselines the test
 * runtime classpath resolves, and that is the same Gradle resolution.
 */
class UnitTestBaselineScopeTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun build(vararg childNames: String): List<Project> {
    val root = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).withName("root").build()
    return childNames.map { ProjectBuilder.builder().withParent(root).withName(it).build() }
      .onEach { it.pluginManager.apply("java-library") }
  }

  private fun Project.dependsOnProject(configuration: String, path: String) =
    dependencies.add(configuration, dependencies.project(mapOf("path" to path)))

  /** What a library variant publishes: its own packaged baseline. */
  private fun Project.publishBaseline(): File {
    val out = layout.buildDirectory.dir("hotswan-v2/baseline/debug")
    val task = tasks.register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java) { it.outputDir.set(out) }
    CrossModuleArtifacts.publishUnitTestBaseline(this, "debug", task)
    return out.get().asFile
  }

  private fun Project.unitTestBaselines(): Set<File> =
    CrossModuleArtifacts.onClasspath(this, configurations.getByName("testRuntimeClasspath"), CrossModuleArtifacts.Channel.UNIT_TEST_BASELINE)
      .files

  @Test
  fun `a module's unit tests get the baselines of its libraries, transitive ones included, and no others`() {
    val (feature, lib, core, other) = build("feature", "lib", "core", "other")
    feature.dependsOnProject("implementation", ":lib")
    lib.dependsOnProject("implementation", ":core")
    listOf(feature, lib, core, other).forEach { (it as ProjectInternal).evaluate() }
    feature.publishBaseline()
    val libBaseline = lib.publishBaseline()
    val coreBaseline = core.publishBaseline()
    other.publishBaseline()

    assertEquals(setOf(libBaseline, coreBaseline), feature.unitTestBaselines())
    assertEquals(setOf(coreBaseline), lib.unitTestBaselines())
  }

  /** AGP puts the tested module on its own unit-test classpath; its baseline is already this task's own input. */
  @Test
  fun `the tested module's own baseline is not merged in a second time`() {
    val (feature, lib) = build("feature", "lib")
    feature.dependsOnProject("implementation", ":lib")
    feature.dependsOnProject("testRuntimeOnly", ":feature")
    listOf(feature, lib).forEach { (it as ProjectInternal).evaluate() }
    feature.publishBaseline()
    val libBaseline = lib.publishBaseline()

    assertEquals(setOf(libBaseline), feature.unitTestBaselines())
  }

  /**
   * A library with several Android variants publishes one baseline per variant, each with the attributes of that
   * variant's own `<variant>RuntimeElements`, so a consumer gets the variant its own classpath selects. The first
   * Android runtime elements of the module would hand `prodDebug` the attributes of `demoDebug`, and the lenient view
   * would then drop the library without a word.
   */
  @Test
  fun `each variant's baseline carries that variant's attributes, so a consumer gets its own flavor`() {
    val (feature, lib) = build("feature", "lib")
    feature.dependsOnProject("implementation", ":lib")
    listOf(feature, lib).forEach { (it as ProjectInternal).evaluate() }
    val flavor = Attribute.of("test.flavor", String::class.java)
    val platform = Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java)
    // What AGP creates per variant. A Usage no ordinary classpath asks for keeps them out of normal resolution here;
    // the baselines copy every other attribute.
    val baselines = listOf("demoDebug" to "demo", "prodDebug" to "prod").associate { (variant, flavorName) ->
      lib.configurations.create("${variant}RuntimeElements") { config ->
        config.isCanBeConsumed = true
        config.isCanBeResolved = false
        config.attributes.attribute(Usage.USAGE_ATTRIBUTE, lib.objects.named(Usage::class.java, "test-android-runtime"))
        config.attributes.attribute(flavor, flavorName)
        config.attributes.attribute(platform, "androidJvm")
      }
      val out = lib.layout.buildDirectory.dir("hotswan-v2/baseline/$variant")
      val task = lib.tasks.register("package${variant.replaceFirstChar { it.uppercase() }}InterpAssets", PackageInterpAssetsTask::class.java) {
        it.outputDir.set(out)
      }
      CrossModuleArtifacts.publishUnitTestBaseline(lib, variant, task)
      variant to out.get().asFile
    }
    feature.configurations.getByName("testRuntimeClasspath").attributes.attribute(flavor, "prod")

    assertEquals(setOf(baselines.getValue("prodDebug")), feature.unitTestBaselines())
  }

  /** The application's channel and this one never answer each other: the APK's packaging stays as it was. */
  @Test
  fun `a unit-test baseline does not reach the application's packaging`() {
    val (app, lib) = build("app", "lib")
    app.dependsOnProject("implementation", ":lib")
    listOf(app, lib).forEach { (it as ProjectInternal).evaluate() }
    lib.publishBaseline()

    val appBaselines = CrossModuleArtifacts.onClasspath(
      app,
      app.configurations.getByName("runtimeClasspath"),
      CrossModuleArtifacts.Channel.ANDROID_BASELINE,
    ).files
    assertEquals(emptySet<File>(), appBaselines)
    assertEquals("positive control: the same graph does resolve it for unit tests", 1, app.unitTestBaselines().size)
  }
}
