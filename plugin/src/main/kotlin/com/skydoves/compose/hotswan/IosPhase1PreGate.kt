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

import java.io.File

// iOS phase-1 pre-gate: skip the link-free fast leg from the IDE when it cannot succeed.
//
// The iOS reload is fast-first and two-phase: phase 1 runs the link-free `hotswanReload<Target>Fast`
// task (compile plus socket op-stream push), and only on its `fast-path unavailable` miss does phase 2
// run the full link-and-copy warm-restart task, a second Gradle invocation. For an edit the socket push
// cannot carry, phase 1's compile is reused by phase 2 but its Gradle startup, configuration and gate
// evaluation are wasted.
//
// The device-side gate (`fastReloadGate` in :interpreter-compiler-gradle) is pure over files the IDE can
// read from `<module>/build/generated/hotswan-v2/`:
//   - `op-stream-manifest.json`: `reloadableDecls[]` (key / fp / covered)
//   - `op-stream-adapter-subjects.json`: the adapter-eligible keys (a `HotSwanBlocks.blockFor` reload site)
//   - `op-stream-baseline.json`: the `key -> fp` baseline the gate diffs against
//   - `op-stream-adapter-exclusions.json`: diagnostic only, `{key, fqName, reason}` for every @Composable
//     the adapter declined, so a skip can name the composable and its reason code. Never affects the
//     decision.
// The manifest fingerprints describe the last compile, not the current edit, so the IDE cannot re-run the
// exact gate. It can decide three conservative conditions, each of which implies the device gate would
// refuse:
//   1. `covered ∩ adapterEligible` is empty: no declaration in the module is socket-reloadable.
//   2. The baseline is absent or empty and no seed is on offer: every current declaration diffs as
//      "added". `HotReloadIosTask.seedBaselineFromInstalledBuild` can seed the baseline from the manifest
//      of the build the simulator has installed, but only this pre-gate sees that manifest before the
//      task's own compile overwrites it, so it takes a [PREBUILD_MANIFEST_FILE_NAME] snapshot and keeps
//      phase 1. Otherwise the first save would take a full leg, whose warm restart also latches
//      `delta-superseded` for the rest of the app process.
//   3. Spatial: some changed file cannot contain any covered and eligible declaration (package and name
//      containment), so its edit can only change non-reloadable declarations.
// A wrong skip only costs the fast path for that reload (the full warm restart is always correct); a
// wrong keep costs one extra Gradle invocation. Correctness is unaffected either way.

/**
 * The pre-gate decision: [skipPhase1] with a human-readable [reason] (logged by the caller). [viaDeltaTier] is
 * true when phase 1 was kept only because the reload delta can carry the edit, so the caller can say so.
 */
internal data class IosPhase1PreGateDecision(
  val skipPhase1: Boolean,
  val reason: String,
  val viaDeltaTier: Boolean = false,
)

/**
 * Whether a reload delta can land in the app that is answering now. Read from the port file's `image=` token
 * (`0x<hash>@<Mach-O file name>`), which the runtime rewrites whenever another Kotlin world takes the port.
 *
 * A delta binds into the dynamic cache (`lib...-cache.dylib`), so the tier is live exactly while that cache is the
 * answering image. After a warm restart the delivered framework (`hotswanreload...`) answers instead and the device
 * refuses every delta until a relaunch; a static build answers from the app's own binary and has no delta tier.
 * Absent or unreadable evidence answers false, which keeps the instant-only rule.
 */
internal fun iosDeltaTierReady(portImage: String?): Boolean =
  portImage?.substringAfterLast('@', "")?.trim()?.endsWith("-cache.dylib") == true

/** Keep-phase-1 singleton for call sites that cannot (or need not) evaluate the pre-gate. */
internal val IOS_PRE_GATE_KEEP = IosPhase1PreGateDecision(false, "pre-gate not evaluated")

/**
 * Parses the op-stream manifest's `reloadableDecls[]` for the keys with `"covered": true`. A tolerant,
 * dependency-free scan (the IDE plugin has no JSON parser on this path): slice from the `"reloadableDecls"`
 * marker, then scan the flat `{...}` objects for order-insensitive `"key"` / `"covered"` fields. Any parse
 * shortfall undercounts covered keys, which only biases toward skip, the safe direction. Never throws.
 */
