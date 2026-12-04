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
package com.skydoves.compose.hotswan.interpreter.runtime

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Reflection-based access to the running compositions' slot tables, used to keep state across a
 * reload.
 *
 * Two symptoms it addresses:
 *  1. Editing the initializer of `val s by remember { mutableStateOf("X") }` in an interpreted
 *     composable: `remember {}` lowers to `cache(invalid = false) {…}`, which returns the existing
 *     slot on a re-run and never re-runs the factory.
 *  2. A structural parent edit re-keys children, so Compose removes and re-inserts their groups and
 *     discards their slot values (`remember`, `rememberScrollState`, `animateContentSize` nodes).
 *     State held by native Compose code can only be reached at the `SlotTable` level.
 *
 * [snapshot] walks every running composition's `CompositionData` (the read-only tooling view, which
 * both the gap-buffer and link-buffer `SlotTable` implementations provide) and records every group's
 * key path and slot data; the restart-scope helpers re-run composables without touching their slots.
 * `rememberSaveable` state is carried across a structural reload by [SaveableRegistryInjector];
 * [restoreSnapshot] delegates to [SlotTableWriteBack.restore], which writes nothing.
 *
 * All reflection is best-effort: a failure logs a warning and degrades to "no preservation" rather
 * than failing the reload.
 */
internal object SlotPreservation {

  private const val TAG: String = "HotSwanV2"

  /**
   * `CompositionImpl`'s slot-table accessor base names, newest Compose naming first:
   * `getSlotStorage` (1.11+), `getSlotTable` (1.10.x and earlier). [getterMatches] tolerates the
   * `$<module>` internal mangle.
   */
  private val SLOT_HOLDER_GETTER_NAMES: List<String> =
    listOf("getSlotStorage", "getSlotTable")

  /** Backing-field fallback names, same ordering as [SLOT_HOLDER_GETTER_NAMES]. */
  private val SLOT_HOLDER_FIELD_NAMES: List<String> =
    listOf("slotStorage", "slotTable")

  /** A captured group: its composition-group `key`, sourceInfo, and the raw slot `data` list. */
  internal class GroupSlots(
    val key: Any?,
    val sourceInfo: String?,
    val node: Any?,
    /** Group keys from the composition root to this group: the closest thing to a stable identity. */
    val keyPath: List<Any?>,
    /** Raw slot data of this group (`CompositionGroup.getData()`), captured by reference. */
    val data: List<Any?>,
    /** Count of slots in [data] that hold a non-`Empty` value. */
    val nonEmptySlotCount: Int,
    /**
     * The `CompositionGroup` this row was captured from. Its `getIdentity()` can be used to `seek`
     * here for a write-back ([SlotTableWriteBack]); only meaningful on a post-reload snapshot. May be
     * null after a reflection failure.
     */
    val compositionGroup: Any?,
  )

  /** A captured composition: identity (by reference) + every group flattened by key-path. */
  internal class CompositionSnapshot(
    val composition: Any,
    val groups: List<GroupSlots>,
  )

  internal class Snapshot(
    val compositions: List<CompositionSnapshot>,
    /**
     * Every known composition was enumerated and walked to its leaves. Only then can the snapshot say
     * a group is absent ([liveGroupKeys]): a skipped composition, or a walk stopped at its depth
     * budget, may hold exactly that group.
     */
    val complete: Boolean = false,
  ) {
    val groupCount: Int get() = compositions.sumOf { it.groups.size }
    val nonEmptySlots: Int get() = compositions.sumOf { c -> c.groups.sumOf { it.nonEmptySlotCount } }
  }

  /**
   * The [keys] some group in [snapshot] carries, or all of [keys] when the snapshot cannot prove an
   * absence (null or not [Snapshot.complete]).
   *
   * Restart groups, the ones a re-shape is reported for, carry their key as an `Int`.
   */
  internal fun liveGroupKeys(snapshot: Snapshot?, keys: Set<Int>): Set<Int> {
    if (snapshot == null || !snapshot.complete || keys.isEmpty()) return keys
    val present = HashSet<Int>()
    for (c in snapshot.compositions) {
      for (g in c.groups) {
        val k = g.key as? Int ?: continue
        if (k in keys) present += k
      }
    }
    return keys.filterTo(LinkedHashSet()) { it in present }
  }

  // ── cached reflection ───────────────────────────────────────────────────
  @Volatile private var slotStorageGetter: Method? = null

  @Volatile private var compositionGroupsGetter: Method? = null

  @Volatile private var groupKeyGetter: Method? = null

  @Volatile private var groupSourceInfoGetter: Method? = null

  @Volatile private var groupNodeGetter: Method? = null

  @Volatile private var groupDataGetter: Method? = null

