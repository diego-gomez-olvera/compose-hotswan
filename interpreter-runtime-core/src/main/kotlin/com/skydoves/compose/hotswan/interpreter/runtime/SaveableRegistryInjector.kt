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

/**
 * Preserves `rememberSaveable` state across a structural reload through Compose's own restore path.
 *
 * Instead of overwriting `SaveableHolder.value` reflectively in place, which corrupts
 * `RememberObserver` ordering metadata when a group is later removed, this feeds the
 * saved values to `SaveableStateRegistry.consumeRestored(key)`, the API that serves configuration
 * change restoration. The re-created `SaveableHolder` is constructed with the restored value and
 * registers once with a fresh identity; no slot or observer lifecycle is touched.
 *
 * On the main thread, before the groups are re-created:
 *  1. Walk every running composition's `CompositionData`.
 *  2. For each slot that is (or wraps) an `androidx.compose.runtime.saveable.SaveableHolder`, read
 *     its `registry`.
 *  3. Group holders by registry identity (usually one root registry plus a few
 *     `SaveableStateHolderImpl` / `LazySaveableStateHolder` sub-registries).
 *  4. Call each registry's public `performSave()`, which returns every registered key's value in its
 *     saved form (for example `LazyGridState` as `[firstIndex, firstOffset]`).
 *  5. Merge that map into the registry's private `restored` map, the one `consumeRestored(key)`
 *     reads, allocating a `MutableScatterMap` when the field is null.
 *
 * The recompose then builds fresh holders, and `RememberSaveable`'s
 * `registry?.consumeRestored(finalKey)?.let { saver.restore(it) }` returns the saved value, exactly
 * as after a configuration change.
 *
 * Best-effort reflection: a failure logs a warning and degrades to "no preservation". Gated by the
 * same `-Dhotswan.slotRestore` / `setprop debug.hotswan.slotRestore` flag as
 * [SlotTableWriteBack.enabled]; on by default.
 */
internal object SaveableRegistryInjector {

  private const val TAG: String = "HotSwanV2"

  // Reflective accessors, looked up once per process.
  @Volatile private var saveableHolderClass: Class<*>? = null

  @Volatile private var saveableHolderKeyField: java.lang.reflect.Field? = null

  @Volatile private var saveableHolderRegistryField: java.lang.reflect.Field? = null

  @Volatile private var rememberObserverHolderClass: Class<*>? = null

  @Volatile private var rememberObserverHolderWrappedField: java.lang.reflect.Field? = null

  @Volatile private var rememberObserverHolderWrappedMethod: java.lang.reflect.Method? = null

  @Volatile private var registryImplClass: Class<*>? = null

  @Volatile private var registryImplRestoredField: java.lang.reflect.Field? = null

  @Volatile private var performSaveMethod: java.lang.reflect.Method? = null

  /**
   * What [snapshot] captured: every resolved `SaveableStateRegistryImpl` mapped to the values its
   * providers held, plus the counters the log line reports.
   *
   * Capture and injection are separate because a structural rebuild needs them on either side of a
   * dispose: capture reads live `SaveableHolder` slots, so it runs while the composition stands, but
   * `saveStateAndDisposeForHotReload` unregisters every holder's provider on the way down, so the
   * injection must come after it or `consumeRestored` finds nothing (losing, for example, a
   * navigation back stack).
   */
  class Captured internal constructor(
    internal val implToSaved: java.util.IdentityHashMap<Any, Map<String, List<Any?>>>,
    internal val registryCount: Int,
    internal val holdersSeen: Int,
  ) {
    val keyCount: Int get() = implToSaved.values.sumOf { it.size }

    /** The same capture holding only the registries with a key [mark] admits, each whole. */
    internal fun onlyRegistriesWith(mark: (String) -> Boolean): Captured {
      val kept = java.util.IdentityHashMap<Any, Map<String, List<Any?>>>()
      for ((impl, saved) in implToSaved) {
        if (saved.keys.any(mark)) kept[impl] = saved
      }
      return Captured(kept, registryCount, holdersSeen)
    }
  }

  /**
   * Captures and immediately injects. Must run on the main thread after any preparation that needs
   * the pre-reload tree (such as `SlotPreservation.snapshot`) and before the groups are re-created.
   * Returns what was injected, or null when disabled or nothing was found.
   */
  fun snapshotAndInject(classLoader: ClassLoader): Injection? =
    snapshot(classLoader)?.let { inject(it) }

