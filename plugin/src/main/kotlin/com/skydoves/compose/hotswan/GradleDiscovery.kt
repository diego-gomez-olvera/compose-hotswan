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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest

/** One project of the build, as Gradle itself reported it ([GradleDiscovery]). */
internal data class DiscoveredModule(
  val path: String,
  val dir: File,
  val plugins: List<String>,
  val tasks: List<String>,
) {
  val isAndroidApp: Boolean get() = "com.android.application" in plugins
  val hasHotSwan: Boolean get() = GradleDiscovery.HOTSWAN_PLUGIN_ID in plugins || tasks.any { it.startsWith("hotReload") || it.startsWith("hotswanReload") }
  val androidReloadTasks: List<String> get() = tasks.filter { it.startsWith("hotReload") }
}

/**
 * What Gradle itself says about the build, for the edits the build-script text scan cannot route: an app module, or a
 * HotSwan apply, behind a convention plugin the scan does not follow (a precompiled script plugin, one outside
 * `build-logic`), and a library HotSwan reaches only through the app's propagation (#37). One `help` run
 * with the init script the `hotswan` CLI uses for the same question (the two copies are pinned identical), cached until
 * a build file changes.
 */
internal object GradleDiscovery {

  const val HOTSWAN_PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.compiler"

  /** The init script, the CLI's `hotswan-cli/discovery.init.gradle`, byte for byte. */
  const val INIT_SCRIPT_RESOURCE: String = "/hotswan/discovery.init.gradle"

  private const val OUT_PROPERTY = "hotswan.cli.discoveryOut"

  /** `IsolatedProjects.DISCOVERY_PROPERTY` in the Gradle plugin. */
  private const val ISOLATED_PROPERTY = "hotswan.cli.isolatedProjects"

  private val JSON = Json { ignoreUnknownKeys = true }

  /**
   * The `help` invocation: no configuration cache and no configure-on-demand, so every project is configured and
   * read. Isolated projects forbids reading other projects and refuses a build without the configuration cache, so
   * this run turns isolation off for itself and tells HotSwan the real build is isolated, which keeps it from listing
   * modules that build cannot reach.
   */
  fun gradleArgs(initScript: File, out: File, isolatedProjects: Boolean): List<String> =
    listOf(
      // One token: the Tooling API launch ([toolingInvocationOf]) reads every token without a leading `-` as a task.
      "--init-script=${initScript.absolutePath}",
      "-P$OUT_PROPERTY=${out.absolutePath}",
      "--no-configuration-cache",
      "--no-configure-on-demand",
      "-Dorg.gradle.unsafe.isolated-projects=false",
    ) + (if (isolatedProjects) listOf("-P$ISOLATED_PROPERTY=true") else emptyList()) + listOf("-q", "help")