  @Volatile private var groupChildrenGetter: Method? = null

  @Volatile private var hasInvalidationsGetter: Method? = null

  @Volatile private var composerEmptySentinel: Any? = null

  @Volatile private var composerEmptyResolved: Boolean = false

  /**
   * Snapshots the slot tree of every running composition reachable through the Recomposer. Read-only;
   * prefer the main thread, since slot-table internals are main-thread-confined.
   *
   * Returns an empty snapshot (never null) on a reflection failure, meaning "preservation unavailable
   * for this reload".
   */
  fun snapshot(classLoader: ClassLoader): Snapshot {
    val (compositions, enumeratedAll) = try {
      RecomposerInvalidator.collectKnownCompositionsWithCoverage(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "SlotPreservation.snapshot: cannot enumerate compositions: ${e.message}")
      return Snapshot(emptyList())
    }
    if (compositions.isEmpty()) return Snapshot(emptyList())
    val entries = compositions.map { composition ->
      val data = try {
        compositionDataOf(composition)
      } catch (e: Exception) {
        HotLog.w(TAG, "SlotPreservation.snapshot: slotStorage→CompositionData failed on ${composition.javaClass.name}: ${e.message}")
        null
      }
      if (data == null) HotLog.w(TAG, "SlotPreservation.snapshot: no CompositionData for ${composition.javaClass.name}")
      composition to data
    }
    return snapshotOf(entries, enumeratedAll, resolveComposerEmpty(classLoader))
  }

  /**
   * The walk behind [snapshot] over each composition's `CompositionData` ([entries], null where it
   * could not be read). [Snapshot.complete] only when [enumeratedAll] and every composition was walked
   * to its leaves with every group's key read.
   */
  internal fun snapshotOf(
    entries: List<Pair<Any, Any?>>,
    enumeratedAll: Boolean,
    empty: Any?,
    depthBudget: Int = 4096,
  ): Snapshot {
    val out = ArrayList<CompositionSnapshot>(entries.size)
    var walkedToLeaves = true
    for ((composition, data) in entries) {
      if (data == null) continue
      val groups = ArrayList<GroupSlots>()
      try {
        if (!walkGroups(data, emptyList(), empty, groups, depthBudget)) walkedToLeaves = false
      } catch (e: Exception) {
        HotLog.w(TAG, "SlotPreservation.snapshot: group walk failed on ${composition.javaClass.name} (data=${data.javaClass.name}): $e")
        continue
      }
      out.add(CompositionSnapshot(composition, groups))
    }
    return Snapshot(out, complete = enumeratedAll && walkedToLeaves && out.size == entries.size)
  }

  /**
   * Re-runs, without touching slots, every restart scope whose `@FunctionKeyMeta` group key is in
   * [keys]. Unlike `HotReloaderKt.invalidateGroupsWithKey`, which rewrites the group key so the next
   * recompose re-creates the group and discards its slot subtree, this finds the `RecomposeScope` in
   * the matched group's slots and invalidates it through public API, so it cannot corrupt the
   * composition. Pair with [RecomposerInvalidator.invalidateAllPreservingState] so the re-run is not
   * skipped. Returns the number of scopes invalidated.
   */
  fun invalidateRestartScopesWithKeys(classLoader: ClassLoader, keys: Set<Int>): Int =
    invalidateRestartScopesWithKeysStats(classLoader, keys).matched

  /**
   * Targeted-invalidation outcome: scopes matched, and how many ended IGNORED, needed escalation to the
   * nearest used ancestor, reported UNKNOWN (only the Unit-returning `invalidate()` exists, for example
   * on minified hosts) or errored. None of the last four proves the matched leaf re-runs (an ancestor
   * re-run can still skip a leaf inside, say, a Material `TopAppBar`), so the caller keeps the
   * whole-tree force unless all are zero.
   */
  internal class KeyInvalidationStats(
    @JvmField val matched: Int,
    @JvmField val ignored: Int,
    @JvmField val escalated: Int,
    @JvmField val unknown: Int,
    @JvmField val errors: Int,
  ) {
    /** True if every matched scope was invalidated directly with an observable, accepted result. */
    fun provesCoverage(): Boolean = matched > 0 && ignored == 0 && escalated == 0 && unknown == 0 && errors == 0
  }

  private val EMPTY_STATS = KeyInvalidationStats(0, 0, 0, 0, 0)

