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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

internal const val HOTSWAN_PLUGIN_ID = "com.github.skydoves.compose.hotswan.compiler"

internal data class ModuleInfo(
  val path: String,
  val dir: File,
  val plugins: List<String>,
  val tasks: List<String>,
  val applicationId: String?,
  val hotswanVersion: String?,
) {
  val isAndroidApp: Boolean get() = "com.android.application" in plugins
  val hasHotswan: Boolean get() = HOTSWAN_PLUGIN_ID in plugins || reloadTasks.isNotEmpty()
  val androidReloadTasks: List<String> get() = tasks.filter { it.startsWith("hotReload") }
  val desktopReloadTasks: List<String>
    get() = tasks.filter { it.startsWith("hotswanReload") && !it.contains("Ios") }
  val iosReloadTasks: List<String> get() = tasks.filter { it.startsWith("hotswanReload") && it.contains("Ios") }
  val reloadTasks: List<String> get() = androidReloadTasks + desktopReloadTasks + iosReloadTasks
  val installTasks: List<String> get() = tasks.filter { it.startsWith("install") && !it.startsWith("installDist") }

  fun taskPath(task: String): String = if (path == ":") ":$task" else "$path:$task"
}

/** What one discovery run learned about a Gradle build. */
internal class ProjectModel(
  val root: File,
  val gradleVersion: String?,
  val agpVersion: String?,
  val kotlinVersion: String?,
  val modules: List<ModuleInfo>,
  val discoveredAtMs: Long,
  val includedBuilds: List<File> = emptyList(),
) {
  val hotswanModules: List<ModuleInfo> get() = modules.filter { it.hasHotswan }
  val appModules: List<ModuleInfo> get() = modules.filter { it.isAndroidApp }
  val hotswanVersion: String? get() = modules.firstNotNullOfOrNull { it.hotswanVersion }

  fun module(path: String): ModuleInfo? {
    val want = if (path.startsWith(":")) path else ":$path"
    return modules.firstOrNull { it.path == want }
  }

  /** The module that owns [file]: the deepest module directory containing it. */
  fun moduleOf(file: File): ModuleInfo? {
    val target = file.canonicalFile.path
    return modules
      .filter { target.startsWith(it.dir.canonicalFile.path + File.separator) }
      .maxByOrNull { it.dir.canonicalFile.path.length }
  }

  fun toJson(): JsonObject = buildJsonObject {
    put("schema", 1)
    put("rootDir", root.absolutePath)
    gradleVersion?.let { put("gradleVersion", it) }
    agpVersion?.let { put("agpVersion", it) }
    kotlinVersion?.let { put("kotlinVersion", it) }
    put("discoveredAtMs", discoveredAtMs)
    put("includedBuilds", JsonArray(includedBuilds.map { JsonPrimitive(it.absolutePath) }))
    put(
      "projects",
      JsonArray(
        modules.map { m ->
          buildJsonObject {
            put("path", m.path)
            put("dir", m.dir.absolutePath)
            put("plugins", JsonArray(m.plugins.map { JsonPrimitive(it) }))
            put("tasks", JsonArray(m.tasks.map { JsonPrimitive(it) }))
            m.applicationId?.let { put("applicationId", it) }
            m.hotswanVersion?.let { put("hotswanVersion", it) }
          }
        },
      ),
    )
  }

  companion object {
    private val JSON = Json { ignoreUnknownKeys = true }

    fun parse(text: String, discoveredAtMs: Long = System.currentTimeMillis()): ProjectModel {
      val root = JSON.parseToJsonElement(text).jsonObject
      fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull
      val modules = (root["projects"] as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        ModuleInfo(
          path = o.str("path") ?: return@mapNotNull null,
          dir = File(o.str("dir") ?: return@mapNotNull null),
          plugins = (o["plugins"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
          tasks = (o["tasks"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
          applicationId = o.str("applicationId"),
          hotswanVersion = o.str("hotswanVersion"),
        )
      }
      return ProjectModel(
        root = File(root.str("rootDir") ?: "."),
        gradleVersion = root.str("gradleVersion"),
        agpVersion = root.str("agpVersion"),
        kotlinVersion = root.str("kotlinVersion"),
        modules = modules,
        discoveredAtMs = root["discoveredAtMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: discoveredAtMs,
        includedBuilds = (root["includedBuilds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.let(::File) }.orEmpty(),
      )
    }
  }
}

/** A task choice, or the reason there is no single one. */
internal sealed interface TaskPick {
  data class Picked(val task: String) : TaskPick
  data class Ambiguous(val candidates: List<String>) : TaskPick
  object None : TaskPick
}

internal object TaskPicker {

  /**
   * The Android reload task for [module]: the named [variant] when given, else the only `Debug` one,
   * else the only one. A flavoured module (`hotReloadDemoDebug`, `hotReloadProdDebug`) is ambiguous until
   * a variant is chosen, which the CLI then remembers.
   */
  fun android(module: ModuleInfo, variant: String?): TaskPick {
    val tasks = module.androidReloadTasks
    if (tasks.isEmpty()) return TaskPick.None
    if (!variant.isNullOrBlank()) {
      val want = "hotReload" + variant.replaceFirstChar { it.uppercase() }
      return tasks.firstOrNull { it.equals(want, ignoreCase = true) }?.let { TaskPick.Picked(it) }
        ?: TaskPick.Ambiguous(tasks)
    }
    if ("hotReloadDebug" in tasks) return TaskPick.Picked("hotReloadDebug")
    val debug = tasks.filter { it.endsWith("Debug") }
    if (debug.size == 1) return TaskPick.Picked(debug.single())
    val nonRelease = tasks.filterNot { it.endsWith("Release") }
    if (debug.isEmpty() && nonRelease.size == 1) return TaskPick.Picked(nonRelease.single())
    return TaskPick.Ambiguous(debug.ifEmpty { tasks })
  }

  fun desktop(module: ModuleInfo): TaskPick {
    val tasks = module.desktopReloadTasks
    return when (tasks.size) {
      0 -> TaskPick.None
      1 -> TaskPick.Picked(tasks.single())
      else -> tasks.firstOrNull { it == "hotswanReloadJvmMain" }?.let { TaskPick.Picked(it) } ?: TaskPick.Ambiguous(tasks)
    }
  }

  /**
   * The iOS simulator legs, fast first: `…Fast` then the full one it falls back to. The full task is only
   * registered when `-PhotswanIosBaseName` is passed, which discovery does not do, so its name is derived
   * from the fast one, as the IDE does.
   */
  fun ios(module: ModuleInfo): Pair<String?, String?> {
    val tasks = module.iosReloadTasks.filter { it.contains("Simulator") }
    val fast = tasks.firstOrNull { it.endsWith("Fast") }
    val full = tasks.firstOrNull { !it.endsWith("Fast") && !it.endsWith("Resident") } ?: fast?.removeSuffix("Fast")
    return fast to full
  }

  /** The install task matching [variant] (default debug) for an app module. */
  fun install(module: ModuleInfo, variant: String?): TaskPick {
    val tasks = module.installTasks.filterNot { it.contains("AndroidTest") }
    if (tasks.isEmpty()) return TaskPick.None
    if (!variant.isNullOrBlank()) {
      val want = "install" + variant.replaceFirstChar { it.uppercase() }
      return tasks.firstOrNull { it.equals(want, ignoreCase = true) }?.let { TaskPick.Picked(it) }
        ?: TaskPick.Ambiguous(tasks)
    }
    if ("installDebug" in tasks) return TaskPick.Picked("installDebug")
    val debug = tasks.filter { it.endsWith("Debug") }
    return if (debug.size == 1) TaskPick.Picked(debug.single()) else TaskPick.Ambiguous(debug.ifEmpty { tasks })
  }

  /** `hotReloadDemoDebug` to `demoDebug`. */
  fun variantOf(task: String): String =
    task.removePrefix("hotReload").removePrefix("install").replaceFirstChar { it.lowercase() }
}

internal object ProjectLocator {

  /**
   * The Gradle root for [start]: the nearest directory with a settings file and a wrapper, else the
   * nearest with a settings file. Stopping at the first settings file alone would pick an included
   * build such as `build-logic/` when the command runs from inside it.
   */
  fun findRoot(start: File): File? {
    var dir: File? = start.canonicalFile
    var firstSettings: File? = null
    while (dir != null) {
      val hasSettings = File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile
      if (hasSettings) {
        if (File(dir, "gradlew").isFile || File(dir, "gradlew.bat").isFile) return dir
        if (firstSettings == null) firstSettings = dir
      }
      dir = dir.parentFile
    }
    return firstSettings
  }

  fun gradleCommand(root: File): List<String> {
    val wrapper = File(root, if (Platform.isWindows) "gradlew.bat" else "gradlew")
    if (wrapper.isFile) {
      if (!Platform.isWindows && !wrapper.canExecute()) return listOf("sh", wrapper.absolutePath)
      return listOf(wrapper.absolutePath)
    }
    return listOf(Proc.which("gradle") ?: "gradle")
  }
}

/** The files whose change means the discovery cache is stale. */
internal object Fingerprint {
  /** Bumped when the discovery script or the cached shape changes, so an older cache is read again. */
  private const val CACHE_VERSION = "5"

  /**
   * @param isolated whether discovery runs as under isolated projects ([usesIsolatedProjects]). Part of the key because
   *   the user's own `gradle.properties` can switch it, and that file is outside the project.
   */
  fun of(root: File, model: ProjectModel?, isolated: Boolean = usesIsolatedProjects(root)): String {
    val files = buildList {
      listOf("settings.gradle.kts", "settings.gradle", "gradle.properties", "build.gradle.kts", "build.gradle")
        .forEach { add(File(root, it)) }
      File(root, "gradle").listFiles { f -> f.name.endsWith(".versions.toml") }?.forEach { add(it) }
      model?.modules?.forEach { m ->
        add(File(m.dir, "build.gradle.kts"))
        add(File(m.dir, "build.gradle"))
      }
      // Convention plugins decide which modules apply HotSwan: every included build's sources count.
      val included = (model?.includedBuilds.orEmpty() + listOf(File(root, "buildSrc"), File(root, "build-logic"))).distinctBy { it.absolutePath }
      for (dir in included) {
        if (dir.isDirectory) {
          dir.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && !it.name.startsWith(".") }
            .filter { it.isFile }
            .forEach { add(it) }
        }
      }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(CACHE_VERSION.toByteArray())
    digest.update(byteArrayOf(if (isolated) 1 else 0))
    for (f in files.distinctBy { it.path }.sortedBy { it.path }) {
      digest.update(f.path.toByteArray())
      if (f.isFile) {
        digest.update(f.lastModified().toString().toByteArray())
        digest.update(f.length().toString().toByteArray())
      } else {
        digest.update(byteArrayOf(0))
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }.take(32)
  }
}

/** Whether a module's sources declare a Compose iOS entry; the IDE's signatures and source sets. */
internal object IosEntry {
  private val SIGNATURES = listOf(
    Regex("""\bComposeUIViewController\s*[({]"""),
    Regex("""\bhotSwanComposeUIViewController\s*[({]"""),
    Regex("""\bhotSwanReloadContainerViewController\s*[({]"""),
  )
  private val SOURCE_SETS = listOf("iosMain", "iosSimulatorArm64Main", "iosX64Main", "iosArm64Main", "appleMain", "nativeMain", "uikitMain", "commonMain")
  private const val MAX_FILES = 4_000

  fun declares(moduleDir: File): Boolean {
    var read = 0
    for (set in SOURCE_SETS) {
      val dir = File(moduleDir, "src/$set")
      if (!dir.isDirectory) continue
      for (f in dir.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
        if (++read > MAX_FILES) return false
        val text = runCatching { f.readText() }.getOrNull() ?: continue
        if (SIGNATURES.any { it.containsMatchIn(text) }) return true
      }
    }
    return false
  }
}

/**
 * The Gradle property the CLI's discovery run passes when the build it describes uses isolated projects; the HotSwan
 * plugin then behaves as it does under isolation. Must equal `IsolatedProjects.DISCOVERY_PROPERTY` in the plugin.
 */
internal const val DISCOVERY_ISOLATED_PROPERTY: String = "hotswan.cli.isolatedProjects"

/**
 * Whether the build at [root] turns on Gradle isolated projects: `org.gradle.unsafe.isolated-projects` in the
 * user's `gradle.properties` (which wins, as in Gradle) or the project's.
 */
internal fun usesIsolatedProjects(
  root: File,
  userHome: File = File(System.getenv("GRADLE_USER_HOME") ?: (System.getProperty("user.home") + "/.gradle")),
): Boolean {
  fun read(dir: File): String? = File(dir, "gradle.properties").takeIf { it.isFile }?.let { file ->
    java.util.Properties().apply { file.inputStream().use { load(it) } }.getProperty("org.gradle.unsafe.isolated-projects")
  }
  return (read(userHome) ?: read(root))?.trim().equals("true", ignoreCase = true)
}