  /** [snapshotAndInject] keeping only registries that hold a key [mark] admits, each whole ([TypedStateKey]). */
  fun snapshotAndInject(classLoader: ClassLoader, mark: (String) -> Boolean): Injection? =
    snapshot(classLoader)?.let { inject(it.onlyRegistriesWith(mark)) }

  /**
   * What one [inject] wrote, so [withdrawUnconsumed] can take back what the reload's recompose did
   * not consume.
   *
   * An injection carries every key a registry holds, while a reload re-creates only some of them. A
   * key nothing consumed would stay in the `restored` map, and a later re-creation at that key (even
   * a later reload's group replace) would be handed this moment's value, for example scrolling a grid
   * back to an old position.
   */
  class Injection internal constructor(internal val records: List<Record>) {
    val keyCount: Int get() = records.size

    /** One injected key: the map it went into, the list written, and what the key held before (or [NONE]). */
    internal class Record(val map: Any, val key: String, val injected: List<Any?>, val previous: Any?)
  }

  /**
   * Kill switch for [withdrawUnconsumed], read per call: `adb shell setprop debug.hotswan.withdrawInjected false`
   * (`-Dhotswan.withdrawInjected=false` on a JVM) leaves every injected value in place.
   */
  internal fun withdrawEnabled(): Boolean {
    val raw = ArtBridgePlatform.readSystemProperty("debug.hotswan.withdrawInjected")?.takeIf { it.isNotBlank() }
      ?: System.getProperty("hotswan.withdrawInjected", "true")
    return raw.lowercase() !in setOf("false", "0", "off", "no")
  }

  /** "The key was absent before the injection", distinct from any value a map can hold. */
  internal val NONE: Any = Any()

  /**
   * Takes back what [injection] wrote and nothing consumed: a key still holding the exact injected
   * list goes back to its previous value (keeping a value a configuration change left unconsumed) or
   * is removed. A consumed key, or one written since, is left alone. Main thread, after the reload's
   * recompose. Returns how many keys were taken back.
   */
  fun withdrawUnconsumed(injection: Injection): Int {
    if (!withdrawEnabled()) return 0
    var withdrawn = 0
    for (r in injection.records) {
      val ok = runCatching {
        if (mapGet(r.map, r.key) !== r.injected) return@runCatching false
        if (r.previous === NONE) mapRemove(r.map, r.key) else mapSet(r.map, r.key, r.previous)
        true
      }.onFailure { HotLog.w(TAG, "SaveableRegistryInjector: withdrawing \"${r.key}\" failed: ${it.message}") }
        .getOrDefault(false)
      if (ok) withdrawn += 1
    }
    if (withdrawn > 0) {
      HotLog.i(
        TAG,
        "SaveableRegistryInjector: withdrew $withdrawn of ${injection.keyCount} injected saved-state key(s) the " +
          "reload did not consume, so no later re-creation is handed this reload's values",
      )
    }
    return withdrawn
  }

  /** Capture only. Must run on the main thread while the composition is still composed. */
  fun snapshot(classLoader: ClassLoader): Captured? {
    if (!SlotTableWriteBack.enabled) return null

    val compositions = try {
      RecomposerInvalidator.collectKnownCompositions(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "SaveableRegistryInjector: collectKnownCompositions failed: ${e.message}")
      return null
    }
    if (compositions.isEmpty()) return null

    // Group SaveableHolders by registry identity (usually one root registry plus per-screen ones).
    val registryToHolders = java.util.IdentityHashMap<Any, MutableList<Any>>()
    var holdersSeen = 0
    for (composition in compositions) {
      val data = try {
        compositionDataOf(composition)
      } catch (e: Exception) {
        HotLog.w(TAG, "SaveableRegistryInjector: compositionDataOf failed on ${composition.javaClass.name}: ${e.message}")
        null
      } ?: continue
      try {
        walkCollect(data, registryToHolders, depthBudget = 4096) { holdersSeen += 1 }
      } catch (e: Exception) {
        HotLog.w(TAG, "SaveableRegistryInjector: walk failed on ${composition.javaClass.name}: ${e.message}")
      }
    }
    if (registryToHolders.isEmpty()) return null

    // Resolve each registry to its `SaveableStateRegistryImpl` (the one with the `restored` field).
    // `SaveableHolder.registry` may be a wrapper (`SaveableStateRegistryWrapper`,
    // `DisposableSaveableStateRegistry`, `LazySaveableStateHolder`) delegating through
    // `$$delegate_0`. Several wrappers can share one impl, so dedupe by impl identity.
    val implToSaved = java.util.IdentityHashMap<Any, Map<String, List<Any?>>>()
    for ((registry, _) in registryToHolders) {
      val impl = resolveRegistryImpl(registry) ?: continue
      if (impl in implToSaved) continue
      // Call `performSave` on the outermost registry: delegation forwards it to the impl, and the
      // outermost also includes wrapper-added providers (such as the AndroidX SavedState one).
      val saved = try {
        callPerformSave(registry)
      } catch (e: Exception) {
        HotLog.w(TAG, "SaveableRegistryInjector: performSave() failed on ${registry.javaClass.name}: ${e.message}")
        null
      } ?: continue
      if (saved.isEmpty()) continue
      implToSaved[impl] = saved
    }

    return Captured(implToSaved, registryToHolders.size, holdersSeen)
  }

