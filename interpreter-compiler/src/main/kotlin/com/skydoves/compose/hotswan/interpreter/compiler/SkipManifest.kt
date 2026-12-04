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
package com.skydoves.compose.hotswan.interpreter.compiler

import java.io.File
import java.security.MessageDigest

/**
 * The build-time refusal manifest: one file per source file under
 * `build/generated/hotswan-v2/refused-classes`, naming the declarations [ClassSplitter] (and the
 * adapter) refused to make hot-reloadable. The IDE reads it to warn about edits that will not
 * reload; compiler warnings are hidden by the IDE's `-q`, and the module-wide
 * `skipped-patterns.json` is rewritten by every incremental compile.
 *
 * Per source file, like [LiteralKeyManifest], so an incremental compile cannot erase other files'
 * entries. Each manifest carries [SOURCE_HASH_FIELD]; a consumer must hash its own text and say
 * nothing on a mismatch (the sidecar is not a declared Gradle output, so it can be stale). A
 * visited file with no refusals gets an empty manifest, distinguishing "nothing refused" from
 * "never compiled". Only reasons with `reportedToUser` appear, so an empty manifest does not mean
 * everything reloads.
 *
 * ```
 * # HotSwan v2 refused class manifest
 * version: 1
 * source: /abs/path/to/HomeViewModel.kt
 * sourceHash: 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08
 * count: 1
 * com.example.HomeViewModel	VIEW_RECEIVER_SUBTYPE	androidx.lifecycle.ViewModel	it extends androidx.lifecycle.ViewModel, a type this module does not compile
 * ```
 *
 * Rows are tab-separated: FQN, [SkipReasonCode], external supertype (or `-`), and a short phrase
 * built here so consumers need no table of codes.
 */
internal object SkipManifest {

  const val SCHEMA_VERSION: Int = 1

  /** The directory tail, relative to the module's `build/` dir. */
  const val RELATIVE_DIR: String = "generated/hotswan-v2/refused-classes"

  const val FILE_SUFFIX: String = ".refused"

  const val HEADER: String = "# HotSwan v2 refused class manifest"
  const val VERSION_FIELD: String = "version"
  const val SOURCE_FIELD: String = "source"
  const val SOURCE_HASH_FIELD: String = "sourceHash"
  const val COUNT_FIELD: String = "count"

  /** Written in the supertype column when the refusal is not about a supertype. */
  const val NO_SUPER: String = "-"

  /**
   * One refused declaration, flattened to what a consumer can render without HotSwan internals. [sourceRanges] locate
   * its code for its fingerprint ([FINGERPRINT_SUFFIX]); they are not in the row.
   */
  data class Refusal(
    val fqName: String,
    val reasonCode: String,
    val superClass: String,
    val why: String,
    val sourceRanges: List<IntRange> = emptyList(),
  ) {
    /** One tab-separated manifest row. Tabs and newlines in any field are neutralized. */
    fun render(): String =
      listOf(fqName, reasonCode, superClass, why).joinToString("\t") { flatten(it) }
  }

  /**
   * Resolves `<module>/build/[RELATIVE_DIR]` from kotlinc's class [outputDirectory] by walking up
   * to the nearest ancestor named `build`. Same rule as [LiteralKeyManifest.dirFor] and
   * [SkipLogWriter.outputFileFor], so the IDE can find every HotSwan diagnostic from the module
   * directory alone.
   */
  fun dirFor(outputDirectory: File): File {
    var dir: File? = outputDirectory.absoluteFile
    while (dir != null) {
      if (dir.name == "build") return File(dir, RELATIVE_DIR)
      dir = dir.parentFile
    }
    return File(outputDirectory.absoluteFile, RELATIVE_DIR)
  }

  /**
   * `<basename>-<12 hex of SHA-256(sourcePath)>.refused`, the [LiteralKeyManifest.fileNameFor]
   * rule. The basename keeps the directory readable; the path digest keeps two same-named files in
   * one module (`src/demoDebug/.../Foo.kt` vs `src/main/.../Foo.kt`) from overwriting each other.
   */
  fun fileNameFor(sourcePath: String): String {
    val base = sourcePath.substringAfterLast('/').substringAfterLast('\\')
    return "$base-${sha256Hex(sourcePath.toByteArray(Charsets.UTF_8)).take(12)}$FILE_SUFFIX"
  }

  /**
   * The hash both sides compute over a source file's text, identical to
   * [LiteralKeyManifest.sourceHash] (BOM dropped, line separators normalized), because the producer
   * reads bytes from disk while the consumer holds a `String` decoded from the IDE's VFS.
   */
  fun sourceHash(text: String): String =
    sha256Hex(normalize(text).toByteArray(Charsets.UTF_8))

  internal fun normalize(text: String): String =
    text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

  /** Renders one file's manifest. Rows are sorted so the output is build-stable. */
  fun render(sourcePath: String, sourceHash: String, refusals: Collection<Refusal>): String =
    renderRows(sourcePath, sourceHash, refusals.map { it.render() })

