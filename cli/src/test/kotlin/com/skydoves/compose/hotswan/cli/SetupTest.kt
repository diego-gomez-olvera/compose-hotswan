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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SetupTest {

  @get:Rule
  val tmp = TemporaryFolder()

  // ── BuildScripts ──────────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun blocksSkipBracesInStringsAndComments() {
    val text = """
      |val s = "plugins { not a block }" // plugins {
      |val lone = "{" + '}'.toString() + "{"
      |/* plugins { */
      |plugins {
      |  id("a") // }
      |  id("b")
      |}
      |android { defaultConfig { } }
    """.trimMargin()
    val names = BuildScripts.blocks(text).map { it.name }
    assertEquals(listOf("plugins", "android"), names)
    val plugins = BuildScripts.find(text, "plugins")!!
    assertTrue(BuildScripts.body(text, plugins).contains("id(\"b\")"))
    assertNull(BuildScripts.find(text, "defaultConfig"))
    assertEquals("defaultConfig", BuildScripts.find(text, "defaultConfig", BuildScripts.find(text, "android"))?.name)
  }

  @Test
  fun insertIntoKeepsTheBlockIndentation() {
    val four = "plugins {\n    alias(libs.plugins.android.application)\n}\n"
    assertEquals(
      "plugins {\n    alias(libs.plugins.android.application)\n    alias(x)\n}\n",
      BuildScripts.insertInto(four, BuildScripts.find(four, "plugins")!!, "alias(x)"),
    )
    val two = "plugins {\n  id(\"a\")\n}\n"
    assertEquals("plugins {\n  id(\"a\")\n  alias(x)\n}\n", BuildScripts.insertInto(two, BuildScripts.find(two, "plugins")!!, "alias(x)"))
  }

  @Test
  fun insertIntoOpensAOneLineBlockAndAClosingLineWithContent() {
    val oneLine = "plugins { id(\"a\") }\n"
    assertEquals(
      "plugins {\n    id(\"a\")\n    alias(x)\n}\n",
      BuildScripts.insertInto(oneLine, BuildScripts.find(oneLine, "plugins")!!, "alias(x)"),
    )
    val trailing = "plugins {\n  id(\"a\") }\n"
    assertEquals(
      "plugins {\n  id(\"a\")\n  alias(x)\n}\n",
      BuildScripts.insertInto(trailing, BuildScripts.find(trailing, "plugins")!!, "alias(x)"),
    )
  }

  @Test
  fun insertTopLevelGoesAfterImportsAndNamedBlocks() {
    val text = "import foo.Bar\n\nbuildscript {\n  repositories { google() }\n}\n\nallprojects { }\n"
    val out = BuildScripts.insertTopLevel(text, "plugins {\n  id(\"x\")\n}", after = listOf("buildscript"))
    assertEquals("import foo.Bar\n\nbuildscript {\n  repositories { google() }\n}\n\nplugins {\n  id(\"x\")\n}\n\nallprojects { }\n", out)
    val noBlocks = BuildScripts.insertTopLevel("// header\nimport a.B\nrootProject.name = \"x\"\n", "pluginManagement {\n}")
    assertEquals("// header\nimport a.B\n\npluginManagement {\n}\n\nrootProject.name = \"x\"\n", noBlocks)
    assertEquals("plugins {\n}\n", BuildScripts.insertTopLevel("", "plugins {\n}"))
  }

  @Test
  fun diffListsAddedAndRemovedLines() {
    assertEquals(LineDiff(listOf(2 to "b", 4 to "d"), emptyList()), BuildScripts.diff("a\nc\n", "a\nb\nc\nd\n"))
    // A rewritten line shows as removed and added, and the lines after it stay unchanged.
    val d = BuildScripts.diff("plugins { id(\"a\") }\n\nandroid { }\n", "plugins {\n    id(\"a\")\n    alias(x)\n}\n\nandroid { }\n")
    assertEquals(listOf(1 to "plugins { id(\"a\") }"), d.removed)
    assertEquals(listOf("plugins {", "    id(\"a\")", "    alias(x)", "}"), d.added.map { it.second })
  }

  @Test
  fun tomlEditsAppendToTheirTables() {
    val toml = "[versions]\nkotlin = \"2.3.21\"\n\n[libraries]\nx = { module = \"a:b\" }\n"
    val withVersion = BuildScripts.tomlAppend(toml, "versions", "hotswan = \"2.4.0\"")
    assertEquals("[versions]\nkotlin = \"2.3.21\"\nhotswan = \"2.4.0\"\n\n[libraries]\nx = { module = \"a:b\" }\n", withVersion)
    val withPlugins = BuildScripts.tomlAppend(withVersion, "plugins", "hs = { id = \"p\" }")
    assertTrue(withPlugins.endsWith("x = { module = \"a:b\" }\n\n[plugins]\nhs = { id = \"p\" }\n"))
    assertEquals("2.4.0", BuildScripts.tomlString(withPlugins, "versions", "hotswan"))
    assertEquals("hs", BuildScripts.tomlLineMentioning(withPlugins, "plugins", "\"p\"")?.let(BuildScripts::tomlKey))
    assertEquals("libs.plugins.hotswan.compiler", BuildScripts.pluginAccessor("hotswan-compiler"))
  }

  // ── SetupPlanner ──────────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun catalogProjectGetsTheCatalogRootAndModuleEdits() {
    val p = project(catalog = CATALOG)
    val plan = planner(p, p.model()).plan(null)
    assertEquals(listOf(":app"), plan.modules.map { it.path })
    assertEquals(
      "[versions]\nkotlin = \"2.3.21\"\nhotswan = \"2.4.0\"\n\n[plugins]\nandroid-application = { id = \"com.android.application\", version = \"8.13.0\" }\n" +
        "hotswan-compiler = { id = \"com.github.skydoves.compose.hotswan.compiler\", version.ref = \"hotswan\" }\n",
      plan.after(p.root, "gradle/libs.versions.toml"),
    )
    assertEquals(
      "plugins {\n    alias(libs.plugins.android.application) apply false\n    alias(libs.plugins.hotswan.compiler) apply false\n}\n",
      plan.after(p.root, "build.gradle.kts"),
    )
    assertEquals(
      "plugins {\n    alias(libs.plugins.android.application)\n    alias(libs.plugins.kotlin.compose)\n    alias(libs.plugins.hotswan.compiler)\n}\n\nandroid { }\n",
      plan.after(p.root, "app/build.gradle.kts"),
    )
    assertNull("settings already lists mavenCentral()", plan.edits.firstOrNull { it.file.name.startsWith("settings") })
    assertFalse(plan.isolatedProjects)
  }

  @Test
  fun planningAgainAfterApplyChangesNothing() {
    val p = project(catalog = CATALOG)
    for (edit in planner(p, p.model()).plan(null).edits) edit.file.writeText(edit.after)
    // Gradle applies it now, which is what the model says after `--apply` reads the build again.
    val again = planner(p, p.model(hotswan = true)).plan(null)
    assertEquals(emptyList<String>(), again.edits.map { it.file.name })
    assertEquals(listOf(":app"), again.alreadyApplied.map { it.path })
  }

  @Test
  fun aHalfDoneSetupOnlyAddsWhatIsMissing() {
    val p = project(catalog = CATALOG)
    val first = planner(p, p.model()).plan(null).edits
    for (edit in first.filterNot { it.file.path.endsWith("app/build.gradle.kts") }) edit.file.writeText(edit.after)
    val plan = planner(p, p.model()).plan(null)
    assertEquals(listOf("build.gradle.kts"), plan.edits.map { it.file.name })
    assertEquals("app", plan.edits.single().file.parentFile.name)
  }

  @Test
  fun projectWithoutACatalogUsesIdAndVersion() {
    val p = project(catalog = null)
    val plan = planner(p, p.model()).plan(null)
    assertTrue(plan.after(p.root, "build.gradle.kts")!!.contains("    id(\"$HOTSWAN_PLUGIN_ID\") version \"2.4.0\" apply false\n"))
    assertTrue(plan.after(p.root, "app/build.gradle.kts")!!.contains("    id(\"$HOTSWAN_PLUGIN_ID\")\n}"))
  }

  @Test
  fun groovyScriptsGetGroovySyntax() {
    val p = project(catalog = null, groovy = true)
    val plan = planner(p, p.model()).plan(null)
    assertTrue(plan.after(p.root, "build.gradle")!!.contains("id '$HOTSWAN_PLUGIN_ID' version '2.4.0' apply false"))
    assertTrue(plan.after(p.root, "app/build.gradle")!!.contains("id '$HOTSWAN_PLUGIN_ID'\n"))
  }

  @Test
  fun anExistingCatalogAliasIsReused() {
    val p = project(catalog = CATALOG.replace("[plugins]\n", "[plugins]\nhs = { id = \"$HOTSWAN_PLUGIN_ID\", version = \"2.4.0\" }\n"))
    val plan = planner(p, p.model()).plan(null)
    assertNull("the catalog already has it", plan.after(p.root, "gradle/libs.versions.toml"))
    assertTrue(plan.after(p.root, "app/build.gradle.kts")!!.contains("alias(libs.plugins.hs)"))
  }

  @Test
  fun anAppliedModuleNeedsNoEdits() {
    val p = project(catalog = CATALOG, hotswanApplied = true)
    val plan = planner(p, p.model()).plan(null)
    assertTrue(plan.edits.isEmpty())
    assertEquals(listOf(":app"), plan.alreadyApplied.map { it.path })
  }

  @Test
  fun kotlinBelowTheLinkFloorIsRefused() {
    val p = project(catalog = CATALOG)
    assertFailure(ExitCode.NOT_READY, "Kotlin 2.2.20") { planner(p, p.model(kotlin = "2.2.20")).plan(null) }
    assertFailure(ExitCode.NOT_READY, "Kotlin 2.3.0-RC2") { planner(p, p.model(kotlin = "2.3.0-RC2")).plan(null) }
    assertTrue(planner(p, p.model(kotlin = "2.3.20")).plan(null).edits.isNotEmpty())
    assertTrue(planner(p, p.model(kotlin = "2.5.0")).plan(null).edits.isNotEmpty())
  }

  @Test
  fun appModuleSelection() {
    val p = project(catalog = CATALOG)
    val second = ModuleInfo(":wear", File(p.root, "wear"), listOf("com.android.application", COMPOSE_COMPILER_PLUGIN_ID), emptyList(), "w", null)
    assertFailure(ExitCode.USAGE, ":app, :wear") { planner(p, p.model(extra = listOf(second))).plan(null) }
    assertEquals(listOf(":app"), planner(p, p.model(extra = listOf(second))).plan(listOf("app")).modules.map { it.path })
    assertFailure(ExitCode.USAGE, "No module :nope") { planner(p, p.model()).plan(listOf(":nope")) }
    assertFailure(ExitCode.NOT_READY, "no Android application module") { planner(p, p.model(appPlugins = listOf("org.jetbrains.kotlin.multiplatform"))).plan(null) }
  }

  @Test
  fun aModuleWithoutTheComposeCompilerIsRefused() {
    val p = project(catalog = CATALOG)
    assertFailure(ExitCode.NOT_READY, COMPOSE_COMPILER_PLUGIN_ID) {
      planner(p, p.model(appPlugins = listOf("com.android.application"))).plan(null)
    }
  }

  @Test
  fun aModuleWithoutAPluginsBlockIsRefused() {
    val p = project(catalog = CATALOG, appScript = "apply plugin: 'com.android.application'\n")
    assertFailure(ExitCode.NOT_READY, "no `plugins { }` block") { planner(p, p.model()).plan(null) }
  }

  @Test
  fun mavenCentralIsAddedWhereItIsMissing() {
    val p = project(catalog = CATALOG, settings = "pluginManagement {\n  repositories {\n    google()\n  }\n}\ndependencyResolutionManagement {\n  repositories {\n    google()\n  }\n}\n")
    val settings = planner(p, p.model()).plan(null).after(p.root, "settings.gradle.kts")!!
    assertEquals(
      "pluginManagement {\n  repositories {\n    google()\n    mavenCentral()\n  }\n}\ndependencyResolutionManagement {\n  repositories {\n    google()\n    mavenCentral()\n  }\n}\n",
      settings,
    )
    val bare = project(catalog = CATALOG, settings = "rootProject.name = \"x\"\ninclude(\":app\")\n", name = "bare")
    val added = planner(bare, bare.model()).plan(null).after(bare.root, "settings.gradle.kts")!!
    assertTrue(added, added.startsWith("pluginManagement {\n    repositories {\n        gradlePluginPortal()\n        mavenCentral()\n    }\n}\n\nrootProject.name"))
  }

  @Test
  fun isolatedProjectsAddsTheSettingsPlugin() {
    val p = project(catalog = CATALOG, isolated = true)
    val plan = planner(p, p.model()).plan(null)
    assertTrue(plan.isolatedProjects)
    val settings = plan.after(p.root, "settings.gradle.kts")!!
    assertTrue(settings, settings.contains("}\n\nplugins {\n    id(\"$HOTSWAN_SETTINGS_PLUGIN_ID\") version \"2.4.0\"\n}\n"))
    assertTrue(settings.indexOf("plugins {") > settings.indexOf("pluginManagement {"))
    assertFailure(ExitCode.NOT_READY, "Gradle 8.8") { planner(p, p.model(gradle = "8.7")).plan(null) }
  }

  @Test
  fun isolatedProjectsFromTheGradleUserHomeCounts() {
    val p = project(catalog = CATALOG)
    val home = tmp.newFolder("gradle-home").apply { resolve("gradle.properties").writeText("org.gradle.unsafe.isolated-projects=true\n") }
    val plan = planner(p, p.model(), home).plan(null)
    assertTrue(plan.isolatedProjects)
    assertTrue(plan.after(p.root, "settings.gradle.kts")!!.contains(HOTSWAN_SETTINGS_PLUGIN_ID))
  }

  @Test
  fun anAppliedPluginTooOldForTheCliIsRefused() {
    val p = project(catalog = CATALOG, hotswanApplied = true)
    assertFailure(ExitCode.NOT_READY, "HotSwan 2.2.0") { planner(p, p.model(hotswanVersion = "2.2.0")).plan(null) }
    assertTrue(planner(p, p.model(hotswanVersion = "2.3.0")).plan(null).edits.isEmpty())
  }

  @Test
  fun aCommentedOutLineIsNotApplication() {
    val p = project(catalog = CATALOG, appScript = "plugins {\n    alias(libs.plugins.android.application)\n    // alias(libs.plugins.hotswan.compiler)\n}\n")
    val app = planner(p, p.model()).plan(null).after(p.root, "app/build.gradle.kts")!!
    assertTrue(app, app.contains("\n    alias(libs.plugins.hotswan.compiler)\n}"))
  }

  @Test
  fun aModuleLineWithApplyFalseIsRefusedByName() {
    val p = project(catalog = CATALOG, appScript = "plugins {\n    alias(libs.plugins.android.application)\n    alias(libs.plugins.hotswan.compiler) apply false\n}\n")
    assertFailure(ExitCode.NOT_READY, "names HotSwan") { planner(p, p.model()).plan(null) }
  }

  @Test
  fun anAccessorThatOnlyStartsWithOursIsNotOurs() {
    val p = project(catalog = CATALOG, appScript = "plugins {\n    alias(libs.plugins.android.application)\n    alias(libs.plugins.hotswan.compiler.lint)\n}\n")
    assertTrue(planner(p, p.model()).plan(null).after(p.root, "app/build.gradle.kts")!!.contains("    alias(libs.plugins.hotswan.compiler)\n}"))
  }

  @Test
  fun aSingleProjectBuildAppliesItInTheRootScript() {
    val p = project(catalog = CATALOG)
    val model = p.model().let { m ->
      ProjectModel(m.root, m.gradleVersion, m.agpVersion, m.kotlinVersion, listOf(ModuleInfo(":", p.root, m.appModules.single().plugins, emptyList(), "x", null)), 0L)
    }
    val root = planner(p, model).plan(null).after(p.root, "build.gradle.kts")!!
    assertTrue(root, root.contains("    alias(libs.plugins.hotswan.compiler)\n}"))
    assertFalse("the app itself must not get apply false", root.contains("hotswan.compiler) apply false"))
  }

  @Test
  fun crlfFilesKeepTheirLineSeparators() {
    val p = project(catalog = CATALOG.replace("\n", "\r\n"))
    val edit = planner(p, p.model()).plan(null).edits.first { it.file.name == "libs.versions.toml" }
    assertFalse("no bare LF", Regex("(?<!\r)\n").containsMatchIn(edit.after))
    assertEquals(2, edit.diff.added.size)
    assertTrue(edit.diff.removed.isEmpty())
  }

  @Test
  fun scannerEdgeShapes() {
    val template = "val s = \"\${foo(\"{\")}\"\nplugins {\n  id(\"a\")\n}\n"
    assertEquals("plugins", BuildScripts.find(template, "plugins")?.name)
    val annotated = "@Suppress(\"DSL_SCOPE_VIOLATION\") plugins {\n  id(\"a\")\n}\n"
    assertEquals("plugins", BuildScripts.find(annotated, "plugins")?.name)
    val commented = "plugins {\n// note\n    id(\"a\")\n}\n"
    assertEquals("plugins {\n// note\n    id(\"a\")\n    alias(x)\n}\n", BuildScripts.insertInto(commented, BuildScripts.find(commented, "plugins")!!, "alias(x)"))
    assertEquals("  ", BuildScripts.indentUnit("/*\n * header\n */\nplugins {\n  id(\"a\")\n}\n"))
    val fileAnnotated = BuildScripts.insertTopLevel("@file:Suppress(\"X\")\n\nrootProject.name = \"x\"\n", "pluginManagement {\n}")
    assertTrue(fileAnnotated, fileAnnotated.startsWith("@file:Suppress(\"X\")\n\npluginManagement {\n}\n"))
  }

  @Test
  fun quotedTomlKeysAndSpacedHeaders() {
    val toml = "[ versions ]\n\"hotswan\" = \"2.4.0\"\n\n[ plugins ]\nx = { id = \"x\" }\n"
    assertEquals("2.4.0", BuildScripts.tomlString(toml, "versions", "hotswan"))
    assertTrue(BuildScripts.tomlHasKey(toml, "plugins", "x"))
  }

  @Test
  fun aFilteredMavenCentralCounts() {
    val p = project(catalog = CATALOG, settings = "pluginManagement {\n  repositories {\n    mavenCentral { content { includeGroup(\"a\") } }\n  }\n}\n")
    assertNull(planner(p, p.model()).plan(null).after(p.root, "settings.gradle.kts"))
  }

  @Test
  fun aGradleReleaseCandidateBelow88IsRefused() {
    val p = project(catalog = CATALOG, isolated = true)
    assertFailure(ExitCode.NOT_READY, "Gradle 8.8") { planner(p, p.model(gradle = "8.7-rc-1")).plan(null) }
  }

  @Test
  fun aVersionTheBuildAlreadyPinsWins() {
    val old = project(catalog = CATALOG.replace("[plugins]\n", "[plugins]\nhs = { id = \"$HOTSWAN_PLUGIN_ID\", version = \"2.2.0\" }\n"), name = "old")
    assertFailure(ExitCode.NOT_READY, "pins HotSwan 2.2.0") { planner(old, old.model()).plan(null) }
    val keyed = project(catalog = CATALOG.replace("kotlin = \"2.3.21\"\n", "kotlin = \"2.3.21\"\nhotswan = \"2.3.0\"\n"), isolated = true, name = "keyed")
    val plan = planner(keyed, keyed.model()).plan(null)
    assertEquals("2.3.0", plan.version)
    assertTrue(plan.after(keyed.root, "settings.gradle.kts")!!.contains("hotswan.settings\") version \"2.3.0\""))
    assertTrue(plan.notes.any { "pins HotSwan 2.3.0" in it })
  }

  @Test
  fun aRootThatDeclaresItByIdDecidesTheVersion() {
    val p = project(catalog = CATALOG)
    File(p.root, "build.gradle.kts").writeText("plugins {\n    alias(libs.plugins.android.application) apply false\n    id(\"$HOTSWAN_PLUGIN_ID\") version \"2.3.0\" apply false\n}\n")
    val plan = planner(p, p.model()).plan(null)
    assertNull("the catalog is left alone", plan.after(p.root, "gradle/libs.versions.toml"))
    assertNull("the root already registers it", plan.after(p.root, "build.gradle.kts"))
    assertTrue(plan.after(p.root, "app/build.gradle.kts")!!.contains("    id(\"$HOTSWAN_PLUGIN_ID\")\n}"))
    assertEquals("2.3.0", plan.version)
  }

  @Test
  fun isolatedProjectsAddsTheSettingsPluginWhenTheAppAlreadyAppliesIt() {
    val p = project(catalog = CATALOG, hotswanApplied = true, isolated = true)
    val plan = planner(p, p.model(hotswanVersion = "2.4.0")).plan(null)
    assertEquals(listOf("settings.gradle.kts"), plan.edits.map { it.file.name })
  }

  @Test
  fun aGroovyScriptWithoutPluginsBlockIsRefused() {
    val p = project(catalog = null, groovy = true)
    File(p.root, "build.gradle").writeText("buildscript {\n  dependencies { classpath 'x:y:1' }\n}\napply plugin: 'base'\n")
    assertFailure(ExitCode.NOT_READY, "does not add one to a Groovy script") { planner(p, p.model()).plan(null) }
  }

  @Test
  fun anAliasSpelledDifferentlyStillCollides() {
    val p = project(catalog = CATALOG.replace("[plugins]\n", "[plugins]\nhotswan_compiler = { id = \"other.plugin\", version = \"1\" }\n"))
    assertFailure(ExitCode.NOT_READY, "already has a plugin alias") { planner(p, p.model()).plan(null) }
  }

  @Test
  fun positionalArgumentsAreAUsageError() {
    val out = java.io.ByteArrayOutputStream()
    val code = Cli(java.io.PrintStream(out), java.io.PrintStream(java.io.ByteArrayOutputStream()), tmp.newFolder("cwd")).run(listOf("setup", "app"))
    assertEquals(ExitCode.USAGE, code)
  }

  @Test
  fun versionCompare() {
    assertTrue(SetupPlanner.isBelow("2.3.0", "2.3.20"))
    assertTrue(SetupPlanner.isBelow("2.3.10-RC", "2.3.20"))
    assertFalse(SetupPlanner.isBelow("2.3.20-RC", "2.3.20"))
    assertFalse(SetupPlanner.isBelow("2.10.0", "2.3.20"))
    assertFalse(SetupPlanner.isBelow("garbage", "2.3.20"))
    assertTrue(SetupPlanner.isBelow("8.7", "8.8.0"))
    assertFalse(SetupPlanner.isBelow("8.8", "8.8.0"))
  }

  // ── Fixtures ──────────────────────────────────────────────────────────────────────────────────────────────

  private inner class Fixture(val root: File, private val appDir: File) {
    fun model(
      kotlin: String? = "2.3.21",
      gradle: String? = "9.1.0",
      appPlugins: List<String> = listOf("com.android.application", "org.jetbrains.kotlin.android", COMPOSE_COMPILER_PLUGIN_ID),
      extra: List<ModuleInfo> = emptyList(),
      hotswan: Boolean = applied,
      hotswanVersion: String? = null,
    ): ProjectModel {
      val plugins = if (hotswan) appPlugins + HOTSWAN_PLUGIN_ID else appPlugins
      val app = ModuleInfo(":app", appDir, plugins, emptyList(), "com.example.app", hotswanVersion)
      return ProjectModel(root, gradle, "8.13.0", kotlin, listOf(ModuleInfo(":", root, emptyList(), emptyList(), null, null), app) + extra, 0L)
    }
    var applied = false
  }

  private fun project(
    catalog: String?,
    groovy: Boolean = false,
    hotswanApplied: Boolean = false,
    appScript: String? = null,
    settings: String? = null,
    isolated: Boolean = false,
    name: String = "p",
  ): Fixture {
    val root = tmp.newFolder(name)
    val ext = if (groovy) "gradle" else "gradle.kts"
    val app = File(root, "app").apply { mkdirs() }
    if (catalog != null) File(root, "gradle").apply { mkdirs() }.resolve("libs.versions.toml").writeText(catalog)
    val rootPlugin = if (catalog != null) "alias(libs.plugins.android.application) apply false" else if (groovy) "id 'com.android.application' version '8.13.0' apply false" else "id(\"com.android.application\") version \"8.13.0\" apply false"
    File(root, "build.$ext").writeText("plugins {\n    $rootPlugin\n}\n")
    val appPlugins = if (catalog != null) "    alias(libs.plugins.android.application)\n    alias(libs.plugins.kotlin.compose)\n" else if (groovy) "    id 'com.android.application'\n" else "    id(\"com.android.application\")\n"
    File(app, "build.$ext").writeText(appScript ?: "plugins {\n$appPlugins}\n\nandroid { }\n")
    File(root, "settings.$ext").writeText(
      settings ?: "pluginManagement {\n    repositories {\n        google()\n        mavenCentral()\n        gradlePluginPortal()\n    }\n}\n\nrootProject.name = \"x\"\ninclude(\":app\")\n",
    )
    if (isolated) File(root, "gradle.properties").writeText("org.gradle.unsafe.isolated-projects=true\n")
    return Fixture(root, app).also { it.applied = hotswanApplied }
  }

  private fun SetupPlan.after(root: File, path: String): String? = edits.firstOrNull { it.file == File(root, path) }?.after

  /** A planner that reads an empty Gradle user home, so this machine's `~/.gradle` cannot change the result. */
  private fun planner(p: Fixture, model: ProjectModel, gradleHome: File = tmp.newFolder()) = SetupPlanner(p.root, model, "2.4.0", gradleHome)

  private fun assertFailure(code: Int, messagePart: String, block: () -> Unit) {
    try {
      block()
      fail("expected a refusal containing \"$messagePart\"")
    } catch (e: CliFailure) {
      assertEquals(e.message, code, e.code)
      assertTrue("\"${e.message}\" should contain \"$messagePart\"", e.message!!.contains(messagePart))
      assertTrue("a refusal names the remedy", !e.remedy.isNullOrBlank())
    }
  }

  private companion object {
    const val CATALOG = "[versions]\nkotlin = \"2.3.21\"\n\n[plugins]\nandroid-application = { id = \"com.android.application\", version = \"8.13.0\" }\n"
  }
}
