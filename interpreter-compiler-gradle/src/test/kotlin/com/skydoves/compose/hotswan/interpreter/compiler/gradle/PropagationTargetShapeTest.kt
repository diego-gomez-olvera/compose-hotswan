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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.propagationAdmitsShape
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.registerPropagationTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Propagation must reach a pure-KMP Compose library.
 *
 * An iOS-only (or iOS+desktop) feature or design-system library, where a Compose Multiplatform iOS
 * product keeps its UI, carries no AGP plugin. Hooking only the two AGP library ids would leave it
 * without the plugin, the adapter pass and the op-stream manifest, with nothing warning about it.
 *
 * These tests drive Gradle's own `PluginManager`: the plugin ids are registered for the test JVM by
 * `src/test/resources/META-INF/gradle-plugins/<id>.properties` over the no-op [FakeAndroidBasePlugin]
 * and friends, because the real KGP/AGP plugins are `compileOnly` here (see `InterpreterDebugOnlyTest`).
 * What is exercised is HotSwan's own decision (which shapes are hooked, and what the Compose gate
 * refuses), not KGP's or AGP's behaviour.
 */
class PropagationTargetShapeTest {

  private fun newProject(): Project = ProjectBuilder.builder().build()

  /** Applies [ids] in order and answers how many times propagation would apply the plugin. */
  private fun propagationApplyCount(vararg ids: String): Int {
    val sub = newProject()
    var applied = 0
    registerPropagationTarget(sub) { applied++ }
    ids.forEach { sub.pluginManager.apply(it) }
    return applied
  }