  fun invalidateRestartScopesWithKeysStats(classLoader: ClassLoader, keys: Set<Int>): KeyInvalidationStats {
    if (keys.isEmpty()) return EMPTY_STATS
    val compositions = try {
      RecomposerInvalidator.collectKnownCompositions(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "invalidateRestartScopesWithKeys: cannot enumerate compositions: ${e.message}")
      return EMPTY_STATS
    }
    if (compositions.isEmpty()) return EMPTY_STATS
    val recomposeScopeClass = try {
      Class.forName("androidx.compose.runtime.RecomposeScope", false, classLoader)
    } catch (_: Exception) {
      null
    }
    var n = 0
    var walkErrors = 0
    val resultCounts = LinkedHashMap<String, Int>()
    val ignoredKeys = LinkedHashSet<Int>()
    for (composition in compositions) {
      val data = try { compositionDataOf(composition) } catch (_: Exception) { null }
      if (data == null) {
        // A composition that cannot be read could host a matched scope: coverage is unproven.
        walkErrors += 1
        continue
      }
      try {
        walkGroupsForScopeInvalidation(data, keys, recomposeScopeClass, depthBudget = 4096, ancestorGroups = ArrayList()) { key, result ->
          n += 1
          resultCounts.merge(result, 1, Int::plus)
          if (result.startsWith("IGNORED")) ignoredKeys += key
        }
      } catch (e: Exception) {
        // A failed walk leaves coverage unproven for every key whose scope lives in this
        // composition, so count it and let the caller escalate.
        walkErrors += 1
        HotLog.w(TAG, "invalidateRestartScopesWithKeys: walk failed on ${composition.javaClass.name}: $e")
      }
    }
    if (n > 0) {
      HotLog.i(TAG, "invalidateRestartScopesWithKeys: invalidated $n restart scope(s) for keys=$keys results=$resultCounts (no bash)")
    }
    if (ignoredKeys.isNotEmpty()) {
      HotLog.w(
        TAG,
        "invalidateRestartScopesWithKeys: ${ignoredKeys.size} key(s) ended IGNORED by Compose even after " +
          "forcedRecompose + nearest-used-ancestor escalation — the edit will NOT auto-reflect via " +
          "this path (caller escalates to the whole-tree force) keys=$ignoredKeys",
      )
    }
    val ignoredTotal = resultCounts.entries.sumOf { (k, v) -> if (k.startsWith("IGNORED")) v else 0 }
    val escalatedTotal = resultCounts.entries.sumOf { (k, v) -> if (k.contains("@")) v else 0 }
    val unknownTotal = resultCounts.entries.sumOf { (k, v) -> if (k.startsWith("UNKNOWN")) v else 0 }
    val errorTotal = walkErrors + resultCounts.entries.sumOf { (k, v) -> if (k.startsWith("ERROR")) v else 0 }
    return KeyInvalidationStats(
      matched = n,
      ignored = ignoredTotal,
      escalated = escalatedTotal,
      unknown = unknownTotal,
      errors = errorTotal,
    )
  }

  private fun walkGroupsForScopeInvalidation(
    group: Any, // CompositionData or CompositionGroup
    keys: Set<Int>,
    recomposeScopeClass: Class<*>?,
    depthBudget: Int,
    ancestorGroups: ArrayList<Any>, // root→parent chain of CompositionGroups above `child`
    onInvalidated: (Int, String) -> Unit,
  ) {
    if (depthBudget <= 0) return
    val childrenIter = (compositionGroupsGetter(group.javaClass).invoke(group) as? Iterable<*>) ?: return
    for (child in childrenIter) {
      if (child == null) continue
      val key = runCatching { groupKeyGetter(child.javaClass).invoke(child) }.getOrNull()
      if (key is Int && key in keys) {
        forciblyRestartScopeInGroup(child, ancestorGroups, recomposeScopeClass) { result -> onInvalidated(key, result) }
      }
      ancestorGroups.add(child)
      walkGroupsForScopeInvalidation(child, keys, recomposeScopeClass, depthBudget - 1, ancestorGroups, onInvalidated)
      ancestorGroups.removeAt(ancestorGroups.size - 1)
    }
  }

