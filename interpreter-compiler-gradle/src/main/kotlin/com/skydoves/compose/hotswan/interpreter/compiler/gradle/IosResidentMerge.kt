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
 * The module's sidecars after a resident save: what a compile of the whole module would have written for the
 * sources on disk, assembled from the installed build's snapshot (every file the unit did not compile) and the
 * unit's own sidecars (every file it did).
 *
 * Written into the module's `generated/hotswan-v2`, because the reload task keeps its session state beside the
 * manifest. The independent oracle for this contract is a real module compile followed by a diff.
 *
 * Each merge keeps the writer's own bytes for every record it carries over and re-renders only what a record cannot
 * carry: counts, histograms and the build stamp. Every case the merge cannot make exact is a refusal, and the save
 * then takes the Gradle compile. Pure over texts.
 */
internal object IosResidentMerge {

  sealed interface Result<out T> {
    data class Ok<T>(val value: T) : Result<T>
    data class Refused(val reason: String) : Result<Nothing>
  }

  // ── The op-stream manifest ─────────────────────────────────────────────────────────────────────────────────

  /**
   * [snapshot] and [unit] are `op-stream-manifest.json` texts; [unitFiles] the sources the unit compiled.
   *
   * Rows are grouped by `source`: the writer walks one file at a time, so a file's rows are contiguous and the
   * module's file order is the snapshot's. A unit file with rows where the snapshot had none has no known place in
   * that order and is refused. Composables carry no source; each is joined to its row by `funKey`, which is the row
   * key's `hashCode` (`declKeyToFunKey`).
   */
  fun manifest(
    snapshot: String,
    unit: String,
    unitFiles: Set<String>,
    read: (String) -> String? = { null },
  ): Result<String> {
    val base = ManifestText.parse(snapshot) ?: return Result.Refused("the installed build's manifest could not be read")
    val mine = ManifestText.parse(unit) ?: return Result.Refused("the unit's manifest could not be read")
    if (base.schemaVersion != mine.schemaVersion) {
      return Result.Refused("the unit's manifest is schema ${mine.schemaVersion}, the installed build's ${base.schemaVersion}")
    }
    val baseStamp = base.stamp ?: return Result.Refused("the installed build's manifest carries no build stamp")
    val unitStamp = mine.stamp ?: return Result.Refused("the unit's manifest carries no build stamp")
    if (baseStamp.status != MANIFEST_STAMP_STATUS_OK || unitStamp.status != MANIFEST_STAMP_STATUS_OK) {
      return Result.Refused("a manifest could not stamp its sources (${baseStamp.status}, ${unitStamp.status})")
    }
    mine.rows.firstOrNull { it.source !in unitFiles }?.let {
      return Result.Refused("the unit wrote a row for ${it.source?.let(::fileNameOf)}, which it did not compile")
    }
    val baseSources = base.rows.mapTo(HashSet()) { it.source }
    mine.rows.firstOrNull { it.source !in baseSources }?.let {
      return Result.Refused(
        "${it.source?.let(::fileNameOf)} gained its first reloadable declaration, whose place in the module's order " +
          "only a module compile knows",
      )
    }
    // An added declaration whose name a file outside the unit declares too can move how that file's calls resolve (a
    // more specific overload), which a module compile would recompile and the unit cannot see. A private one cannot.
    val baseKeysInUnit = base.rows.filter { it.source in unitFiles }.mapTo(HashSet()) { it.key }
    val namesOutside = base.rows.filter { it.source !in unitFiles }.mapTo(HashSet()) { simpleNameOf(it.key) }
    for (added in mine.rows.filter { it.key !in baseKeysInUnit }) {
      val name = simpleNameOf(added.key)
      if (name in namesOutside && read(added.source ?: "")?.let { declaredPrivateOnly(it, name) } != true) {
        return Result.Refused(
          "$name is new in ${added.source?.let(::fileNameOf)} and another file declares one of that name, so which one " +
            "each caller now binds to only a module compile knows",
        )
      }
    }
    // Rows: the snapshot's order, each unit file's group replaced whole.
    val unitGroups = mine.rows.groupBy { it.source }
    val rows = ArrayList<ManifestText.Row>(base.rows.size)
    val emitted = HashSet<String?>()
    for (row in base.rows) {
      if (row.source in unitFiles) {
        if (emitted.add(row.source)) rows += unitGroups[row.source].orEmpty()
      } else {
        rows += row
      }
    }
    // Rows may share a key across files (private declarations of one name, generated resource accessors); the writer
    // keeps each file's, and so does the group replacement above.
    // Composables: the snapshot's, less those of unit files, plus the unit's, by funKey. A funKey whose key several
    // files declare cannot say which file its composable came from, which matters only when one of them is recompiled.
    val sourcesOfFunKey = base.rows.groupBy({ declKeyToFunKey(it.key) }, { it.source }).mapValues { it.value.toSet() }
    val composables = ArrayList<ManifestText.Composable>()
    for (c in base.composables) {
      val sources = sourcesOfFunKey[c.funKey]
        ?: return Result.Refused("the installed build's composable ${c.funKey} joins no row, so its file is unknown")
      val recompiled = sources.filter { it in unitFiles }
      when {
        recompiled.isEmpty() -> composables += c
        sources.size > 1 -> return Result.Refused(
          "the composable ${c.funKey} is declared under one key in ${sources.size} files, one of them recompiled, so which " +
            "file its body came from is unknown",
        )
      }
    }
    val unitFunKeys = mine.rows.associate { declKeyToFunKey(it.key) to it.source }
    for (c in mine.composables) {
      if (unitFunKeys[c.funKey] == null) return Result.Refused("the unit's composable ${c.funKey} joins none of its rows")
      composables += c
    }
    composables.groupingBy { it.funKey }.eachCount().entries.firstOrNull { it.value > 1 }?.let {
      return Result.Refused("two composables would share the funKey ${it.key}")
    }
    composables.sortBy { it.funKey }
    // The stamp: every source the module reads, each unit file at the text the unit read.
    val unitFps = unitStamp.sources.associate { it.path to it.fp }
    unitFiles.firstOrNull { it !in unitFps }?.let {
      return Result.Refused("the unit's stamp does not list ${fileNameOf(it)}")
    }
    val sources = baseStamp.sources.map { s -> unitFps[s.path]?.let { ManifestStampSource(s.path, it) } ?: s }
    val module = baseStamp.module
    val token = manifestStampToken(module, MANIFEST_STAMP_STATUS_OK, sources)
    return Result.Ok(
      ManifestText.render(
        schemaVersion = base.schemaVersion,
        stamp = ManifestStamp(token = token, module = module, status = MANIFEST_STAMP_STATUS_OK, sources = sources),
        composables = composables,
        rows = rows,
      ),
    )
  }