  // ---------------------------------------------------------------------------------------------
  // A pure-KMP Compose library, the module an iOS product's UI actually lives in.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun `a pure-KMP Compose library — no AGP anywhere — is handed the plugin`() {
    assertEquals(
      "an iOS-only / iOS+desktop feature module carries no AGP plugin, and propagation " +
        "must still reach it",
      1,
      propagationApplyCount(KMP, COMPOSE),
    )
  }

  @Test
  fun `the same module is reached whichever order its own plugins block applies them`() {
    // Gradle replays plugin-apply events to listeners registered later, and the shape gate must not
    // depend on the consumer's `plugins { }` ordering.
    assertEquals(1, propagationApplyCount(COMPOSE, KMP))
  }

  @Test
  fun `it is handed the plugin exactly once, not once per shape it matches`() {
    // Belt and braces for the production `hasPlugin(...)` guard: the shape list must not double-fire.
    assertEquals(1, propagationApplyCount(KMP, COMPOSE, KMP))
  }

  // ---------------------------------------------------------------------------------------------
  // Negative cases: modules propagation must not reach.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun `NEGATIVE — a pure-KMP module WITHOUT Compose is never handed the plugin`() {
    // `:core:data`, `:core:model` without Compose, `:network`... There is nothing to rewrite there, and
    // applying anyway is not harmless: the no-Compose skip means `interpreter-runtime` is never added
    // while KGP still enrols the compiler plugin, so the dispatch rewrite fails the module's compile.
    assertEquals(0, propagationApplyCount(KMP))
  }

  @Test
  fun `NEGATIVE — an Android library WITHOUT Compose is never handed the plugin`() {
    assertEquals(0, propagationApplyCount(ANDROID_LIBRARY))
    assertEquals(0, propagationApplyCount(ANDROID_KMP_LIBRARY))
  }

  @Test
  fun `NEGATIVE — a module with no plugins at all is never handed the plugin`() {
    assertEquals(0, propagationApplyCount())
  }

  @Test
  fun `NEGATIVE — a sibling Android APP module is still not instrumented by someone else's propagation`() {
    // The KMP entry must not become a back door into `com.android.application`: HotSwan would floor
    // its minSdk and rewrite its variants without the user having asked for it on that module.
    assertEquals(0, propagationApplyCount(ANDROID_APPLICATION, COMPOSE))
    assertEquals(0, propagationApplyCount(ANDROID_APPLICATION, KMP, COMPOSE))
  }

  // ---------------------------------------------------------------------------------------------
  // The shapes that already worked must keep working, and keep being handled by their own entry.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun `a classic Android Compose library is still handed the plugin, exactly once`() {
    // A typical `:feature:*` or `:core:designsystem` module.
    assertEquals(1, propagationApplyCount(ANDROID_LIBRARY, COMPOSE))
    // ...and the AGP-8 KMP shape (`com.android.library` + kotlin-multiplatform) matches two entries
    // but is admitted by one: the KMP entry stands down for anything carrying AGP.
    assertEquals(1, propagationApplyCount(ANDROID_LIBRARY, KMP, COMPOSE))
  }

  @Test
  fun `an AGP-KMP Compose library is still handed the plugin, exactly once`() {
    // A shared UI or `:feature:*` module built with AGP-KMP + KMP + Compose.
    assertEquals(1, propagationApplyCount(ANDROID_KMP_LIBRARY, COMPOSE))
    assertEquals(1, propagationApplyCount(ANDROID_KMP_LIBRARY, KMP, COMPOSE))
  }

  // ---------------------------------------------------------------------------------------------
  // The table the settings plugin's copy of this rule replays too.
  // ---------------------------------------------------------------------------------------------

  /**
   * The settings plugin cannot load this class, so it carries its own copy of the rule
   * (`ComposeLibraryShapes`). Both replay `testdata/compose-library-shapes.txt`: a rule changed on one side
   * only turns that side's test red.
   */
  @Test
  fun `every row of the shared Compose library table gets its verdict`() {
    val rows = composeLibraryShapeTable()
    assertTrue("arrange: the table must hold both verdicts, got ${rows.size} rows", rows.any { it.first } && rows.any { !it.first })
    val wrong = rows.filter { (handed, ids) -> (propagationApplyCount(*ids.toTypedArray()) > 0) != handed }
    assertEquals("rows whose verdict differs from the table", emptyList<Pair<Boolean, List<String>>>(), wrong)
  }

  @Test
  fun `the isolated-projects warning hands out the settings plugin line with this version`() {
    val message = InterpreterCompilerGradlePlugin.isolatedProjectsWithoutSettingsPluginWarning(":app", "9.9.9")
    assertTrue(message, ":app" in message)
    assertTrue(message, "settings.gradle.kts" in message)
    assertTrue(message, "id(\"com.github.skydoves.compose.hotswan.settings\") version \"9.9.9\"" in message)
  }

  /**
   * The note is the one place a `-q` reload shows why an edit elsewhere did nothing, so every reload task of the app
   * module carries it: the Android or desktop `no-classes` line and the iOS zero-update note alike.
   */
  @Test
  fun `an app module under isolated projects without the settings plugin notes it on every reload task`() {
    val project = newProject()
    val reload = project.tasks.register("hotReloadDebug", HotReloadTask::class.java)
    val ios = project.tasks.register("hotswanReloadIosSimulatorArm64", HotReloadIosTask::class.java)

    markIsolatedWithoutSettingsPlugin(project)
    val registeredLater = project.tasks.register("hotReloadRelease", HotReloadTask::class.java)

    for (task in listOf(reload, registeredLater)) {
      assertEquals(task.name, LateModulesNote.isolatedProjects(HotswanBuildConfig.VERSION), task.get().handOffNote.get())
    }
    val iosNote = ios.get().handOffNote.get()
    assertTrue(iosNote, iosNote.startsWith("hot reload is OFF for every module that does not apply HotSwan itself"))
    assertTrue(iosNote, "com.github.skydoves.compose.hotswan.settings" in iosNote)
  }

  @Test
  fun `a settings plugin of another version is named with the line that aligns it`() {
    assertEquals(null, settingsPluginVersionSkew(null, "2.4.0"))
    assertEquals(null, settingsPluginVersionSkew("2.4.0", "2.4.0"))
    assertEquals("a version the settings jar could not read is not a skew", null, settingsPluginVersionSkew("unknown", "2.4.0"))
    val message = settingsPluginVersionSkew("2.3.9", "2.4.0").orEmpty()
    assertTrue(message, "2.3.9" in message && "id(\"com.github.skydoves.compose.hotswan.settings\") version \"2.4.0\"" in message)
  }

  private fun composeLibraryShapeTable(): List<Pair<Boolean, List<String>>> {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var table: java.io.File? = null
    while (dir != null && table == null) {
      table = java.io.File(dir, "testdata/compose-library-shapes.txt").takeIf { it.isFile }
      dir = dir.parentFile
    }
    return (table ?: error("testdata/compose-library-shapes.txt not found above ${System.getProperty("user.dir")}"))
      .readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
      .map { line ->
        val cells = line.split(Regex("\\s+"))
        check(cells[0] == "1" || cells[0] == "0") { "a row must start with 1 or 0: $line" }
        (cells[0] == "1") to cells.drop(1)
      }
  }

  // ---------------------------------------------------------------------------------------------
  // The pure rule behind the wiring.
  // ---------------------------------------------------------------------------------------------

  @Test
  fun `the KMP entry admits only a module with no AGP plugin`() {
    assertTrue(propagationAdmitsShape(KMP, hasAndroidPlugin = false))
    assertFalse(
      "a module AGP identifies keeps the decision the AGP entry makes",
      propagationAdmitsShape(KMP, hasAndroidPlugin = true),
    )
  }

  @Test
  fun `the two AGP entries admit unconditionally, exactly as they did before`() {
    listOf(ANDROID_LIBRARY, ANDROID_KMP_LIBRARY).forEach { id ->
      assertTrue(id, propagationAdmitsShape(id, hasAndroidPlugin = true))
      assertTrue(id, propagationAdmitsShape(id, hasAndroidPlugin = false))
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The marker that tells a newly-reached module it is not a lone island.
  // ---------------------------------------------------------------------------------------------

  /**
   * The propagated-module marker must be written before the apply, not after it.
   *
   * The marker is read inside `apply()` via `plugins.withId(kotlin-multiplatform)` and
   * `whenEvaluated`, and `whenEvaluated` runs inline on an already-evaluated project, which is the
   * normal case for propagation. A marker written after the apply lets a module propagation just
   * reached print the "instrumented this module only" warning, the opposite of what happened.
   *
   * Pinned against the source because reproducing it needs a real KMP project with iOS targets and
   * this module's test JVM has no KGP ([InterpreterDebugOnlyTest] documents that harness limit).
   */
  @Test
  fun `the propagated marker is written before the apply that can read it`() {
    val code = pluginSourceWithoutComments()
    val marker = code.indexOf("extraProperties.set(PROPAGATED_MARKER, true)")
    val apply = code.indexOf("sub.pluginManager.apply(InterpreterCompilerGradlePlugin::class.java)")
    assertTrue("both statements must still exist — marker=$marker apply=$apply", marker > 0 && apply > 0)
    assertTrue(
      "apply() reads the marker synchronously on an already-evaluated subproject, so a marker " +
        "written after it cannot suppress the lone-island warning it exists to suppress",
      marker < apply,
    )
  }

  /** The plugin source with comments removed, so a KDoc cannot stand in for the wiring. */
  private fun pluginSourceWithoutComments(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    var source: java.io.File? = null
    while (dir != null && source == null) {
      source = java.io.File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: java.io.File(dir, "interpreter-compiler-gradle/" + PLUGIN_SOURCE_REL).takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("InterpreterCompilerGradlePlugin.kt not found from ${System.getProperty("user.dir")}", source != null)
    return source!!.readLines()
      .filterNot { line ->
        val trimmed = line.trimStart()
        trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
      }
      .joinToString("\n")
  }

  private companion object {
    const val KMP = "org.jetbrains.kotlin.multiplatform"
    const val COMPOSE = "org.jetbrains.kotlin.plugin.compose"
    const val ANDROID_LIBRARY = "com.android.library"
    const val ANDROID_KMP_LIBRARY = "com.android.kotlin.multiplatform.library"
    const val ANDROID_APPLICATION = "com.android.application"
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
  }
}

/**
 * No-op stand-ins for the consumer plugins this module compiles against but never has at test
 * runtime (`compileOnly` AGP + KGP). Registered under the real ids by
 * `src/test/resources/META-INF/gradle-plugins/<id>.properties` so `pluginManager.withPlugin(id)`, the
 * mechanism propagation is built on, can be exercised for real. The two AGP shapes that apply the
 * `com.android.base` umbrella in production do so here too, because that is the plugin HotSwan reads
 * to answer "is there AGP on this module".
 */
internal class FakeAndroidBasePlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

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

/** AGP-KMP's `androidLibrary { }` plugin, which does not apply the `com.android.base` umbrella. */
internal class FakeAndroidKmpLibraryPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

internal class FakeKotlinMultiplatformPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}

internal class FakeComposeCompilerPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}