  fun parse(text: String): List<DiscoveredModule> {
    val root = JSON.parseToJsonElement(text).jsonObject
    return (root["projects"] as? JsonArray).orEmpty().mapNotNull { element ->
      val o = element as? JsonObject ?: return@mapNotNull null
      fun list(key: String) = (o[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
      DiscoveredModule(
        path = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
        dir = File(o["dir"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null),
        plugins = list("plugins"),
        tasks = list("tasks"),
      )
    }
  }

  /**
   * The module whose reload carries an edit of [filePath], or `null` when Gradle does not know one either.
   *
   * Android routes every edit through an application module's `hotReload<Variant>`, which gathers the other modules'
   * changes: the file's own module when it is one, else the only application module with a reload task (several make
   * the answer the user's, through the module-path setting). Desktop and iOS ([preferOwningModule]) reload the file's
   * own module, when HotSwan is applied there.
   */
  fun route(modules: List<DiscoveredModule>, filePath: String, preferOwningModule: Boolean): String? {
    val file = File(filePath).absoluteFile.normalize().path
    // The root project is never a target, as in the build-script scan: its task path would be `::hotReload…`.
    val owning = modules
      .filter { it.path != ":" && file.startsWith(it.dir.absoluteFile.normalize().path + File.separator) }
      .maxByOrNull { it.dir.path.length }
    if (preferOwningModule) return owning?.takeIf { it.hasHotSwan }?.path
    val apps = modules.filter { it.path != ":" && it.isAndroidApp && it.androidReloadTasks.isNotEmpty() }
    if (owning != null && owning in apps) return owning.path
    return apps.singleOrNull()?.path
  }

  /**
   * The files whose change makes a discovery stale: the settings, the root build, the version catalogs, every module's
   * build script, and every source of `buildSrc`, `build-logic`, `gradle/build-logic` and the other builds the
   * settings include ([includedBuildDirs]; convention plugins decide which modules apply HotSwan). Whether the run
   * would be isolated is part of it too: the user's own `gradle.properties` can switch that without touching the
   * project.
   */
  fun fingerprint(baseDir: File, modules: List<DiscoveredModule>, isolatedProjects: Boolean): String {
    val files = inputFiles(baseDir, modules)
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(byteArrayOf(if (isolatedProjects) 1 else 0))
    for (f in files) {
      digest.update(f.path.toByteArray())
      if (f.isFile) digest.update("${f.lastModified()}:${f.length()}".toByteArray()) else digest.update(byteArrayOf(0))
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /** The newest modification time among [fingerprint]'s files, to tell a build file edited during the run. */
  fun newestInput(baseDir: File, modules: List<DiscoveredModule>): Long =
    inputFiles(baseDir, modules).maxOfOrNull { if (it.isFile) it.lastModified() else 0L } ?: 0L

  private fun inputFiles(baseDir: File, modules: List<DiscoveredModule>): List<File> {
    val files = buildList {
      listOf("settings.gradle.kts", "settings.gradle", "gradle.properties", "build.gradle.kts", "build.gradle")
        .forEach { add(File(baseDir, it)) }
      File(baseDir, "gradle").listFiles { f -> f.name.endsWith(".versions.toml") }?.forEach { add(it) }
      modules.forEach { m ->
        add(File(m.dir, "build.gradle.kts"))
        add(File(m.dir, "build.gradle"))
      }
      val builds = listOf(File(baseDir, "buildSrc"), File(baseDir, "build-logic"), File(baseDir, "gradle/build-logic")) +
        includedBuildDirs(baseDir)
      for (dir in builds.distinctBy { it.absolutePath }) {
        if (!dir.isDirectory) continue
        // Only the build's own output directory is skipped, not a source package that happens to be named `build`.
        val output = File(dir, "build").absolutePath
        dir.walkTopDown()
          .onEnter { it.absolutePath != output && it.name != ".gradle" && !it.name.startsWith(".") }
          .filter { it.isFile }
          .forEach { add(it) }
      }
    }
    return files.distinctBy { it.path }.sortedBy { it.path }
  }

  /** The directories `includeBuild("…")` names in the settings script, read as text (the discovery has not run yet). */
  fun includedBuildDirs(baseDir: File): List<File> {
    val settings = listOf("settings.gradle.kts", "settings.gradle").map { File(baseDir, it) }.firstOrNull { it.isFile }
      ?: return emptyList()
    val text = runCatching { settings.readText() }.getOrDefault("")
    return Regex("""includeBuild\(\s*["']([^"']+)["']""").findAll(text).map { File(baseDir, it.groupValues[1]) }.toList()
  }

  /**
   * Whether the build turns on Gradle isolated projects: `org.gradle.unsafe.isolated-projects` in the user's
   * `gradle.properties` (which wins, as in Gradle) or the project's.
   */
  fun usesIsolatedProjects(
    baseDir: File,
    userHome: File = File(System.getenv("GRADLE_USER_HOME") ?: (System.getProperty("user.home") + "/.gradle")),
  ): Boolean {
    fun read(dir: File): String? = File(dir, "gradle.properties").takeIf { it.isFile }?.let { file ->
      java.util.Properties().apply { file.inputStream().use { load(it) } }.getProperty("org.gradle.unsafe.isolated-projects")
    }
    return (read(userHome) ?: read(baseDir))?.trim().equals("true", ignoreCase = true)
  }
}