  // ── The adapter subjects ───────────────────────────────────────────────────────────────────────────────────

  /**
   * The snapshot's subjects less those of unit files, plus the unit's. A subject is a row's key, or a getter's
   * (`<pkg>.<get-X>()`, whose row is the property). A key several files declare is refused when only some of them were
   * recompiled, since the other copy may be the adapted one; and a declaration both sides know must be adapted on both
   * or neither, since a unit sees the rest of the module as a library and an adapter rule scoped to the module could
   * otherwise decide it differently from the build the app runs.
   */
  fun subjects(snapshot: String, snapshotManifest: String, unit: String, unitManifest: String, unitFiles: Set<String>): Result<String> {
    val rows = ManifestText.parse(snapshotManifest)?.rows ?: return Result.Refused("the installed build's manifest could not be read")
    val unitRows = ManifestText.parse(unitManifest)?.rows ?: return Result.Refused("the unit's manifest could not be read")
    val sourcesOfKey = rows.groupBy({ it.key }, { it.source }).mapValues { it.value.toSet() }
    val base = parseStringArray(snapshot) ?: return Result.Refused("the installed build's adapter subjects could not be read")
    val mine = parseStringArray(unit) ?: return Result.Refused("the unit's adapter subjects could not be read")
    val merged = sortedSetOf<String>()
    for (subject in base) {
      val sources = sourcesOfKey[rowKeyOf(subject)] ?: return Result.Refused("the installed build's subject $subject has no row")
      val recompiled = sources.count { it in unitFiles }
      when {
        recompiled == 0 -> merged += subject
        recompiled < sources.size -> return Result.Refused(
          "$subject is declared in ${sources.size} files and only some were recompiled, so which copy is adapted is unknown",
        )
      }
    }
    val baseAdapted = base.mapTo(HashSet(), ::rowKeyOf)
    val unitAdapted = mine.mapTo(HashSet(), ::rowKeyOf)
    val known = rows.filter { it.source in unitFiles }.mapTo(HashSet()) { it.key }
    unitRows.map { it.key }.firstOrNull { it in known && (it in baseAdapted) != (it in unitAdapted) }?.let { key ->
      return Result.Refused(
        "the unit and the installed build disagree on whether $key is reloadable, which a module compile would decide",
      )
    }
    merged += mine
    return Result.Ok(renderSubjects(merged))
  }

  /** A subject's row key: a `@Composable` getter's subject is `<pkg>.<get-X>()`, its row the property `<pkg>.X`. */
  internal fun rowKeyOf(subject: String): String {
    val getter = Regex("""^(.*)\.<get-([^>]+)>\(\)$""").find(subject) ?: return subject
    return "${getter.groupValues[1]}.${getter.groupValues[2]}"
  }

  /** The declared name a key ends in: `a.b.Foo(kotlin.Int)` and `a.b.<get-Foo>()` both name `Foo`. */
  internal fun simpleNameOf(key: String): String =
    key.substringBefore('(').substringAfterLast('.').removeSurrounding("<get-", ">")

  /**
   * Whether every top-level declaration named [name] in [text] is `private`, read off the declaration heads; `false`
   * when none is found, so an undecidable head counts as visible.
   */
  internal fun declaredPrivateOnly(text: String, name: String): Boolean {
    val head = Regex(
      """^((?:@[\w.]+(?:\([^)\n]*\))?\s+)*(?:[a-z]+\s+)*)(?:fun|val|var|class|object|interface)\s+(?:<[^>\n]*>\s*)?(?:[\w.]+\.)?${Regex.escape(name)}\b""",
      RegexOption.MULTILINE,
    )
    val modifiers = head.findAll(text).map { it.groupValues[1] }.toList()
    return modifiers.isNotEmpty() && modifiers.all { Regex("""\bprivate\b""").containsMatchIn(it) }
  }

  /** `AdapterSubjectsManifestWriter.render`, byte for byte. */
  internal fun renderSubjects(keys: Collection<String>): String {
    val sorted = keys.toSortedSet()
    if (sorted.isEmpty()) return "[]\n"
    return sorted.joinToString(prefix = "[\n", postfix = "\n]\n", separator = ",\n") { "  ${jsonString(it)}" }
  }

  // ── The exclusion records ──────────────────────────────────────────────────────────────────────────────────

  /**
   * What the counts of the files the unit replaces were in the installed build, from its manifest: its functions in
   * those files that were adapted, and those that were covered (one row each, as the writers count them).
   */
  data class BasePart(val adapted: Int, val covered: Int)

  /**
   * [BasePart] for [unitFiles]. The subjects are a set of keys, so an adapted key that several files declare cannot say
   * which of its functions were adapted; one of them in a recompiled file is refused.
   */
  fun basePart(snapshotManifest: String, snapshotSubjects: String?, unitFiles: Set<String>): Result<BasePart> {
    val rows = ManifestText.parse(snapshotManifest)?.rows ?: return Result.Refused("the installed build's manifest could not be read")
    val adapted = snapshotSubjects
      ?.let { parseStringArray(it) ?: return Result.Refused("the installed build's adapter subjects could not be read") }
      ?.mapTo(HashSet(), ::rowKeyOf).orEmpty()
    val filesOfKey = rows.groupBy({ it.key }, { it.source }).mapValues { it.value.toSet() }
    val inUnit = rows.filter { it.source in unitFiles }
    inUnit.firstOrNull { it.key in adapted && filesOfKey.getValue(it.key).size > 1 }?.let {
      return Result.Refused(
        "${it.key} is adapted and declared in ${filesOfKey.getValue(it.key).size} files, so how many of the recompiled " +
          "files' functions were adapted is unknown",
      )
    }
    return Result.Ok(BasePart(adapted = inUnit.count { it.key in adapted }, covered = inUnit.count { it.covered }))
  }

  /**
   * Why an exclusion file cannot be split by source file, or null when it can. Its total must be its first count plus
   * one per record (every candidate adapted or declined, every subject covered or recorded), which fails exactly when
   * the writer merged identical records; and every record must name a file, the unit's one it compiled.
   */
  private fun splitRefusal(
    what: String,
    census: ExclusionText,
    total: String,
    part: String,
    unitFiles: Set<String>?,
  ): String? {
    val t = (census.root[total] as? Number)?.toInt()
    val p = (census.root[part] as? Number)?.toInt()
    if (t == null || p == null || t != p + census.records.size) {
      return "$what counts $t $total for $p $part and ${census.records.size} records, so it cannot be split by file"
    }
    census.records.firstOrNull { it.sourceFile == null }?.let { return "$what has a record for ${it.fqName} with no file" }
    if (unitFiles != null) {
      census.records.firstOrNull { it.sourceFile !in unitFiles }?.let {
        return "$what has a record for ${it.fqName} in ${it.sourceFile?.let(::fileNameOf)}, which the unit did not compile"
      }
    }
    return null
  }

