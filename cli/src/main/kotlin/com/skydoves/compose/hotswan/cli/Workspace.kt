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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The CLI's files under `<project>/.hotswan/`, the directory the IDE plugin already uses (and already
 * keeps out of git with a nested `.gitignore` of `*`).
 *
 *  - `cli/project.json`: the discovery cache, keyed by [Fingerprint].
 *  - `cli/config.json`: choices the user made once (a variant per module, the app id).
 *  - `cli/state.json`: when the last reload started, for change detection.
 *  - `runs/<id>/`: one directory per reload: logs, receipt, screenshots, the report.
 */
internal class Workspace(val root: File) {
  val dir: File = File(root, ".hotswan")
  val cliDir: File = File(dir, "cli")
  val runsDir: File = File(dir, "runs")

  fun ensure() {
    cliDir.mkdirs()
    val ignore = File(dir, ".gitignore")
    if (!ignore.isFile || ignore.readText().trim() != "*") runCatching { ignore.writeText("*\n") }
  }

  // ── Small JSON key/value files ──────────────────────────────────────────────

  private fun readObject(name: String): Map<String, JsonElement> {
    val f = File(cliDir, name)
    if (!f.isFile) return emptyMap()
    return runCatching { JSON.parseToJsonElement(f.readText()).jsonObject.toMap() }.getOrDefault(emptyMap())
  }

  /** Written to a temp file of this process's own and moved into place, so a reader never sees half a file. */
  private fun writeObject(name: String, values: Map<String, JsonElement>) {
    ensure()
    val f = File(cliDir, name)
    val tmp = File(cliDir, "$name.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
    try {
      tmp.writeText(JSON.encodeToString(JsonObject.serializer(), JsonObject(values)))
      Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: IOException) {
      tmp.delete()
      throw CliFailure(ExitCode.NOT_READY, "Could not write ${f.path}: ${e.message}", "Check that the project directory is writable.")
    }
  }

  /**
   * Runs [block] holding the workspace's exclusive lock, so two CLIs in one project (an agent running `ui tap`
   * beside a `reload`, or an MCP server beside a terminal) cannot lose each other's read-modify-write.
   */
  fun <T> locked(block: () -> T): T {
    ensure()
    try {
      FileChannel.open(File(cliDir, ".lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
        ch.lock().use { return block() }
      }
    } catch (e: IOException) {
      throw CliFailure(ExitCode.NOT_READY, "Could not lock ${cliDir.path}: ${e.message}", "Check that the project directory is writable.")
    }
  }

  /** Writes [file] through a temp file of this process's own and an atomic move. */
  fun writeAtomically(file: File, text: String) {
    val tmp = File(file.parentFile, "${file.name}.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
    try {
      tmp.writeText(text)
      Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: IOException) {
      tmp.delete()
      throw CliFailure(ExitCode.NOT_READY, "Could not write ${file.path}: ${e.message}", "Check that the project directory is writable.")
    }
  }

  private fun update(name: String, change: (MutableMap<String, JsonElement>) -> Unit) = locked {
    val map = readObject(name).toMutableMap()
    change(map)
    writeObject(name, map)
  }

  fun config(key: String): String? = readObject("config.json")[key]?.jsonPrimitive?.contentOrNull

  fun setConfig(key: String, value: String?) = update("config.json") { map ->
    if (value == null) map.remove(key) else map[key] = JsonPrimitive(value)
  }

  fun state(key: String): String? = readObject("state.json")[key]?.jsonPrimitive?.contentOrNull

  fun setState(values: Map<String, String>) = update("state.json") { map ->
    values.forEach { (k, v) -> map[k] = JsonPrimitive(v) }
  }

  // ── Discovery cache ─────────────────────────────────────────────────────────

  fun cachedModel(): Pair<ProjectModel, String>? {
    val f = File(cliDir, "project.json")
    if (!f.isFile) return null
    return runCatching {
      val o = JSON.parseToJsonElement(f.readText()).jsonObject
      val fingerprint = o["fingerprint"]?.jsonPrimitive?.contentOrNull ?: return null
      val model = ProjectModel.parse(JSON.encodeToString(JsonElement.serializer(), o["model"] ?: return null))
      model to fingerprint
    }.getOrNull()
  }

  fun saveModel(model: ProjectModel, fingerprint: String) {
    writeObject("project.json", mapOf("fingerprint" to JsonPrimitive(fingerprint), "model" to model.toJson()))
  }

  // ── Runs ───────────────────────────────────────────────────────────────────

  fun newRun(kind: String): File {
    ensure()
    runsDir.mkdirs()
    if (!runsDir.isDirectory || !runsDir.canWrite()) {
      throw CliFailure(ExitCode.NOT_READY, "Cannot write run records to ${runsDir.path}.", "Check its permissions (was it created by another user, or is the disk full?).")
    }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
    // mkdir is the lock: a second CLI started at the same moment gets the next number instead of sharing.
    var seq = (listRuns().mapNotNull { runNumber(it) }.maxOrNull() ?: 0) + 1
    repeat(MAX_RUN_ATTEMPTS) {
      val run = File(runsDir, "%04d-%s-%s".format(seq, stamp, kind))
      if (run.mkdir()) {
        prune(keep = KEEP_RUNS)
        return run
      }
      seq++
    }
    throw CliFailure(ExitCode.NOT_READY, "Could not create a run directory in ${runsDir.path}.", "Check that the disk is not full and the directory is writable.")
  }

  /** Runs oldest first, by their number (a name sort would put run 10000 before run 9999). */
  fun listRuns(): List<File> = runsDir.listFiles { f -> f.isDirectory && runNumber(f) != null }
    ?.sortedBy { runNumber(it) }
    .orEmpty()

  private fun runNumber(f: File): Int? = f.name.substringBefore('-').toIntOrNull()

  /** A run by its number (`7`, `0007`) or its full name; the latest when [id] is null. */
  fun findRun(id: String?): File? {
    val runs = listRuns()
    if (id == null) return runs.lastOrNull()
    val n = id.toIntOrNull()
    return runs.lastOrNull { it.name == id || (n != null && runNumber(it) == n) }
  }

  private fun prune(keep: Int) {
    val runs = listRuns()
    if (runs.size <= keep) return
    runs.take(runs.size - keep).forEach { it.deleteRecursively() }
  }

  companion object {
    const val KEEP_RUNS: Int = 40
    private const val MAX_RUN_ATTEMPTS = 50
    private val JSON = Json { prettyPrint = true }
  }
}