  /**
   * Compose's own live-edit restart (`SlotTable.invalidateGroupsWithKey` and
   * `findEffectiveRecomposeScope`) without the slot-destroying `bashGroup`:
   *
   *  1. Set `forcedRecompose = true` on the matched group's scope, so the body re-executes instead of
   *     `skipToGroupEnd` when recomposition reaches it.
   *  2. If the scope is `used` (has a restart block and anchor), invalidate it.
   *  3. Otherwise (stable params, no state reads: `invalidate()` would return IGNORED), walk up the
   *     ancestors, force every unused one, and invalidate the nearest `used` ancestor; its re-run
   *     descends to the matched group, whose flag defeats the skip.
   *
   * `getUsed`, `setForcedRecompose` and `invalidateForResult` are public and unmangled on
   * `RecomposeScopeImpl` in both the gap-buffer and link-buffer runtimes. A reflection miss degrades
   * to a plain invalidate and never throws.
   */
  private fun forciblyRestartScopeInGroup(
    child: Any,
    ancestorGroups: List<Any>,
    recomposeScopeClass: Class<*>?,
    onResult: (String) -> Unit,
  ) {
    val scope = scopeInGroup(child, recomposeScopeClass)
    if (scope == null) {
      // A key-matched group without a resolvable scope (slot-layout drift) is unproven coverage:
      // report it so the caller escalates instead of silently dropping the key.
      onResult("ERROR:no-scope")
      return
    }
    runCatching {
      val forcedSet = setForcedRecompose(scope)
      if (!forcedSet) {
        // No setForcedRecompose on this Compose version: plain invalidate, result observed only.
        onResult(invalidateScopeForResultName(scope) ?: return@runCatching)
        return@runCatching
      }
      if (scopeIsUsed(scope) != false) {
        // Used (or unknown): the scope itself is invalidatable.
        onResult(invalidateScopeForResultName(scope) ?: return@runCatching)
        return@runCatching
      }
      // Never-used scope: escalate to the nearest used ancestor, forcing intermediates.
      for (g in ancestorGroups.asReversed()) {
        val anc = scopeInGroup(g, recomposeScopeClass) ?: continue
        if (scopeIsUsed(anc) == true) {
          onResult((invalidateScopeForResultName(anc) ?: "NO_METHOD") + "@ancestor")
          return@runCatching
        }
        setForcedRecompose(anc)
      }
      // No used ancestor: invalidate directly (likely IGNORED; the whole-tree force in
      // RecomposerInvalidator covers this case).
      onResult((invalidateScopeForResultName(scope) ?: "NO_METHOD") + "@no-used-ancestor")
    }.onFailure {
      HotLog.w(TAG, "forciblyRestartScopeInGroup failed on ${scope.javaClass.name}: ${it.message}")
      onResult("ERROR:${it.javaClass.simpleName}")
    }
  }

  /** Cached `RecomposeScopeImpl.getUsed()` / `setForcedRecompose(boolean)` (public and unmangled). */
  @Volatile private var scopeUsedGetter: Method? = null

  @Volatile private var scopeForcedRecomposeSetter: Method? = null

  /** `scope.used`, or null when the getter is missing on this Compose build. */
  private fun scopeIsUsed(scope: Any): Boolean? = runCatching {
    val m = scopeUsedGetter?.takeIf { it.declaringClass.isInstance(scope) }
      ?: scope.javaClass.methods.firstOrNull { it.name == "getUsed" && it.parameterCount == 0 }
        ?.apply { isAccessible = true }
        ?.also { scopeUsedGetter = it }
    m?.invoke(scope) as? Boolean
  }.getOrNull()

  /** Sets `scope.forcedRecompose = true`; false when the setter is missing. */
  private fun setForcedRecompose(scope: Any): Boolean = runCatching {
    val m = scopeForcedRecomposeSetter?.takeIf { it.declaringClass.isInstance(scope) }
      ?: scope.javaClass.methods.firstOrNull { it.name == "setForcedRecompose" && it.parameterCount == 1 }
        ?.apply { isAccessible = true }
        ?.also { scopeForcedRecomposeSetter = it }
      ?: return@runCatching false
    m.invoke(scope, true)
    true
  }.getOrDefault(false)

  /**
   * Re-runs every restart scope of every known composition, the unfiltered form of
   * [invalidateRestartScopesWithKeys]. Used by the literal-patch path when no precise affected keys
   * are known: a literal patch never changes the slot-table shape, so re-running every scope is safe.
   * Pair with [RecomposerInvalidator.invalidateAllPreservingState]. Returns the number of scopes
   * invalidated.
   */
  fun invalidateAllRestartScopes(classLoader: ClassLoader): Int {
    val compositions = try {
      RecomposerInvalidator.collectKnownCompositions(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "invalidateAllRestartScopes: cannot enumerate compositions: ${e.message}")
      return 0
    }
    if (compositions.isEmpty()) return 0
    val recomposeScopeClass = try {
      Class.forName("androidx.compose.runtime.RecomposeScope", false, classLoader)
    } catch (_: Exception) {
      null
    }
    var n = 0
    val resultCounts = LinkedHashMap<String, Int>()
    for (composition in compositions) {
      val data = try { compositionDataOf(composition) } catch (_: Exception) { null } ?: continue
      try {
        walkGroupsForAllScopeInvalidation(data, recomposeScopeClass, depthBudget = 4096) { result ->
          n += 1
          resultCounts.merge(result, 1, Int::plus)
        }
      } catch (e: Exception) {
        HotLog.w(TAG, "invalidateAllRestartScopes: walk failed on ${composition.javaClass.name}: $e")
      }
    }
    if (n > 0) {
      HotLog.i(
        TAG,
        "invalidateAllRestartScopes: invalidated $n restart scope(s) across ${compositions.size} composition(s) " +
          "results=$resultCounts (no bash; IGNORED = never-used scope that this walk cannot restart)",
      )
    }
    return n
  }

