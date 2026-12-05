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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.aggregateCrossModuleExitRegistrars
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.crossModuleExitRegistrarArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosCrossModuleExitRegistrarArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosCrossModuleExitRegistrarsTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.parseExitRegistrarsJson
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the cross-module exit-registry aggregation the Gradle plugin performs for the iOS-sim entry
 * compile: parse each dependency module's `exit-registrars.json`, merge, de-dup and sort the fqNames, and
 * carry them to the pre-plugin's `crossModuleExitRegistrars` CLI option. Also pins the transitive
 * project-dependency enumeration ([collectDependencyProjectPaths]). These are the pure seams extracted
 * from `registerIosCrossModuleExitAggregation`, plus the aggregation task and the args provider
 * ([iosCrossModuleExitRegistrarArgs]); the `freeCompilerArgs` wiring itself needs a live KMP
 * `KotlinNativeTarget` (the harness limitation `IosSimulatorReloadGateTest` documents), so it is not
 * covered here.
 */
class CrossModuleExitRegistrarAggregationTest {

  // ---- 1. parseExitRegistrarsJson: the schema ExitRegistrarManifestWriter emits ----

  @Test fun `parses a plain JSON array of fqNames`() {
    val json = """
      [
        "com.example.core.registerCoreExits",
        "com.example.ui.registerUiExits"
      ]
    """.trimIndent()
    assertEquals(
      listOf("com.example.core.registerCoreExits", "com.example.ui.registerUiExits"),
      parseExitRegistrarsJson(json),
    )
  }

  @Test fun `empty array yields no fqNames`() {
    assertEquals(emptyList<String>(), parseExitRegistrarsJson("[]\n"))
  }

  @Test fun `null and blank inputs are tolerated`() {
    assertEquals(emptyList<String>(), parseExitRegistrarsJson(null))
    assertEquals(emptyList<String>(), parseExitRegistrarsJson("   "))
  }

  @Test fun `single-line array without whitespace parses`() {
    assertEquals(listOf("a.b.c"), parseExitRegistrarsJson("""["a.b.c"]"""))
  }

  // ---- 2. aggregateCrossModuleExitRegistrars: merge, dedup and sort across N deps ----

  @Test fun `aggregates de-duplicates and sorts across multiple dep manifests`() {
    val core = """["com.z.registerZExits", "com.a.registerAExits"]"""
    val ui = """["com.a.registerAExits", "com.m.registerMExits"]""" // com.a duplicated across deps
    val merged = aggregateCrossModuleExitRegistrars(listOf(core, ui))
    assertEquals(
      listOf("com.a.registerAExits", "com.m.registerMExits", "com.z.registerZExits"),
      merged,
    )
  }

  @Test fun `null blank and empty dep manifests contribute nothing`() {
    val merged = aggregateCrossModuleExitRegistrars(
      listOf(null, "   ", "[]\n", """["com.a.reg"]"""),
    )
    assertEquals(listOf("com.a.reg"), merged)
  }

  @Test fun `no dep manifests yields an empty aggregate`() {
    assertEquals(emptyList<String>(), aggregateCrossModuleExitRegistrars(emptyList()))
    assertEquals(emptyList<String>(), aggregateCrossModuleExitRegistrars(listOf(null, null)))
  }

  // ---- 3. crossModuleExitRegistrarArgs: the CLI-option tokens (empty when no fqName) ----

  @Test fun `no fqNames produce no compiler args (byte-identical to no aggregation)`() {
    assertEquals(emptyList<String>(), crossModuleExitRegistrarArgs(emptyList()))
  }

  @Test fun `a single fqName becomes one well-formed -P plugin-option pair`() {
    val args = crossModuleExitRegistrarArgs(listOf("com.a.reg"))
    assertEquals(
      listOf(
        "-P",
        "plugin:com.github.skydoves.compose.hotswan.compiler.pre:crossModuleExitRegistrars=com.a.reg",
      ),
      args,
    )
  }

  /**
   * Wire format: the Kotlin CLI comma-splits every `-P` value with a plain `split(",")` (no escaping), so
   * a `<key>=<fq1>,<fq2>` CSV parses as a well-formed option followed by a bare `<fq2>` token and aborts
   * every consumer iOS-sim compile (`e: Wrong plugin option format: null`) once a second dependency
   * registrar appears; and the option is single-occurrence, so one `-P` per fqName is rejected too
   * (`Multiple values are not allowed …`). The sound emission is exactly one occurrence joining all
   * fqNames with `';'` (which the CLI passes through intact and the pre-plugin's processOption splits
   * on), never a raw comma.
   */
  @Test fun `multiple fqNames emit exactly one comma-free occurrence joining all with semicolons`() {
    val args = crossModuleExitRegistrarArgs(listOf("com.a.reg", "com.b.reg", "com.c.reg"))
    assertEquals(
      listOf(
        "-P",
        "plugin:com.github.skydoves.compose.hotswan.compiler.pre:crossModuleExitRegistrars=" +
          "com.a.reg;com.b.reg;com.c.reg",
      ),
      args,
    )
    assertTrue("payload must never contain a raw comma", args.none { ',' in it })
  }

