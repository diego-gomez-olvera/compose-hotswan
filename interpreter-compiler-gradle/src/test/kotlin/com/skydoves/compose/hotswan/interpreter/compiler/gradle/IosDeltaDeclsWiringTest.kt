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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_IOS_DELTA_DECLS
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_IOS_DYNAMIC_CACHE
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveDeltaInstallDecls
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosDeltaAutoDerivationEnabled
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The derived set reaches both readers, and exactly one door is ever open.
 *
 * The app module's compile and the delta task must be told the same thing. Here the two are told it
 * through different doors (the manual value eagerly, the derived value lazily), so the property is
 * stated as the arithmetic it actually is, and a mutation to either side breaks it:
 *
 * ```
 * whatTheDeltaTaskCarries == whatTheCompileWasToldEagerly + whatTheCompileWasToldLazily
 * ```
 */
class IosDeltaDeclsWiringTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private val fastTask = "hotswanReloadIosSimulatorArm64Fast"

  private fun projectWithDerivableEdit(
    name: String,
    dynamicCache: Boolean = true,
    manual: String? = null,
    requestFast: Boolean = true,
  ): Project {
    val dir = tmp.newFolder(name)
    val properties = buildString {
      // Written explicitly in both directions: the topology defaults to on, so a helper that expressed
      // `dynamicCache = false` by writing nothing would silently test the on path.
      append("$PROP_IOS_DYNAMIC_CACHE=$dynamicCache\n")
      if (manual != null) append("$PROP_IOS_DELTA_DECLS=$manual\n")
    }
    if (properties.isNotEmpty()) File(dir, "gradle.properties").writeText(properties)

    val source = File(dir, "Screen.kt")
    source.writeText(
      """
      package org.example

      @Composable
      fun Home(title: String) {
      }
      """.trimIndent(),
    )
    val generated = File(dir, "build/generated/hotswan-v2").apply { mkdirs() }
    // A stamp whose recorded fingerprint does not match the file on disk, i.e. the developer just saved.
    File(generated, "op-stream-manifest.json").writeText(
      """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok","sources":""" +
        """[{"path":"${source.absolutePath}","fp":"stale"}]},"composables":[],"reloadableDecls":[]}""",
    )
    File(generated, "op-stream-adapter-subjects.json")
      .writeText("""["org.example.Home(kotlin.String)"]""")

    val project = ProjectBuilder.builder().withProjectDir(dir).build()
    if (requestFast) project.gradle.startParameter.setTaskNames(listOf(":x:$fastTask"))
    return project
  }

  private fun manualOf(project: Project) =
    project.providers.gradleProperty(PROP_IOS_DELTA_DECLS)

  /**
   * The `freeCompilerArgs` the app module's iOS-sim compile really receives: the eager half (which
   * carries `-PhotswanIosDeltaDecls` when it is set) plus the lazy half (the derived set).
   */
  private fun compilerArgsOf(project: Project, auto: List<String>): List<String> {
    val eager = InterpreterCompilerGradlePlugin.nativeHotReloadCompilerArgs(
      m0PrologueEnabled = false,
      m1AdapterEnabled = true,
      reloadAdapterBlanketEnabled = true,
      literalPatchingEnabled = false,
      deltaInstallDecls = effectiveDeltaInstallDecls(project, isIosSim = true),
      promoteFileLocalRefs = true,
    )
    return eager + IosDeltaEntry.installDeclsOption(pluginIdOf(eager), auto)
  }

  /**
   * The compiler-plugin id both halves must use, taken from the eager half rather than hard-coded: the
   * two doors put their option under one id or the delta task's reader finds only one of them, and a
   * literal here would hide exactly that.
   */
  private fun pluginIdOf(eager: List<String>): String =
    eager.first { it.startsWith("plugin:") }.removePrefix("plugin:").substringBefore(':')

  /** What the delta task reads back off those args: the only reader there is. */
  private fun declsTheDeltaTaskWouldSee(project: Project, auto: List<String>): List<String> {
    val args = compilerArgsOf(project, auto)
    return IosDeltaEntry.declsFromCompilerArgs(args, pluginIdOf(args))
  }

  @Test
  fun `with nobody typing anything the set is derived, and both readers get it`() {
    val project = projectWithDerivableEdit("auto")
    val enabled = iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64")
    assertTrue(enabled)

    val auto = iosDeltaAutoDeclsProvider(project, manualOf(project), enabled).get()
    assertEquals(listOf("org.example.Home(kotlin.String)"), auto)

    // The join, stated as what the delta task actually does: it inverts the compile's own args. So the
    // set it carries is a function of the two doors rather than a second reading of either.
    assertEquals(listOf("org.example.Home(kotlin.String)"), declsTheDeltaTaskWouldSee(project, auto))
  }

  @Test
  fun `an explicit value wins and SUPPRESSES the derivation, so the option is never added twice`() {
    // Not `orElse` on the derived side: a developer naming one declaration must not silently also get
    // every other declaration in that file, and the eager path has already put the manual value on the
    // command line.
    val project = projectWithDerivableEdit("manual", manual = "o.p.Q(kotlin.Int)")
    val enabled = iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64")

    val auto = iosDeltaAutoDeclsProvider(project, manualOf(project), enabled).get()

    assertEquals(emptyList<String>(), auto)
    assertEquals(listOf("o.p.Q(kotlin.Int)"), declsTheDeltaTaskWouldSee(project, auto))
    // Exactly one door: the option appears on the command line once, never twice.
    val args = compilerArgsOf(project, auto)
    assertEquals(1, args.count { it.contains(":${IosDeltaEntry.OPTION_KEY}=") })
  }

  @Test
  fun `the dynamic-cache flag is a door and the derivation is behind it`() {
    val project = projectWithDerivableEdit("noflag", dynamicCache = false)
    assertFalse(iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64"))
    assertEquals(
      emptyList<String>(),
      iosDeltaAutoDeclsProvider(project, manualOf(project), autoDerivationEnabled = false).get(),
    )
  }

  @Test
  fun `a non-simulator target never derives, so the shipping klib carries no install entry`() {
    val project = projectWithDerivableEdit("device")
    assertFalse(iosDeltaAutoDerivationEnabled(project, isIosSim = false, targetName = "iosArm64"))
  }

  @Test
  fun `an ordinary app build derives nothing even with the flag on`() {
    // The compile task the derived argument lands on is in every graph, so without the request check an
    // Xcode build would generate a dev-only install entry into the framework that ships.
    val project = projectWithDerivableEdit("xcode", requestFast = false)
    project.gradle.startParameter.setTaskNames(listOf(":app:shared:embedAndSignAppleFrameworkForXcode"))
    assertFalse(iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64"))
  }

  @Test
  fun `a module whose own sources did not move derives nothing, which is why it stays UP-TO-DATE`() {
    // A project-wide `-PhotswanIosDeltaDecls` change re-runs every dependency module's compile. A
    // per-module derivation answers empty for a module whose sources did not move, so its compiler args
    // never change.
    val dir = tmp.newFolder("untouched")
    File(dir, "gradle.properties").writeText("$PROP_IOS_DYNAMIC_CACHE=true\n")
    val source = File(dir, "Screen.kt")
    source.writeText("package org.example\nfun Home(title: String) {\n}\n")
    val generated = File(dir, "build/generated/hotswan-v2").apply { mkdirs() }
    val fp = EmittedClassFingerprint.hash(source.readBytes())
    File(generated, "op-stream-manifest.json").writeText(
      """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok","sources":""" +
        """[{"path":"${source.absolutePath}","fp":"$fp"}]},"composables":[],"reloadableDecls":[]}""",
    )
    File(generated, "op-stream-adapter-subjects.json")
      .writeText("""["org.example.Home(kotlin.String)"]""")
    val project = ProjectBuilder.builder().withProjectDir(dir).build()
    project.gradle.startParameter.setTaskNames(listOf(":x:$fastTask"))

    assertEquals(
      emptyList<String>(),
      iosDeltaAutoDeclsProvider(
        project,
        manualOf(project),
        iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64"),
      ).get(),
    )
  }

  @Test
  fun `with no artifacts on disk at all the derivation is empty rather than throwing`() {
    // A module that has never been compiled. The delta task's own named refusal is what the developer
    // sees; what must not happen is a configuration failure on the inner loop.
    val dir = tmp.newFolder("virgin")
    File(dir, "gradle.properties").writeText("$PROP_IOS_DYNAMIC_CACHE=true\n")
    val project = ProjectBuilder.builder().withProjectDir(dir).build()
    project.gradle.startParameter.setTaskNames(listOf(":x:$fastTask"))
    assertEquals(
      emptyList<String>(),
      iosDeltaAutoDeclsProvider(
        project,
        manualOf(project),
        iosDeltaAutoDerivationEnabled(project, isIosSim = true, targetName = "iosSimulatorArm64"),
      ).get(),
    )
  }

  @Test
  fun `the derivation is wired into the compile LAZILY, which is what keeps the configuration cache`() {
    // Source-level, and it is the one claim no in-process fixture in this module can make: KGP is
    // `compileOnly` here, so `apply(Project)` with a live KotlinNativeTarget cannot run. What is pinned
    // is that the auto set reaches `freeCompilerArgs` as a provider (`addAll(provider.map { … })`) and
    // never as a resolved list: an eager `providers.gradleProperty` read invalidates the configuration
    // cache on every different value, while a value source used only as a task input does not.
    val plugin = File(
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle",
      "InterpreterCompilerGradlePlugin.kt",
    ).readText()
    assertTrue(
      "the auto set must reach freeCompilerArgs through iosDeltaAutoDeclsProvider",
      plugin.contains("iosDeltaAutoDeclsProvider("),
    )
    assertTrue(
      "and it must be mapped into the option lazily, not resolved at configuration time",
      Regex("""iosDeltaAutoDeclsProvider\([^)]*\)[\s\S]{0,400}?\)\.map \{ IosDeltaEntry\.installDeclsOption\(""")
        .containsMatchIn(plugin),
    )
    assertFalse(
      "the auto provider must never be .get()/.orNull'd during configuration",
      Regex("""iosDeltaAutoDeclsProvider\([\s\S]{0,400}?\)\.(get|orNull)\b""").containsMatchIn(plugin),
    )
  }

  @Test
  fun `the delta task reads back exactly what the compiler was told, commas included`() {
    // The delta task does not re-derive; it inverts the option. A key with two parameters travels
    // percent-escaped (`-P` splits on `,`), so the inverse has to unescape or the delta would be built
    // for a key the entry does not contain.
    val decls = listOf(
      "com.example.app.App(com.example.app.di.AppGraph,kotlin.Function1)",
      "o.p.Q()",
    )
    val args = IosDeltaEntry.installDeclsOption("x.y", decls)
    assertEquals(decls, IosDeltaEntry.declsFromCompilerArgs(args, "x.y"))
    // A compile that was told nothing yields nothing: the fail-closed direction.
    assertEquals(emptyList<String>(), IosDeltaEntry.declsFromCompilerArgs(listOf("-Xfoo"), "x.y"))
    // Another plugin's option of the same name is not ours.
    assertEquals(emptyList<String>(), IosDeltaEntry.declsFromCompilerArgs(args, "other.plugin"))
  }
}