internal fun parseCoveredReloadableKeys(manifestJson: String?): Set<String> {
  if (manifestJson.isNullOrBlank()) return emptySet()
  val declsRegion = manifestJson.substringAfter("\"reloadableDecls\"", "")
  if (declsRegion.isEmpty()) return emptySet()
  val out = LinkedHashSet<String>()
  for (obj in FLAT_JSON_OBJECT.findAll(declsRegion)) {
    val body = obj.groupValues[1]
    val key = DECL_KEY_FIELD.find(body)?.groupValues?.get(1) ?: continue
    val covered = DECL_COVERED_FIELD.find(body)?.groupValues?.get(1) == "true"
    if (covered) out += key
  }
  return out
}

/**
 * Parses the adapter-subjects sidecar (a plain JSON array of key strings) into a set. Absent or malformed
 * means empty, so the intersection with covered keys is empty and the result is a skip, matching the device
 * gate. Never throws.
 *
 * The sidecar stays a bare array; the exclusion diagnostics live in the sibling
 * `op-stream-adapter-exclusions.json` ([parseAdapterExclusions]) because every quoted string in this file
 * reads back as an adapter-eligible key, here and in the device gate's `MiniJson.parse(json) as? List<*>`.
 */
internal fun parseAdapterSubjectKeys(subjectsJson: String?): Set<String> {
  if (subjectsJson.isNullOrBlank()) return emptySet()
  return JSON_QUOTED_STRING.findAll(subjectsJson).mapTo(LinkedHashSet()) { it.groupValues[1] }
}

/**
 * One entry of the compiler plugin's adapter-exclusion sidecar: a `@Composable` the adapter declined, with the
 * stable `AdapterSkipReasonCode` that says why it is not socket-reloadable.
 */
internal data class AdapterExclusion(val key: String?, val fqName: String, val reason: String)

/**
 * Parses `op-stream-adapter-exclusions.json`'s `excluded[]`, the compiler plugin's per-composable answer to
 * "why is this not socket-reloadable?". Same tolerant scan as [parseCoveredReloadableKeys], over the
 * `"key"` / `"fqName"` / `"reason"` fields. Diagnostic only: the value decorates a decision string and never
 * changes one, so an absent, older or malformed sidecar yields an undecorated reason. Never throws.
 */
internal fun parseAdapterExclusions(exclusionsJson: String?): List<AdapterExclusion> {
  if (exclusionsJson.isNullOrBlank()) return emptyList()
  val region = exclusionsJson.substringAfter("\"excluded\"", "")
  if (region.isEmpty()) return emptyList()
  val out = mutableListOf<AdapterExclusion>()
  for (obj in FLAT_JSON_OBJECT.findAll(region)) {
    val body = obj.groupValues[1]
    val fqName = DECL_FQNAME_FIELD.find(body)?.groupValues?.get(1) ?: continue
    val reason = DECL_REASON_FIELD.find(body)?.groupValues?.get(1) ?: continue
    out += AdapterExclusion(DECL_KEY_FIELD.find(body)?.groupValues?.get(1), fqName, reason)
  }
  return out
}

/**
 * The `"<Simple>: <REASON>"` fragments for the exclusions [fileText] actually declares: the same package-prefix
 * test as [fileMayDeclareReloadableKey], but the name match is declaration-shaped (`fun Name(`, `fun <T> Name(`,
 * `fun Recv.Name(`) rather than bare containment.
 *
 * Stricter than [fileMayDeclareReloadableKey], which may over-match because that only keeps the fast path. This
 * one produces user-facing text, where a bare `\bName\b` scan would report a composable named `Map` for a file
 * that merely mentions the `Map<...>` type. Under-matching only omits a diagnostic line.
 *
 * Capped at [limit] so one changed file cannot produce an unbounded reason string.
 */
internal fun exclusionReasonsFor(
  fileText: String,
  exclusions: List<AdapterExclusion>,
  limit: Int = 4,
): List<String> {
  if (exclusions.isEmpty()) return emptyList()
  val filePkg = FILE_PACKAGE_DECL.find(fileText)?.groupValues?.get(1).orEmpty()
  return exclusions.asSequence()
    .filter { ex ->
      val simpleName = ex.fqName.substringAfterLast('.')
      val qualifier = ex.fqName.substringBeforeLast('.', "")
      val pkgMatches = filePkg.isEmpty() || qualifier == filePkg || qualifier.startsWith("$filePkg.")
      pkgMatches && simpleName.isNotEmpty() &&
        Regex("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.]+\\.)?${Regex.escape(simpleName)}\\s*\\(")
          .containsMatchIn(fileText)
    }
    .map { "${it.fqName.substringAfterLast('.')}: ${it.reason}" }
    .distinct()
    .take(limit)
    .toList()
}