  // ---- 4. (removed) the configuration-time walk over other projects' configurations ----
  //
  // The dependency manifests now arrive as artifacts each module publishes and the entry resolves from its iOS
  // compile classpath (`IosResolvedGraphModuleSetTest`): isolated projects forbids reading another project's
  // configurations, which is all the walk did.

  // ---- 5. the aggregation task writes a file, and the args are read from it at query time ----
  //
  // A plain `project.provider { … }` has no producer, so the configuration cache stores it as a fixed
  // value evaluated at store time: a clean-then-build would bake 0 registrars (the dep JSONs do not
  // exist yet) and only the next build would inject them. [HotSwanIosCrossModuleExitRegistrarsTask] reads
  // the dependency manifests when it runs, after the dependency compiles, and the
  // [CrossModuleExitRegistrarAggregationSource] ValueSource renders its file when the compile queries its
  // args. Reading the args resolves nothing ([IosCrossModuleExitRegistrarReadTest]). The real CC
  // store/reuse round-trip needs a full build (TestKit) and is not covered here.

  private fun aggregationTask(project: org.gradle.api.Project): HotSwanIosCrossModuleExitRegistrarsTask =
    project.tasks.getByName(iosCrossModuleExitRegistrarsTaskName("iosSimulatorArm64"))
      as HotSwanIosCrossModuleExitRegistrarsTask

  @Test fun `args read what the aggregation wrote after the provider was built`() {
    val project = ProjectBuilder.builder().withName("entry").build()
    val coreJson = java.io.File(project.projectDir, "core/build/generated/hotswan-v2/exit-registrars.json")
    val uiJson = java.io.File(project.projectDir, "ui/build/generated/hotswan-v2/exit-registrars.json")
    val absentJson = java.io.File(project.projectDir, "empty/build/generated/hotswan-v2/exit-registrars.json")

    // Build the provider before any manifest exists: the clean-build ordering a store-time-fixed
    // provider gets wrong (it would bake an empty list here).
    val args = iosCrossModuleExitRegistrarArgs(
      project,
      "iosSimulatorArm64",
      project.files(coreJson, uiJson, absentJson),
    )

    // The dep compiles "run" (write their manifests) after the provider was built, then the aggregation…
    coreJson.parentFile.mkdirs()
    coreJson.writeText("""["com.z.registerZExits", "com.a.registerAExits"]""")
    uiJson.parentFile.mkdirs()
    uiJson.writeText("""["com.a.registerAExits", "com.m.registerMExits"]""")
    aggregationTask(project).aggregate()

    // …and the query (the entry compile's input fingerprinting) still sees them: merged, de-duped, sorted.
    assertEquals(
      listOf(
        "-P",
        "plugin:com.github.skydoves.compose.hotswan.compiler.pre:crossModuleExitRegistrars=" +
          "com.a.registerAExits;com.m.registerMExits;com.z.registerZExits",
      ),
      args.get(),
    )
  }

  @Test fun `no args when no dep manifest exists or the aggregation has not run (byte-identical compile)`() {
    val project = ProjectBuilder.builder().withName("entry2").build()
    val args = iosCrossModuleExitRegistrarArgs(
      project,
      "iosSimulatorArm64",
      project.files(
        java.io.File(project.projectDir, "a/build/generated/hotswan-v2/exit-registrars.json"),
        java.io.File(project.projectDir, "b/build/generated/hotswan-v2/exit-registrars.json"),
      ),
    )
    assertEquals("before the aggregation ever ran", emptyList<String>(), args.get())

    val other = ProjectBuilder.builder().withName("entry2b").build()
    val otherArgs = iosCrossModuleExitRegistrarArgs(
      other,
      "iosSimulatorArm64",
      other.files(java.io.File(other.projectDir, "a/build/generated/hotswan-v2/exit-registrars.json")),
    )
    aggregationTask(other).aggregate()
    assertEquals("after aggregating absent manifests", emptyList<String>(), otherArgs.get())
  }

  @Test fun `the aggregation tolerates a malformed dep manifest and keeps the healthy ones`() {
    val project = ProjectBuilder.builder().withName("entry3").build()
    val good = java.io.File(project.projectDir, "good/build/generated/hotswan-v2/exit-registrars.json")
    val bad = java.io.File(project.projectDir, "bad/build/generated/hotswan-v2/exit-registrars.json")
    good.parentFile.mkdirs()
    good.writeText("""["com.a.reg"]""")
    bad.parentFile.mkdirs()
    bad.writeText("not json at all")
    val args = iosCrossModuleExitRegistrarArgs(project, "iosSimulatorArm64", project.files(good, bad))
    aggregationTask(project).aggregate()
    assertEquals(
      listOf(
        "-P",
        "plugin:com.github.skydoves.compose.hotswan.compiler.pre:crossModuleExitRegistrars=com.a.reg",
      ),
      args.get(),
    )
  }
}