  /**
   * Records with the same `fqName`, key and reason are left by the writer's stable sort in the module's file order;
   * two whose files have no known place in it cannot be ordered, and are refused.
   */
  private fun tieRefusal(records: List<ExclusionText.Record>, fileOrder: (String?) -> Int): String? =
    records.groupBy { Triple(it.fqName, it.key, it.reason) }.values.firstOrNull { tied ->
      tied.size > 1 && tied.any { fileOrder(it.sourceFile) == Int.MAX_VALUE }
    }?.let { "${it.first().fqName} is recorded in ${it.size} files, and not all of them have a place in the module's order" }

  /** The module's file order, from the installed build's manifest: the order the writers walk and break ties in. */
  fun fileOrder(snapshotManifest: String): (String?) -> Int {
    val order = ManifestText.parse(snapshotManifest)?.rows?.mapNotNull { it.source }?.distinct()
      ?.withIndex()?.associate { (i, source) -> source to i }.orEmpty()
    return { source -> source?.let { order[it] } ?: Int.MAX_VALUE }
  }

  private fun ordered(records: List<ExclusionText.Record>, fileOrder: (String?) -> Int): List<ExclusionText.Record> =
    records.sortedWith(compareBy({ it.fqName }, { it.key ?: "" }, { it.reason }, { fileOrder(it.sourceFile) }))

  /**
   * The adapter exclusions: the snapshot's records outside the unit's files plus the unit's, with the counts taken
   * apart and put back (the installed build's, less [base]'s share, plus the unit's). Refused whenever either side has
   * an `EARLY_RETURN_GROUP_EXIT` record: the gate reads those records' `callers`, and a unit cannot see a caller
   * outside itself. `null` means the writer would write nothing (no candidate at all) and the module's file stays as it
   * is. [unit] is null when the unit had no candidate.
   */
  fun adapterExclusions(
    snapshot: String?,
    unit: String?,
    unitFiles: Set<String>,
    base: BasePart,
    fileOrder: (String?) -> Int = { 0 },
  ): Result<String?> {
    val baseCensus = snapshot?.let { ExclusionText.parse(it) ?: return Result.Refused("the installed build's adapter exclusions could not be read") }
    val mine = unit?.let { ExclusionText.parse(it) ?: return Result.Refused("the unit's adapter exclusions could not be read") }
    (baseCensus?.records.orEmpty() + mine?.records.orEmpty()).firstOrNull { it.reason == EARLY_RETURN_GROUP_EXIT_REASON }?.let {
      return Result.Refused("${it.fqName} is excluded as $EARLY_RETURN_GROUP_EXIT_REASON, whose callers only a module compile sees")
    }
    val modes = listOfNotNull(baseCensus, mine).map { it.adapterMode() ?: return Result.Refused("an adapter census states no mode") }.distinct()
    if (modes.size > 1) return Result.Refused("the unit's adapter pass ran in another mode than the installed build's")
    baseCensus?.let { splitRefusal("the installed build's adapter census", it, "candidates", "adapted", null) }?.let { return Result.Refused(it) }
    mine?.let { splitRefusal("the unit's adapter census", it, "candidates", "adapted", unitFiles) }?.let { return Result.Refused(it) }
    val kept = baseCensus?.records.orEmpty().filter { it.sourceFile !in unitFiles }
    val declinedInUnit = baseCensus?.records.orEmpty().count { it.sourceFile in unitFiles }
    tieRefusal(kept + mine?.records.orEmpty(), fileOrder)?.let { return Result.Refused(it) }
    val records = ordered(kept + mine?.records.orEmpty(), fileOrder)
    fun count(census: ExclusionText?, field: String): Int = (census?.root?.get(field) as? Number)?.toInt() ?: 0
    val adapted = count(baseCensus, "adapted") - base.adapted + count(mine, "adapted")
    val candidates = count(baseCensus, "candidates") - (base.adapted + declinedInUnit) + count(mine, "candidates")
    if (candidates == 0 && records.isEmpty()) return Result.Ok(null)
    val mode = modes.singleOrNull() ?: return Result.Refused("no adapter census says which mode the pass ran in")
    return Result.Ok(ExclusionText.renderAdapter(mode.schemaVersion, mode.runtimeAvailable, mode.mode, candidates, adapted, records))
  }

  /** The producer exclusions, by the same rule: records by file, counts taken apart and put back. */
  fun producerExclusions(
    snapshot: String,
    unit: String,
    unitFiles: Set<String>,
    base: BasePart,
    fileOrder: (String?) -> Int = { 0 },
  ): Result<String> {
    val baseCensus = ExclusionText.parse(snapshot) ?: return Result.Refused("the installed build's producer exclusions could not be read")
    val mine = ExclusionText.parse(unit) ?: return Result.Refused("the unit's producer exclusions could not be read")
    val schema = baseCensus.schemaVersion() ?: return Result.Refused("the installed build's producer exclusions state no schema")
    if (mine.schemaVersion() != schema) return Result.Refused("the unit's producer exclusions are another schema")
    splitRefusal("the installed build's producer census", baseCensus, "subjects", "covered", null)?.let { return Result.Refused(it) }
    splitRefusal("the unit's producer census", mine, "subjects", "covered", unitFiles)?.let { return Result.Refused(it) }
    val kept = baseCensus.records.filter { it.sourceFile !in unitFiles }
    val uncoveredInUnit = baseCensus.records.count { it.sourceFile in unitFiles }
    tieRefusal(kept + mine.records, fileOrder)?.let { return Result.Refused(it) }
    val records = ordered(kept + mine.records, fileOrder)
    fun count(census: ExclusionText, field: String): Int = (census.root[field] as? Number)?.toInt() ?: 0
    val covered = count(baseCensus, "covered") - base.covered + count(mine, "covered")
    val subjects = count(baseCensus, "subjects") - (base.covered + uncoveredInUnit) + count(mine, "subjects")
    return Result.Ok(ExclusionText.renderProducer(schema, subjects = subjects, covered = covered, records = records))
  }

  // ── The promotion set ──────────────────────────────────────────────────────────────────────────────────────

