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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.MutableState
import androidx.savedstate.SavedState
import androidx.savedstate.read

/**
 * Explains why UI state reset after a warm-restart reload. A slot can come back empty for four
 * reasons:
 *
 *  1. **Positional-key drift.** Nested Compose group keys derive from source offsets, so an edit
 *     shifts the composite key of `rememberSaveable` slots below it; the new composition misses its
 *     saved entry and runs `init()`, leaving the old entry orphaned beside a new same-shaped one.
 *     [detectDrift] finds such pairs.
 *  2. **Non-encodable values**, dropped by [HotSwanStateCodec] (see
 *     [HotSwanStateCodec.dropSummary]).
 *  3. **A throwing `Saver`**, which aborts a save tick ([noteSaveFailure]).
 *  4. **A plain `remember` the compiler could not promote.** It never reaches the registry, so it
 *     is invisible here; `RememberSaveablePromoter` reports it at build time and
 *     [PROMOTE_REPORT_HINT] points there. Alone it produces no device log line.
 *
 * Pure apart from the save-failure tally, and diagnosis only: nothing is evicted, because a scope
 * also gains keys when an edit adds a `rememberSaveable`.
 */
internal object HotSwanStateDiagnostics {

  /**
   * Points from the device log to the build-time promote report: a refused plain `remember` (`Dp`,
   * `FocusRequester`, `CoroutineScope`, ...) never reaches the registry, so nothing at runtime can
   * list it.
   */
  const val PROMOTE_REPORT_HINT: String =
    "state held by a plain `remember` HotSwan could not promote is NOT tracked here (it never reaches " +
      "the save registry) — your BUILD log lists every such call site by file, line and type. The " +
      "surprising ones are a warning; for the full list (including the live handles that are " +
      "SUPPOSED to be rebuilt) rebuild with --info and grep '[HotSwan v2] rememberSaveable promote:'"

  /** One suspected `old → new` key-drift pair inside one save scope. */
  internal data class DriftPair(
    /** Human-readable scope: `"<root>"`, or a `SaveableStateHolder` destination key path. */
    val scope: String,
    /** The pre-reload key that the new composition never asked for. */
    val orphanKey: String,
    /** The freshly-registered, same-shaped key that replaced it. */
    val replacementKey: String,
    /** True if the orphan still holds exactly the value it was restored with. */
    val valueUnchanged: Boolean,
  )

  /**
   * Compares the restored tree with what the live composition now saves and returns suspected drift
   * pairs, per scope (the root map and, recursively, each `SaveableStateHolder` scope): an orphan
   * is a restored key still holding its unchanged value, and its replacement is a new key whose
   * value has the same [shapeOf]. Each key pairs at most once, so merely adding a differently
   * shaped `rememberSaveable` reports nothing.
   */
  internal fun detectDrift(
    restored: Map<String, List<Any?>>?,
    current: Map<String, List<Any?>>,
  ): List<DriftPair> {
    if (restored.isNullOrEmpty()) return emptyList()
    val out = ArrayList<DriftPair>()
    walk("<root>", restored, current, out)
    return out
  }

  private fun walk(
    scope: String,
    restored: Map<*, *>,
    current: Map<*, *>,
    out: MutableList<DriftPair>,
  ) {
    val restoredKeys = restored.keys.filterIsInstance<String>().toSet()
    val orphans = ArrayList<Pair<String, Any?>>()
    val fresh = ArrayList<Pair<String, Any?>>()
    for ((k, v) in current) {
      if (k !is String) continue
      if (k in restoredKeys) {
        if (sameValue(restored[k], v)) orphans += k to v
      } else {
        fresh += k to v
      }
    }
    if (orphans.isNotEmpty() && fresh.isNotEmpty()) {
      val used = HashSet<String>()
      for ((ok, ov) in orphans) {
        val shape = shapeOf(ov)
        val match = fresh.firstOrNull { (fk, fv) -> fk !in used && shapeOf(fv) == shape }
        if (match != null) {
          used += match.first
          out += DriftPair(scope, ok, match.first, valueUnchanged = true)
        }
      }
    }
    // Descend into nested `SaveableStateHolder` scopes: a provider slot whose single element is a
    // `Map` of `String -> List` (the shape a nested registry `performSave()` produces).
    for ((k, v) in current) {
      if (k !is String) continue
      val curChildren = nestedScopes(v) ?: continue
      val resChildren = nestedScopes(restored[k]) ?: continue
      for ((destKey, curDest) in curChildren) {
        val resDest = resChildren[destKey] ?: continue
        walk("$scope/$k/$destKey", resDest, curDest, out)
      }
    }
  }

