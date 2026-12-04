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

import java.io.File

/**
 * What a resident compile left for the reload that follows it: the unit it compiled and what the delta carries,
 * or why there is no unit this save.
 *
 * The reload task runs in the same Gradle invocation and reads this instead of the module compile's arguments, which
 * a resident save never produces. It is deleted when the compile starts, and a compiled one carries the stamp token of
 * the manifest its merge wrote ([Compiled.manifestToken]): a record that outlives its compile (`-x`, a crash, a later
 * module compile) no longer matches the module's manifest, and the reload refuses it ([iosResidentRecordRefusal]).
 */
internal sealed interface IosResidentRecord {

  data class Compiled(
    val unitKlib: String,
    val installedKlib: String,
    val installedSidecars: String,
    val decls: List<String>,
    val absentDecls: List<String>,
    val unitFiles: List<String>,
    val millis: Long,
    val manifestToken: String,
  ) : IosResidentRecord

  data class Refused(val reason: String) : IosResidentRecord

  /**
   * No source differs from the installed build: the module's sidecars are that build's again (stamped
   * [manifestToken]), there is no unit, and the reload may only settle the save by uninstalling.
   */
  data class Reverted(val manifestToken: String) : IosResidentRecord

  companion object {
    const val FILE_NAME: String = "record.json"

    fun render(record: IosResidentRecord): String {
      val j = IosResidentMerge::jsonString
      fun list(values: List<String>) = values.joinToString(prefix = "[", postfix = "]", separator = ", ") { j(it) }
      return when (record) {
        is Refused -> "{\"status\": \"refused\", \"reason\": ${j(record.reason)}}\n"
        is Reverted -> "{\"status\": \"reverted\", \"manifestToken\": ${j(record.manifestToken)}}\n"
        is Compiled ->
          "{\"status\": \"compiled\", \"unitKlib\": ${j(record.unitKlib)}, \"installedKlib\": ${j(record.installedKlib)}, " +
            "\"installedSidecars\": ${j(record.installedSidecars)}, \"decls\": ${list(record.decls)}, " +
            "\"absentDecls\": ${list(record.absentDecls)}, \"unitFiles\": ${list(record.unitFiles)}, " +
            "\"millis\": ${record.millis}, \"manifestToken\": ${j(record.manifestToken)}}\n"
      }
    }

    fun parse(text: String): IosResidentRecord? {
      val root = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: return null
      fun strings(key: String): List<String>? = (root[key] as? List<*>)?.map { it as? String ?: return null }
      return when (root["status"]) {
        "refused" -> Refused(root["reason"] as? String ?: return null)
        "reverted" -> Reverted(root["manifestToken"] as? String ?: return null)
        "compiled" -> Compiled(
          unitKlib = root["unitKlib"] as? String ?: return null,
          installedKlib = root["installedKlib"] as? String ?: return null,
          installedSidecars = root["installedSidecars"] as? String ?: return null,
          decls = strings("decls") ?: return null,
          absentDecls = strings("absentDecls") ?: return null,
          unitFiles = strings("unitFiles") ?: return null,
          millis = (root["millis"] as? Number)?.toLong() ?: return null,
          manifestToken = root["manifestToken"] as? String ?: return null,
        )
        else -> null
      }
    }

    fun read(file: File): IosResidentRecord? = file.takeIf { it.isFile }?.let { runCatching { parse(it.readText()) }.getOrNull() }

    /** Staged and renamed, so a reader never sees half a record. */
    fun write(file: File, record: IosResidentRecord) {
      file.parentFile?.mkdirs()
      val tmp = File(file.parentFile, ".${file.name}.tmp")
      tmp.writeText(render(record))
      java.nio.file.Files.move(
        tmp.toPath(),
        file.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
      )
    }
  }
}

/**
 * Why a resident record may not be reloaded, or `null` when it may. It must be the record of the compile whose
 * merge (or, for [IosResidentRecord.Reverted], whose restore) [liveManifest] still carries: its stamp token is the one
 * the merge wrote ([manifestToken]), so no compile has rewritten the manifest since. Together with the gate's
 * provenance check (the manifest describes the sources on disk, else `NotCurrent`), that ties the unit's klib to the
 * sources the reload is about to ship.
 */
internal fun iosResidentRecordRefusal(manifestToken: String, liveManifest: File?): String? {
  val token = liveManifest?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    ?.let(::parseManifestStamp)?.token
  return when {
    token == null -> "the module has no stamped manifest to tie the resident compile to"
    token != manifestToken ->
      "the module's manifest was written again after the resident compile (a compile ran since), so its unit is not " +
        "what the sources are now"
    else -> null
  }
}