  /**
   * The snapshot's promotions outside the unit's files plus the unit's, from the per-file `bySource` both carry. A
   * refused side was refused before the unit compiled ([IosResidentCompile]); a side without `bySource` predates it.
   */
  fun promotion(snapshot: String, unit: String, unitFiles: Set<String>): Result<String> {
    val base = PromotionText.parse(snapshot) ?: return Result.Refused("the installed build's promotion set could not be read")
    val mine = PromotionText.parse(unit) ?: return Result.Refused("the unit's promotion set could not be read")
    if (base.refused || mine.refused) return Result.Refused("a promotion was refused, so no merge can be exact")
    val baseBy = base.bySource
      ?: return Result.Refused("the installed build's promotion set predates per-file attribution; rebuild the app once")
    val mineBy = mine.bySource ?: return Result.Refused("the unit's promotion set has no per-file attribution")
    mineBy.keys.firstOrNull { it !in unitFiles }?.let { return Result.Refused("the unit promoted in ${fileNameOf(it)}, which it did not compile") }
    val merged = sortedMapOf<String, List<String>>()
    baseBy.filterKeys { it !in unitFiles }.forEach { (k, v) -> merged[k] = v }
    mineBy.forEach { (k, v) -> merged[k] = v }
    return Result.Ok(PromotionText.render(merged.values.flatten(), merged))
  }

  // ── The literal keys ───────────────────────────────────────────────────────────────────────────────────────

  /**
   * Every literal-key file a module compile would write now, by name: the unit's for its files, the snapshot's for the
   * rest (only where it describes the text on disk, since a file the snapshot compile did not visit keeps whatever it
   * had), each unioned with the module's own copy when that copy describes the same text, as
   * `LiteralKeyManifest.writeAll` does. A name absent from the result is left as it is.
   */
  fun literalKeys(
    live: Map<String, String>,
    snapshot: Map<String, String>,
    unit: Map<String, String>,
    unitFiles: Set<String>,
    read: (String) -> String?,
  ): Result<Map<String, String>> {
    val out = sortedMapOf<String, String>()
    for (name in (unit.keys + snapshot.keys).toSortedSet()) {
      val ios = unit[name]?.let { text ->
        val parsed = LiteralKeysText.parse(text) ?: return Result.Refused("the unit's literal keys $name could not be read")
        if (parsed.source !in unitFiles) return Result.Refused("the unit wrote literal keys for ${fileNameOf(parsed.source)}")
        parsed
      } ?: snapshot[name]?.let { text ->
        val parsed = LiteralKeysText.parse(text) ?: return Result.Refused("the installed build's literal keys $name could not be read")
        parsed.takeIf { it.source !in unitFiles && read(it.source)?.let(LiteralKeysText::sourceHash) == it.sourceHash }
      } ?: continue
      val mine = live[name]?.let(LiteralKeysText::parse)?.takeIf { it.sourceHash == ios.sourceHash }
      out[name] = LiteralKeysText.render(ios.source, ios.sourceHash, ios.keys + mine?.keys.orEmpty())
    }
    return Result.Ok(out)
  }

  /**
   * The module's literal frozen table after the unit: each installed entry keeps its readers outside the unit, and the
   * unit's own entries join, which is exact, since a reader inside the unit is the unit's to see.
   *
   * A property the unit newly freezes and does not declare is refused. The module compile would stop wrapping it in
   * the file declaring it, which the unit does not compile, so that file's keys and the installed code's wrapper would
   * stay, and a literal patch would move them and not the new derived value. The unit sees the rest of the module as a
   * library and cannot tell its files from another module's, so a new initializer read of another module's top-level
   * val is refused too, and the save takes the Gradle route.
   */
  fun literalFrozen(snapshot: String, unit: String, unitFiles: Set<String>): Result<String> {
    val base = LiteralFrozenText.parse(snapshot) ?: return Result.Refused("the installed build's literal frozen table could not be read")
    val mine = LiteralFrozenText.parse(unit) ?: return Result.Refused("the unit's literal frozen table could not be read")

    // A property is its FQ name and its file: two files of a package may each declare a private `Charcoal`. The unit
    // names its own files; one it reads from outside is a library to it ("", so internal or public, so one per name) and
    // is the installed entry of that name declared outside the unit.
    fun outsideEntry(e: LiteralFrozenText.Entry) = base.firstOrNull { it.fqName == e.fqName && it.declaringFile !in unitFiles }
    mine.firstOrNull { it.declaringFile.isEmpty() && outsideEntry(it) == null }?.let { e ->
      return Result.Refused(
        "${e.fqName.substringAfterLast('.')} is newly read by a field initializer in ${e.readers.sorted().joinToString { fileNameOf(it) }}, so a " +
          "module compile would stop offering its literal as patchable in the file declaring it, which this unit does not compile",
      )
    }
    val merged = LinkedHashMap<Pair<String, String>, LiteralFrozenText.Entry>()
    for (e in base) (e.readers - unitFiles).takeIf { it.isNotEmpty() }?.let { merged[e.fqName to e.declaringFile] = e.copy(readers = it) }
    for (e in mine) {
      val declaring = if (e.declaringFile.isEmpty()) outsideEntry(e)!!.declaringFile else e.declaringFile
      val prior = merged[e.fqName to declaring]
      merged[e.fqName to declaring] = prior?.copy(readers = prior.readers + e.readers) ?: e.copy(declaringFile = declaring)
    }
    return Result.Ok(LiteralFrozenText.render(merged.values))
  }

  /**
   * The unchanged sources whose literal keys only a compile can supply: visited by the literal pass (a composable of
   * theirs is a manifest composable, an adapter subject or an exclusion record) and with no snapshot copy at their
   * current text. The keys are not a compile output, so a FROM-CACHE compile restores the klib and leaves another
   * text's keys beside it; a module compile rewrites them, and the gate's uninstall reads them by source without a
   * hash check. So the unit compiles such a file too. Empty on any snapshot taken after a compile that ran.
   */
  fun literalKeysToRefresh(snapshot: File, unitFiles: Set<String>, read: (String) -> String?): List<String> {
    fun at(name: String): String? = File(snapshot, name).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
    val manifest = at(MANIFEST)?.let { ManifestText.parse(it) } ?: return emptyList()
    val sourcesOfKey = manifest.rows.groupBy({ it.key }, { it.source })
    val visited = HashSet<String>()
    val funKeys = manifest.composables.mapTo(HashSet()) { it.funKey }
    manifest.rows.filter { declKeyToFunKey(it.key) in funKeys }.mapNotNullTo(visited) { it.source }
    at(SUBJECTS)?.let(::parseStringArray)?.forEach { key -> sourcesOfKey[key]?.filterNotNullTo(visited) }
    for (census in listOf(ADAPTER_EXCLUSIONS, PRODUCER_EXCLUSIONS)) {
      at(census)?.let { ExclusionText.parse(it) }?.records?.mapNotNullTo(visited) { it.sourceFile }
    }
    val fresh = File(snapshot, LITERAL_KEYS).listFiles { f -> f.isFile && f.name.endsWith(".keys") }.orEmpty()
      .mapNotNull { runCatching { LiteralKeysText.parse(it.readText()) }.getOrNull() }
      .filter { keys -> read(keys.source)?.let(LiteralKeysText::sourceHash) == keys.sourceHash }
      .mapTo(HashSet()) { it.source }
    return visited.filter { it !in unitFiles && it !in fresh }.sorted()
  }