/** `"CODE×N, CODE×M"`: the module-wide exclusion histogram, most frequent first, capped at [limit]. */
internal fun exclusionHistogram(exclusions: List<AdapterExclusion>, limit: Int = 3): String =
  exclusions.groupingBy { it.reason }.eachCount()
    .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    .take(limit)
    .joinToString(", ") { "${it.key}×${it.value}" }

/** The adapter's compiler-contract break: the one exclusion reason that means nothing in the module can be adapted. */
private const val COMPOSER_HOLDER_UNRECOGNIZED: String = "COMPOSER_HOLDER_UNRECOGNIZED"

/**
 * The prose for a compiler-contract break, or `""` for every other reason.
 *
 * The adapter explains this one as a `STRONG_WARNING`, which the Kotlin compiler renders as a `w:` line, but
 * [HotReloadService] passes `-q` on both of its reload invocations, so only the reason code reaches the IDE,
 * through the exclusions sidecar.
 *
 * Unlike the other codes it is not a per-composable shape limit: the adapter could not find the Compose composer
 * in a lowered body at all, so nothing in the module can be adapted and the whole iOS fast leg is dark.
 */
internal fun compilerContractRemedyOrEmpty(exclusions: List<AdapterExclusion>): String {
  val broken = exclusions.count { it.reason == COMPOSER_HOLDER_UNRECOGNIZED }
  if (broken == 0) return ""
  return " — $COMPOSER_HOLDER_UNRECOGNIZED means the adapter could not find Compose's composer in a " +
    "lowered @Composable body ($broken of them), which is a compiler-codegen contract break rather than " +
    "a limitation of your code: nothing in this module can be made instant-reloadable while it holds. It " +
    "usually means the Compose compiler plugin changed how it stores the composer. Check that the " +
    "Compose and Kotlin plugin versions are ones this HotSwan release supports, and report it if they are"
}

/**
 * The op-stream manifest's file name under `<module>/build/generated/hotswan-v2/`. A frozen contract shared with
 * `:interpreter-compiler-gradle` (a separate Gradle build, so the literal is duplicated rather than imported, like
 * `IOS_PORT_FILE_IMAGE_PREFIX`), and pinned by a test.
 */
internal const val MANIFEST_FILE_NAME: String = "op-stream-manifest.json"

/**
 * The pre-build manifest snapshot this pre-gate leaves for `HotReloadIosTask.seedBaselineFromInstalledBuild`:
 * `HotReloadIosTask.PREBUILD_MANIFEST_SUFFIX` appended to [MANIFEST_FILE_NAME]. A frozen cross-build contract,
 * duplicated for the same reason as [MANIFEST_FILE_NAME] and pinned by a test.
 */
internal const val PREBUILD_MANIFEST_FILE_NAME: String = "$MANIFEST_FILE_NAME.prebuild"

/**
 * The snapshot's source-mtime stamp: `HotReloadIosTask.PREBUILD_STAMP_SUFFIX` appended to
 * [PREBUILD_MANIFEST_FILE_NAME]. One decimal number, the `lastModified()` of the manifest that was copied.
 * A frozen cross-build contract, pinned by tests on both sides.
 */
internal const val PREBUILD_STAMP_FILE_NAME: String = "$PREBUILD_MANIFEST_FILE_NAME.stamp"

/**
 * Offers the reload task a seed for an empty gate baseline by copying the manifest as the last completed build
 * left it. Returns `true` if a snapshot is now on disk.
 *
 * The IDE takes it, not the task: the task runs after its own compile, so the manifest it can read already
 * describes the edit, and seeding from it would record an unshipped edit as installed. This runs before Gradle
 * is invoked, so the file it copies is still the output of the last completed build.
 *
 * The task admits a snapshot only when `sourceMillis <= appInstalledAt <= writtenMillis`, which together prove
 * that no compile happened between the installed image's link and this copy. So this writes:
 *  - the copy itself, left with its natural mtime, the moment the IDE took it (`writtenMillis`);
 *  - a sibling [PREBUILD_STAMP_FILE_NAME] holding the source manifest's `lastModified()` (`sourceMillis`),
 *    which the copy's own mtime can no longer carry.
 * The stamp is removed first and written last, so a mid-write failure leaves a stamp-less snapshot (which the
 * task refuses) rather than a stamp describing a snapshot that is not there. The copy is written
 * temp-then-rename so the task never reads a half-copied manifest.
 *
 * [replaceExisting]: the session prewarm compiles the module at start-up, which rewrites the manifest, so it
 * takes the snapshot before compiling (`replaceExisting = true`), and the per-save path takes one only when none
 * exists (`replaceExisting = false`). Within a session the pre-compile snapshot is preserved; after an Xcode
 * rebuild and reinstall the stale snapshot is refused by the task's second clock (`writtenMillis >= installedAt`)
 * and the next session's prewarm replaces it.
 *
 * Any failure returns `false`, and the caller does not offer a seed.
 */