  /**
   * Writes one manifest per entry of [refusalsByFile] (possibly empty) into [dir] and returns how
   * many were written. Unreadable sources are skipped, and the directory is never cleaned.
   *
   * Unlike [LiteralKeyManifest], the last writer wins. A stale row here would wrongly call a class
   * unreloadable, and the hash covers only the text, not the compiler version, `excludePatterns` or
   * the classpath, so merging could resurrect a refusal the current compile no longer makes.
   */
  fun writeAll(dir: File, refusalsByFile: Map<String, List<Refusal>>): Int {
    if (refusalsByFile.isEmpty()) return 0
    var written = 0
    for ((sourcePath, refusals) in refusalsByFile) {
      val src = File(sourcePath)
      val bytes = try {
        if (!src.isFile) continue
        src.readBytes()
      } catch (_: Exception) {
        continue
      }
      val text = String(bytes, Charsets.UTF_8)
      val hash = sourceHash(text)
      val target = File(dir, fileNameFor(sourcePath))
      try {
        target.parentFile?.mkdirs()
        target.writeText(render(sourcePath, hash, refusals))
        // Beside it, not in it: a reader that predates the fingerprints requires the row to have four columns.
        File(dir, fileNameFor(sourcePath) + FINGERPRINT_SUFFIX).writeText(renderFingerprints(text, refusals))
        written++
      } catch (_: Exception) {
        // Best effort: a diagnostic artifact must never break a build.
      }
    }
    return written
  }

  /**
   * Appended to a manifest's file name for its fingerprints: one `<fqName>\t<sha256>` row per refusal whose source range
   * is known, the hash of that declaration's own text ([fingerprintOf]). A reload compares them with the ones the
   * installed app was built from, so it names the refused declarations an edit changed (#41), and not the
   * ones beside it: an edit above a declaration moves it but leaves its text as it was.
   */
  const val FINGERPRINT_SUFFIX: String = ".fp"

  /**
   * The fingerprint of the code at [ranges] in [text], or null when none of them is inside it. [text] is the file as read
   * from disk; the compiler's offsets index it without a BOM and with `\r\n` and `\r` turned into `\n` (measured:
   * `RefusedFingerprintTest`), so it is converted the same way first, or every line above a declaration on a Windows
   * checkout would shift its slice.
   */
  fun fingerprintOf(text: String, ranges: List<IntRange>): String? {
    val indexed = normalize(text)
    val slices = ranges.filter { it.first >= 0 && it.last < indexed.length && !it.isEmpty() }.sortedBy { it.first }
      .map { indexed.substring(it.first, it.last + 1) }
    if (slices.isEmpty()) return null
    return sha256Hex(slices.joinToString("\u0000").toByteArray(Charsets.UTF_8))
  }

  /**
   * One `<fqName>\t<fingerprint>` row per name. Overloads share a name (`Owner.method`), so their ranges are
   * fingerprinted together: an edit to any of them changes the row.
   */
  internal fun renderFingerprints(text: String, refusals: Collection<Refusal>): String =
    refusals.groupBy { it.fqName }
      .mapNotNull { (name, rows) -> fingerprintOf(text, rows.flatMap { it.sourceRanges })?.let { flatten(name) + "\t" + it } }
      .toSortedSet().joinToString("") { it + "\n" }

  /** The single place the manifest's bytes are produced. */
  private fun renderRows(sourcePath: String, sourceHash: String, rows: Collection<String>): String {
    val sorted = rows.toSortedSet()
    val sb = StringBuilder()
    sb.append(HEADER).append('\n')
    sb.append(VERSION_FIELD).append(": ").append(SCHEMA_VERSION).append('\n')
    sb.append(SOURCE_FIELD).append(": ").append(sourcePath).append('\n')
    sb.append(SOURCE_HASH_FIELD).append(": ").append(sourceHash).append('\n')
    sb.append(COUNT_FIELD).append(": ").append(sorted.size).append('\n')
    sorted.forEach { sb.append(it).append('\n') }
    return sb.toString()
  }

  /**
   * The manifest row for an adapter decline (a composable that is not a reload site), sharing this
   * manifest's per-file hashing and IDE rendering. Callers must gate on
   * [AdapterSkipReasonCode.reportedToUser]; this function does not filter.
   */
  fun refusalOf(record: AdapterExclusionRecord): Refusal = Refusal(
    fqName = record.fqName,
    reasonCode = record.reasonCode.code,
    superClass = NO_SUPER,
    why = record.detail,
  )

  /**
   * Turns a [SkipRecord] into the flat row a consumer renders. [SkipRecord.detail] is long
   * compiler-internal reasoning, and the IDE renders each entry in a `JLabel` that truncates the
   * end, so the phrase built here is short and leads with the fact the user can act on.
   */
  fun refusalOf(record: SkipRecord): Refusal {
    val superFqn = record.superClass
    return Refusal(
      fqName = record.fqClassName,
      reasonCode = record.reasonCode.code,
      superClass = superFqn ?: NO_SUPER,
      why = whyOf(record.reasonCode, superFqn),
      sourceRanges = record.sourceRanges,
    )
  }

