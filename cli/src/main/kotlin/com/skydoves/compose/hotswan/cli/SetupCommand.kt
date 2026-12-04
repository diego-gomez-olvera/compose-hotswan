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

import com.skydoves.compose.hotswan.protocol.Version
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files

internal const val HOTSWAN_SETTINGS_PLUGIN_ID = "com.github.skydoves.compose.hotswan.settings"
internal const val COMPOSE_COMPILER_PLUGIN_ID = "org.jetbrains.kotlin.plugin.compose"

private const val MANUAL_STEPS = "https://hotswan.dev/docs/cli#setup"

/**
 * `hotswan setup`: applies the HotSwan Gradle plugin to a project. Without `--apply` it prints the edits and changes
 * nothing. With `--apply` it writes them, reads the Gradle build again, and puts every file back if a write fails or
 * Gradle does not then apply the plugin in each module, so a failed setup never leaves a half-edited build.
 */
internal class SetupCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("setup", setOf("apply", "module", "plugin-version", "refresh"))
    args.positional(0)?.let { throw UsageException("setup takes no arguments; name the modules with --module $it") }
    val root = s.requireRoot()
    val version = args.value("plugin-version") ?: Version.LIBRARY_VERSION
    if (version.endsWith("-SNAPSHOT")) {
      throw CliFailure(
        ExitCode.USAGE,
        "This CLI is a development build ($version), which is not a published plugin version.",
        "Name the version to apply: hotswan setup --plugin-version <released version>",
      )
    }
    val requested = args.value("module")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    val plan = SetupPlanner(root, s.model(), version).plan(requested)
    val apply = args.has("apply")
    val done = if (apply && plan.edits.isNotEmpty()) applyAndVerify(plan) else plan
    report(done, apply, root)
    return ExitCode.OK
  }

  /**
   * Writes [plan], checks Gradle applies it, then covers the Compose modules HotSwan did not reach on its own: it
   * applies itself to the other Compose modules except those Gradle configured before the module that applies it
   * (a KMP UI module next to a thin Android app, for one). Every file is put back if any step fails.
   */
  private fun applyAndVerify(plan: SetupPlan): SetupPlan {
    val written = ArrayList<SetupEdit>()
    write(plan.edits, written)
    val model = verify(plan, plan.modules, written)
    val unreached = model.modules.filter { COMPOSE_COMPILER_PLUGIN_ID in it.plugins && !it.hasHotswan }
    if (unreached.isEmpty()) return plan.copy(notes = plan.notes.filterNot { it == SetupPlanner.REACH_NOTE })
    val paths = unreached.joinToString { it.path }
    val second = try {
      SetupPlanner(plan.root, model, plan.version).plan(unreached.map { it.path })
    } catch (e: CliFailure) {
      return plan.copy(notes = plan.notes + "HotSwan does not reach $paths, so edits there need a rebuild: ${e.message} ${e.remedy.orEmpty()}")
    }
    s.out.progress("HotSwan does not reach $paths on its own; applying it there too…")
    write(second.edits, written)
    verify(plan, plan.modules + unreached, written)
    return plan.copy(
      modules = plan.modules + unreached,
      edits = plan.edits + second.edits,
      notes = plan.notes.filterNot { it == SetupPlanner.REACH_NOTE } +
        "Also applied to $paths: Gradle configures ${if (unreached.size == 1) "it" else "them"} before " +
        "${plan.modules.joinToString { it.path }}, so HotSwan could not reach ${if (unreached.size == 1) "it" else "them"} on its own.",
    )
  }

  private fun write(edits: List<SetupEdit>, written: MutableList<SetupEdit>) {
    for (edit in edits) {
      val current = if (edit.file.isFile) edit.file.readText() else null
      if (current != edit.before) {
        val stuck = restore(written)
        throw CliFailure(ExitCode.FAILED, "${edit.file.path} changed while setup was planning." + backMessage(stuck), "Run `hotswan setup --apply` again.")
      }
    }
    val start = written.size
    try {
      for (edit in edits) {
        writeThroughLinks(edit.file, edit.after)
        written += edit
      }
    } catch (e: Exception) {
      val failed = edits[written.size - start].file.path
      val stuck = restore(written)
      throw CliFailure(
        ExitCode.FAILED,
        "Could not write $failed: ${e.message}." + backMessage(stuck),
        "Check that the build files are writable, then run `hotswan setup --apply` again.",
      )
    }
  }

  /** Reads the build again; puts back every file in [written] and fails unless Gradle applies HotSwan in [modules]. */
  private fun verify(plan: SetupPlan, modules: List<ModuleInfo>, written: List<SetupEdit>): ProjectModel {
    s.out.progress("Reading the Gradle build again to check the plugin is applied…")
    var read: ProjectModel? = null
    val failure = runCatching { s.model(refresh = true) }.fold(
      onSuccess = { model ->
        read = model
        val missing = modules.filter { m -> model.modules.none { it.path == m.path && it.hasHotswan } }
        if (missing.isEmpty()) {
          null
        } else {
          CliFailure(
            ExitCode.FAILED,
            "After the edits, Gradle does not apply HotSwan in ${missing.joinToString { it.path }}.",
            "Apply the plugin by hand ($MANUAL_STEPS), or report this with `hotswan report`.",
          )
        }
      },
      onFailure = { e ->
        val cause = e as? CliFailure ?: CliFailure(ExitCode.FAILED, e.message ?: e.javaClass.simpleName)
        if (HOTSWAN_PLUGIN_ID in cause.message.orEmpty() && "was not found" in cause.message.orEmpty()) {
          CliFailure(
            ExitCode.NOT_READY,
            "Gradle could not download the HotSwan plugin ${plan.version}.",
            "Check that ${plan.version} is on Maven Central (a new release can take an hour to appear) and that " +
              "pluginManagement lists mavenCentral(); or ${plan.versionSource}.",
          )
        } else {
          // Discovery's own remedy ("`./gradlew help` must succeed") no longer applies once the files are back.
          CliFailure(cause.code, cause.message.orEmpty(), "Fix what the error names, or apply the plugin by hand ($MANUAL_STEPS).")
        }
      },
    ) ?: return read!!
    val stuck = restore(written)
    throw CliFailure(failure.code, "Gradle could not apply the edits: ${failure.message}" + backMessage(stuck), failure.remedy)
  }

  /** Puts [edits] back as they were; returns the files that could not be restored. */
  private fun restore(edits: List<SetupEdit>): List<File> = edits.asReversed().mapNotNull { edit ->
    runCatching {
      if (edit.before == null) edit.file.delete() else writeThroughLinks(edit.file, edit.before)
    }.exceptionOrNull()?.let { edit.file }
  }

  private fun backMessage(stuck: List<File>): String =
    if (stuck.isEmpty()) "\nEvery file is back as it was." else "\nCould not put back: ${stuck.joinToString { it.path }}."

  /** Writes [text] to the file a symlink points at, so a shared or linked build file stays linked. */
  private fun writeThroughLinks(file: File, text: String) {
    val target = file.toPath().let { if (Files.isSymbolicLink(it)) it.toRealPath().toFile() else file }
    target.parentFile?.mkdirs()
    Workspace(target.parentFile ?: file).writeAtomically(target, text)
  }

  private fun report(plan: SetupPlan, applied: Boolean, root: File) {
    val changed = applied && plan.edits.isNotEmpty()
    if (s.out.json) {
      s.out.emit("setup", true, ExitCode.OK) {
        put("applied", changed)
        put("pluginVersion", plan.version)
        put("modules", JsonArray(plan.modules.map { JsonPrimitive(it.path) }))
        put("alreadyApplied", JsonArray(plan.alreadyApplied.map { JsonPrimitive(it.path) }))
        put("isolatedProjects", plan.isolatedProjects)
        put(
          "edits",
          JsonArray(
            plan.edits.map { e ->
              buildJsonObject {
                put("file", relativize(e.file.path, root))
                put("reasons", JsonArray(e.reasons.map { JsonPrimitive(it) }))
                put("added", lines(e.diff.added))
                put("removed", lines(e.diff.removed))
              }
            },
          ),
        )
        put("notes", JsonArray(plan.notes.map { JsonPrimitive(it) }))
        put("next", if (plan.edits.isEmpty() || applied) "hotswan run" else "hotswan setup --apply")
      }
      return
    }
    val out = s.out
    if (plan.edits.isEmpty()) {
      out.line("${out.okMark} HotSwan ${plan.version} is already applied in ${plan.alreadyApplied.joinToString { it.path }}.")
    } else {
      out.line(
        if (applied) {
          "${out.okMark} Applied HotSwan ${plan.version} to ${plan.modules.joinToString { it.path }}; Gradle now applies it."
        } else {
          "HotSwan ${plan.version} for ${plan.modules.joinToString { it.path }}: setup would make these edits."
        },
      )
      for (e in plan.edits) {
        out.line()
        out.line(out.bold(relativize(e.file.path, root)) + out.dim("  (" + e.reasons.joinToString("; ") + ")"))
        for ((line, text) in e.diff.removed) out.line(out.red("  - ") + out.dim("$line ") + text)
        for ((line, text) in e.diff.added) out.line(out.green("  + ") + out.dim("$line ") + text)
      }
    }
    if (plan.notes.isNotEmpty()) out.line()
    plan.notes.forEach { out.line("${out.warnMark} $it") }
    out.line()
    out.line(
      if (plan.edits.isEmpty() || applied) {
        "Next: `hotswan run` builds, installs and launches the app; then edit and `hotswan reload`."
      } else {
        "Nothing was changed. Run `hotswan setup --apply` to make these edits."
      },
    )
  }

  private fun lines(of: List<Pair<Int, String>>) = JsonArray(
    of.map { (line, text) ->
      buildJsonObject {
        put("line", line)
        put("text", text)
      }
    },
  )
}