  /**
   * The `Map<destinationKey, registrySaveMap>` inside a `SaveableStateHolderImpl` provider slot, or
   * `null` for any other value.
   */
  private fun nestedScopes(slot: Any?): Map<String, Map<*, *>>? {
    val list = slot as? List<*> ?: return null
    val map = list.singleOrNull() as? Map<*, *> ?: return null
    if (map.isEmpty()) return null
    val out = LinkedHashMap<String, Map<*, *>>(map.size)
    for ((k, v) in map) {
      val ks = k as? String ?: return null
      val vm = v as? Map<*, *> ?: return null
      out[ks] = vm
    }
    return out
  }

  /**
   * A structural fingerprint of a save value (tags without payloads), so a drifted slot whose value
   * was reset still pairs with its orphan while different kinds of state never pair.
   */
  internal fun shapeOf(v: Any?): String = when (v) {
    null -> "0"
    is Boolean -> "z"
    is Int -> "i"
    is Long -> "j"
    is Float -> "f"
    is Double -> "d"
    is String -> "s"
    is Char -> "c"
    // A `MutableState` is what `mutableStateSaver` emits; its shape is its inner value's shape. The
    // wrapper is kept in the fingerprint so `state(String)` never pairs with a bare `String`.
    is MutableState<*> -> "st(" + shapeOf(v.value) + ")"
    is List<*> -> v.joinToString(",", "[", "]") { shapeOf(it) }
    is Set<*> -> v.joinToString(",", "{", "}") { shapeOf(it) }
    is SavedState -> v.read { toMap() }.entries
      .joinToString(",", "sv(", ")") { it.key + ":" + shapeOf(it.value) }
    is Map<*, *> -> v.entries.joinToString(",", "m(", ")") { shapeOf(it.key) + ":" + shapeOf(it.value) }
    is IntArray -> "ia${v.size}"
    is LongArray -> "ja${v.size}"
    is FloatArray -> "fa${v.size}"
    is DoubleArray -> "da${v.size}"
    is BooleanArray -> "za${v.size}"
    is CharArray -> "ca${v.size}"
    is Array<*> -> "oa${v.size}"
    else -> "T:" + (v::class.simpleName ?: "?")
  }

  /** Deep equality over the save-form leaf set, comparing arrays by content. */
  internal fun sameValue(a: Any?, b: Any?): Boolean = when {
    // A `MutableState` has identity equality, so compare the value it carries instead.
    a is MutableState<*> && b is MutableState<*> -> sameValue(a.value, b.value)
    a is SavedState && b is SavedState -> sameValue(a.read { toMap() }, b.read { toMap() })
    a is List<*> && b is List<*> ->
      a.size == b.size && a.indices.all { sameValue(a[it], b[it]) }
    a is Set<*> && b is Set<*> ->
      a.size == b.size && a.toList().indices.all { sameValue(a.toList()[it], b.toList()[it]) }
    a is Map<*, *> && b is Map<*, *> ->
      a.size == b.size && a.all { (k, v) -> b.containsKey(k) && sameValue(v, b[k]) }
    a is IntArray && b is IntArray -> a.contentEquals(b)
    a is LongArray && b is LongArray -> a.contentEquals(b)
    a is FloatArray && b is FloatArray -> a.contentEquals(b)
    a is DoubleArray && b is DoubleArray -> a.contentEquals(b)
    a is BooleanArray && b is BooleanArray -> a.contentEquals(b)
    a is CharArray && b is CharArray -> a.contentEquals(b)
    a is Array<*> && b is Array<*> -> a.contentEquals(b)
    else -> a == b
  }

