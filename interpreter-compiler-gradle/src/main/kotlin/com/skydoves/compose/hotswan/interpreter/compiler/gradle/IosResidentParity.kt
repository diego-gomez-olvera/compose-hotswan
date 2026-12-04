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

import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Checks whether a file compiled alone writes the same op-streams the module compile wrote. A resident save compiles
 * only the files it changed, against the installed klib as a library, and an instant reload in resident mode pushes
 * that unit's op-streams. This compiles every source the installed build compiled, each alone, the way a save's unit
 * does, and compares each composable's stream with the installed build's, byte for byte, by funKey. Every source must
 * still be the text the installed build compiled, so a difference is the unit's view of the module, never an edit.
 */
internal object IosResidentParity {

  /**
   * One file: the unit's refusal or compile error, or how its composables compared with the module compile's. Streams
   * are what an instant push sends; rows are what the gate reads (`fp` decides whether a declaration moved), so a row
   * that differs on an unedited file is a change the gate would see in every save of that file.
   */
  data class FileResult(
    val file: String,
    val error: String? = null,
    val identical: List<String> = emptyList(),
    val differ: List<String> = emptyList(),
    val unitOnly: List<String> = emptyList(),
    val moduleOnly: List<String> = emptyList(),
    val rowsIdentical: Int = 0,
    val rowsDiffer: List<String> = emptyList(),
  )

  sealed interface Outcome {
    data class Compared(val files: List<FileResult>) : Outcome

    data class Refused(val reason: String) : Outcome
  }

  fun run(
    installedKlib: File?,
    installedSidecars: File?,
    scratch: File,
    only: Set<String>?,
    compile: (File, List<String>, (String) -> Unit) -> ToolResult? = IosKonanWorkers::run,
    info: (String) -> Unit,
  ): Outcome {
    if (installedKlib == null || !installedKlib.exists() || installedSidecars == null) {
      return Outcome.Refused("there is no snapshot of the build the app runs; build the app once from Xcode")
    }
    val argv = IosResidentArgv.read(File(installedSidecars, File(IosResidentArgv.RELATIVE_PATH).name))
      ?: return Outcome.Refused("the build the app runs recorded no compiler command line")
    val konanHome = IosResidentCompile.konanHomeOf(argv) ?: return Outcome.Refused("the build the app runs names no Kotlin/Native distribution")
    val recorded = argv.filter { it.endsWith(".kt") && !it.startsWith("-") }
    val manifestText = File(installedSidecars, MANIFEST_NAME).takeIf { it.isFile }?.readText()
      ?: return Outcome.Refused("the build the app runs kept no manifest")
    when (val dirty = IosResidentCompile.dirtySources(manifestText, recorded, ::readSourceTextOrNull)) {
      is IosResidentCompile.Dirty.Refused -> return Outcome.Refused(dirty.reason)
      is IosResidentCompile.Dirty.Files -> if (dirty.paths.isNotEmpty()) {
        return Outcome.Refused("${dirty.paths.size} source(s) differ from the installed build (${File(dirty.paths.first()).name}), so a difference could be an edit")
      }
    }
    val module = ManifestText.parse(manifestText) ?: return Outcome.Refused("the installed build's manifest could not be read")
    val frozen = IosResidentCompile.frozenTableOptions(installedSidecars)
      ?: return Outcome.Refused("the build the app runs predates the literal frozen table")
    val moduleStreams = module.composables.associate { it.funKey to it.text }
    val moduleRows = module.rows.groupBy { it.source }
    val dir = File(scratch, PARITY_DIR)
    val results = ArrayList<FileResult>()
    for (source in recorded.filter { only == null || File(it).name in only || it in only }) {
      val rows = moduleRows[source].orEmpty()
      if (rows.isEmpty()) continue // a file with no reloadable declaration has no stream to compare
      dir.deleteRecursively()
      val sidecars = File(dir, "sidecars")
      val plan = when (val p = IosResidentUnit.plan(argv, listOf(source), installedKlib, sidecars, File(dir, "unit-klib"), frozen)) {
        is IosResidentUnit.Plan.Refused -> {
          results += FileResult(source, error = p.reason)
          continue
        }
        is IosResidentUnit.Plan.Compile -> p
      }
      val result = compile(konanHome, listOf(IosKonanInvocation.konanCompiler(konanHome).path) + plan.argv, info)
      if (result == null) return Outcome.Refused("the warm konan worker is not available")
      if (!result.succeeded) {
        results += FileResult(source, error = "exit ${result.exitCode}: ${IosResidentCompile.firstCompilerError(result.output)}")
        continue
      }
      val unitManifest = File(File(sidecars, File(IosResidentArgv.RELATIVE_PATH).parent), MANIFEST_NAME).takeIf { it.isFile }
        ?.readText()?.let { ManifestText.parse(it) }
      if (unitManifest == null) {
        results += FileResult(source, error = "the unit wrote no readable manifest")
        continue
      }
      results += compare(source, rows, moduleStreams, unitManifest)
    }
    dir.deleteRecursively()
    return Outcome.Compared(results)
  }