internal fun writePreBuildManifestSnapshot(
  generatedDir: File,
  replaceExisting: Boolean = true,
): Boolean = runCatching {
  // A snapshot already on disk was taken earlier, so it is closer to the installed build. Report that a seed
  // is on offer without touching it.
  if (!replaceExisting &&
    File(generatedDir, PREBUILD_MANIFEST_FILE_NAME).isFile &&
    File(generatedDir, PREBUILD_STAMP_FILE_NAME).isFile
  ) {
    return true
  }
  val manifest = File(generatedDir, MANIFEST_FILE_NAME).takeIf { it.isFile } ?: return false
  val sourceMillis = manifest.lastModified().takeIf { it > 0L } ?: return false
  val snapshot = File(generatedDir, PREBUILD_MANIFEST_FILE_NAME)
  val stamp = File(generatedDir, PREBUILD_STAMP_FILE_NAME)
  val temp = File(generatedDir, "$PREBUILD_MANIFEST_FILE_NAME.tmp")
  // Remove the stamp first: while the copy is being replaced, a stamp describing the previous copy must not be
  // readable.
  stamp.delete()
  temp.writeBytes(manifest.readBytes())
  snapshot.delete()
  if (!temp.renameTo(snapshot)) {
    temp.delete()
    return false
  }
  stamp.writeText(sourceMillis.toString())
  true
}.getOrElse { false }

/**
 * `true` when the promoted baseline sidecar has at least one `key<TAB>fp` entry, the shape
 * `EmittedClassFingerprint.serialize` writes (`# header` line plus TAB-separated rows). A header-only, blank or
 * absent baseline parses to an empty map on the device, which makes every current key an "added" diff, so the
 * gate refuses and phase 1 cannot succeed.
 */
internal fun baselineHasEntries(baselineText: String?): Boolean =
  baselineText != null && baselineText.lineSequence().any { !it.startsWith("#") && '\t' in it }

/**
 * `true` when [fileText] may declare any of [keys]: the file's `package` is a prefix of the key's qualifier and
 * the key's simple name occurs (word-bounded) in the text. Loose on purpose, in the keep direction (a
 * same-package caller of the composable also matches, which only keeps phase 1); package-prefix matching keeps
 * a `pkg.Class.member` key matched to its `pkg` file. A file with no parseable `package` falls back to the
 * simple-name check alone.
 */
internal fun fileMayDeclareReloadableKey(fileText: String, keys: Set<String>): Boolean {
  if (keys.isEmpty()) return false
  val filePkg = FILE_PACKAGE_DECL.find(fileText)?.groupValues?.get(1).orEmpty()
  return keys.any { key ->
    val fqName = key.substringBefore('(')
    val simpleName = fqName.substringAfterLast('.')
    val qualifier = fqName.substringBeforeLast('.', "")
    val pkgMatches = filePkg.isEmpty() || qualifier == filePkg || qualifier.startsWith("$filePkg.")
    pkgMatches && simpleName.isNotEmpty() &&
      Regex("\\b${Regex.escape(simpleName)}\\b").containsMatchIn(fileText)
  }
}

/**
 * Whether the seed this pre-gate is about to offer can actually be admitted: `true` yes, `false` provably not,
 * `null` unknown.
 *
 * The task admits a snapshot only when `sourceMillis <= installedAt <= writtenMillis`, i.e. only when the
 * manifest it copied provably predates the app image the simulator is running. When builds ran after the
 * install, the manifest on disk is newer than the install, the seed is refused, and keeping phase 1 for it
 * only spends a fast-leg compile before the full leg starts from scratch.
 *
 * `null` is a separate answer because without a readable install stamp nothing can be proven, and a wrong guess
 * would cost the user their fast path. `null` means "offer the seed and keep phase 1"; only a proven
 * inadmissibility skips.
 */