  private fun walkGroupsForAllScopeInvalidation(
    group: Any, // CompositionData or CompositionGroup
    recomposeScopeClass: Class<*>?,
    depthBudget: Int,
    onInvalidated: (String) -> Unit,
  ) {
    if (depthBudget <= 0) return
    val childrenIter = (compositionGroupsGetter(group.javaClass).invoke(group) as? Iterable<*>) ?: return
    for (child in childrenIter) {
      if (child == null) continue
      invalidateScopeInGroup(child, recomposeScopeClass, onInvalidated)
      walkGroupsForAllScopeInvalidation(child, recomposeScopeClass, depthBudget - 1, onInvalidated)
    }
  }

  /** Cached `RecomposeScopeImpl.invalidateForResult(Object)`, public and unmangled. */
  @Volatile private var invalidateForResultMethod: Method? = null

  /**
   * Finds the `RecomposeScopeImpl` in a group's data, invalidates it and reports the
   * `InvalidationResult` name to [onInvalidated].
   *
   * Uses `invalidateForResult(null)` rather than the Unit-returning `invalidate()` so the result is
   * observable: a never-used scope returns IGNORED, which `invalidate()` hides. The side effect is
   * the same. Falls back to `invalidate()` (reported as "UNKNOWN") when `invalidateForResult` is
   * missing.
   */
  private fun invalidateScopeInGroup(child: Any, recomposeScopeClass: Class<*>?, onInvalidated: (String) -> Unit) {
    val scope = scopeInGroup(child, recomposeScopeClass) ?: return
    runCatching {
      val result = invalidateScopeForResultName(scope)
      if (result != null) onInvalidated(result)
    }.onFailure { HotLog.w(TAG, "invalidate failed on ${scope.javaClass.name}: ${it.message}") }
  }

  /** The `RecomposeScopeImpl` slot in a group's data, or null. */
  private fun scopeInGroup(child: Any, recomposeScopeClass: Class<*>?): Any? {
    val data: List<Any?> = runCatching {
      (groupDataGetter(child.javaClass).invoke(child) as? Iterable<*>)?.toList() ?: emptyList<Any?>()
    }.getOrDefault(emptyList())
    return data.firstOrNull { slot ->
      slot != null && (
        (recomposeScopeClass != null && recomposeScopeClass.isInstance(slot)) ||
          slot.javaClass.name == "androidx.compose.runtime.RecomposeScopeImpl"
        )
    }
  }

  /**
   * Invalidates [scope] and returns the `InvalidationResult` name ("SCHEDULED", "IGNORED", …),
   * "UNKNOWN" when only `invalidate()` exists, or null when no invalidate member resolves.
   */
  private fun invalidateScopeForResultName(scope: Any): String? {
    val forResult = invalidateForResultMethod?.takeIf { it.declaringClass.isInstance(scope) }
      ?: scope.javaClass.methods.firstOrNull { it.name == "invalidateForResult" && it.parameterCount == 1 }
        ?.apply { isAccessible = true }
        ?.also { invalidateForResultMethod = it }
    if (forResult != null) {
      val result = forResult.invoke(scope, null)
      return (result as? Enum<*>)?.name ?: result?.toString() ?: "null"
    }
    val m = scope.javaClass.methods.firstOrNull { it.name == "invalidate" && it.parameterCount == 0 }
      ?.apply { isAccessible = true }
      ?: return null
    m.invoke(scope)
    return "UNKNOWN"
  }