  /** Write [captured] back into each registry's `restored` map. Safe to call after a dispose. */
  fun inject(captured: Captured): Injection {
    var injectedHolders = 0
    val records = ArrayList<Injection.Record>()
    for ((impl, saved) in captured.implToSaved) {
      val ok = runCatching { injectRestored(impl, saved, records) }
        .onFailure { HotLog.w(TAG, "SaveableRegistryInjector: injectRestored failed on ${impl.javaClass.name}: ${it.message}") }
        .getOrDefault(false)
      if (ok) injectedHolders += saved.size
    }

    if (injectedHolders > 0) {
      HotLog.i(
        TAG,
        "SaveableRegistryInjector: captured + injected $injectedHolders saved-state key(s) " +
          "across ${captured.registryCount} registry(ies) (${captured.holdersSeen} SaveableHolder slot(s) seen)",
      )
    }
    return Injection(records)
  }

  // ── slot walk ────────────────────────────────────────────────────────────

  private fun walkCollect(
    group: Any, // CompositionData or CompositionGroup
    out: java.util.IdentityHashMap<Any, MutableList<Any>>,
    depthBudget: Int,
    onHolderSeen: () -> Unit,
  ) {
    if (depthBudget <= 0) return
    val children = (compositionGroupsGetter(group.javaClass).invoke(group) as? Iterable<*>) ?: return
    for (child in children) {
      if (child == null) continue
      val data: List<Any?> = runCatching {
        (groupDataGetter(child.javaClass).invoke(child) as? Iterable<*>)?.toList() ?: emptyList<Any?>()
      }.getOrDefault(emptyList())
      for (slot in data) {
        if (slot == null) continue
        val holder = unwrapToSaveableHolder(slot) ?: continue
        onHolderSeen()
        val registry = readSaveableHolderRegistry(holder) ?: continue
        out.getOrPut(registry) { ArrayList() }.add(holder)
      }
      walkCollect(child, out, depthBudget - 1, onHolderSeen)
    }
  }

  /**
   * [slot] itself if it is a `SaveableHolder`, the wrapped value if it is a `RememberObserverHolder`
   * around one (any of the gap/link and reusable variants), otherwise null.
   */
  private fun unwrapToSaveableHolder(slot: Any): Any? {
    if (isSaveableHolderClass(slot.javaClass)) return slot
    val inner = readWrappedRememberObserver(slot) ?: return null
    return if (isSaveableHolderClass(inner.javaClass)) inner else null
  }

  private fun isSaveableHolderClass(c: Class<*>): Boolean {
    val name = c.name
    if (name == "androidx.compose.runtime.saveable.SaveableHolder") {
      if (saveableHolderClass == null) saveableHolderClass = c
      return true
    }
    return false
  }

  /**
   * The `wrapped` value of a `RememberObserverHolder`, or null. That interface is internal to Compose,
   * so it is detected by class and member names rather than referenced.
   */
  private fun readWrappedRememberObserver(slot: Any): Any? {
    // Only the known holder wrappers (gap/link, reusable or not).
    val cls = slot.javaClass
    val name = cls.name
    val isHolderWrapper = name.endsWith("RememberObserverHolder") &&
      (name.startsWith("androidx.compose.runtime.") || name.contains(".compose.runtime."))
    if (!isHolderWrapper) return null
    if (rememberObserverHolderClass == null) rememberObserverHolderClass = cls

    // Try cached field first.
    val cachedF = rememberObserverHolderWrappedField
    if (cachedF != null && cachedF.declaringClass.isInstance(slot)) {
      return runCatching { cachedF.get(slot) }.getOrNull()
    }
    val cachedM = rememberObserverHolderWrappedMethod
    if (cachedM != null && cachedM.declaringClass.isInstance(slot)) {
      return runCatching { cachedM.invoke(slot) }.getOrNull()
    }

    // Walk class hierarchy for `wrapped` field.
    var c: Class<*>? = cls
    while (c != null) {
      val f = runCatching { c!!.getDeclaredField("wrapped") }.getOrNull()
      if (f != null) {
        f.isAccessible = true
        rememberObserverHolderWrappedField = f
        return runCatching { f.get(slot) }.getOrNull()
      }
      c = c.superclass
    }
    // Fallback: `getWrapped()` accessor.
    c = cls
    while (c != null) {
      val m = c!!.declaredMethods.firstOrNull {
        it.name == "getWrapped" && it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
      }
      if (m != null) {
        m.isAccessible = true
        rememberObserverHolderWrappedMethod = m
        return runCatching { m.invoke(slot) }.getOrNull()
      }
      c = c.superclass
    }
    return null
  }

