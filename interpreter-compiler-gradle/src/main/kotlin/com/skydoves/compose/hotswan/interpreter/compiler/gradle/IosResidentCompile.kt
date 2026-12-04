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

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * The resident one-file compile: the files that differ from the build the app runs, compiled alone in the warm worker
 * against the klib that build's module cache came from, at their real paths.
 *
 * Everything it reads about that build comes from one snapshot, taken when the app cache was built
 * ([IosDynamicCacheDriver.keepInstalledModuleKlib]): the klib, the argv that produced it, its manifest (the dirty set is
 * taken against it) and its promotion set. Any of them taken from a later compile would be silently wrong: a library
 * path from a newer dependency, a file reverted since that build read as clean, a promotion the app never made.
 *
 * Every refusal names what is missing and leaves the save to the Gradle compile. The unit's HotSwan sidecars go to the
 * scratch directory through the plugins' `sidecarBuildDir`, so the module's own `build/generated/hotswan-v2` is never
 * written by the compile. The unit shares the warm worker with the delta, and so its failure budget.
 */
internal object IosResidentCompile {

  sealed interface Outcome {
    /**
     * [unit] is the sources compiled; [sidecars] is the unit's `generated/hotswan-v2`, one file's view of the module;
     * [decls] and [absentDecls] are what the delta carries; [merged] is how many module sidecars the merge wrote.
     */
    data class Compiled(
      val unitKlib: File,
      val sidecars: File,
      val unit: List<String>,
      val millis: Long,
      val decls: List<String> = emptyList(),
      val absentDecls: List<String> = emptyList(),
      val merged: Int = 0,
      val manifestToken: String = "",
    ) : Outcome

    data class Refused(val reason: String) : Outcome

    /**
     * No source differs from the installed build: the module's sidecars were put back to that build's ([restored]
     * files, stamped [manifestToken]), and the reload settles the save by uninstalling what earlier saves installed.
     */
    data class Reverted(val restored: Int, val manifestToken: String) : Outcome
  }

  sealed interface Dirty {
    data class Files(val paths: List<String>) : Dirty

    data class Refused(val reason: String) : Dirty
  }

  /**
   * The sources whose text differs from [baseManifestJson]'s build stamp, the same test the delta derivation makes
   * ([deriveIosDeltaDecls]), plus every source of the recorded compile the stamp does not list (added since). Pure.
   */
  fun dirtySources(baseManifestJson: String?, recordedSources: List<String>, read: (String) -> String?): Dirty {
    val stamp = baseManifestJson?.let(::parseManifestStamp)
      ?: return Dirty.Refused("the manifest of the build the app runs is missing or has no build stamp")
    if (stamp.status != MANIFEST_STAMP_STATUS_OK) {
      return Dirty.Refused("the build the app runs could not stamp its sources (${stamp.status})")
    }
    val dirty = ArrayList<String>()
    for (source in stamp.sources) {
      val text = read(source.path)
        ?: return Dirty.Refused("${File(source.path).name} is gone since the build the app runs")
      if (EmittedClassFingerprint.hash(text.toByteArray(Charsets.UTF_8)) != source.fp) dirty += source.path
    }
    val stamped = stamp.sources.mapTo(HashSet()) { it.path }
    recordedSources.filterTo(dirty) { it !in stamped }
    return Dirty.Files(dirty)
  }

  /**
   * The Kotlin/Native distribution the recorded compile used: the parent of `klib/common/stdlib` among its libraries.
   * The unit must run the same compiler as the build the app runs.
   */
  fun konanHomeOf(argv: List<String>): File? = argv.indices
    .filter { argv[it] == "-library" && it + 1 < argv.size }
    .map { File(argv[it + 1]) }
    .firstOrNull { it.path.replace('\\', '/').endsWith("/klib/common/stdlib") }
    ?.parentFile?.parentFile?.parentFile

  /** `"refused": true` in a promotion set, the one field this reads (the sidecar's own writer puts it first). */
  internal fun promotionRefused(json: String): Boolean = Regex(""""refused"\s*:\s*true""").containsMatchIn(json)

  /**
   * What the delta carries: every declaration that differs from the build the app runs, derived against the snapshot's
   * manifest and adapter subjects. That is the device's own rule (only a full reload advances its baseline, and a full
   * reload latches the delta tier off), and the reload checks that the app runs the snapshot's build before anything
   * ships (`LC_UUID` and the launch stamp). The module compile infers the base from session files instead, which after
   * a reinstall can be stale (a `.fullbaseline` from the last session outlives it). [Delta.refusal] is the derivation's
   * own message when it names nothing.
   */
  data class Delta(val decls: List<String>, val absent: List<String>, val refusal: String? = null)

  fun deltaFor(snapshotManifest: String?, snapshotSubjects: List<String>, read: (String) -> String?): Delta =
    when (val d = deriveIosDeltaDecls(snapshotManifest, snapshotSubjects, read)) {
      is IosDeltaDeclsDerivation.Derived -> Delta(d.decls, deriveIosDeltaAbsentDecls(snapshotManifest, read))
      is IosDeltaDeclsDerivation.Unavailable -> Delta(emptyList(), emptyList(), d.reason)
    }