  /**
   * Post-recompose restore hook. Takes a post-reload snapshot and passes both snapshots to
   * [SlotTableWriteBack.restore], which is a no-op that returns 0: overwriting slot values in place
   * corrupts slot-table metadata, so `rememberSaveable` state is preserved before the groups are
   * re-created by [SaveableRegistryInjector] instead.
   *
   * Must run on the main thread after the reload's recompose has drained
   * ([RecomposerInvalidator.recomposerIdle]), never during a recompose. When
   * [SlotTableWriteBack.enabled] is off (`-Dhotswan.slotRestore=false` or
   * `setprop debug.hotswan.slotRestore false`) no post-reload snapshot is taken.
   *
   * @param changedCacheOrdinalsByKey identity (`@FunctionKeyMeta` key or declaring class internal
   *   name) to cache-call ordinals to re-initialize (their `remember {}` already re-ran via
   *   [StackInterpreter.hotReloadCacheReinit]).
   * @return the restore result, currently always 0.
   */
  fun restoreSnapshot(
    classLoader: ClassLoader,
    before: Snapshot,
    changedCacheOrdinalsByKey: Map<Any, Set<Int>>,
  ): Int {
    if (!SlotTableWriteBack.enabled) return 0
    if (before.compositions.isEmpty()) return 0
    val after = try {
      snapshot(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "restoreSnapshot: post-reload snapshot failed: ${e.message}")
      return 0
    }
    val empty = resolveComposerEmpty(classLoader)
    return try {
      SlotTableWriteBack.restore(classLoader, before, after, changedCacheOrdinalsByKey, empty)
    } catch (e: Throwable) {
      HotLog.w(TAG, "restoreSnapshot: write-back failed: $e")
      0
    }
  }

  /**
   * Diagnostic: compares a pre-reload [before] snapshot with a fresh one and logs how many
   * state-bearing groups were re-created (their slot data lost). Read-only.
   */
  fun reportPostRecomposeDelta(classLoader: ClassLoader, before: Snapshot) {
    if (before.compositions.isEmpty()) return
    val after = snapshot(classLoader)
    // Match compositions by identity and groups by key path; report slots that disappeared.
    var reCreatedGroups = 0
    var lostNonEmptySlots = 0
    for (b in before.compositions) {
      val a = after.compositions.firstOrNull { it.composition === b.composition } ?: run {
        // The whole composition is gone (for example a popped destination): all its slots are lost.
        reCreatedGroups += b.groups.size
        lostNonEmptySlots += b.groups.sumOf { it.nonEmptySlotCount }
        return@run null
      } ?: continue
      val afterByPath = HashMap<List<Any?>, GroupSlots>()
      for (g in a.groups) afterByPath.putIfAbsent(g.keyPath, g)
      for (g in b.groups) {
        if (g.nonEmptySlotCount == 0) continue
        val ag = afterByPath[g.keyPath]
        if (ag == null || ag.nonEmptySlotCount < g.nonEmptySlotCount) {
          reCreatedGroups += 1
          lostNonEmptySlots += g.nonEmptySlotCount - (ag?.nonEmptySlotCount ?: 0)
        }
      }
    }
    HotLog.i(
      TAG,
      "SlotPreservation: post-recompose — before=${before.groupCount}g/${before.nonEmptySlots}slots, " +
        "after=${after.groupCount}g/${after.nonEmptySlots}slots; " +
        "re-created (slot-losing) groups≈$reCreatedGroups, lost cache/state slots≈$lostNonEmptySlots " +
        "(these slots are not restored)",
    )
  }

  // ── Diagnostic: where does a measure-affecting value live in the slot table? ─────────────────
  //
  // Compose stores every `remember(k1, …, kn)` key as a slot and the remembered result in the next
  // one, so a read-only walk shows both the key the last pass wrote and the object the cache still
  // hands out. A stored key that is still old means the body never re-executed; a new key with an old
  // cached object means the `remember` did not re-evaluate.
  //
  // Off by default; `-Dhotswan.diagSlots=true` or `setprop debug.hotswan.diagSlots true`.
  private val DIAG_CLASS_MARKERS: Array<String> = arrayOf(
    "PaddingValues",
    "GridSlot",
    "GridCells",
    "LazyGridMeasure",
    "MeasurePolicy",
    "LazyGridState",
  )

  val diagEnabled: Boolean by lazy {
    val sysProp = System.getProperty("hotswan.diagSlots")
    if (sysProp != null) return@lazy sysProp.equals("true", ignoreCase = true)
    val androidProp = runCatching {
      val m = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
      m.invoke(null, "debug.hotswan.diagSlots") as? String
    }.getOrNull()
    !androidProp.isNullOrEmpty() && androidProp.equals("true", ignoreCase = true)
  }

  /**
   * Logs every group holding a measure-affecting slot ([DIAG_CLASS_MARKERS]), with each slot's identity
   * and any `PaddingValues` a cached lambda captured (one field level deep). Read-only; no-op unless
   * [diagEnabled].
   */
  fun diagDumpMeasureSlots(classLoader: ClassLoader, phase: String) {
    if (!diagEnabled) return
    val snap = try {
      snapshot(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "SlotDiag[$phase]: snapshot failed: ${e.message}")
      return
    }
    var shown = 0
    for (c in snap.compositions) {
      for (g in c.groups) {
        val hit = g.data.any { it != null && matchesDiagMarker(it.javaClass.name) }
        if (!hit) continue
        shown += 1
        val slots = g.data.withIndex().joinToString(", ") { (i, v) -> "[$i]${describeDiagSlot(v)}" }
        HotLog.i(
          TAG,
          "SlotDiag[$phase] key=${g.key} src=${g.sourceInfo?.take(90)} path=${g.keyPath.takeLast(4)} $slots",
        )
      }
    }
    HotLog.i(TAG, "SlotDiag[$phase]: $shown measure-bearing group(s) across ${snap.compositions.size} composition(s)")
  }