/** One file `setup` changes: what is on disk ([before], `null` when it creates the file) and what it writes. */
internal class SetupEdit(val file: File, val before: String?, val after: String, val reasons: List<String>, val diff: LineDiff)

internal data class SetupPlan(
  val root: File,
  /** The version the build will apply: the requested one, unless the build already pins another. */
  val version: String,
  /** How to change [version], phrased as an instruction. */
  val versionSource: String,
  val modules: List<ModuleInfo>,
  val alreadyApplied: List<ModuleInfo>,
  val isolatedProjects: Boolean,
  val edits: List<SetupEdit>,
  val notes: List<String>,
)

/**
 * Works out the edits `hotswan setup` makes; reads files and the [model], writes nothing. Each shape it cannot
 * edit safely throws a [CliFailure] naming the reason and the manual step, instead of guessing.
 *
 * Files are edited as `\n` text and written back with the line separator they had.
 */
internal class SetupPlanner(
  private val root: File,
  private val model: ProjectModel,
  private val version: String,
  private val gradleUserHome: File? = null,
) {

  private val texts = LinkedHashMap<File, String?>()
  private val crlf = HashSet<File>()
  private val updated = LinkedHashMap<File, String>()
  private val reasons = LinkedHashMap<File, MutableList<String>>()
  private val notes = ArrayList<String>()

  /** The version the build ends up applying, and how to change it. */
  private var effective = version
  private var effectiveSource = "pick another version with --plugin-version"

  fun plan(requested: List<String>?): SetupPlan {
    checkKotlin()
    val selected = selectModules(requested)
    val pending = selected.filterNot { it.hasHotswan }
    val already = selected.filter { it.hasHotswan }
    already.firstNotNullOfOrNull { m -> (m.hotswanVersion ?: model.hotswanVersion)?.takeIf { isBelow(it, MIN_CLI_PLUGIN) } }?.let { old ->
      throw CliFailure(
        ExitCode.NOT_READY,
        "This project already applies HotSwan $old, and the CLI needs $MIN_CLI_PLUGIN or newer. Setup does not change an existing version.",
        "Update the HotSwan version in your build (the catalog's entry or the plugin's version) to $version, then run `hotswan run`.",
      )
    }
    already.firstNotNullOfOrNull { it.hotswanVersion ?: model.hotswanVersion }?.let { effective = it }
    val isolated = isolatedProjects()
    if (pending.isNotEmpty()) {
      pending.firstOrNull { COMPOSE_COMPILER_PLUGIN_ID !in it.plugins }?.let { m ->
        throw CliFailure(
          ExitCode.NOT_READY,
          "${m.path} does not apply the Compose compiler plugin ($COMPOSE_COMPILER_PLUGIN_ID), so HotSwan would skip it.",
          "Apply HotSwan to the module that builds your Compose UI: hotswan setup --module <path>",
        )
      }
      // A root that already declares the plugin by id (a half-done setup) decides the version; the catalog is left alone.
      val rootDeclared = rootDeclaresById()
      val catalog = File(root, "gradle/libs.versions.toml").takeIf { it.isFile && !rootDeclared }
      val accessor = catalog?.let { addToCatalog(it) }
      // A single-project build applies the plugin in the root script itself, so it is not registered there first.
      val rootIsApp = pending.any { it.dir.canonicalFile == root.canonicalFile }
      if (!rootIsApp) addToRoot(accessor)
      for (m in pending) addToModule(m, accessor, withVersion = rootIsApp)
      checkVersion()
      addRepositories()
    }
    // Also when the app already applies it: without the settings plugin an isolated build reaches only the app module.
    if (isolated) addSettingsPlugin()
    if (pending.isNotEmpty() && model.modules.any { COMPOSE_COMPILER_PLUGIN_ID in it.plugins && it !in selected }) notes += REACH_NOTE
    notes += "If you also use the IDE plugin, keep it on the same version ($effective)."
    val edits = updated.mapNotNull { (file, after) ->
      val before = texts[file]
      val normalizedBefore = before?.replace("\r\n", "\n")
      if (normalizedBefore == after) return@mapNotNull null
      val written = if (file in crlf) after.replace("\n", "\r\n") else after
      SetupEdit(file, before, written, reasons[file].orEmpty(), BuildScripts.diff(normalizedBefore.orEmpty(), after))
    }
    return SetupPlan(root, effective, effectiveSource, pending.ifEmpty { already }, already, isolated, edits, notes)
  }

  private fun checkKotlin() {
    val kotlin = model.kotlinVersion
    if (kotlin == null) {
      notes += "Could not read the project's Kotlin version; HotSwan needs Kotlin $MIN_KOTLIN or newer."
      return
    }
    if (isBelow(kotlin, MIN_KOTLIN)) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "This project uses Kotlin $kotlin, and HotSwan needs Kotlin $MIN_KOTLIN or newer.",
        "Update the Kotlin Gradle plugin and the Compose compiler plugin to $RECOMMENDED_KOTLIN or newer, then run `hotswan setup` again.",
      )
    }
  }

  /** The build may already pin a version (a catalog entry or key, a root declaration); it wins over the requested one. */
  private fun checkVersion() {
    if (isBelow(effective, MIN_CLI_PLUGIN)) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "This build already pins HotSwan $effective, and the CLI needs $MIN_CLI_PLUGIN or newer.",
        effectiveSource.replaceFirstChar { it.uppercase() } + " to $version, then run `hotswan setup` again.",
      )
    }
    if (effective != version) notes += "The build already pins HotSwan $effective, which setup keeps; $effectiveSource to use $version."
  }

  private fun selectModules(requested: List<String>?): List<ModuleInfo> {
    if (!requested.isNullOrEmpty()) {
      return requested.map { raw ->
        val path = if (raw.startsWith(":")) raw else ":$raw"
        model.modules.firstOrNull { it.path == path } ?: throw CliFailure(
          ExitCode.USAGE,
          "No module $path in this build.",
          "Modules: " + model.modules.map { it.path }.filter { it != ":" }.take(12).joinToString(),
        )
      }
    }
    val apps = model.appModules
    return when {
      apps.size == 1 -> apps
      apps.isEmpty() -> throw CliFailure(
        ExitCode.NOT_READY,
        "This build has no Android application module.",
        "Name the module that owns your app (the one with `binaries.framework` for iOS, or the desktop app): " +
          "hotswan setup --module <path>" +
          model.modules.filter { COMPOSE_COMPILER_PLUGIN_ID in it.plugins }.take(6).map { it.path }
            .takeIf { it.isNotEmpty() }?.joinToString(prefix = ". Modules with the Compose compiler: ").orEmpty(),
      )
      else -> throw CliFailure(
        ExitCode.USAGE,
        "This build has several Android application modules: ${apps.joinToString { it.path }}.",
        "Pick the one to reload: hotswan setup --module ${apps.first().path}",
      )
    }
  }

  /** Adds the version and the plugin to the catalog, and returns the accessor the build scripts use. */
  private fun addToCatalog(catalog: File): String {
    var text = read(catalog)!!
    val existing = BuildScripts.tomlLineMentioning(text, "plugins", "\"$HOTSWAN_PLUGIN_ID\"")
    if (existing != null) {
      val alias = BuildScripts.tomlKey(existing)
      val inline = Regex("""\bversion\s*=\s*"([^"]+)"""").find(existing)?.groupValues?.get(1)
      val ref = Regex("""version\.ref\s*=\s*"([^"]+)"""").find(existing)?.groupValues?.get(1)
      when {
        inline != null -> pin(inline, "change the version of `$alias` in gradle/libs.versions.toml")
        ref != null -> BuildScripts.tomlString(text, "versions", ref)?.let { pin(it, "change `$ref` in gradle/libs.versions.toml") }
      }
      return BuildScripts.pluginAccessor(alias)
    }
    val alias = "hotswan-compiler"
    if (BuildScripts.tomlKeys(text, "plugins").any { BuildScripts.pluginAccessor(it) == BuildScripts.pluginAccessor(alias) }) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "gradle/libs.versions.toml already has a plugin alias `$alias` for another plugin.",
        "Add HotSwan under another alias by hand ($MANUAL_STEPS).",
      )
    }
    val versionKey = "hotswan"
    val entry = if (BuildScripts.tomlTable(text, "versions") != null) {
      val keyed = BuildScripts.tomlString(text, "versions", versionKey)
      if (keyed == null) {
        if (BuildScripts.tomlHasKey(text, "versions", versionKey)) {
          throw CliFailure(
            ExitCode.NOT_READY,
            "gradle/libs.versions.toml has a `$versionKey` version that is not a plain string.",
            "Add HotSwan to the catalog by hand ($MANUAL_STEPS).",
          )
        }
        text = BuildScripts.tomlAppend(text, "versions", "$versionKey = \"$version\"")
        effectiveSource = "change `$versionKey` in gradle/libs.versions.toml"
      } else {
        pin(keyed, "change `$versionKey` in gradle/libs.versions.toml")
      }
      "$alias = { id = \"$HOTSWAN_PLUGIN_ID\", version.ref = \"$versionKey\" }"
    } else {
      effectiveSource = "change the version of `$alias` in gradle/libs.versions.toml"
      "$alias = { id = \"$HOTSWAN_PLUGIN_ID\", version = \"$version\" }"
    }
    text = BuildScripts.tomlAppend(text, "plugins", entry)
    write(catalog, text, "the HotSwan plugin in the version catalog")
    return BuildScripts.pluginAccessor(alias)
  }

  private fun pin(found: String, howToChange: String) {
    effective = found
    effectiveSource = howToChange
  }

  /** Registers the plugin in the root build without applying it, so every module shares one plugin class loader. */
  private fun addToRoot(accessor: String?) {
    val file = script(root, "build") ?: File(root, "build.gradle.kts")
    val groovy = file.name.endsWith(".gradle")
    val text = read(file).orEmpty()
    val plugins = BuildScripts.find(text, "plugins")
    if (plugins != null) {
      val statements = hotswanStatements(BuildScripts.body(text, plugins), accessor)
      if (statements.isNotEmpty()) {
        if (accessor == null) {
          Regex("""version\s*\(?\s*["']([^"']+)["']""").find(statements.first())?.groupValues?.get(1)
            ?.let { pin(it, "change the HotSwan version in ${file.name}") }
        }
        return
      }
    }
    val line = when {
      accessor != null -> "alias($accessor) apply false"
      groovy -> "id '$HOTSWAN_PLUGIN_ID' version '$version' apply false"
      else -> "id(\"$HOTSWAN_PLUGIN_ID\") version \"$version\" apply false"
    }
    if (accessor == null) effectiveSource = "change the HotSwan version in ${file.name}"
    val updatedText = if (plugins != null) {
      BuildScripts.insertInto(text, plugins, line)
    } else {
      if (groovy && file.isFile) refuseNewGroovyBlock(file, line)
      BuildScripts.insertTopLevel(text, "plugins {\n${BuildScripts.indentUnit(text)}$line\n}", after = listOf("buildscript"))
    }
    write(file, updatedText, "registered for every module, not applied")
  }

  private fun addToModule(module: ModuleInfo, accessor: String?, withVersion: Boolean) {
    val file = script(module.dir, "build") ?: throw CliFailure(
      ExitCode.NOT_READY,
      "${module.path} has no build.gradle.kts or build.gradle.",
      "Add the plugin to the script that configures ${module.path} by hand ($MANUAL_STEPS).",
    )
    val groovy = file.name.endsWith(".gradle")
    val text = read(file)!!
    val rel = relativize(file.path, root)
    val plugins = BuildScripts.find(text, "plugins") ?: throw CliFailure(
      ExitCode.NOT_READY,
      "$rel has no `plugins { }` block that setup can read.",
      "Add HotSwan where this module applies its plugins ($MANUAL_STEPS).",
    )
    val statements = hotswanStatements(BuildScripts.body(text, plugins), accessor)
    if (statements.isNotEmpty()) {
      // Gradle does not apply it (the model says so), yet the block names it: an `apply false`, or application
      // that depends on something setup cannot see. A second line would hide that, so stop and name it.
      throw CliFailure(
        ExitCode.NOT_READY,
        "$rel names HotSwan (`${statements.first().trim()}`), but Gradle does not apply it to ${module.path}.",
        if (statements.all { APPLY_FALSE.containsMatchIn(it) }) {
          "Remove `apply false` from that line, then run `hotswan run`."
        } else {
          "Check how that line is applied, or run `hotswan setup --refresh` if you just added it."
        },
      )
    }
    val line = when {
      accessor != null -> "alias($accessor)"
      withVersion && groovy -> "id '$HOTSWAN_PLUGIN_ID' version '$version'"
      withVersion -> "id(\"$HOTSWAN_PLUGIN_ID\") version \"$version\""
      groovy -> "id '$HOTSWAN_PLUGIN_ID'"
      else -> "id(\"$HOTSWAN_PLUGIN_ID\")"
    }
    if (withVersion && accessor == null) effectiveSource = "change the HotSwan version in $rel"
    write(file, BuildScripts.insertInto(text, plugins, line), "applies HotSwan to ${module.path}")
  }

  /**
   * The plugin and its runtime are on Maven Central. Without a `pluginManagement` block Gradle looks only at the
   * Plugin Portal, so one is added that keeps the Portal and adds Central.
   */
  private fun addRepositories() {
    val file = script(root, "settings") ?: return
    var text = read(file)!!
    val management = BuildScripts.find(text, "pluginManagement")
    if (management == null) {
      val u = BuildScripts.indentUnit(text)
      text = BuildScripts.insertTopLevel(text, "pluginManagement {\n${u}repositories {\n$u${u}gradlePluginPortal()\n$u${u}mavenCentral()\n$u}\n}")
      write(file, text, "plugins resolve from Maven Central")
    } else {
      val repos = BuildScripts.find(text, "repositories", management)
      if (repos == null) {
        text = BuildScripts.insertInto(text, management, "repositories { gradlePluginPortal(); mavenCentral() }")
        write(file, text, "plugins resolve from Maven Central")
      } else if (!MAVEN_CENTRAL.containsMatchIn(BuildScripts.stripComments(BuildScripts.body(text, repos)))) {
        text = BuildScripts.insertInto(text, repos, "mavenCentral()")
        write(file, text, "plugins resolve from Maven Central")
      }
    }
    // The runtime HotSwan adds to the app resolves from the project repositories.
    val resolution = BuildScripts.find(text, "dependencyResolutionManagement")
    val repos = resolution?.let { BuildScripts.find(text, "repositories", it) }
    if (repos != null && !MAVEN_CENTRAL.containsMatchIn(BuildScripts.stripComments(BuildScripts.body(text, repos)))) {
      write(file, BuildScripts.insertInto(text, repos, "mavenCentral()"), "the HotSwan runtime resolves from Maven Central")
    }
  }

  private fun addSettingsPlugin() {
    val gradle = model.gradleVersion
    if (gradle != null && isBelow(gradle, "8.8.0")) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "Isolated projects is on, and HotSwan's settings plugin needs Gradle 8.8 or newer (this build runs $gradle).",
        "Update the Gradle wrapper to 8.8 or newer, then run `hotswan setup` again.",
      )
    }
    val file = script(root, "settings") ?: return
    val text = read(file)!!
    val groovy = file.name.endsWith(".gradle")
    // The settings plugin must be the same version as the plugin the build applies.
    val line = if (groovy) "id '$HOTSWAN_SETTINGS_PLUGIN_ID' version '$effective'" else "id(\"$HOTSWAN_SETTINGS_PLUGIN_ID\") version \"$effective\""
    val plugins = BuildScripts.find(text, "plugins")
    if (plugins != null && HOTSWAN_SETTINGS_PLUGIN_ID in BuildScripts.stripComments(BuildScripts.body(text, plugins))) return
    val updatedText = if (plugins != null) {
      BuildScripts.insertInto(text, plugins, line)
    } else {
      if (groovy) refuseNewGroovyBlock(file, line)
      BuildScripts.insertTopLevel(text, "plugins {\n${BuildScripts.indentUnit(text)}$line\n}", after = listOf("pluginManagement", "buildscript"))
    }
    write(file, updatedText, "isolated projects: HotSwan reaches your other Compose modules from settings")
  }

  /** Groovy allows nothing but `buildscript`/`pluginManagement` before `plugins {}`; placing a new one is the user's call. */
  private fun refuseNewGroovyBlock(file: File, line: String): Nothing = throw CliFailure(
    ExitCode.NOT_READY,
    "${relativize(file.path, root)} has no `plugins { }` block, and setup does not add one to a Groovy script.",
    "Add `plugins { $line }` near the top of it (after `buildscript { }` and `pluginManagement { }`), then run `hotswan setup` again.",
  )

  /** Whether the root `plugins { }` already declares the plugin by its id. */
  private fun rootDeclaresById(): Boolean {
    val file = script(root, "build") ?: return false
    val text = read(file) ?: return false
    val plugins = BuildScripts.find(text, "plugins") ?: return false
    return hotswanStatements(BuildScripts.body(text, plugins), null).isNotEmpty()
  }

  /** Read the way Gradle does: the user's `gradle.properties` wins over the project's. */
  private fun isolatedProjects(): Boolean =
    if (gradleUserHome != null) usesIsolatedProjects(root, gradleUserHome) else usesIsolatedProjects(root)

  /** The statements of a `plugins { }` body that name the HotSwan plugin, comments removed. */
  private fun hotswanStatements(pluginsBody: String, accessor: String?): List<String> {
    val byAccessor = accessor?.let { Regex(Regex.escape(it) + """(?![\w.])""") }
    return BuildScripts.stripComments(pluginsBody).split('\n', ';').filter { statement ->
      PLUGIN_ID_LITERAL.containsMatchIn(statement) || (byAccessor?.containsMatchIn(statement) == true)
    }
  }

  private fun script(dir: File, name: String): File? =
    File(dir, "$name.gradle.kts").takeIf { it.isFile } ?: File(dir, "$name.gradle").takeIf { it.isFile }

  /** The planned `\n` text of [file]: the edits so far, else what is on disk (`null` for a file that does not exist). */
  private fun read(file: File): String? {
    updated[file]?.let { return it }
    if (!texts.containsKey(file)) {
      val raw = if (file.isFile) file.readText() else null
      texts[file] = raw
      if (raw != null && "\r\n" in raw) crlf += file
    }
    return texts[file]?.replace("\r\n", "\n")
  }

  private fun write(file: File, text: String, reason: String) {
    read(file)
    updated[file] = text
    reasons.getOrPut(file) { ArrayList() } += reason
  }

  internal companion object {
    /** Below this the compiler plugin fails to link (`ConsumerKotlinFloor.MIN_LINKABLE_KOTLIN_VERSION`). */
    const val MIN_KOTLIN: String = "2.3.20"
    const val RECOMMENDED_KOTLIN: String = "2.3.21"

    /** The first Gradle plugin that accepts reloads from the CLI (see `Session.pluginProblem`). */
    const val MIN_CLI_PLUGIN: String = "2.3.0"

    const val REACH_NOTE: String =
      "After the edits, --apply checks that HotSwan reaches every Compose module and applies it to the ones it cannot reach on its own."

    private val PLUGIN_ID_LITERAL = Regex("""["']${Regex.escape(HOTSWAN_PLUGIN_ID)}["']""")
    private val APPLY_FALSE = Regex("""\bapply\s*\(?\s*false\b""")
    private val MAVEN_CENTRAL = Regex("""\bmavenCentral\b""")

    /**
     * `major.minor.patch` compared numerically, a missing part read as 0 (`8.8` is `8.8.0`); a qualifier (`-RC`,
     * `-rc-1`) is ignored, as the Gradle plugin's Kotlin check does.
     */
    fun isBelow(version: String, floor: String): Boolean {
      fun parse(v: String): List<Int>? {
        val parts = v.trim().substringBefore('-').split('.')
        if (parts.size > 3) return null
        return (parts + List(3 - parts.size) { "0" }).map { it.toIntOrNull() ?: return null }
      }
      val a = parse(version) ?: return false
      val b = parse(floor) ?: return false
      for (i in 0 until 3) if (a[i] != b[i]) return a[i] < b[i]
      return false
    }
  }
}