  private fun whyOf(code: SkipReasonCode, superFqn: String?): String = when (code) {
    // Extending an external type is only the precondition: the class is refused because a copied
    // body also issues a `super.<method>()` call or reads a non-public member inherited from that
    // supertype. So the phrase must not read as "any subclass is refused".
    SkipReasonCode.VIEW_RECEIVER_SUBTYPE ->
      if (superFqn != null) {
        "it extends $superFqn and reaches into it in a way HotSwan cannot relocate"
      } else {
        "it reaches into a framework/library supertype in a way HotSwan cannot relocate"
      }
    // This code names a method, not a class (`ClassSplitter.recordInvalidSiblingNameSkip` keys it
    // `<dottedOwner>.<accessorName>`), so the phrase must read correctly with an accessor as
    // subject.
    SkipReasonCode.INVALID_SIBLING_NAME ->
      "it is a property accessor whose copy would need a JVM-invalid class name"
    // Also names a method, not a class: the phrase must make sense about one function in a file
    // whose other functions reload fine.
    SkipReasonCode.GENERIC_DECLARATION ->
      "it is generic, and HotSwan cannot relocate a type parameter into the reloadable copy"
    // Names a method as well; the remedy leads, inside the `JLabel` budget.
    SkipReasonCode.ESCAPING_LOCAL_CLASS ->
      "declare its return type (`: X`): it returns an anonymous or local class"
    SkipReasonCode.OBJECT_SERIALIZABLE_IDENTITY ->
      "it is a Parcelable object, which can be re-materialized outside HotSwan's control"
    SkipReasonCode.HELPER_SUPER_CTOR_NEW_ARG,
    SkipReasonCode.HELPER_SUPER_CTOR_ON_CARRIER,
    SkipReasonCode.CTOR_NO_DELEGATION,
    ->
      "its constructor cannot be re-emitted in a form the JVM verifier accepts"
    // Kept apart from the group above even though the bytecode objection is the same: this is the
    // only member of that family the user can fix in their own source, by moving the coroutine
    // chain out of the initializer. The remedy leads because 110 chars is the `JLabel` budget
    // (`SkipManifestTest` pins it) and a trailing clause would be truncated.
    SkipReasonCode.HELPER_SUPER_CTOR_COROUTINE_ANALYSED ->
      "move its coroutine out of the field initializer — with a superclass, Kotlin rejects the pair"
    // Names a method; the remedy leads, inside the `JLabel` budget.
    SkipReasonCode.PROTECTED_ACROSS_PACKAGE ->
      "make the protected member it references internal or public, or put both classes in one package"
    // The user can fix it in their own source; the remedy leads, inside the `JLabel` budget.
    SkipReasonCode.UNCOPYABLE_LOCAL_CLASS ->
      "declare the object its constructor creates as a named nested class to hot-reload it"
    SkipReasonCode.INVALID_IR ->
      "the copy HotSwan built for it did not pass Kotlin's own IR validator"
    SkipReasonCode.EXTENSION_EXCEPTION ->
      "building a hot-reloadable copy of it threw inside the compiler"
    // ── The structural gates ──
    // These name the user's own build configuration and say so, so the user looks at their
    // `exclude(...)` line rather than for a bug in HotSwan.
    SkipReasonCode.EXCLUDED_BY_CONFIG ->
      "your build excludes it from HotSwan (hotSwanCompiler exclude, or @HotPathArt)"
    SkipReasonCode.EXCLUDED_FILE_FACADE ->
      "your build excludes this file, so its top-level functions (and @Composable) do not reload"
    SkipReasonCode.FRAMEWORK_ENTRY_SUBCLASS ->
      "Android creates it before HotSwan starts, so HotSwan leaves it native"
    SkipReasonCode.FRAMEWORK_PACKAGE_PREFIX ->
      "its package is one HotSwan treats as a framework package, so it is not " +
        "instrumented at all"
    // The silent gates never produce a Refusal (`SkipReasonCode.reportedToUser` is false, so
    // `ClassSplitter` builds no record), but the `when` must stay exhaustive, and a promoted gate
    // would need these phrases.
    SkipReasonCode.NESTED_OR_LOCAL_CLASS ->
      "it is a nested, inner or local declaration"
    SkipReasonCode.UNSUPPORTED_CLASS_KIND ->
      "HotSwan does not yet hot-reload this kind of declaration"
    SkipReasonCode.VALUE_CLASS ->
      "it is a value class, which is inlined away at every call site"
    SkipReasonCode.SYNTHETIC_ORIGIN ->
      "it is compiler-generated, not something you wrote"
  }

  /** Tabs and newlines would break the row format; a field can never carry one. */
  private fun flatten(s: String): String =
    s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

  private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
      val v = b.toInt() and 0xFF
      out.append("0123456789abcdef"[v ushr 4])
      out.append("0123456789abcdef"[v and 0x0F])
    }
    return out.toString()
  }
}