  private fun matchesDiagMarker(name: String): Boolean {
    for (m in DIAG_CLASS_MARKERS) if (name.contains(m)) return true
    return false
  }

  private fun describeDiagSlot(v: Any?): String {
    if (v == null) return "null"
    val cls = v.javaClass
    val n = cls.name.substringAfterLast('.')
    val id = Integer.toHexString(System.identityHashCode(v))
    if (cls.name.contains("PaddingValues")) return "$n#$id=${runCatching { v.toString() }.getOrDefault("?")}"
    if (v is Int || v is Boolean || v is String || v is Float || v is Long) return "$n=$v"
    // One field level deep: a cached SAM/lambda (the measure policy) captures its keys as fields.
    val captured = runCatching {
      cls.declaredFields.asSequence()
        .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
        .take(40)
        .mapNotNull { f ->
          val fv = runCatching { f.apply { isAccessible = true }.get(v) }.getOrNull() ?: return@mapNotNull null
          if (!fv.javaClass.name.contains("PaddingValues")) return@mapNotNull null
          "${f.name}=${Integer.toHexString(System.identityHashCode(fv))}:$fv"
        }
        .joinToString(",")
    }.getOrDefault("")
    return if (captured.isEmpty()) "$n#$id" else "$n#$id{$captured}"
  }

  /** True if the composition still has scheduled invalidations (recompose not yet drained). */
  fun hasInvalidations(composition: Any): Boolean {
    val m = hasInvalidationsGetter?.takeIf { it.declaringClass.isInstance(composition) }
      ?: findInChain(composition.javaClass) { it.name == "getHasInvalidations" && it.parameterTypes.isEmpty() }
        ?.also { hasInvalidationsGetter = it }
      ?: return false
    return try {
      (m.invoke(composition) as? Boolean) ?: false
    } catch (_: Exception) {
      false
    }
  }

  // ── internals ───────────────────────────────────────────────────────────

  private fun compositionDataOf(composition: Any): Any? {
    // The accessor name changed across Compose versions: 1.10.x and earlier have
    // `getSlotTable$runtime()` returning a `SlotTable`, which is itself a `CompositionData`; 1.11+ has
    // `getSlotStorage$runtime()` returning a `SlotStorage` that exposes it. Try both, accessor before
    // backing field, newest name first. Missing the old name would leave every restart-scope walk
    // empty on 1.10 apps.
    for (candidate in SLOT_HOLDER_GETTER_NAMES) {
      val cached = slotStorageGetter?.takeIf {
        it.declaringClass.isInstance(composition) && getterMatches(it, candidate)
      }
      val getter = cached
        ?: findInChain(composition.javaClass) {
          getterMatches(it, candidate) &&
            it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
        }?.also { slotStorageGetter = it }
      if (getter != null) {
        val storage = getter.invoke(composition)
        if (storage != null) return storage
        HotLog.w(TAG, "SlotPreservation: ${getter.name}() returned null on ${composition.javaClass.name}")
      }
    }
    // Fallback: read the backing field directly (also rename-tolerant).
    for (fieldName in SLOT_HOLDER_FIELD_NAMES) {
      val f = findFieldInChain(composition.javaClass, fieldName) ?: continue
      val v = f.get(composition)
      if (v != null) return v
    }
    HotLog.w(
      TAG,
      "SlotPreservation: no slot-table accessor/field (${SLOT_HOLDER_GETTER_NAMES.joinToString()} / " +
        "${SLOT_HOLDER_FIELD_NAMES.joinToString()}) on ${composition.javaClass.name}; " +
        "methods=${composition.javaClass.declaredMethods.joinToString { it.name }}; " +
        "fields=${composition.javaClass.declaredFields.joinToString { it.name }}",
    )
    return null
  }

  /**
   * Matches a property accessor by base name, tolerating the `$<module>` mangle on `internal` members
   * (`getSlotTable$runtime`) and excluding the synthetic `$annotations` accessor.
   */
  private fun getterMatches(m: Method, baseName: String): Boolean =
    (
      m.name == baseName ||
        (m.name.startsWith("$baseName\$") && !m.name.endsWith("\$annotations"))
      )