internal fun iosSeedSnapshotAdmissible(generatedDir: File, installedAtMillis: Long?): Boolean? {
  if (installedAtMillis == null || installedAtMillis <= 0L) return null
  val snapshot = File(generatedDir, PREBUILD_MANIFEST_FILE_NAME)
  val live = File(generatedDir, MANIFEST_FILE_NAME)
  // The task prefers the live manifest when it already predates the install, and falls back to a snapshot.
  // Mirror that order, or this would refuse a case the task would admit.
  if (live.isFile && live.lastModified() in 1L..installedAtMillis) return true
  if (!snapshot.isFile) {
    // The live manifest is provably newer than the install and there is no snapshot to fall back to, so the
    // task has nothing it can admit; a snapshot written now would copy that same manifest and be refused too.
    // Still `null` when the live manifest is missing: absent evidence proves nothing.
    return if (live.isFile && live.lastModified() > installedAtMillis) false else null
  }
  val sourceMillis = File(generatedDir, PREBUILD_STAMP_FILE_NAME)
    .takeIf { it.isFile }
    ?.let { runCatching { it.readText().trim().toLong() }.getOrNull() }
    ?: return null
  val writtenMillis = snapshot.lastModified()
  return sourceMillis in 1L..installedAtMillis && writtenMillis >= installedAtMillis
}

/**
 * The pure per-module pre-gate decision (see the file header). [changedKtFileTexts] carries the content of every
 * changed `.kt` file in this module; [changedNonKtFileCount] counts changed non-`.kt` files, which cannot declare a
 * composable, so any of them forces the warm restart (a resource-only edit must not socket-"apply" invisibly).
 * An empty change set yields keep: with no spatial evidence the fast path is never degraded blindly.
 */
internal fun iosPhase1PreGateForModule(
  manifestJson: String?,
  subjectsJson: String?,
  baselineText: String?,
  changedKtFileTexts: List<String>,
  changedNonKtFileCount: Int = 0,
  /**
   * The compiler plugin's `op-stream-adapter-exclusions.json`, when present. Diagnostic only: it appends the
   * why (`"ScheduleScreen: COMPOSABLE_DEFAULT_GROUP"`) to [IosPhase1PreGateDecision.reason] and never changes
   * [IosPhase1PreGateDecision.skipPhase1].
   */
  exclusionsJson: String? = null,
  /**
   * `true` when a [PREBUILD_MANIFEST_FILE_NAME] snapshot is on disk for this module, so the reload task has a
   * candidate to seed the empty baseline from. It only suppresses the "first reload of this session" skip; every
   * other condition is evaluated as usual.
   */
  seedOffered: Boolean = false,
  /**
   * `true` when [iosBaselineProvablyUntrusted] showed that this simulator will drop the shard. A dropped shard
   * makes every key `added`, so the fast gate refuses the module, the same outcome as an empty baseline, which is
   * why this is folded into that condition.
   */
  baselineProvablyUntrusted: Boolean = false,
  /**
   * Whether a reload delta can land in the answering app ([iosDeltaTierReady]). Asked only when the instant-only
   * rule would skip, because the answer can cost a `simctl` spawn. Defaults to "no".
   */
  deltaReady: () -> Boolean = { false },
): IosPhase1PreGateDecision {
  val subjectKeys = parseAdapterSubjectKeys(subjectsJson)
  val reloadableKeys = parseCoveredReloadableKeys(manifestJson) intersect subjectKeys
  val exclusions = parseAdapterExclusions(exclusionsJson)
  // Instant reload needs a covered and adapter-eligible key; a reload delta needs only adapter eligibility. An
  // uncovered edit the delta can carry must not be sent to a full reload, which would also latch the process
  // against every later delta.
  val ready by lazy(LazyThreadSafetyMode.NONE) { deltaReady() }
  val deltaCanCarry: (Collection<String>) -> Boolean = { texts ->
    texts.isNotEmpty() && subjectKeys.isNotEmpty() && texts.all { fileMayDeclareReloadableKey(it, subjectKeys) } &&
      ready
  }
  if (reloadableKeys.isEmpty() && !(changedNonKtFileCount == 0 && deltaCanCarry(changedKtFileTexts))) {
    val histogram = exclusionHistogram(exclusions)
    return IosPhase1PreGateDecision(
      true,
      "no instant-reloadable composables in this module — " +
        "instant reload would refuse every changed declaration" +
        (if (histogram.isEmpty()) "" else "; top reasons: $histogram") +
        compilerContractRemedyOrEmpty(exclusions),
    )
  }
  // With a snapshot on disk the task can seed this shard from the build the simulator has installed, so the
  // session's first save does not need a full leg (and a warm restart that latches `delta-superseded`). An
  // empty baseline and a baseline this simulator will drop (`baselineHasEntries` only checks for rows) lead to
  // the same device-side refusal, and neither is worth a phase 1 unless a seed can retire it.
  if ((!baselineHasEntries(baselineText) || baselineProvablyUntrusted) && !seedOffered) {
    return IosPhase1PreGateDecision(
      true,
      if (baselineProvablyUntrusted) {
        "this simulator has no usable instant-reload baseline (the app it runs is not the build the " +
          "baseline describes) — a full reload prepares instant reload for the next edits"
      } else {
        "first reload of this session — a full reload prepares instant reload for the next edits"
      },
    )
  }
  if (changedKtFileTexts.isEmpty() && changedNonKtFileCount == 0) return IOS_PRE_GATE_KEEP
  if (changedNonKtFileCount > 0) {
    return IosPhase1PreGateDecision(
      true,
      "changed non-Kotlin file(s) need a full reload to be delivered",
    )
  }
  val filesOutsideCoveredSet = changedKtFileTexts.filter { !fileMayDeclareReloadableKey(it, reloadableKeys) }
  if (filesOutsideCoveredSet.isNotEmpty() && deltaCanCarry(changedKtFileTexts)) {
    return IosPhase1PreGateDecision(
      false,
      "every changed file may hold a composable the reload delta can carry, and the app answers from the " +
        "dynamic cache a delta binds into",
      viaDeltaTier = true,
    )
  }
  return if (filesOutsideCoveredSet.isNotEmpty()) {
    // Name the offending composables and their reason codes when the compiler plugin recorded them.
    val why = filesOutsideCoveredSet
      .flatMap { exclusionReasonsFor(it, exclusions) }
      .distinct()
      .take(4)
    IosPhase1PreGateDecision(
      true,
      "changed file(s) contain no instant-reloadable composable — this edit needs a full reload" +
        if (why.isEmpty()) "" else " (${why.joinToString("; ")})",
    )
  } else {
    IosPhase1PreGateDecision(false, "every changed file may hold an instant-reloadable composable")
  }
}