  // ── SaveableHolder field accessors ───────────────────────────────────────

  /** The `registry` field of a `SaveableHolder`, or null. */
  private fun readSaveableHolderRegistry(holder: Any): Any? {
    val f = saveableHolderRegistryField ?: run {
      val found = runCatching {
        holder.javaClass.getDeclaredField("registry").apply { isAccessible = true }
      }
        .onFailure { HotLog.w(TAG, "SaveableHolder.registry field lookup failed: ${it.message}") }
        .getOrNull() ?: return null
      saveableHolderRegistryField = found
      found
    }
    return runCatching { f.get(holder) }.getOrNull()
  }

  // ── wrapper unwrap ───────────────────────────────────────────────────────

  /**
   * Follows `SaveableStateRegistry by base` wrappers (`$$delegate_0`, from Kotlin interface delegation)
   * to the registry that has a `restored` field, i.e. `SaveableStateRegistryImpl`. Returns null when
   * none is reachable (for example a fully custom registry). Capped at 8 hops.
   */
  private fun resolveRegistryImpl(registry: Any): Any? {
    var current: Any = registry
    var hops = 0
    while (hops < 8) {
      if (hasField(current.javaClass, "restored")) return current
      val delegate = readField(current, "\$\$delegate_0") ?: return null
      current = delegate
      hops += 1
    }
    return null
  }

  private fun hasField(start: Class<*>, name: String): Boolean {
    var c: Class<*>? = start
    while (c != null) {
      try {
        c.getDeclaredField(name)
        return true
      } catch (_: NoSuchFieldException) {
      }
      c = c.superclass
    }
    return false
  }