  // ── Into the module ────────────────────────────────────────────────────────────────────────────────────────

  private const val MANIFEST = "op-stream-manifest.json"
  private const val SUBJECTS = "op-stream-adapter-subjects.json"
  private const val ADAPTER_EXCLUSIONS = "op-stream-adapter-exclusions.json"
  private const val PRODUCER_EXCLUSIONS = "op-stream-producer-exclusions.json"
  private const val PROMOTION = "op-stream-promotion-set.json"
  private const val LITERAL_KEYS = "literal-keys"
  private const val LITERAL_FROZEN = IosDynamicCacheDriver.LITERAL_FROZEN_NAME

  /**
   * [unitSidecars] (the unit's `generated/hotswan-v2`) over [snapshot] (the installed build's, as kept) into [live] (the
   * module's `generated/hotswan-v2`). Every file is computed before any is written, so a refusal leaves the module's
   * files as they were; the writes themselves go through a backup, and a failed one puts every file back.
   *
   * Left alone: `exit-registrars.json` (a unit's registrar is named after `<module>$hsunit`, which nothing links) and
   * `exit-registry-ids.json` (read only by the instant push, which a resident save does not make, and rewritten by
   * the next module compile before any push reads it). Returns how many files were written.
   */
  fun mergeInto(
    live: File,
    snapshot: File,
    unitSidecars: File,
    unitFiles: Set<String>,
    scope: String? = null,
    read: (String) -> String?,
  ): Result<Int> {
    return try {
      val writes = LinkedHashMap<String, String>()
      val snapManifest = at(snapshot, MANIFEST) ?: throw Refusal("the installed build kept no manifest")
      val unitManifest = at(unitSidecars, MANIFEST) ?: throw Refusal("the unit wrote no manifest")
      writes[MANIFEST] = manifest(snapManifest, unitManifest, unitFiles, read).orReturn()
      val snapSubjects = at(snapshot, SUBJECTS)
      if (snapSubjects == null && at(snapshot, ADAPTER_EXCLUSIONS) != null) {
        throw Refusal("the installed build kept an adapter census but no adapter subjects, so what it adapted is unknown")
      }
      snapSubjects?.let { snap ->
        val mine = at(unitSidecars, SUBJECTS) ?: throw Refusal("the unit wrote no adapter subjects")
        writes[SUBJECTS] = subjects(snap, snapManifest, mine, unitManifest, unitFiles).orReturn()
      }
      val base = basePart(snapManifest, snapSubjects, unitFiles).orReturn()
      val order = fileOrder(snapManifest)
      adapterExclusions(at(snapshot, ADAPTER_EXCLUSIONS), at(unitSidecars, ADAPTER_EXCLUSIONS), unitFiles, base, order).orReturn()
        ?.let { writes[ADAPTER_EXCLUSIONS] = it }
      at(snapshot, PRODUCER_EXCLUSIONS)?.let { snap ->
        val mine = at(unitSidecars, PRODUCER_EXCLUSIONS) ?: throw Refusal("the unit wrote no producer exclusions")
        writes[PRODUCER_EXCLUSIONS] = producerExclusions(snap, mine, unitFiles, base, order).orReturn()
      }
      at(snapshot, PROMOTION)?.let { snap ->
        writes[PROMOTION] = promotion(snap, at(unitSidecars, PROMOTION) ?: throw Refusal("the unit wrote no promotion set"), unitFiles).orReturn()
      }
      literalKeys(keysIn(live, scope), keysIn(snapshot), keysIn(unitSidecars), unitFiles, read).orReturn()
        .forEach { (name, text) -> writes["$LITERAL_KEYS/$name"] = text }
      at(snapshot, LITERAL_FROZEN)?.let { snap ->
        val mine = at(unitSidecars, LITERAL_FROZEN) ?: throw Refusal("the unit wrote no literal frozen table")
        writes[LITERAL_FROZEN] = literalFrozen(snap, mine, unitFiles).orReturn()
      }
      mirrorIntoScope(live, writes, scope)
      commit(live, writes)
      Result.Ok(writes.size)
    } catch (refusal: Refusal) {
      Result.Refused(refusal.reason)
    }
  }

  /**
   * [live] put back to [snapshot]'s, for a save after which no source differs from the installed build. A module
   * compile of the same sources writes what that build wrote, so each sidecar the snapshot keeps is copied as kept, and
   * one it does not keep stays as it is, as [mergeInto] leaves it. The literal keys follow [literalKeys] with no unit,
   * and every file the literal pass visits must end with keys of its text on disk: the uninstall that settles a revert
   * reads them by source, and only a compile writes keys for a text no copy describes. Returns how many files were
   * written.
   */
  fun restoreInto(live: File, snapshot: File, scope: String? = null, read: (String) -> String?): Result<Int> = try {
    val writes = LinkedHashMap<String, String>()
    writes[MANIFEST] = at(snapshot, MANIFEST) ?: throw Refusal("the installed build kept no manifest")
    for (name in listOf(SUBJECTS, ADAPTER_EXCLUSIONS, PRODUCER_EXCLUSIONS, PROMOTION, LITERAL_FROZEN)) {
      at(snapshot, name)?.let { writes[name] = it }
    }
    val liveKeys = keysIn(live, scope)
    val restored = literalKeys(liveKeys, keysIn(snapshot), emptyMap(), emptySet(), read).orReturn()
    restored.forEach { (name, text) -> writes["$LITERAL_KEYS/$name"] = text }
    val current = (liveKeys + restored).values.mapNotNull { LiteralKeysText.parse(it) }
      .filter { read(it.source)?.let(LiteralKeysText::sourceHash) == it.sourceHash }.mapTo(HashSet()) { it.source }
    literalKeysToRefresh(snapshot, emptySet(), read).filterNot { it in current }.takeIf { it.isNotEmpty() }?.let { stale ->
      throw Refusal(
        "the literal keys of ${stale.joinToString { fileNameOf(it) }} describe another text than the one on disk, and " +
          "only a compile writes them",
      )
    }
    mirrorIntoScope(live, writes, scope)
    commit(live, writes)
    Result.Ok(writes.size)
  } catch (refusal: Refusal) {
    Result.Refused(refusal.reason)
  }

  private fun at(dir: File, name: String): String? {
    val file = File(dir, name).takeIf { it.isFile } ?: return null
    return runCatching { file.readText() }.getOrElse { throw Refusal("${file.path} could not be read (${it.javaClass.simpleName})") }
  }