/**
 * SHA-256 (hex) of a baseline shard's exact bytes: the content identity the device compares.
 *
 * Must match the Gradle side's `baselineShardDigest` byte for byte, or this pre-gate would answer a different
 * question from the one the device asks. An absent or unreadable shard digests as the empty string, matching
 * only a record written for an empty shard.
 */
internal fun baselineShardDigestHex(shardText: String?): String =
  java.security.MessageDigest.getInstance("SHA-256")
    .digest(shardText.orEmpty().toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

/**
 * Whether the device can be proven, from here, to drop this baseline shard.
 *
 * The device admits a shard only when its `<shard>.container` sidecar carries a record for this simulator naming
 * both the live app-container id and the shard's current digest (`HotReloadIosTask.baselineTrustedForContainer`).
 * A dropped shard makes every current key `added`, so the fast gate refuses the whole module. The shard file is
 * shared while the trust record is per simulator and content-addressed, so promoting on one simulator
 * invalidates the record of every other, and "the shard has rows" does not mean it is usable.
 *
 * A conservative subset: the device also compares the live app-container id, which the IDE cannot know without
 * spawning `simctl` on every save. So this returns `true` only for cases decidable from the sidecar and the shard
 * alone, and `false` ("cannot tell") otherwise. Every `true` is a case the device is certain to refuse.
 *
 * Mirrors the precedence of the Gradle-side predicate, and must be kept in step with it:
 *  - no sidecar, no udid, or no keyed records: cannot prove (`false`)
 *  - a record for this udid with a different digest: untrusted
 *  - a record for this udid with no digest field: untrusted, since the device refuses a record that names an
 *    install but no content
 *  - keyed records exist, none for this udid, and no legacy bare line: untrusted, since this simulator has
 *    never received a delivery of this shard
 *  - a matching digest: cannot prove (the container id may still differ), `false`
 */
internal fun iosBaselineProvablyUntrusted(
  sidecarText: String?,
  udid: String?,
  shardDigest: String,
): Boolean {
  if (sidecarText == null || udid.isNullOrBlank()) return false
  var sawLegacy = false
  var sawKeyedRecord = false
  for (raw in sidecarText.lineSequence()) {
    val line = raw.trim()
    if (line.isEmpty() || line.startsWith("#")) continue
    val tab = line.indexOf('\t')
    if (tab < 0) {
      sawLegacy = true
      continue
    }
    sawKeyedRecord = true
    if (line.substring(0, tab) == udid) {
      val value = line.substring(tab + 1)
      val split = value.indexOf('\t')
      if (split < 0) return true // no digest field: the device refuses it
      return value.substring(split + 1).trim() != shardDigest
    }
  }
  // Records exist, none of them names this simulator, and no legacy line answers for it.
  return sawKeyedRecord && !sawLegacy
}

/**
 * Takes the pre-compile manifest snapshot for every iOS module before anything recompiles. Returns how many were
 * written.
 *
 * Called from the session prewarm, which warms the Gradle daemon and the Kotlin/Native frontend by compiling and
 * so rewrites `op-stream-manifest.json`. The seed for an empty gate baseline must be the manifest as the last
 * completed build left it, so the snapshot has to be taken first.
 *
 * Every module, not just the one the prewarm compiles: the developer may edit any module, and a snapshot is one
 * file copy. Modules are discovered by artifact rather than by parsing build scripts: a directory holding
 * `op-stream-manifest.json` is a module HotSwan has already compiled, exactly the population that can be seeded.
 *
 * Best-effort: a module that fails is skipped.
 */
internal fun snapshotIosManifestsBeforePrewarm(baseDir: File): Int {
  var written = 0
  val skip = setOf(".git", ".gradle", ".idea", "src", "node_modules")
  fun walk(dir: File, depth: Int) {
    if (depth > 7) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      if (!child.isDirectory) continue
      if (child.name == "build") {
        val gen = File(child, "generated/hotswan-v2")
        if (File(gen, MANIFEST_FILE_NAME).isFile && writePreBuildManifestSnapshot(gen)) written++
        continue // never descend into a build directory
      }
      if (child.name in skip || child.name.startsWith(".")) continue
      walk(child, depth + 1)
    }
  }
  runCatching { walk(baseDir, 0) }
  return written
}