  /** One-line human summary for the device log, or `null` when nothing drifted. */
  internal fun describe(pairs: List<DriftPair>): String? {
    if (pairs.isEmpty()) return null
    val head = pairs.take(6).joinToString("; ") { "${it.scope}: ${it.orphanKey} -> ${it.replacementKey}" }
    val more = if (pairs.size > 6) " (+${pairs.size - 6} more)" else ""
    return "${pairs.size} saved slot(s) LOST to positional-key drift — the edit shifted the Compose " +
      "group keys under them, so the new composition asked for a key the save file does not have " +
      "and fell back to init(). [$head]$more"
  }

  // Save failures (cause 3): deduped per distinct reason, since a throwing `Saver` throws every
  // tick.

  private val saveFailures = LinkedHashMap<String, Int>()

  /** How many distinct save-failure reasons [consumeFreshSaveFailure] has already reported. */
  private var reportedSaveFailureKinds: Int = 0

  /** Record one save-loop failure. Counted always; rendered at most once per distinct [reason]. */
  internal fun noteSaveFailure(reason: String) {
    saveFailures[reason] = (saveFailures[reason] ?: 0) + 1
  }

  /** Tally of every distinct save failure seen so far, or `null` when the loop never threw. */
  internal fun saveFailureSummary(): String? {
    if (saveFailures.isEmpty()) return null
    return saveFailures.entries.joinToString("; ") { "${it.key} ×${it.value}" }
  }

  /**
   * The line to log for save failures, or `null` when nothing new has failed. Compares the
   * distinct-reason count, not the summary string, whose tallies change every tick.
   */
  internal fun consumeFreshSaveFailure(): String? {
    if (saveFailures.size <= reportedSaveFailureKinds) return null
    reportedSaveFailureKinds = saveFailures.size
    return "periodic state save FAILED — this tick's state was NOT persisted, so a reload right now " +
      "would restore the previous successful snapshot (or nothing). The save loop keeps running and " +
      "retries every tick. [${saveFailureSummary()}]"
  }

  /** Test seam: forgets the save-failure tally (a freshly loaded image starts empty). */
  internal fun resetSaveFailureStats() {
    saveFailures.clear()
    reportedSaveFailureKinds = 0
  }

  /**
   * Renders every live cause of a state reset in one line, ending with [PROMOTE_REPORT_HINT], or
   * returns `null` when nothing was lost. Arguments are latched by the caller
   * (`PeriodicSaveDecider`), so `null` means "nothing new".
   *
   * @param drift fresh drift pairs from [detectDrift].
   * @param dropSummary [HotSwanStateCodec.dropSummary] when a new kind of drop appeared.
   * @param saveFailure [consumeFreshSaveFailure]'s line.
   * @param domainDetail [HotSwanDomainState.refusalSummary]: why the domain-object ladder could not
   *   carry the types behind a drop, and how to fix it.
   */
  internal fun describeStateLoss(
    drift: List<DriftPair>,
    dropSummary: String?,
    saveFailure: String? = null,
    domainDetail: String? = null,
  ): String? {
    val causes = ArrayList<String>(3)
    describe(drift)?.let { causes += "(1) $it" }
    if (dropSummary != null) {
      causes += "(2) state NOT saved (no reload-crossing form for the type): $dropSummary" +
        (domainDetail?.let { d -> " — $d" } ?: "")
    } else if (domainDetail != null) {
      // A restore-side domain loss produces no codec drop, so report it on its own.
      causes += "(2) state saved but NOT restored in this image: $domainDetail"
    }
    saveFailure?.let { causes += "(3) $it" }
    if (causes.isEmpty()) return null
    return "WHY YOUR STATE RESET — " + causes.joinToString(" | ") + " | NOTE: $PROMOTE_REPORT_HINT"
  }
}