  /** The keys under [dir]: [scope]'s when the compile wrote one (a cache hit restores it), else the shared ones. */
  private fun keysIn(dir: File, scope: String? = null): Map<String, String> = runCatching {
    val scoped = scope?.let { File(dir, "$LITERAL_KEYS/$it") }?.takeIf { it.isDirectory }
    (scoped ?: File(dir, LITERAL_KEYS)).listFiles { f -> f.isFile && f.name.endsWith(".keys") }.orEmpty()
      .associate { it.name to it.readText() }
  }.getOrElse { throw Refusal("the literal keys under ${dir.path} could not be read (${it.javaClass.simpleName})") }

  /**
   * The literal keys and frozen table of [writes], also under the compile's own [scope], the copy readers prefer: a
   * merge that wrote only the shared one would leave the scope on the module compile's text. Only into a scope the
   * compile wrote: one created here would hold the saved files' keys alone, and readers would prefer it to the whole
   * set.
   */
  private fun mirrorIntoScope(live: File, writes: MutableMap<String, String>, scope: String?) {
    if (scope == null || !File(live, "$LITERAL_KEYS/$scope").isDirectory) return
    val mirrored = writes.mapNotNull { (name, text) ->
      when {
        name == LITERAL_FROZEN -> "$LITERAL_KEYS/$scope/$LITERAL_FROZEN" to text
        name.startsWith("$LITERAL_KEYS/") -> "$LITERAL_KEYS/$scope/${name.removePrefix("$LITERAL_KEYS/")}" to text
        else -> null
      }
    }
    writes.putAll(mirrored)
  }

  private fun <T> Result<T>.orReturn(): T = when (this) {
    is Result.Ok -> value
    is Result.Refused -> throw Refusal(reason)
  }

  private class Refusal(val reason: String) : Exception(reason)

  /**
   * Stage every file, then move each over its target keeping a backup; a failed move puts every moved file back from its
   * backup and removes every staged file, so a refusal leaves the directory as it was. A crash between the moves is
   * not covered: the next module compile rewrites every file it owns.
   */
  private fun commit(live: File, writes: Map<String, String>) {
    val staged = ArrayList<Pair<File, File>>()
    val moved = ArrayList<Pair<File, File?>>()
    try {
      for ((name, text) in writes) {
        val target = File(live, name)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.resident")
        tmp.writeText(text)
        staged += tmp to target
      }
      for ((tmp, target) in staged) {
        val backup = target.takeIf { it.isFile }?.let { File(it.parentFile, ".${it.name}.resident-bak").also { b -> it.copyTo(b, overwrite = true) } }
        try {
          java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: Exception) {
          backup?.delete() // this target was not moved, so its backup restores nothing
          throw failure
        }
        moved += target to backup
      }
      moved.forEach { (_, backup) -> backup?.delete() }
    } catch (failure: Exception) {
      val unrestored = moved.filterNot { (target, backup) ->
        runCatching {
          if (backup != null) {
            java.nio.file.Files.move(backup.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          } else {
            target.delete()
          }
          true
        }.getOrDefault(false)
      }
      staged.forEach { (tmp, _) -> tmp.delete() }
      throw Refusal(
        "the merged sidecars could not be written (${failure.javaClass.simpleName}: ${failure.message}); " +
          if (unrestored.isEmpty()) "the module's are as they were" else "${unrestored.size} could not be put back, so the next module compile has to rewrite them",
      )
    }
  }

  // ── Shared text helpers ────────────────────────────────────────────────────────────────────────────────────

  private fun fileNameOf(path: String): String = File(path).name

  internal fun jsonString(s: String): String {
    val out = StringBuilder(s.length + 2)
    out.append('"')
    for (c in s) {
      when (c) {
        '"' -> out.append("\\\"")
        '\\' -> out.append("\\\\")
        '\n' -> out.append("\\n")
        '\r' -> out.append("\\r")
        '\t' -> out.append("\\t")
        else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
      }
    }
    out.append('"')
    return out.toString()
  }

  private fun parseStringArray(text: String): List<String>? =
    (runCatching { MiniJson.parse(text) }.getOrNull() as? List<*>)?.map { it as? String ?: return null }
}

/**
 * The top-level elements of the JSON array that follows [marker] in [text], each exactly as written: from its `{` to
 * its matching `}`. Null when the array is not there or is not an array of objects. Strings are skipped with their
 * escapes, so a brace inside one is not structure.
 */
internal object JsonArrayText {
  fun elements(text: String, marker: String): List<String>? {
    val at = text.indexOf(marker)
    if (at < 0 || !marker.endsWith("[")) return null
    var i = at + marker.length
    val out = ArrayList<String>()
    while (true) {
      while (i < text.length && text[i].isWhitespace()) i++
      if (i >= text.length) return null
      if (text[i] == ']') return out
      if (text[i] != '{') return null
      val end = matchingBrace(text, i) ?: return null
      out += text.substring(i, end + 1)
      i = end + 1
      while (i < text.length && text[i].isWhitespace()) i++
      if (i >= text.length) return null
      when (text[i]) {
        ',' -> i++
        ']' -> return out
        else -> return null
      }
    }
  }