/**
 * The nearest ancestor of [filePath] (within [baseDir]) that holds a `build.gradle(.kts)`: the changed file's
 * owning Gradle module dir, or null. Same walk as [resolveHotReloadModuleGradlePath], which returns the Gradle
 * path; the pre-gate needs the directory to reach `build/generated/hotswan-v2/`.
 */
internal fun owningModuleDirForFile(baseDir: File, filePath: String): File? {
  var dir: File? = File(filePath).absoluteFile.parentFile
  while (dir != null && dir.startsWith(baseDir)) {
    if (File(dir, "build.gradle.kts").isFile || File(dir, "build.gradle").isFile) {
      // The project root dir is not a reload-target module.
      return if (dir == baseDir) null else dir
    }
    dir = dir.parentFile
  }
  return null
}

/**
 * Evaluates the phase-1 pre-gate over the changed files: the side-effecting shell around the pure
 * [iosPhase1PreGateForModule], unit-testable against a real directory tree. Groups the changed files by owning
 * module, considers only modules that declare an iOS-simulator target ([resolveIosReloadTaskSuffix], the same
 * detection that routes the iOS leg), reads that module's sidecar files, and skips phase 1 if any involved
 * module's decision is skip (one missed fast leg already sends the whole iOS leg to the full task). No
 * iOS-relevant changed file means keep. Never throws.
 */