  private fun readField(obj: Any, name: String): Any? {
    var c: Class<*>? = obj.javaClass
    while (c != null) {
      val f = runCatching { c!!.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
      if (f != null) return runCatching { f.get(obj) }.getOrNull()
      c = c.superclass
    }
    return null
  }

  // ── registry performSave + restored-field inject ─────────────────────────

  /** Calls `SaveableStateRegistry.performSave(): Map<String, List<Any?>>` reflectively. */
  private fun callPerformSave(registry: Any): Map<String, List<Any?>>? {
    val m = performSaveMethod?.takeIf { it.declaringClass.isInstance(registry) } ?: run {
      var c: Class<*>? = registry.javaClass
      var found: java.lang.reflect.Method? = null
      while (c != null && found == null) {
        found = c.declaredMethods.firstOrNull {
          it.name == "performSave" && it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
        }
        c = c.superclass
      }
      // Interface walk.
      if (found == null) {
        registry.javaClass.methods.firstOrNull {
          it.name == "performSave" && it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
        }?.let { found = it }
      }
      found?.apply { isAccessible = true }?.also { performSaveMethod = it }
    } ?: return null
    @Suppress("UNCHECKED_CAST")
    return m.invoke(registry) as? Map<String, List<Any?>>
  }

  /**
   * Merges [saved] into [registry]'s `restored` map (the one `consumeRestored` reads), allocating a
   * `MutableScatterMap` when the field is null. Merging keeps any value an earlier configuration
   * change left unconsumed. Returns true on success.
   */
  private fun injectRestored(
    registry: Any,
    saved: Map<String, List<Any?>>,
    records: MutableList<Injection.Record>,
  ): Boolean {
    if (saved.isEmpty()) return false
    val f = registryImplRestoredField?.takeIf { it.declaringClass.isInstance(registry) } ?: run {
      var c: Class<*>? = registry.javaClass
      var found: java.lang.reflect.Field? = null
      while (c != null && found == null) {
        found = runCatching { c!!.getDeclaredField("restored").apply { isAccessible = true } }
          .getOrNull()
        c = c.superclass
      }
      if (found != null) {
        registryImplRestoredField = found
        if (registryImplClass == null) registryImplClass = found.declaringClass
      }
      found
    } ?: run {
      HotLog.w(TAG, "SaveableRegistryInjector: no `restored` field on ${registry.javaClass.name}; fields=${registry.javaClass.declaredFields.joinToString { it.name }}")
      return false
    }

    val existing = f.get(registry)
    // Reflection on the map's actual type avoids a compile-time dependency on androidx.collection.
    return if (existing == null) {
      // `androidx.collection.MutableScatterMap` is what Compose itself uses and is on the runtime
      // classpath through Compose; load it by name to avoid a compile-time dependency.
      val mapCls = try {
        Class.forName("androidx.collection.MutableScatterMap", false, registry.javaClass.classLoader)
      } catch (e: ClassNotFoundException) {
        HotLog.w(TAG, "SaveableRegistryInjector: androidx.collection.MutableScatterMap not on classpath: ${e.message}")
        return false
      }
      val newMap = mapCls.getDeclaredConstructor().newInstance()
      putAllIntoScatterMap(newMap, saved)
      f.set(registry, newMap)
      for ((k, v) in saved) records += Injection.Record(newMap, k, v, NONE)
      true
    } else {
      // What each key held before, read first: the withdrawal puts it back.
      val previous = saved.keys.associateWith { k -> runCatching { mapGet(existing, k) }.getOrNull() ?: NONE }
      putAllIntoScatterMap(existing, saved)
      for ((k, v) in saved) records += Injection.Record(existing, k, v, previous.getValue(k))
      true
    }
  }

  private fun mapGet(map: Any, key: String): Any? =
    map.javaClass.methods.first { it.name == "get" && it.parameterTypes.size == 1 }.invoke(map, key)

  private fun mapRemove(map: Any, key: String) {
    map.javaClass.methods.first { it.name == "remove" && it.parameterTypes.size == 1 }.invoke(map, key)
  }

  private fun mapSet(map: Any, key: String, value: Any?) {
    (
      map.javaClass.methods.firstOrNull { it.name == "set" && it.parameterTypes.size == 2 }
        ?: map.javaClass.methods.first { it.name == "put" && it.parameterTypes.size == 2 }
      ).invoke(map, key, value)
  }

  /** Calls `MutableScatterMap.set(key, value)` for each entry of [src]; there is no `putAll(Map)`. */
  private fun putAllIntoScatterMap(dst: Any, src: Map<String, List<Any?>>) {
    val cls = dst.javaClass
    // `set(K, V)` is the operator setter; fall back to `put(K, V)`.
    val setM = cls.methods.firstOrNull {
      it.name == "set" && it.parameterTypes.size == 2
    } ?: cls.methods.firstOrNull {
      it.name == "put" && it.parameterTypes.size == 2
    } ?: run {
      HotLog.w(TAG, "SaveableRegistryInjector: no set/put(K,V) on ${cls.name}")
      return
    }
    setM.isAccessible = true
    for ((k, v) in src) {
      runCatching { setM.invoke(dst, k, v) }
        .onFailure { HotLog.w(TAG, "SaveableRegistryInjector: ${setM.name}(\"$k\", _) failed: ${it.message}") }
    }
  }

  // ── reflection helpers (same shape as SlotPreservation's) ────────────────

  @Volatile private var slotStorageGetter: java.lang.reflect.Method? = null

  @Volatile private var compositionGroupsGetter: java.lang.reflect.Method? = null

  @Volatile private var groupDataGetter: java.lang.reflect.Method? = null

  private fun compositionDataOf(composition: Any): Any? {
    val getter = slotStorageGetter?.takeIf { it.declaringClass.isInstance(composition) }
      ?: findInChain(composition.javaClass) {
        (it.name == "getSlotStorage" || (it.name.startsWith("getSlotStorage\$") && !it.name.endsWith("\$annotations"))) &&
          it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
      }?.also { slotStorageGetter = it } ?: return null
    return getter.invoke(composition)
  }

  private fun compositionGroupsGetter(c: Class<*>): java.lang.reflect.Method =
    compositionGroupsGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getCompositionGroups" && it.parameterTypes.isEmpty() }!!
        .also { compositionGroupsGetter = it }

  private fun groupDataGetter(c: Class<*>): java.lang.reflect.Method =
    groupDataGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getData" && it.parameterTypes.isEmpty() }!!
        .also { groupDataGetter = it }

  private inline fun findInChain(start: Class<*>, pred: (java.lang.reflect.Method) -> Boolean): java.lang.reflect.Method? {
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

  private fun findInChainOrIface(start: Class<*>, pred: (java.lang.reflect.Method) -> Boolean): java.lang.reflect.Method? {
    findInChain(start, pred)?.let { return it }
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
}