  private fun matchingBrace(text: String, open: Int): Int? {
    var depth = 0
    var i = open
    while (i < text.length) {
      when (text[i]) {
        '"' -> {
          i++
          while (i < text.length && text[i] != '"') i += if (text[i] == '\\') 2 else 1
        }
        '{', '[' -> depth++
        '}', ']' -> {
          depth--
          if (depth == 0) return if (text[i] == '}') i else null
        }
      }
      i++
    }
    return null
  }
}

/** An `op-stream-manifest.json`, parsed for its values and kept as written for its records. */
internal class ManifestText(
  val schemaVersion: Int,
  val stamp: ManifestStamp?,
  val composables: List<Composable>,
  val rows: List<Row>,
) {
  data class Composable(val funKey: Int, val text: String)

  data class Row(val key: String, val source: String?, val text: String, val covered: Boolean = false)

  companion object {
    fun parse(text: String): ManifestText? {
      val root = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: return null
      val schema = (root["schemaVersion"] as? Number)?.toInt() ?: return null
      val parsedComposables = root["composables"] as? List<*> ?: return null
      val parsedRows = root["reloadableDecls"] as? List<*> ?: return null
      val composableTexts = JsonArrayText.elements(text, "\"composables\": [") ?: return null
      val rowTexts = JsonArrayText.elements(text, "\"reloadableDecls\": [") ?: return null
      if (composableTexts.size != parsedComposables.size || rowTexts.size != parsedRows.size) return null
      val composables = parsedComposables.mapIndexed { i, raw ->
        val funKey = ((raw as? Map<*, *>)?.get("funKey") as? Number)?.toInt() ?: return null
        Composable(funKey, composableTexts[i])
      }
      val rows = parsedRows.mapIndexed { i, raw ->
        val m = raw as? Map<*, *> ?: return null
        Row(m["key"] as? String ?: return null, m["source"] as? String, rowTexts[i], m["covered"] == true)
      }
      return ManifestText(schema, parseManifestStamp(text), composables, rows)
    }

    /** `OpStreamManifestWriter.render`, byte for byte, over records it already rendered. */
    fun render(schemaVersion: Int, stamp: ManifestStamp, composables: List<Composable>, rows: List<Row>): String {
      val sb = StringBuilder()
      sb.append("{\n")
      sb.append("  \"schemaVersion\": ").append(schemaVersion).append(",\n")
      sb.append("  \"count\": ").append(composables.size).append(",\n")
      sb.append("  \"build\": ").append(renderStamp(stamp)).append(",\n")
      sb.append("  \"composables\": [")
      if (composables.isEmpty()) {
        sb.append("]")
      } else {
        sb.append('\n')
        composables.forEachIndexed { i, c ->
          sb.append("    ").append(c.text).append(if (i == composables.lastIndex) "\n" else ",\n")
        }
        sb.append("  ]")
      }
      sb.append(",\n")
      sb.append("  \"reloadableDecls\": ")
      if (rows.isEmpty()) {
        sb.append("[]")
      } else {
        sb.append("[\n")
        rows.forEachIndexed { i, r -> sb.append("    ").append(r.text).append(if (i == rows.lastIndex) "\n" else ",\n") }
        sb.append("  ]")
      }
      sb.append('\n')
      sb.append("}")
      return sb.toString()
    }

    private fun renderStamp(stamp: ManifestStamp): String {
      val j = IosResidentMerge::jsonString
      val sb = StringBuilder()
      sb.append("{\n")
      sb.append("    \"token\": ").append(j(stamp.token)).append(",\n")
      sb.append("    \"module\": ").append(j(stamp.module)).append(",\n")
      sb.append("    \"status\": ").append(j(stamp.status)).append(",\n")
      sb.append("    \"sources\": ")
      if (stamp.sources.isEmpty()) {
        sb.append("[]\n")
      } else {
        sb.append("[\n")
        val sorted = stamp.sources.sortedBy { it.path }
        sorted.forEachIndexed { i, s ->
          sb.append("      {\"path\": ").append(j(s.path)).append(", \"fp\": ").append(j(s.fp)).append('}')
          sb.append(if (i == sorted.lastIndex) "\n" else ",\n")
        }
        sb.append("    ]\n")
      }
      sb.append("  }")
      return sb.toString()
    }
  }
}

/** An exclusion file (adapter or producer), parsed for its values and kept as written for its records. */
internal class ExclusionText(val root: Map<*, *>, val records: List<Record>) {

  /** What an adapter exclusion file states about the pass itself; two of one module agree on it. */
  data class AdapterMode(val schemaVersion: Int, val runtimeAvailable: Boolean, val mode: String)

  fun adapterMode(): AdapterMode? = AdapterMode(
    schemaVersion = schemaVersion() ?: return null,
    runtimeAvailable = root["adapterRuntimeAvailable"] as? Boolean ?: return null,
    mode = root["mode"] as? String ?: return null,
  )

  fun schemaVersion(): Int? = (root["schemaVersion"] as? Number)?.toInt()

  data class Record(
    val key: String?,
    val fqName: String,
    val reason: String,
    val sourceFile: String?,
    val blockerCodes: List<String>,
    val text: String,
  )

  companion object {
    fun parse(text: String): ExclusionText? {
      val root = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: return null
      val parsed = root["excluded"] as? List<*> ?: return null
      val texts = JsonArrayText.elements(text, "\"excluded\": [") ?: return null
      if (texts.size != parsed.size) return null
      val records = parsed.mapIndexed { i, raw ->
        val m = raw as? Map<*, *> ?: return null
        Record(
          key = m["key"] as? String,
          fqName = m["fqName"] as? String ?: return null,
          reason = m["reason"] as? String ?: return null,
          sourceFile = m["sourceFile"] as? String,
          blockerCodes = (m["blockers"] as? List<*>).orEmpty().map { b -> (b as? Map<*, *>)?.get("reason") as? String ?: return null },
          text = texts[i],
        )
      }
      return ExclusionText(root, records)
    }

    /** The writers' order: distinct, then by `fqName`, `key`, reason. */
    private fun ordered(records: List<Record>): List<Record> =
      records.distinctBy { it.text }.sortedWith(compareBy({ it.fqName }, { it.key ?: "" }, { it.reason }))

    private fun histogram(codes: List<String>): List<Pair<String, Int>> =
      codes.groupingBy { it }.eachCount().entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { it.key to it.value }

    private fun appendHistogram(sb: StringBuilder, name: String, entries: List<Pair<String, Int>>) {
      sb.append("  ").append(IosResidentMerge.jsonString(name)).append(": {")
      if (entries.isEmpty()) {
        sb.append("},\n")
        return
      }
      sb.append('\n')
      entries.forEachIndexed { i, (code, n) ->
        sb.append("    ").append(IosResidentMerge.jsonString(code)).append(": ").append(n)
        sb.append(if (i == entries.lastIndex) "\n" else ",\n")
      }
      sb.append("  },\n")
    }

    private fun appendRecords(sb: StringBuilder, sorted: List<Record>) {
      sb.append("  \"excluded\": [")
      if (sorted.isEmpty()) {
        sb.append("]\n}\n")
        return
      }
      sb.append('\n')
      sorted.forEachIndexed { i, r -> sb.append("    ").append(r.text).append(if (i == sorted.lastIndex) "\n" else ",\n") }
      sb.append("  ]\n}\n")
    }

    /** `AdapterSubjectsManifestWriter.renderExclusions`, byte for byte, over records it already rendered. */
    fun renderAdapter(schemaVersion: Int, runtimeAvailable: Boolean, mode: String, candidates: Int, adapted: Int, records: List<Record>): String {
      val sorted = ordered(records)
      val sb = StringBuilder()
      sb.append("{\n")
      sb.append("  \"schemaVersion\": ").append(schemaVersion).append(",\n")
      sb.append("  \"adapterRuntimeAvailable\": ").append(runtimeAvailable).append(",\n")
      sb.append("  \"mode\": ").append(IosResidentMerge.jsonString(mode)).append(",\n")
      sb.append("  \"candidates\": ").append(candidates).append(",\n")
      sb.append("  \"adapted\": ").append(adapted).append(",\n")
      sb.append("  \"count\": ").append(sorted.size).append(",\n")
      appendHistogram(sb, "reasonHistogram", histogram(sorted.map { it.reason }))
      appendRecords(sb, sorted)
      return sb.toString()
    }

    /** `ProducerExclusionsWriter.renderExclusions`, byte for byte, over records it already rendered. */
    fun renderProducer(schemaVersion: Int, subjects: Int, covered: Int, records: List<Record>): String {
      val sorted = ordered(records)
      val sb = StringBuilder()
      sb.append("{\n")
      sb.append("  \"schemaVersion\": ").append(schemaVersion).append(",\n")
      sb.append("  \"subjects\": ").append(subjects).append(",\n")
      sb.append("  \"covered\": ").append(covered).append(",\n")
      sb.append("  \"count\": ").append(sorted.size).append(",\n")
      appendHistogram(sb, "reasonHistogram", histogram(sorted.map { it.reason }))
      appendHistogram(sb, "soleBlockerHistogram", histogram(sorted.mapNotNull { it.blockerCodes.distinct().singleOrNull() }))
      appendRecords(sb, sorted)
      return sb.toString()
    }
  }
}

/** An `op-stream-promotion-set.json`: whether it was refused, the names, and (when present) the names by file. */
internal class PromotionText(val refused: Boolean, val promoted: List<String>, val bySource: Map<String, List<String>>?) {