internal fun evaluateIosPhase1PreGate(
  baseDir: File,
  changedFiles: Collection<String>,
  /**
   * The simulator this reload targets, when the caller knows it. The baseline's trust record is per simulator, so
   * without a udid the stale-shard condition is not evaluated. Never spawns anything.
   */
  udid: String? = null,
  /**
   * When the running app image was installed, or `null` when it cannot be read. Used only to tell a seed the
   * reload task can use from one it will refuse. Called at most once per evaluation and only when a seed is in
   * question, so a session whose baseline is already good never pays for it.
   */
  installedAtMillis: (() -> Long?)? = null,
  /**
   * The port file's `image=` token for the app this reload targets, or `null` when it cannot be read. Asked at
   * most once per evaluation, and only when the instant-only rule would skip ([iosDeltaTierReady]). `null` (the
   * kill switch, several simulators, no bundle id) keeps the instant-only rule.
   */
  liveImage: (() -> String?)? = null,
): IosPhase1PreGateDecision {
  if (changedFiles.isEmpty()) return IOS_PRE_GATE_KEEP
  val deltaReadyOnce by lazy(LazyThreadSafetyMode.NONE) {
    iosDeltaTierReady(runCatching { liveImage?.invoke() }.getOrNull())
  }
  var keptViaDeltaTier = false
  return try {
    val byModule = changedFiles.mapNotNull { path ->
      owningModuleDirForFile(baseDir, path)?.let { it to path }
    }.groupBy({ it.first }, { it.second })
    var sawIosModule = false
    for ((moduleDir, files) in byModule) {
      val buildScript = listOf("build.gradle.kts", "build.gradle")
        .map { File(moduleDir, it) }
        .firstOrNull { it.isFile }
        ?.let { runCatching { it.readText() }.getOrNull() }
        .orEmpty()
      if (resolveIosReloadTaskSuffix(buildScript) == null) continue // not an iOS-leg module
      sawIosModule = true
      val gen = File(moduleDir, "build/generated/hotswan-v2")
      fun read(name: String): String? =
        File(gen, name).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
      val ktTexts = files.filter { it.endsWith(".kt") }
        .mapNotNull { runCatching { File(it).readText() }.getOrNull() }
      val nonKtCount = files.count { !it.endsWith(".kt") }
      val baselineText = read("op-stream-baseline.json")
      // The per-simulator trust record that sits beside the shard. Two reads, no process.
      val provablyUntrusted = iosBaselineProvablyUntrusted(
        sidecarText = read("op-stream-baseline.json.container"),
        udid = udid,
        shardDigest = baselineShardDigestHex(baselineText),
      )
      // The one write this shell makes, and only where it can change an outcome: the reload task can retire an
      // unusable baseline only if it is handed the manifest as the last completed build left it, and Gradle has
      // not been invoked yet. See [writePreBuildManifestSnapshot].
      //
      // The offer matches the task's own seedability (`HotReloadIosTask.iosBaselineShardIsSeedable` treats an
      // untrusted shard as seedable too), and only a proven refusal ([iosSeedSnapshotAdmissible] `false`)
      // withholds it. `seedWanted` is evaluated first so the install clock (a `simctl` spawn) is asked only when a
      // seed is in question.
      val seedWanted = !baselineHasEntries(baselineText) || provablyUntrusted
      val seedAdmissible = if (!seedWanted) {
        null
      } else {
        runCatching { iosSeedSnapshotAdmissible(gen, installedAtMillis?.invoke()) }.getOrNull()
      }
      val seedOffered = seedWanted && seedAdmissible != false &&
        // Never replace: a snapshot already here was taken by the session prewarm, before its compile rewrote
        // the manifest.
        writePreBuildManifestSnapshot(gen, replaceExisting = false)
      val decision = iosPhase1PreGateForModule(
        manifestJson = read(MANIFEST_FILE_NAME),
        subjectsJson = read("op-stream-adapter-subjects.json"),
        baselineText = baselineText,
        changedKtFileTexts = ktTexts,
        changedNonKtFileCount = nonKtCount,
        exclusionsJson = read("op-stream-adapter-exclusions.json"),
        seedOffered = seedOffered,
        baselineProvablyUntrusted = provablyUntrusted,
        deltaReady = { deltaReadyOnce },
      )
      if (decision.skipPhase1) {
        return IosPhase1PreGateDecision(true, "${moduleDir.name}: ${decision.reason}")
      }
      if (decision.viaDeltaTier) keptViaDeltaTier = true
    }
    when {
      keptViaDeltaTier -> IosPhase1PreGateDecision(
        false,
        "the reload delta can carry this edit (the app answers from its dynamic cache)",
        viaDeltaTier = true,
      )
      sawIosModule -> IosPhase1PreGateDecision(false, "every changed file may hold an instant-reloadable composable")
      else -> IOS_PRE_GATE_KEEP
    }
  } catch (_: Exception) {
    IOS_PRE_GATE_KEEP // any surprise falls back to the two-phase behaviour, never a failure
  }
}

/** One flat `{ ... }` JSON object (no nesting), the `reloadableDecls[]` entry shape. */
private val FLAT_JSON_OBJECT = Regex("\\{([^{}]*)\\}")

/** Order-insensitive `"key": "<value>"` field inside a decl object. */
private val DECL_KEY_FIELD = Regex("\"key\"\\s*:\\s*\"([^\"]*)\"")

/** Order-insensitive `"covered": true|false` field inside a decl object. */
private val DECL_COVERED_FIELD = Regex("\"covered\"\\s*:\\s*(true|false)")

/** Order-insensitive `"fqName": "<value>"` field inside an `excluded[]` entry. */
private val DECL_FQNAME_FIELD = Regex("\"fqName\"\\s*:\\s*\"([^\"]*)\"")

/** Order-insensitive `"reason": "<CODE>"` field inside an `excluded[]` entry. */
private val DECL_REASON_FIELD = Regex("\"reason\"\\s*:\\s*\"([^\"]*)\"")

/** One JSON string literal (escaped body in group 1), the adapter-subjects array element. */
private val JSON_QUOTED_STRING = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

/** The changed file's `package a.b.c` header (first match wins). */
private val FILE_PACKAGE_DECL = Regex("^\\s*package\\s+([\\w.]+)", RegexOption.MULTILINE)