  /** [rows] are the module's rows for [source]; a key's stream is the composable of its funKey on each side. */
  internal fun compare(source: String, rows: List<ManifestText.Row>, moduleStreams: Map<Int, String>, unit: ManifestText): FileResult {
    val unitRows = unit.rows.filter { it.source == source }.associateBy { it.key }
    val unitStreams = unit.composables.associate { it.funKey to it.text }
    val identical = ArrayList<String>()
    val differ = ArrayList<String>()
    val unitOnly = ArrayList<String>()
    val moduleOnly = ArrayList<String>()
    for (row in rows) {
      val unitRow = unitRows[row.key]
      val moduleStream = moduleStreams[declKeyToFunKey(row.key)]?.takeIf { row.covered }
      val unitStream = unitStreams[declKeyToFunKey(row.key)]?.takeIf { unitRow?.covered == true }
      when {
        moduleStream == null && unitStream == null -> Unit
        moduleStream == null -> unitOnly += row.key
        unitStream == null -> moduleOnly += row.key
        moduleStream == unitStream -> identical += row.key
        else -> differ += row.key
      }
    }
    val rowsDiffer = ArrayList<String>()
    var rowsIdentical = 0
    for (key in (rows.map { it.key } + unitRows.keys).distinct()) {
      val moduleRow = rows.firstOrNull { it.key == key }?.text
      if (moduleRow != null && moduleRow == unitRows[key]?.text) rowsIdentical++ else rowsDiffer += key
    }
    return FileResult(source, null, identical, differ, unitOnly, moduleOnly, rowsIdentical, rowsDiffer)
  }

  /** One line per file, then the totals: what the report file holds. */
  internal fun render(files: List<FileResult>): String = buildString {
    append("file\terror\tidentical\tdiffer\tunit_only\tmodule_only\trows_identical\trows_differ\tkeys_that_differ\n")
    for (f in files) {
      append(File(f.file).name).append('\t').append(f.error ?: "-").append('\t')
      append(f.identical.size).append('\t').append(f.differ.size).append('\t').append(f.unitOnly.size).append('\t').append(f.moduleOnly.size)
      append('\t').append(f.rowsIdentical).append('\t').append(f.rowsDiffer.size)
      append('\t').append((f.differ + f.unitOnly.map { "+$it" } + f.moduleOnly.map { "-$it" } + f.rowsDiffer.map { "~$it" }).joinToString(" ")).append('\n')
    }
  }

  internal fun summary(files: List<FileResult>): String =
    "${files.size} file(s) compiled alone (${files.count { it.error != null }} refused or failed): " +
      "${files.sumOf { it.identical.size }} stream(s) identical to the module compile's, ${files.sumOf { it.differ.size }} different, " +
      "${files.sumOf { it.unitOnly.size }} covered only by the unit, ${files.sumOf { it.moduleOnly.size }} only by the module; " +
      "${files.sumOf { it.rowsIdentical }} row(s) identical, ${files.sumOf { it.rowsDiffer.size }} different"

  private const val MANIFEST_NAME = "op-stream-manifest.json"
  internal const val PARITY_DIR: String = "parity"
}

/**
 * `hotswanIosResidentParity<Target>`: [IosResidentParity.run] over the installed build, writing
 * `build/hotswan-resident/<target>/parity-report.tsv` and one summary line. Diagnostic only: nothing reloads, and only
 * its own scratch tree is written. `-PhotswanIosParityFiles=<name,...>` limits it to some files.
 */
@DisableCachingByDefault(because = "Diagnostic compile against the installed app snapshot; writes only a scratch report")
internal abstract class HotSwanIosResidentParityTask : HotSwanIosResidentWarmupBase() {

  @get:Internal abstract val onlyFiles: Property<String>

  @TaskAction
  fun compare() {
    val snapshot = snapshot()
    val scratch = scratchDir.get().asFile
    val outcome = snapshot.skip?.let { IosResidentParity.Outcome.Refused(it) } ?: IosResidentParity.run(
      installedKlib = snapshot.klib,
      installedSidecars = snapshot.sidecars,
      scratch = scratch,
      only = onlyFiles.orNull?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet(),
      info = { logger.info(it) },
    )
    when (outcome) {
      is IosResidentParity.Outcome.Refused -> logger.quiet("hotswan-ios: resident parity not checked: ${outcome.reason}")
      is IosResidentParity.Outcome.Compared -> {
        val report = File(scratch, "parity-report.tsv")
        report.parentFile.mkdirs()
        report.writeText(IosResidentParity.render(outcome.files))
        logger.quiet("hotswan-ios: resident parity: ${IosResidentParity.summary(outcome.files)} (${report.path})")
      }
    }
  }
}