  companion object {
    fun parse(text: String): PromotionText? {
      val root = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: return null
      val refused = root["refused"] as? Boolean ?: return null
      val promoted = (root["promoted"] as? List<*>)?.map { it as? String ?: return null } ?: return null
      val bySource = (root["bySource"] as? Map<*, *>)?.entries?.associate { (k, v) ->
        (k as? String ?: return null) to ((v as? List<*>)?.map { it as? String ?: return null } ?: return null)
      }
      return PromotionText(refused, promoted, bySource)
    }

    /** `AdapterSubjectsManifestWriter.renderPromotion` for an accepted promotion, byte for byte. */
    fun render(promoted: List<String>, bySource: Map<String, List<String>>): String {
      val j = IosResidentMerge::jsonString
      val sb = StringBuilder()
      sb.append("{\n")
      sb.append("  \"schemaVersion\": 1,\n")
      sb.append("  \"refused\": false,\n")
      sb.append("  \"collision\": null,\n")
      sb.append("  \"count\": ").append(promoted.size).append(",\n")
      sb.append("  \"promoted\": [")
      val names = promoted.sorted()
      if (names.isEmpty()) {
        sb.append("]")
      } else {
        sb.append('\n')
        names.forEachIndexed { i, n -> sb.append("    ").append(j(n)).append(if (i == names.lastIndex) "\n" else ",\n") }
        sb.append("  ]")
      }
      sb.append(",\n  \"bySource\": {")
      val files = bySource.entries.sortedBy { it.key }
      if (files.isNotEmpty()) {
        sb.append('\n')
        files.forEachIndexed { i, (path, fileNames) ->
          sb.append("    ").append(j(path)).append(": ")
          sb.append(fileNames.sorted().joinToString(prefix = "[", postfix = "]", separator = ", ") { j(it) })
          sb.append(if (i == files.lastIndex) "\n" else ",\n")
        }
        sb.append("  ")
      }
      sb.append("}")
      sb.append("\n}\n")
      return sb.toString()
    }
  }
}

/**
 * The literal frozen table (`LiteralFrozenTable` in the compiler plugin, a separately published module; pinned by a
 * test): one line per top-level property a field initializer reads, `fqName`, declaring file (`-` for one outside the
 * compiled files), readers, tab-separated.
 */
internal object LiteralFrozenText {

  const val HEADER: String = "# HotSwan v2 literal frozen table"

  data class Entry(val fqName: String, val declaringFile: String, val readers: Set<String>)

  fun parse(text: String): List<Entry>? {
    val lines = text.lines()
    if (lines.getOrNull(0) != HEADER || lines.getOrNull(1) != "version: 1") return null
    val count = lines.getOrNull(2)?.removePrefix("count: ")?.toIntOrNull() ?: return null
    val entries = lines.drop(3).filter { it.isNotBlank() }.map { line ->
      val cells = line.split('\t')
      if (cells.size < 3) return null
      Entry(cells[0], cells[1].takeUnless { it == "-" }.orEmpty(), cells.drop(2).toSet())
    }
    if (entries.size != count) return null
    return entries
  }

  /** `LiteralFrozenTable.render`, byte for byte. */
  fun render(entries: Collection<Entry>): String {
    val sorted = entries.sortedWith(compareBy({ it.fqName }, { it.declaringFile }))
    val sb = StringBuilder()
    sb.append(HEADER).append('\n')
    sb.append("version: 1\n")
    sb.append("count: ").append(sorted.size).append('\n')
    for (e in sorted) {
      sb.append(e.fqName).append('\t').append(e.declaringFile.ifEmpty { "-" })
      e.readers.sorted().forEach { sb.append('\t').append(it) }
      sb.append('\n')
    }
    return sb.toString()
  }
}

/** One `literal-keys/<file>.keys` manifest (`LiteralKeyManifest` in the compiler plugin). */
internal class LiteralKeysText(val source: String, val sourceHash: String, val keys: Set<String>) {

  companion object {
    private const val HEADER = "# HotSwan v2 literal key manifest"

    fun parse(text: String): LiteralKeysText? {
      val lines = text.split('\n')
      if (lines.getOrNull(0) != HEADER || lines.getOrNull(1) != "version: 1") return null
      val source = lines.getOrNull(2)?.takeIf { it.startsWith("source: ") }?.removePrefix("source: ") ?: return null
      val hash = lines.getOrNull(3)?.takeIf { it.startsWith("sourceHash: ") }?.removePrefix("sourceHash: ") ?: return null
      val count = lines.getOrNull(4)?.takeIf { it.startsWith("count: ") }?.removePrefix("count: ")?.toIntOrNull() ?: return null
      val keys = lines.drop(5).filter { it.isNotBlank() }.toSet()
      if (keys.size != count) return null
      return LiteralKeysText(source, hash, keys)
    }

    /** `LiteralKeyManifest.render`, byte for byte. */
    fun render(source: String, sourceHash: String, keys: Collection<String>): String {
      val sorted = keys.toSortedSet()
      val sb = StringBuilder()
      sb.append(HEADER).append('\n')
      sb.append("version: 1\n")
      sb.append("source: ").append(source).append('\n')
      sb.append("sourceHash: ").append(sourceHash).append('\n')
      sb.append("count: ").append(sorted.size).append('\n')
      sorted.forEach { sb.append(it).append('\n') }
      return sb.toString()
    }

    /** `LiteralKeyManifest.sourceHash`: SHA-256 of the text with a leading BOM dropped and line separators made `\n`. */
    fun sourceHash(text: String): String {
      val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
      return java.security.MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    }
  }
}
