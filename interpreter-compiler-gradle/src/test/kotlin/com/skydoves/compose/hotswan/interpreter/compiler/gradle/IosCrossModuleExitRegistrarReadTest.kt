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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.crossModuleExitRegistrarArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosCrossModuleExitRegistrarArgs
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosCrossModuleExitRegistrarsTaskName
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.staleCrossModuleExitRegistrarsWarning
import org.gradle.api.artifacts.Configuration
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Issue #62: the cross-module exit registrar args an iOS simulator `main` compile carries must be readable during
 * configuration without resolving a dependency graph.
 *
 * KGP makes a compile task's `compilerOptions` the compilation's own, and every framework link task takes them as
 * the value of its `freeCompilerArgs` before adding its own. SKIE reads a framework's `freeCompilerArgs` in a KGP
 * lifecycle stage and appends to them from an `afterResolve` hook on the iOS compile classpath. When reading HotSwan's
 * args resolved that classpath, the hook appended to the very list being read and configuration failed with a
 * `ConcurrentModificationException`. The fixture rebuilds that chain from Gradle types alone (a live
 * `KotlinNativeTarget` cannot be built in this test JVM, see [IosSimulatorReloadGateTest]).
 */
class IosCrossModuleExitRegistrarReadTest {

  @Test fun `reading the link args during configuration resolves nothing and survives a hook that appends to them`() {
    val project = ProjectBuilder.builder().withName("entry").build()
    val classpath = project.configurations.create("iosSimulatorArm64CompileKlibraries") {
      it.isCanBeConsumed = false
      it.isCanBeResolved = true
    }
    // The production shape of `iosDependencyManifests`.
    val manifests = project.files(CrossModuleArtifacts.iosManifestsOnClasspath(project, classpath))
      .filter { it.name == "exit-registrars.json" }

    val compileArgs = project.objects.listProperty(String::class.java)
    compileArgs.add("-Xcompile-only")
    compileArgs.addAll(iosCrossModuleExitRegistrarArgs(project, "iosSimulatorArm64", manifests))
    // KGP's `createLinkTask`: the compilation's args as the value, then the link's own.
    val linkArgs = project.objects.listProperty(String::class.java)
    linkArgs.value(compileArgs)
    linkArgs.addAll(project.provider { listOf("-Xlink-only") })

    // SKIE's `addDependencyOnSkieRuntime`: on resolution of the compile classpath, append to the link args.
    var resolutions = 0
    classpath.incoming.afterResolve {
      resolutions++
      linkArgs.addAll("-Xskie-runtime")
    }

    // SKIE's `ConfigureMinOsVersions`: read the framework's `freeCompilerArgs` during configuration.
    val read = linkArgs.get()

    assertEquals("reading the args must not resolve the iOS compile classpath", 0, resolutions)
    assertEquals(Configuration.State.UNRESOLVED, classpath.state)
    assertEquals(listOf("-Xcompile-only", "-Xlink-only"), read)

    // Positive control: in this JVM the hook does fire on resolution, so the zero above is a measurement.
    classpath.resolve()
    assertEquals(1, resolutions)
    assertEquals(listOf("-Xcompile-only", "-Xlink-only", "-Xskie-runtime"), linkArgs.get())
  }

  /**
   * The edge that makes the compile see this build's registrars: without it the args are read before the task
   * writes them, and every project compiles one build behind. A live `KotlinNativeTarget` is out of reach here, so
   * the wiring is pinned in the source, as [IosDynamicCacheWiringTest] does.
   */
  @Test fun `the iOS simulator main compile depends on the aggregation task whose file its args read`() {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("InterpreterCompilerGradlePlugin.kt not found", source != null)
    val code = source!!.readLines()
      .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
      .joinToString(" ")
      .replace(Regex("""\s+"""), " ")
    val from = code.indexOf("private fun registerIosCrossModuleExitAggregation(")
    assertTrue(from > 0)
    val body = code.substring(from, code.indexOf("private fun iosDependencyManifests(", from))
    assertTrue(
      body,
      body.contains("val crossModuleArgs = iosCrossModuleExitRegistrarArgs(project, target.name, manifestFiles)") &&
        body.contains("val aggregation = iosCrossModuleExitRegistrarsTaskName(target.name)") &&
        body.contains(
          "compilation.compileTaskProvider.configure { task -> task.dependsOn(aggregation) " +
            "(task as? org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>) " +
            "?.compilerOptions?.freeCompilerArgs?.addAll(crossModuleArgs)",
        ),
    )
  }

  @Test fun `the aggregation reports a compile whose args were fixed before it ran, and only then`() {
    val project = ProjectBuilder.builder().withName("entry").build()
    val manifest = File(project.projectDir, "dep/build/generated/hotswan-v2/exit-registrars.json")
    manifest.parentFile.mkdirs()
    manifest.writeText("""["com.dep.registerDepExits"]""")
    val args = iosCrossModuleExitRegistrarArgs(project, "iosSimulatorArm64", project.files(manifest))
    val task = project.tasks.getByName(iosCrossModuleExitRegistrarsTaskName("iosSimulatorArm64"))
      as HotSwanIosCrossModuleExitRegistrarsTask

    // Another plugin reads the args during configuration, before the task ever ran (a clean build).
    assertEquals(emptyList<String>(), args.get())
    task.aggregate()
    val expected = crossModuleExitRegistrarArgs(listOf("com.dep.registerDepExits"))
    assertEquals("the read fixed the value for this build", emptyList<String>(), task.compileArgs.get())
    assertNotNull(staleCrossModuleExitRegistrarsWarning(task.path, task.compileArgs.get(), expected))

    // Unread until the task ran: the compile picks up this run's file, so there is nothing to report.
    val fresh = ProjectBuilder.builder().withName("entry2").build()
    val freshArgs = iosCrossModuleExitRegistrarArgs(fresh, "iosSimulatorArm64", fresh.files(manifest))
    val freshTask = fresh.tasks.getByName(iosCrossModuleExitRegistrarsTaskName("iosSimulatorArm64"))
      as HotSwanIosCrossModuleExitRegistrarsTask
    freshTask.aggregate()
    assertEquals(expected, freshArgs.get())
    assertNull(staleCrossModuleExitRegistrarsWarning(freshTask.path, freshTask.compileArgs.get(), expected))
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"
  }
}