  /**
   * Compile the files that differ from the installed build into `[scratch]/unit-klib` and merge the unit's sidecars
   * into [liveSidecars], the module's own `generated/hotswan-v2` ([IosResidentMerge]). What the delta carries is
   * [deltaFor] the snapshot.
   *
   * @param installedKlib the klib the app cache was built from ([IosDynamicCacheDriver.installedModuleKlib])
   * @param installedSidecars that build's sidecars ([IosDynamicCacheDriver.installedModuleSidecars])
   * @param currentSources what the module's compile would read now, or null when unknown; a file it would read that the
   *   installed build did not is refused, because the unit cannot place it and nothing else would see it
   * @param beforeMerge run once, right before the merge (when a module compile's `doFirst` takes its pre-build
   *   snapshot); a save refused earlier runs none. A save the merge itself then refuses has taken it, which is
   *   harmless: a snapshot is never replaced, and the seed admits it by its own clocks.
   */
  fun compile(
    installedKlib: File?,
    installedSidecars: File?,
    currentSources: List<String>?,
    scratch: File,
    liveSidecars: File,
    beforeMerge: () -> Unit = {},
    /** The scope of `literal-keys/` the module compile writes; the merge reads and writes it beside the shared one. */
    literalKeysScope: String? = null,
    /** Tell the unit's producer which ids the app registered ([installedIdsOption]). */
    addedPrivate: Boolean = false,
    info: (String) -> Unit,
  ): Outcome {
    if (installedKlib == null || !installedKlib.exists() || installedSidecars == null) {
      return Outcome.Refused(
        "there is no snapshot of the build the app runs; one is taken when the app cache is rebuilt, so build the " +
          "app once from Xcode",
      )
    }
    val argv = IosResidentArgv.read(File(installedSidecars, File(IosResidentArgv.RELATIVE_PATH).name))
      ?: return Outcome.Refused("the build the app runs recorded no compiler command line")
    val konanHome = konanHomeOf(argv)
      ?: return Outcome.Refused("the build the app runs names no Kotlin/Native distribution among its libraries")
    if (!File(installedSidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).isFile) {
      return Outcome.Refused("the build the app runs kept no klib closure; build the app once from Xcode")
    }
    val stamps = File(installedSidecars, IosResidentInputs.FILE_NAME).takeIf { it.isFile }
      ?.let { runCatching { IosResidentInputs.parse(it.readText()) }.getOrNull() }
      ?: return Outcome.Refused("the build the app runs kept no stamps of its libraries; build the app once from Xcode")
    IosResidentInputs.changed(stamps)?.let { path ->
      // Marked so the next app-cache run takes a new snapshot even though the module's own cache is current.
      runCatching { File(installedSidecars, IosDynamicCacheDriver.INSTALLED_STALE_NAME).writeText(path + "\n") }
      return Outcome.Refused(
        "${File(path).name} changed since the build the app runs (a module it depends on recompiled, or a plugin was " +
          "republished), and the app still runs the old one; build and install the app from Xcode",
      )
    }
    val promotion = File(installedSidecars, PROMOTION_SET_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    if (argv.any { it.endsWith(":$PROMOTE_OPTION=true") } && promotion == null) {
      return Outcome.Refused("the build the app runs promoted file-locals but kept no record of which")
    }
    if (promotion != null && promotionRefused(promotion)) {
      return Outcome.Refused(
        "the build the app runs promoted no file-local (a name collision refused it), and a unit promotes its own " +
          "files' names, which the app would not export",
      )
    }
    val recordedSources = argv.filter { it.endsWith(".kt") && !it.startsWith("-") }
    if (currentSources == null) return Outcome.Refused("the module's current source set is unknown")
    val recorded = recordedSources.toHashSet()
    currentSources.filterNot { it in recorded }.takeIf { it.isNotEmpty() }?.let { added ->
      return Outcome.Refused("${filesSentence(added)} new since the build the app runs")
    }
    val current = currentSources.toHashSet()
    recordedSources.filterNot { it in current }.takeIf { it.isNotEmpty() }?.let { removed ->
      return Outcome.Refused("${filesSentence(removed)} gone since the build the app runs")
    }
    val baseManifest = File(installedSidecars, MANIFEST_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    val dirty = when (val d = dirtySources(baseManifest, recordedSources, ::readSourceTextOrNull)) {
      is Dirty.Refused -> return Outcome.Refused(d.reason)
      is Dirty.Files -> d.paths
    }
    if (dirty.isEmpty()) {
      if (!revertEnabled()) return Outcome.Refused("no source file differs from the installed build")
      return revert(installedSidecars, liveSidecars, beforeMerge, literalKeysScope)
    }
    val snapshotSubjects = File(installedSidecars, SUBJECTS_NAME).takeIf { it.isFile }
      ?.let { runCatching { parseAdapterSubjects(it.readText()).sorted() }.getOrNull() }.orEmpty()
    val delta = deltaFor(baseManifest, snapshotSubjects, ::readSourceTextOrNull)
    delta.refusal?.let { return Outcome.Refused(it) }
    val decls = delta.decls
    val absent = delta.absent
    val frozen = frozenTableOptions(installedSidecars)
      ?: return Outcome.Refused("the build the app runs predates the literal frozen table; build and install the app once from Xcode")
    val extra = IosDeltaEntry.installDeclsOption(InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID, decls) +
      IosDeltaEntry.absentDeclsOption(InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID, absent) + frozen +
      (if (addedPrivate) installedIdsOption(installedSidecars, scratch) else emptyList())
    // Files whose literal keys the snapshot cannot supply ride along; the delta still carries only what the derivation
    // named. Each of them must be a source the installed build compiled, like every file of the unit.
    val refresh = IosResidentMerge.literalKeysToRefresh(installedSidecars, dirty.toSet(), ::readSourceTextOrNull)
      .filter { it in recorded }
    val baseRows = baseManifest?.let { ManifestText.parse(it) }?.rows.orEmpty()
    val unit = unitFiles(dirty, refresh, absent, baseRows, recorded)
    // Only a declaring file the installed build did not compile is left outside, and the unit cannot compile that one.
    val absentNames = absent.toHashSet()
    baseRows.firstOrNull { it.source !in unit && it.key.substringBefore('(') in absentNames }?.let { row ->
      return Outcome.Refused(
        "${row.key.substringBefore('(')} is also declared in ${row.source?.let { File(it).name } ?: "a file the manifest does not name"}, " +
          "which the installed build did not compile, so what a module compile promotes there is unknown",
      )
    }
    val output = File(scratch, "unit-klib")
    val sidecarBuildDir = File(scratch, "sidecars")
    val plan = when (val p = IosResidentUnit.plan(argv, unit, installedKlib, sidecarBuildDir, output, extra)) {
      is IosResidentUnit.Plan.Refused -> return Outcome.Refused(p.reason)
      is IosResidentUnit.Plan.Compile -> p
    }
    // A klib or a sidecar the previous unit wrote and this one does not would otherwise read as this unit's.
    output.deleteRecursively()
    File(output.path + ".klib").delete()
    sidecarBuildDir.deleteRecursively()
    val started = System.currentTimeMillis()
    val result = IosKonanWorkers.run(konanHome, listOf(IosKonanInvocation.konanCompiler(konanHome).path) + plan.argv, info)
      ?: return Outcome.Refused("the warm konan worker is not available, and a cold compile is no faster than Gradle's")
    val millis = System.currentTimeMillis() - started
    if (!result.succeeded || !plan.unitKlib.exists()) {
      return Outcome.Refused("the unit did not compile (exit ${result.exitCode}): ${result.output.takeLast(1500)}")
    }
    val generated = File(sidecarBuildDir, File(IosResidentArgv.RELATIVE_PATH).parent)
    File(generated, PROMOTION_SET_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }?.let {
      if (promotionRefused(it)) {
        return Outcome.Refused(
          "this edit makes a file-local name collide, so the module compile would promote nothing while the app " +
            "runs promoted names",
        )
      }
    }
    val unitManifest = File(generated, MANIFEST_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    val missing = undeclared(decls, unitManifest) ?: return Outcome.Refused("the unit wrote no readable manifest")
    if (missing.isNotEmpty()) {
      return Outcome.Refused(
        "the delta would carry ${namedOrSummarised(missing)}, which no file the unit compiled declares any more (a " +
          "changed signature)",
      )
    }
    beforeMerge()
    val merged = when (val m = IosResidentMerge.mergeInto(liveSidecars, installedSidecars, generated, unit.toSet(), literalKeysScope, ::readSourceTextOrNull)) {
      is IosResidentMerge.Result.Refused -> return Outcome.Refused(m.reason)
      is IosResidentMerge.Result.Ok -> m.value
    }
    // The merged manifest's stamp ties the record to this merge: a compile that rewrites the manifest later unties it.
    val token = File(liveSidecars, MANIFEST_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
      ?.let(::parseManifestStamp)?.token
      ?: return Outcome.Refused("the merged manifest carries no build stamp")
    return Outcome.Compiled(plan.unitKlib, generated, unit, millis, decls, absent, merged, token)
  }

  /**
   * A save that brings every source back to the installed build, settled without a compile. A module compile of those
   * sources would write the installed build's sidecars, so they are put back ([IosResidentMerge.restoreInto]), and the
   * reload uninstalls what earlier saves installed, as it does after that compile.
   */
  private fun revert(installedSidecars: File, liveSidecars: File, beforeMerge: () -> Unit, literalKeysScope: String?): Outcome {
    beforeMerge()
    val restored = when (val r = IosResidentMerge.restoreInto(liveSidecars, installedSidecars, literalKeysScope, ::readSourceTextOrNull)) {
      is IosResidentMerge.Result.Refused -> return Outcome.Refused(r.reason)
      is IosResidentMerge.Result.Ok -> r.value
    }
    val token = File(liveSidecars, MANIFEST_NAME).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
      ?.let(::parseManifestStamp)?.token
      ?: return Outcome.Refused("the installed build's manifest carries no build stamp")
    return Outcome.Reverted(restored, token)
  }

  /** Kill switch: `-Dhotswan.test.iosResidentRevert=false` sends a whole revert back to the module compile. */
  internal fun revertEnabled(): Boolean = System.getProperty("hotswan.test.iosResidentRevert") != "false"

  /** What warming the worker did: the file it compiled and how long that took, or why nothing ran. */
  sealed interface WarmUp {
    data class Warmed(val file: String, val millis: Long) : WarmUp

    data class Skipped(val reason: String) : WarmUp
  }

  /**
   * Warms the konan worker that the first resident save of a session would otherwise start cold.
   *
   * The worker lives in the Gradle daemon, and its first compile pays the JVM start, the compiler's class loading and a
   * cold JIT. So this compiles one unchanged source the installed build compiled, the way a save compiles its unit (the
   * snapshot's command line, libraries and plugins, the unit's module name), into a scratch tree of its own, and throws
   * the result away. Nothing is merged and no record is written, so a warm-up can never be read as a save. The source
   * is the smallest one that declares a composable, so the Compose and HotSwan passes run too.
   *
   * [keepUnit] leaves the unit and a [WARM_UP_UNIT_RECORD] of it for [warmUpDelta] in the same invocation.
   * [preferredSource] is tried first when the installed build compiled it: the file the IDE has open, the likeliest to be
   * saved, since compiling one file warms little of another's.
   */
  fun warmUp(
    installedKlib: File?,
    installedSidecars: File?,
    scratch: File,
    compile: (File, List<String>, (String) -> Unit) -> ToolResult? = IosKonanWorkers::run,
    keepUnit: Boolean = false,
    preferredSource: String? = null,
    info: (String) -> Unit,
  ): WarmUp {
    // Clear first: an earlier warm-up's unit must never reach this one's delta step.
    val dir = File(scratch, WARM_UP_DIR).apply { deleteRecursively() }
    if (installedKlib == null || !installedKlib.exists() || installedSidecars == null) {
      return WarmUp.Skipped("there is no snapshot of the build the app runs yet")
    }
    val argv = IosResidentArgv.read(File(installedSidecars, File(IosResidentArgv.RELATIVE_PATH).name))
      ?: return WarmUp.Skipped("the build the app runs recorded no compiler command line")
    val konanHome = konanHomeOf(argv) ?: return WarmUp.Skipped("the build the app runs names no Kotlin/Native distribution")
    val sources = warmUpCandidates(
      warmUpSources(argv.filter { it.endsWith(".kt") && !it.startsWith("-") }, ::readSourceTextOrNull),
      preferredSource,
    )
    if (sources.isEmpty()) return WarmUp.Skipped("no source the build the app runs compiled could be read")
    var skipped = WarmUp.Skipped("no source was tried")
    for (source in sources.take(WARM_UP_ATTEMPTS)) {
      val plan = when (val p = IosResidentUnit.plan(argv, listOf(source), installedKlib, File(dir, "sidecars"), File(dir, "unit-klib"))) {
        is IosResidentUnit.Plan.Refused -> {
          skipped = WarmUp.Skipped(p.reason)
          continue
        }
        is IosResidentUnit.Plan.Compile -> p
      }
      dir.deleteRecursively()
      val started = System.currentTimeMillis()
      val result = compile(konanHome, listOf(IosKonanInvocation.konanCompiler(konanHome).path) + plan.argv, info)
      val millis = System.currentTimeMillis() - started
      if (result?.succeeded == true && keepUnit) {
        File(dir.apply { mkdirs() }, WARM_UP_UNIT_RECORD).writeText("$source\n${plan.unitKlib.path}\n")
        return WarmUp.Warmed(source, millis)
      }
      dir.deleteRecursively()
      when {
        result == null -> return WarmUp.Skipped("the warm konan worker is not available")
        result.succeeded -> return WarmUp.Warmed(source, millis)
        else -> skipped = WarmUp.Skipped(
          "${File(source).name} did not compile alone (exit ${result.exitCode}): ${firstCompilerError(result.output)}",
        )
      }
    }
    return skipped
  }

  /**
   * The sources a warm-up tries, in order. First the ones a unit can compile alone: a unit is a module of its own
   * against the installed klib, so an `expect` there has no `actual` and an `actual` no `expect`. The word is matched
   * anywhere, so a comment only demotes a file. Then the ones declaring a composable, so the Compose pass runs; then
   * the smallest, which holds the worker's lock the least.
   */
  internal fun warmUpSources(sources: List<String>, read: (String) -> String?): List<String> =
    sources.mapNotNull { path -> read(path)?.let { path to it } }
      .sortedWith(compareBy({ EXPECT_OR_ACTUAL.containsMatchIn(it.second) }, { "@Composable" !in it.second }, { it.second.length }))
      .map { it.first }

  private val EXPECT_OR_ACTUAL = Regex("""\b(expect|actual)\b""")

  /** [ranked] with [preferred] first when it is one of them (the same file by canonical path), else unchanged. */
  internal fun warmUpCandidates(ranked: List<String>, preferred: String?): List<String> {
    val canonical = { path: String -> runCatching { File(path).canonicalPath }.getOrDefault(path) }
    val wanted = preferred?.takeIf { it.isNotBlank() }?.let(canonical) ?: return ranked
    val hit = ranked.firstOrNull { canonical(it) == wanted } ?: return ranked
    return listOf(hit) + ranked.filter { it != hit }
  }

  /** A file that fails for a reason [warmUpSources] does not know costs one attempt, not the warm-up. */
  private const val WARM_UP_ATTEMPTS = 3

  /**
   * The compiler's first error line, else its last line: one line, for a skip that names why. The worker's compiler
   * prints `path:line:col: error: message` (the CLI's plain renderer) with the source line and a caret line after it,
   * so its last line is a caret; Gradle's own renderer prints `e: `.
   */
  internal fun firstCompilerError(output: String): String {
    val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    val error = lines.firstOrNull { it.startsWith("e: ") || it.startsWith("error: ") || ": error: " in it }
    return (error ?: lines.lastOrNull() ?: "no output").take(300)
  }

  /** What warming the delta build did: how long it took, or why nothing ran. */
  sealed interface DeltaWarmUp {
    data class Built(val millis: Long) : DeltaWarmUp

    data class Skipped(val reason: String) : DeltaWarmUp
  }

  /**
   * Warms the backend that the first save's delta build would otherwise start cold.
   *
   * [warmUp] loads the compiler's front half. A save's delta is a per-file dynamic cache (the backend, LLVM and the
   * link), which no klib compile loads. This builds a per-file cache of the unit's own source the way a resident save
   * builds its delta ([IosCachePurpose.UNIT_RELOAD], reading the real `app/` and `deps/`), into a `reload/` of its own
   * ([IosDynamicCacheLayout.reloadView]), on the warm worker only, and deletes the whole tree. It reads the unit the
   * unit step of the same invocation left. Being a separate task keeps a build cancelled during that step from starting
   * it (a cancel interrupts the task's thread, but the worker's socket read ignores that and the action runs on).
   */
  fun warmUpDelta(
    installedKlib: File?,
    installedSidecars: File?,
    scratch: File,
    newDriver: (unitKlib: File, klibFiles: Set<File>, konanHome: File, reloadView: File) -> IosDynamicCacheDriver,
    compile: (File, List<String>, (String) -> Unit) -> ToolResult? = IosKonanWorkers::run,
    info: (String) -> Unit,
  ): DeltaWarmUp {
    val dir = File(scratch, WARM_UP_DIR)
    try {
      val record = File(dir, WARM_UP_UNIT_RECORD).takeIf { it.isFile }?.readLines()?.filter(String::isNotBlank)
      val source = record?.getOrNull(0)
      val unitKlib = record?.getOrNull(1)?.let(::File)?.takeIf { it.exists() }
      if (source == null || unitKlib == null) return DeltaWarmUp.Skipped("the unit step left no unit to build a delta from")
      if (installedKlib == null || installedSidecars == null) {
        return DeltaWarmUp.Skipped("there is no snapshot of the build the app runs yet")
      }
      val argv = IosResidentArgv.read(File(installedSidecars, File(IosResidentArgv.RELATIVE_PATH).name))
        ?: return DeltaWarmUp.Skipped("the build the app runs recorded no compiler command line")
      val konanHome = konanHomeOf(argv)
        ?: return DeltaWarmUp.Skipped("the build the app runs names no Kotlin/Native distribution")
      val closure = File(installedSidecars, IosDynamicCacheDriver.INSTALLED_CLOSURE_NAME).takeIf { it.isFile }
        ?.readLines()?.filter(String::isNotBlank)?.map(::File)
      if (closure.isNullOrEmpty()) return DeltaWarmUp.Skipped("the build the app runs kept no klib closure")
      // The driver refuses a closure it cannot resolve by throwing (IosDynamicCacheUnavailable), with its reason.
      val arguments = runCatching {
        newDriver(unitKlib, (closure + installedKlib).toSet(), konanHome, File(dir, "reload"))
          .preparePerFileCache(source, IosCachePurpose.UNIT_RELOAD)
      }.getOrElse { return DeltaWarmUp.Skipped("${it.javaClass.simpleName}: ${it.message}") }
      val started = System.currentTimeMillis()
      val result = compile(konanHome, arguments, info) ?: return DeltaWarmUp.Skipped("the warm konan worker is not available")
      val millis = System.currentTimeMillis() - started
      return if (result.succeeded) {
        DeltaWarmUp.Built(millis)
      } else {
        DeltaWarmUp.Skipped("the per-file cache did not build (exit ${result.exitCode}): ${firstCompilerError(result.output)}")
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  /**
   * The unit's option naming the installed build's literal frozen table; empty when that build wrote no literal keys
   * (no literal patching, nothing to freeze), and `null` when it wrote keys but no table: it is older than the table,
   * and a unit without it would key what the module compile freezes.
   */
  internal fun frozenTableOptions(installedSidecars: File): List<String>? {
    val table = File(installedSidecars, IosDynamicCacheDriver.LITERAL_FROZEN_NAME)
    return when {
      table.isFile -> listOf("-P", "plugin:${InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID}:$LITERAL_FROZEN_OPTION=${table.path}")
      File(installedSidecars, LITERAL_KEYS_NAME).isDirectory -> null
      else -> emptyList()
    }
  }

  /** The compiler plugin's option naming the installed frozen table; pinned against the plugin's by a test. */
  internal const val LITERAL_FROZEN_OPTION: String = "literalFrozenFrom"

  /**
   * The pre plugin's option naming a file of the ids the installed build registered, one per line: its producer then
   * expands a private composable the app never registered instead of calling it by an id the app lacks. Empty when that
   * build kept no registry: the unit then calls such a composable by id, and the save's own audit sends it to the
   * delta.
   */
  internal fun installedIdsOption(installedSidecars: File, scratch: File): List<String> {
    val registry = File(installedSidecars, EXIT_REGISTRY_IDS_FILE_NAME).takeIf { it.isFile }
      ?.let { runCatching { it.readText() }.getOrNull() } ?: return emptyList()
    val ids = parseRegisteredIds(registry).takeIf { it.isNotEmpty() } ?: return emptyList()
    val out = File(scratch, INSTALLED_IDS_NAME)
    val written = runCatching {
      out.parentFile?.mkdirs()
      out.writeText(ids.sorted().joinToString("\n", postfix = "\n"))
    }
    if (written.isFailure) return emptyList()
    return listOf("-P", "plugin:${InterpreterCompilerGradlePlugin.PRE_COMPILER_PLUGIN_ID}:${IosResidentUnit.INSTALLED_IDS_OPTION}=${out.path}")
  }

  /** Under the resident scratch dir: [installedIdsOption]'s id list. */
  internal const val INSTALLED_IDS_NAME: String = "installed-ids.txt"

  private const val LITERAL_KEYS_NAME = "literal-keys"

  /** Under the resident scratch dir, apart from a save's `unit-klib` and `sidecars`. */
  internal const val WARM_UP_DIR: String = "warmup"

  /** The unit step's hand-over to the delta step: the source's path, then the unit klib's. */
  internal const val WARM_UP_UNIT_RECORD: String = "unit.txt"

  /**
   * The files the unit compiles: the [dirty] ones, the ones whose literal keys only a compile can supply ([refresh]),
   * and every file declaring a name of [absent] that the installed build compiled. The compiler matches a name the
   * delta must define against the whole module by name (`promotionSetForCarried`), so a module compile promotes what
   * such a file's same-named declaration reads, and only compiling that file says what that is (e.g. two screens that
   * each declare a private `Charcoal` are compiled together when either is edited).
   */
  internal fun unitFiles(
    dirty: List<String>,
    refresh: List<String>,
    absent: List<String>,
    baseRows: List<ManifestText.Row>,
    recorded: Set<String>,
  ): List<String> {
    val names = absent.toHashSet()
    val owners = baseRows.filter { it.key.substringBefore('(') in names }.mapNotNull { it.source }.filter { it in recorded }
    return (dirty + refresh + owners).distinct()
  }

  /**
   * The declarations of [decls] that [unitManifest] has no row for, or null when there is no readable manifest. Every
   * declaration the delta names has to be one the unit compiled, or the entry would silently carry less than it was
   * asked to; the usual cause is a declaration whose signature this save changed (its old key still names it).
   */
  internal fun undeclared(decls: List<String>, unitManifest: String?): List<String>? {
    val keys = unitManifest?.let { ManifestText.parse(it) }?.rows?.mapTo(HashSet()) { it.key } ?: return null
    return decls.filterNot { it in keys }
  }

  /** `"A.kt is"` or `"A.kt, B.kt and 3 more are"`: the subject of a refusal about [paths]. */
  private fun filesSentence(paths: List<String>): String {
    val names = paths.map { File(it).name }.sorted()
    val shown = names.take(NAMED_FILES) + listOfNotNull((names.size - NAMED_FILES).takeIf { it > 0 }?.let { "$it more" })
    val listed = if (shown.size == 1) shown[0] else shown.dropLast(1).joinToString() + " and " + shown.last()
    return listed + if (names.size == 1) " is" else " are"
  }

  private const val NAMED_FILES = 5
  private const val MANIFEST_NAME = "op-stream-manifest.json"
  private const val PROMOTION_SET_NAME = "op-stream-promotion-set.json"
  private const val SUBJECTS_NAME = "op-stream-adapter-subjects.json"
  private const val PROMOTE_OPTION = "promoteFileLocalRefs"
}

/** What both warm-up steps share: the snapshot they compile against, their scratch tree, and never up to date. */
@DisableCachingByDefault(because = "Works on the installed app snapshot and its own scratch tree; never up to date")
internal abstract class HotSwanIosResidentWarmupBase : DefaultTask() {

  /** `build/hotswan-ios-dyncache/<target>`, whose `installed-klib/` holds the snapshot of the build the app runs. */
  @get:Internal abstract val dynamicCacheRoot: DirectoryProperty

  @get:Internal abstract val scratchDir: DirectoryProperty

  /** `-PhotswanIosWarmupSource=<path>`: the source to warm first, the one the IDE has open. */
  @get:Internal abstract val preferredSource: Property<String>

  init {
    outputs.upToDateWhen { false }
  }

  /** The one kept build of the app: its klib and sidecars, or [skip] saying why a warm-up has none. */
  protected class Snapshot(val klib: File?, val sidecars: File?, val skip: String? = null)

  protected fun snapshot(): Snapshot {
    val homes = File(IosDynamicCacheLayout(dynamicCacheRoot.get().asFile).root, "installed-klib")
      .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
    val home = homes.singleOrNull()
      ?: return Snapshot(null, null, "there is no single snapshot of the build the app runs (${homes.size} found)")
    return Snapshot(
      klib = home.listFiles()?.singleOrNull { !it.name.startsWith(".") },
      sidecars = File(home, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).takeIf { it.isDirectory },
    )
  }
}

/**
 * `hotswanIosResidentWarmupUnit<Target>`: [IosResidentCompile.warmUp] as a task. It leaves the unit it compiled for
 * [HotSwanIosResidentWarmupTask], which the IDE's pre-warm runs; run alone it warms the front half only. It writes
 * nothing but its own scratch tree, so it needs no opt-in, and it never fails the build: a warm-up that could not run
 * costs the first save its cold start, which is what it costs without one.
 */
@DisableCachingByDefault(because = "Warms the resident compiler for the next save; its effect is a scratch tree, not a build output")
internal abstract class HotSwanIosResidentWarmupUnitTask : HotSwanIosResidentWarmupBase() {

  @TaskAction
  fun warmUp() {
    val snapshot = snapshot()
    val outcome = if (snapshot.skip != null) {
      IosResidentCompile.WarmUp.Skipped(snapshot.skip)
    } else {
      runCatching {
        IosResidentCompile.warmUp(
          installedKlib = snapshot.klib,
          installedSidecars = snapshot.sidecars,
          scratch = scratchDir.get().asFile,
          keepUnit = true,
          preferredSource = preferredSource.orNull,
          info = { logger.info(it) },
        )
      }.getOrElse { IosResidentCompile.WarmUp.Skipped("${it.javaClass.simpleName}: ${it.message}") }
    }
    when (outcome) {
      is IosResidentCompile.WarmUp.Warmed ->
        logger.quiet("$IOS_RESIDENT_WARMED_HEAD${outcome.millis} ms (${File(outcome.file).name})")
      is IosResidentCompile.WarmUp.Skipped -> logger.quiet("$IOS_RESIDENT_WARMUP_SKIPPED_HEAD${outcome.reason}")
    }
  }
}

/**
 * `hotswanIosResidentWarmup<Target>`, the one the IDE's pre-warm runs: the unit step, then
 * [IosResidentCompile.warmUpDelta] on the unit it left. Two tasks rather than one, because a cancelled build finishes
 * the task it is in and starts no other, so a save that arrives during the unit step does not also wait out a delta
 * build. The delta's inputs are the resident reload's own (the cache layout, the stubs, the target, the backend
 * threads).
 */
@DisableCachingByDefault(because = "Warms the resident delta build for the next save; its effect is a scratch tree, not a build output")
internal abstract class HotSwanIosResidentWarmupTask : HotSwanIosResidentWarmupBase() {

  /** Set only where the dynamic-cache topology is built; unset, the delta step skips by name. */
  @get:Internal abstract val deltaTargetName: Property<String>

  @get:Internal abstract val deltaStubFrameworkDir: DirectoryProperty

  @get:Internal abstract val deltaBackendThreads: Property<Int>

  @TaskAction
  fun warmUpDelta() {
    val scratch = scratchDir.get().asFile
    val snapshot = snapshot()
    val outcome = when {
      !deltaTargetName.isPresent -> {
        File(scratch, IosResidentCompile.WARM_UP_DIR).deleteRecursively()
        IosResidentCompile.DeltaWarmUp.Skipped("this module builds no dynamic-cache topology, which a resident delta stands on")
      }
      snapshot.skip != null -> {
        File(scratch, IosResidentCompile.WARM_UP_DIR).deleteRecursively()
        IosResidentCompile.DeltaWarmUp.Skipped(snapshot.skip)
      }
      else -> runCatching {
        IosResidentCompile.warmUpDelta(
          installedKlib = snapshot.klib,
          installedSidecars = snapshot.sidecars,
          scratch = scratch,
          newDriver = { unitKlib, klibFiles, konanHome, reloadView ->
            iosDynamicCacheDriver(
              appKlibFiles = setOf(unitKlib),
              klibFiles = klibFiles,
              cacheRoot = dynamicCacheRoot.get().asFile,
              targetName = deltaTargetName.get(),
              stubFrameworkDir = deltaStubFrameworkDir.orNull?.asFile,
              konanHome = konanHome,
              backendThreads = deltaBackendThreads.orNull,
              archiveExtractRoot = File(reloadView.parentFile, "included"),
              info = { logger.info(it) },
              log = { logger.info(it) },
              reloadView = reloadView,
            )
          },
          info = { logger.info(it) },
        )
      }.getOrElse { IosResidentCompile.DeltaWarmUp.Skipped("${it.javaClass.simpleName}: ${it.message}") }
    }
    when (outcome) {
      is IosResidentCompile.DeltaWarmUp.Built -> logger.quiet("$IOS_RESIDENT_DELTA_WARMED_HEAD${outcome.millis} ms")
      is IosResidentCompile.DeltaWarmUp.Skipped -> logger.quiet("$IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD${outcome.reason}")
    }
  }
}

/** The warm-up's lines, which the IDE's pre-warm reads back (pinned there against this source). */
internal const val IOS_RESIDENT_WARMED_HEAD: String = "hotswan-ios: resident compiler warmed in "
internal const val IOS_RESIDENT_WARMUP_SKIPPED_HEAD: String = "hotswan-ios: resident warm-up skipped: "
internal const val IOS_RESIDENT_DELTA_WARMED_HEAD: String = "hotswan-ios: resident delta build warmed in "
internal const val IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD: String = "hotswan-ios: resident delta warm-up skipped: "

/**
 * `hotswanIosResidentCompile<Target>`: [IosResidentCompile.compile] for one module, and a line saying what it did. It
 * depends on nothing, the module compile included, because that compile is the cost it exists to avoid; every input is
 * read at execution and every file it writes is under [scratchDir].
 */
@DisableCachingByDefault(because = "Reads current sources and the installed app snapshot at execution and writes only its scratch tree; never up to date")
internal abstract class HotSwanIosResidentCompileTask : DefaultTask() {

  /** `build/hotswan-ios-dyncache/<target>`, whose `installed-klib/` holds the snapshot of the build the app runs. */
  @get:Internal abstract val dynamicCacheRoot: DirectoryProperty

  /** What the module's compile reads now (its `sources`), read at execution; no dependency on that compile. */
  @get:Internal abstract val currentSources: ConfigurableFileCollection

  @get:Internal abstract val scratchDir: DirectoryProperty

  /** The module's `generated/hotswan-v2`: the merge's target, and the live manifest and subjects the derivation reads. */
  @get:Internal abstract val liveSidecarDir: DirectoryProperty

  /** Whether this module builds the dynamic-cache topology the resident delta stands on (`hotswanIosDynamicCache`). */
  @get:Internal abstract val dynamicCacheOn: Property<Boolean>

  /**
   * Whether a resident reload is among the requested tasks ([iosPreBuildSnapshotRequested]). The merge rewrites the live
   * manifest as a module compile does, so it first takes the same pre-build snapshot, which the reload's baseline seed
   * reads on a session's first save; a resident compile run on its own takes none, for the reason that rule states.
   */
  @get:Internal abstract val preBuildSnapshot: Property<Boolean>

  /**
   * `-PhotswanIosResident=true`. When off, the task refuses by name and writes nothing: resident saves are opt-in, and
   * the merge writes the module's own sidecars. Not `enabled`, which is every task's own flag.
   */
  @get:Internal abstract val optedIn: Property<Boolean>

  /** The scope of `literal-keys/` this target's compile writes; absent keeps the shared directory only. */
  @get:Internal abstract val literalKeysScope: Property<String>

  /** Hands the unit the app's registered ids, so a newly added private composable expands (hotswanIosAddedPrivate). */
  @get:Internal abstract val addedPrivate: Property<Boolean>

  init {
    outputs.upToDateWhen { false }
  }

  @TaskAction
  fun compileUnit() {
    val record = File(scratchDir.get().asFile, IosResidentRecord.FILE_NAME).apply { delete() }
    if (!optedIn.getOrElse(false)) {
      val reason = "resident saves are off; pass -PhotswanIosResident=true to try one"
      IosResidentRecord.write(record, IosResidentRecord.Refused(reason))
      logger.quiet("hotswan-ios: no resident compile: $reason")
      return
    }
    if (!dynamicCacheOn.getOrElse(true)) {
      val reason = "resident saves stand on the dynamic-cache topology, which this project turns off (hotswanIosDynamicCache=false)"
      IosResidentRecord.write(record, IosResidentRecord.Refused(reason))
      logger.quiet("hotswan-ios: no resident compile: $reason")
      return
    }
    val live = liveSidecarDir.get().asFile
    val layout = IosDynamicCacheLayout(dynamicCacheRoot.get().asFile)
    // One module per cache root, so its one kept build is the app module's own.
    val homes = File(layout.root, "installed-klib").listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
    val home = homes.singleOrNull()
    val outcome = if (home == null) {
      IosResidentCompile.Outcome.Refused(
        when {
          homes.isNotEmpty() ->
            "${homes.size} installed builds are kept under ${layout.root.path}, so which one the app runs is unknown"
          layout.app.listFiles().orEmpty().none { it.isDirectory } ->
            "this module builds no app cache of its own (a library module, or the app module before its first Xcode " +
              "build), so there is no build the app runs to compile against; its saves take the instant reload"
          else -> "there is no snapshot of the build the app runs yet; the next Xcode build of the app takes one"
        },
      )
    } else {
      IosResidentCompile.compile(
        installedKlib = home.listFiles()?.singleOrNull { !it.name.startsWith(".") },
        installedSidecars = File(home, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).takeIf { it.isDirectory },
        currentSources = runCatching { currentSources.files.filter { it.name.endsWith(".kt") }.map { it.path } }.getOrNull(),
        scratch = scratchDir.get().asFile,
        liveSidecars = live,
        info = { logger.info(it) },
        beforeMerge = { if (preBuildSnapshot.getOrElse(false)) writeIosPreBuildManifestSnapshot(File(live, MANIFEST_NAME)) },
        literalKeysScope = literalKeysScope.orNull,
        addedPrivate = addedPrivate.getOrElse(true),
      )
    }
    IosResidentRecord.write(
      record,
      when (outcome) {
        is IosResidentCompile.Outcome.Compiled -> IosResidentRecord.Compiled(
          unitKlib = outcome.unitKlib.path,
          installedKlib = home?.listFiles()?.singleOrNull { !it.name.startsWith(".") }?.path.orEmpty(),
          installedSidecars = home?.let { File(it, IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR).path }.orEmpty(),
          decls = outcome.decls,
          absentDecls = outcome.absentDecls,
          unitFiles = outcome.unit,
          millis = outcome.millis,
          manifestToken = outcome.manifestToken,
        )
        is IosResidentCompile.Outcome.Refused -> IosResidentRecord.Refused(outcome.reason)
        is IosResidentCompile.Outcome.Reverted -> IosResidentRecord.Reverted(outcome.manifestToken)
      },
    )
    when (outcome) {
      is IosResidentCompile.Outcome.Compiled -> logger.quiet(
        "hotswan-ios: resident compile of ${outcome.unit.size} file(s) in ${outcome.millis} ms, " +
          "${outcome.decls.size} declaration(s) carried, ${outcome.merged} sidecar(s) merged: " +
          outcome.unit.joinToString { File(it).name },
      )
      is IosResidentCompile.Outcome.Refused -> logger.quiet("hotswan-ios: no resident compile: ${outcome.reason}")
      is IosResidentCompile.Outcome.Reverted -> logger.quiet(
        "hotswan-ios: no resident compile needed: no source file differs from the installed build, so its " +
          "${outcome.restored} sidecar(s) were put back and the reload settles what earlier saves installed",
      )
    }
  }

  private companion object {
    const val MANIFEST_NAME = "op-stream-manifest.json"
  }
}
