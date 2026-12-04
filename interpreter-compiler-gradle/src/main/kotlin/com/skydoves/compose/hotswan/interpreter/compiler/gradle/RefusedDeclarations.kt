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
import java.security.MessageDigest

/**
 * The declarations the compiler plugin left native (a generic function, a member it cannot relocate), each with the
 * fingerprint of its own source text, so a reload can name the ones an edit changed (#41). Their code is
 * not reloaded: an edit inside one compiles, but the app keeps running what it was installed with.
 *
 * Each module's extraction gathers its manifests into one file ([FILE_NAME]); packaging ships that file in the APK under
 * [ASSET_DIR], and the reload compares the two copies module by module. One row per declaration:
 * `<fqName>\t<fingerprint>\t<why>`, after a `module: <key>` line.
 */
internal object RefusedDeclarations {

  const val FILE_NAME: String = "hotswan-refused.txt"

  /** Where the install-time copies sit in the APK's assets, one `<module key>.txt` per module. */
  const val ASSET_DIR: String = "hotswan-v2/refused"

  private const val MODULE_FIELD: String = "module: "

  data class Entry(val fqName: String, val fingerprint: String, val why: String)

  /** One module's declarations, keyed by name. */
  data class Module(val key: String, val entries: Map<String, Entry>)

  /**
   * Writes [moduleKey]'s refused declarations from the compiler's manifests in [manifestDir] into [target]. The directory
   * holds every compilation of the module (a KMP module's jvm and Android ones, every flavor), so only a declaration
   * whose owning class this compilation produced ([compiledClasses], dotted names) is kept, and a name two manifests
   * give is dropped as ambiguous. Only manifests whose source still has the text they were made from count: one for a
   * deleted or edited-since file says nothing about the code now. Always writes, so a module with nothing refused
   * differs from one never gathered.
   */
  fun gather(manifestDir: File, moduleKey: String, compiledClasses: Set<String>, target: File) {
    val found = HashMap<String, MutableList<Entry>>()
    manifestDir.listFiles { f -> f.isFile && f.name.endsWith(MANIFEST_SUFFIX) }?.forEach { manifest ->
      val lines = runCatching { manifest.readLines() }.getOrNull() ?: return@forEach
      val source = lines.fieldValue("source") ?: return@forEach
      val hash = lines.fieldValue("sourceHash") ?: return@forEach
      val text = runCatching { File(source).readText() }.getOrNull() ?: return@forEach
      if (sourceHash(text) != hash) return@forEach
      val fingerprints = File(manifest.path + FINGERPRINT_SUFFIX).takeIf { it.isFile }?.readLines().orEmpty()
        .mapNotNull { row -> row.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
      for (row in lines.dropWhile { !it.startsWith("count:") }.drop(1)) {
        val cols = row.split('\t')
        if (cols.size < 4 || !ownerCompiled(cols[0], compiledClasses)) continue
        val fingerprint = fingerprints[cols[0]] ?: continue
        found.getOrPut(cols[0]) { mutableListOf() } += Entry(cols[0], fingerprint, cols[3])
      }
    }
    val entries = found.values.filter { it.size == 1 }.associate { it.single().fqName to it.single() }
    target.parentFile?.mkdirs()
    target.writeText(render(Module(moduleKey, entries)))
  }

  /** `a.b.Foo` (a refused class) or `a.b.FooKt.bar` (a refused member) belongs to a class in [compiledClasses]. */
  private fun ownerCompiled(fqName: String, compiledClasses: Set<String>): Boolean =
    fqName in compiledClasses || fqName.substringBeforeLast('.', "") in compiledClasses

  /** Dotted names for [internalNames] as the manifests spell owners: `a/b/Outer$Inner` is `a.b.Outer.Inner`. */
  fun dottedNames(internalNames: Collection<String>): Set<String> =
    internalNames.mapTo(HashSet()) { it.replace('/', '.').replace('$', '.') }

  fun render(module: Module): String = buildString {
    append(MODULE_FIELD).append(module.key).append('\n')
    module.entries.values.sortedBy { it.fqName }.forEach { append(it.fqName).append('\t').append(it.fingerprint).append('\t').append(it.why).append('\n') }
  }

  /** The module one gathered file describes, or null when it is not one. */
  fun parse(text: String): Module? {
    val lines = text.lines()
    val key = lines.firstOrNull()?.takeIf { it.startsWith(MODULE_FIELD) }?.removePrefix(MODULE_FIELD) ?: return null
    val entries = lines.drop(1).mapNotNull { row ->
      row.split('\t').takeIf { it.size >= 3 }?.let { Entry(it[0], it[1], it.drop(2).joinToString("\t")) }
    }.associateBy { it.fqName }
    return Module(key, entries)
  }

  /**
   * What [current] says against [baseline] (the install-time copy, or what the last reload saw): the declarations whose
   * fingerprint changed, and how many of [current]'s modules [baseline] describes. Only a declaration both sides hold
   * is compared. One missing at install is unknown, not new: the compiler's manifests are side files a build-cache hit
   * does not write, so "absent then" can mean "not gathered then".
   */
  fun compare(current: Collection<Module>, baseline: Collection<Module>): Comparison {
    val baselineByKey = baseline.associateBy { it.key }
    val compared = current.filter { it.key in baselineByKey }
    val changed = compared.flatMap { module ->
      val before = baselineByKey.getValue(module.key).entries
      module.entries.values.filter { entry -> before[entry.fqName]?.let { it.fingerprint != entry.fingerprint } == true }
    }.sortedBy { it.fqName }
    return Comparison(changed, comparedModules = compared.size, currentModules = current.size)
  }

  data class Comparison(val changed: List<Entry>, val comparedModules: Int, val currentModules: Int)

  /** What a reload saw, for the next one: `installed: <digest>`, then `<module key>\t<fqName>\t<fingerprint>` rows. */
  fun renderSeen(installedDigest: String, modules: Collection<Module>): String = buildString {
    append("installed: ").append(installedDigest).append('\n')
    modules.sortedBy { it.key }.forEach { m ->
      append(m.key).append('\n')
      m.entries.values.sortedBy { it.fqName }.forEach { append(m.key).append('\t').append(it.fqName).append('\t').append(it.fingerprint).append('\n') }
    }
  }

  /** [renderSeen]'s install digest and modules, or null when it is not one. */
  fun parseSeen(text: String): Pair<String, List<Module>>? {
    val lines = text.lines()
    val digest = lines.firstOrNull()?.takeIf { it.startsWith("installed: ") }?.removePrefix("installed: ") ?: return null
    val modules = LinkedHashMap<String, MutableMap<String, Entry>>()
    for (line in lines.drop(1).filter { it.isNotBlank() }) {
      val cols = line.split('\t')
      when (cols.size) {
        1 -> modules.getOrPut(cols[0]) { LinkedHashMap() }
        3 -> modules.getOrPut(cols[0]) { LinkedHashMap() }[cols[1]] = Entry(cols[1], cols[2], "")
        else -> return null
      }
    }
    return digest to modules.map { (key, entries) -> Module(key, entries) }
  }

  private fun List<String>.fieldValue(name: String): String? =
    firstOrNull { it.startsWith("$name: ") }?.removePrefix("$name: ")

  /** The compiler plugin's `SkipManifest.sourceHash`: BOM dropped, line separators normalized. */
  private fun sourceHash(text: String): String {
    val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
  }

  private const val MANIFEST_SUFFIX: String = ".refused"

  /** The compiler plugin's `SkipManifest.FINGERPRINT_SUFFIX`. */
  private const val FINGERPRINT_SUFFIX: String = ".fp"
}