  /** False when the depth budget cut the walk short or a group's key could not be read. */
  private fun walkGroups(
    group: Any, // a CompositionData (top: SlotTable) or CompositionGroup
    parentPath: List<Any?>,
    empty: Any?,
    out: MutableList<GroupSlots>,
    depthBudget: Int,
  ): Boolean {
    if (depthBudget <= 0) return false
    // CompositionData.getCompositionGroups(): Iterable<CompositionGroup>
    val childrenIter = (compositionGroupsGetter(group.javaClass).invoke(group) as? Iterable<*>) ?: return true
    var walkedToLeaves = true
    for (child in childrenIter) {
      if (child == null) continue
      val key = runCatching { groupKeyGetter(child.javaClass).invoke(child) }
        .onFailure { walkedToLeaves = false }
        .getOrNull()
      val sourceInfo = runCatching { groupSourceInfoGetter(child.javaClass).invoke(child) as? String }.getOrNull()
      val node = runCatching { groupNodeGetter(child.javaClass).invoke(child) }.getOrNull()
      val path = parentPath + key
      val data: List<Any?> = runCatching {
        (groupDataGetter(child.javaClass).invoke(child) as? Iterable<*>)?.toList() ?: emptyList<Any?>()
      }.getOrDefault(emptyList())
      val nonEmpty = if (empty != null) data.count { it != null && it !== empty } else data.count { it != null }
      out.add(GroupSlots(key, sourceInfo, node, path, data, nonEmpty, compositionGroup = child))
      // Recurse: a CompositionGroup is itself a CompositionData.
      if (!walkGroups(child, path, empty, out, depthBudget - 1)) walkedToLeaves = false
    }
    return walkedToLeaves
  }

  private fun compositionGroupsGetter(c: Class<*>): Method =
    compositionGroupsGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getCompositionGroups" && it.parameterTypes.isEmpty() }!!
        .also { compositionGroupsGetter = it }

  private fun groupKeyGetter(c: Class<*>): Method =
    groupKeyGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getKey" && it.parameterTypes.isEmpty() }!!.also { groupKeyGetter = it }

  private fun groupSourceInfoGetter(c: Class<*>): Method =
    groupSourceInfoGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getSourceInfo" && it.parameterTypes.isEmpty() }!!.also { groupSourceInfoGetter = it }

  private fun groupNodeGetter(c: Class<*>): Method =
    groupNodeGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getNode" && it.parameterTypes.isEmpty() }!!.also { groupNodeGetter = it }

  private fun groupDataGetter(c: Class<*>): Method =
    groupDataGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getData" && it.parameterTypes.isEmpty() }!!.also { groupDataGetter = it }

  private fun resolveComposerEmpty(classLoader: ClassLoader): Any? {
    if (composerEmptyResolved) return composerEmptySentinel
    composerEmptyResolved = true
    composerEmptySentinel = try {
      val composerCls = Class.forName("androidx.compose.runtime.Composer", false, classLoader)
      val companion = composerCls.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
      // Companion.getEmpty(): Object
      val getEmpty = companion.javaClass.getMethod("getEmpty").apply { isAccessible = true }
      getEmpty.invoke(companion)
    } catch (e: Exception) {
      HotLog.w(TAG, "SlotPreservation: Composer.Companion.Empty unresolved (${e.message}); non-empty heuristic = non-null")
      null
    }
    return composerEmptySentinel
  }

  // ── reflection helpers ──────────────────────────────────────────────────

  private inline fun findInChain(start: Class<*>, pred: (Method) -> Boolean): Method? {
    var c: Class<*>? = start
    while (c != null) {
      c.declaredMethods.firstOrNull(pred)?.let {
        it.isAccessible = true
        return it
      }
      c = c.superclass
    }
    return null
  }

  private fun findInChainOrIface(start: Class<*>, pred: (Method) -> Boolean): Method? {
    findInChain(start, pred)?.let { return it }
    // Walk implemented interfaces (default-method getters live there).
    val seen = HashSet<Class<*>>()
    val queue = ArrayDeque<Class<*>>()
    var c: Class<*>? = start
    while (c != null) {
      c.interfaces.forEach { queue.add(it) }
      c = c.superclass
    }
    while (queue.isNotEmpty()) {
      val i = queue.removeFirst()
      if (!seen.add(i)) continue
      i.declaredMethods.firstOrNull(pred)?.let {
        it.isAccessible = true
        return it
      }
      i.interfaces.forEach { queue.add(it) }
    }
    return null
  }

  private fun findFieldInChain(start: Class<*>, name: String): Field? {
    var c: Class<*>? = start
    while (c != null) {
      try {
        return c.getDeclaredField(name).apply { isAccessible = true }
      } catch (_: NoSuchFieldException) {
      }
      c = c.superclass
    }
    return null
  }
}
