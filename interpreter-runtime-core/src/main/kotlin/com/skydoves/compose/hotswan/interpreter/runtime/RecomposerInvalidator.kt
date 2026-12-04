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
 * The Compose runtime invalidation surface the interpreter uses, reached entirely by reflection
 * (JNI-free). Lookups are cached in volatile fields, so each costs once per process.
 *
 * `invalidateGroupsWithKey` re-creates the matched groups, so `remember { }` values inside them are
 * re-evaluated. The state-preserving path instead walks every live composition
 * (`Recomposer._knownCompositions`) and calls `Composer.forceRecomposeScopes()` then
 * `CompositionImpl.invalidateAll()`: every restart scope re-runs even though its inputs look
 * unchanged (always the case for a hot-swapped body), while existing slots, and so remembered
 * values, navigation and scroll state, are reused.
 */
@InternalHotSwanApi
public object RecomposerInvalidator {

  /** A resolved [Method] and its receiver (the `Recomposer.Companion` instance, or null for statics). */
  private data class CachedCall(val method: Method, val receiver: Any?)

  @Volatile private var setHotReloadEnabledCache: CachedCall? = null

  @Volatile private var invalidateGroupsWithKeyCache: CachedCall? = null

  @Volatile private var saveStateAndDisposeForHotReloadCache: CachedCall? = null

  @Volatile private var loadStateAndComposeForHotReloadCache: CachedCall? = null

  @Volatile private var getCurrentErrorsCache: CachedCall? = null

  @Volatile private var clearErrorsCache: CachedCall? = null

  /**
   * Toggles Compose's hot-reload mode. Call once at startup. When `true`, the Recomposer stops
   * crashing on schema-change errors and routes them to the error state.
   *
   * @throws IllegalStateException if this Compose runtime does not expose the call.
   */
  public fun setHotReloadEnabled(classLoader: ClassLoader, enabled: Boolean) {
    val cached = setHotReloadEnabledCache ?: resolveSetHotReloadEnabled(classLoader).also {
      setHotReloadEnabledCache = it
    }
    cached.method.invoke(cached.receiver, enabled)
  }

  /**
   * Schedules recomposition of every restart group whose key matches [groupKey]
   * (`@FunctionKeyMeta`, stable across body-only edits), re-creating the matched groups.
   */
  public fun invalidateGroupsWithKey(classLoader: ClassLoader, groupKey: Int) {
    val cached = invalidateGroupsWithKeyCache ?: resolveInvalidateGroupsWithKey(classLoader).also {
      invalidateGroupsWithKeyCache = it
    }
    cached.method.invoke(cached.receiver, groupKey)
  }

  /**
   * Whether this Compose runtime can replace a single group's content, the preferred answer to a
   * re-nesting edit because it keeps every other screen's state. Resolution only; nothing is
   * invoked.
   */
  internal fun supportsGroupReplace(classLoader: ClassLoader): Boolean = runCatching {
    invalidateGroupsWithKeyCache
      ?: resolveInvalidateGroupsWithKey(classLoader).also { invalidateGroupsWithKeyCache = it }
    true
  }.getOrDefault(false)

  /**
   * Whether this Compose runtime supports the full structural rebuild. Asked before anything is
   * installed: without it, a re-nesting push would be patched into a slot table shaped for the old
   * nesting, so the push is held back instead. Resolution only; nothing is invoked.
   */
  internal fun supportsStructuralHotReload(classLoader: ClassLoader): Boolean = runCatching {
    saveStateAndDisposeForHotReloadCache
      ?: resolveSaveStateAndDisposeForHotReload(classLoader).also { saveStateAndDisposeForHotReloadCache = it }
    loadStateAndComposeForHotReloadCache
      ?: resolveLoadStateAndComposeForHotReload(classLoader).also { loadStateAndComposeForHotReloadCache = it }
    true
  }.getOrDefault(false)

  /**
   * Compose's full hot reload, the pair Android Studio Live Edit uses: this call disposes every
   * composition and returns an opaque object holding its `rememberSaveable` state; after the
   * bytecode swap, [loadStateAndComposeForHotReload] re-creates them from the new code and restores
   * that state (`remember { }` resets). Both are `internal` in Compose and matched by name prefix.
   * Reflection failures throw.
   */
  public fun saveStateAndDisposeForHotReload(classLoader: ClassLoader): Any {
    val cached = saveStateAndDisposeForHotReloadCache
      ?: resolveSaveStateAndDisposeForHotReload(classLoader).also { saveStateAndDisposeForHotReloadCache = it }
    return cached.method.invoke(cached.receiver)
      ?: throw IllegalStateException("Recomposer.Companion.saveStateAndDisposeForHotReload returned null")
  }

  public fun loadStateAndComposeForHotReload(classLoader: ClassLoader, state: Any) {
    val cached = loadStateAndComposeForHotReloadCache
      ?: resolveLoadStateAndComposeForHotReload(classLoader).also { loadStateAndComposeForHotReloadCache = it }
    cached.method.invoke(cached.receiver, state)
  }

  /**
   * [saveStateAndDisposeForHotReload] immediately followed by [loadStateAndComposeForHotReload],
   * for a body change with no group keys to target. The bytecode swap must already be complete.
   */
  public fun simulateHotReload(classLoader: ClassLoader) {
    val state = saveStateAndDisposeForHotReload(classLoader)
    loadStateAndComposeForHotReload(classLoader, state)
  }

  /**
   * A Compose live-edit recompose error, read from `Recomposer.Companion.getCurrentErrors()`.
   *
   * [reloadAttributable] is `true` when the reload itself could not land: a stale callsite
   * (`NoSuchMethodError` and kin in the cause chain), an applier failure that left a half-applied
   * node tree, or a slot cast failure (see [toCaughtLiveEditError]). A clean recompose produces no
   * error, and an exception from the app's own code is never flagged.
   */
  public data class CaughtLiveEditError(
    val exceptionClass: String,
    val recoverable: Boolean,
    val reloadAttributable: Boolean,
    /** What failed, derived while the throwable still existed; empty when not attributable. */
    val detail: String = "",
    /**
     * The throwable's message, one line and capped, for every caught error. [detail] stays empty
     * for the app's own exceptions because it becomes a restart reason, but the log should still
     * say what was caught.
     */
    val message: String = "",
    /**
     * The first stack frames, verbatim. Unlike
     * [ReloadCrashBackstop.describeReloadAttributableCause], which skips HotSwan and Compose
     * frames, this keeps them, so it shows whether the interpreter itself threw.
     */
    val stackHead: String = "",
  )

  /**
   * The live-edit recompose errors Compose caught and latched silently (with hot-reload mode on, a
   * failing subtree leaves the screen stale without a crash). Reads the `internal`
   * `Recomposer.Companion.getCurrentErrors()` (Compose 1.7.7 to 1.12.0). Best-effort: empty on any
   * reflection failure. Pair with [clearCaughtLiveEditErrors] at reload start so errors belong to
   * this reload.
   */
  public fun getCaughtLiveEditErrors(classLoader: ClassLoader): List<CaughtLiveEditError> {
    return try {
      // resolveCompanionMethod throws when absent; caught below.
      val cached = getCurrentErrorsCache
        ?: resolveCompanionMethod(classLoader, "getCurrentErrors").also { getCurrentErrorsCache = it }
      val errors = cached.method.invoke(cached.receiver) as? List<*> ?: return emptyList()
      errors.mapNotNull { errInfo -> errInfo?.let { toCaughtLiveEditError(it) } }
    } catch (_: Throwable) {
      emptyList()
    }
  }

  /**
   * Maps one Compose `RecomposerErrorInfo` to a [CaughtLiveEditError]. `internal` so the mapping
   * can be unit-tested with a stand-in object.
   *
   * Applier failures are checked here rather than in [ReloadCrashBackstop.isReloadAttributable]
   * because that predicate is shared with [InterpreterDispatcher.dispatch], which degrades and
   * keeps rendering; widening it would let the dispatcher keep running on a corrupt node tree. The
   * only response here is a restart.
   */
  internal fun toCaughtLiveEditError(errInfo: Any): CaughtLiveEditError {
    // The error-info class is package-private, so its public getters must be made accessible or
    // every cause reads back null and nothing is ever attributable.
    val cause = runCatching {
      errInfo.javaClass.getMethod("getCause").apply { isAccessible = true }.invoke(errInfo) as? Throwable
    }.getOrNull()
    val recoverable = runCatching {
      errInfo.javaClass.getMethod("getRecoverable").apply { isAccessible = true }.invoke(errInfo) as? Boolean
    }.getOrNull() ?: false
    val staleCallsite = cause != null && ReloadCrashBackstop.isReloadAttributable(cause)
    // Each family is checked only if the previous ones did not match, keeping the most specific
    // account.
    val applierFailure = !staleCallsite && cause != null && ReloadCrashBackstop.isApplierFailure(cause)
    // A remember slot read back a neighbouring slot's value: the slot table is out of step with the
    // body.
    val slotCastFailure = !staleCallsite && !applierFailure && cause != null &&
      ReloadCrashBackstop.isComposeSlotCastFailure(cause)
    val reloadAttributable = staleCallsite || applierFailure || slotCastFailure
    // Only for an attributable cause: an app exception's message does not belong in a restart
    // reason.
    val detail = when {
      staleCallsite -> ReloadCrashBackstop.describeReloadAttributableCause(cause)
      applierFailure -> ReloadCrashBackstop.describeApplierFailure(cause)
      slotCastFailure -> ReloadCrashBackstop.describeComposeSlotCastFailure(cause)
      else -> ""
    }
    return CaughtLiveEditError(
      exceptionClass = cause?.javaClass?.name ?: "unknown",
      recoverable = recoverable,
      reloadAttributable = reloadAttributable,
      detail = detail,
      // Set for every caught error, attributable or not.
      message = flattenMessage(cause),
      stackHead = stackHead(cause),
    )
  }

  /** One line, capped: a caught message may be a multi-line ART resolve report. */
  private fun flattenMessage(t: Throwable?): String =
    t?.message?.replace('\n', ' ')?.replace('\r', ' ')?.trim().orEmpty().take(400)

  /** The top [STACK_HEAD_FRAMES] frames verbatim, throw site first. */
  private fun stackHead(t: Throwable?): String {
    if (t == null) return ""
    return runCatching {
      t.stackTrace.take(STACK_HEAD_FRAMES).joinToString(" <- ") { fr ->
        "${fr.className}.${fr.methodName}(${fr.fileName ?: "?"}:${fr.lineNumber})"
      }
    }.getOrDefault("")
  }

  /** Enough frames to name the thrower and its two or three callers; short enough for one logcat line. */
  private const val STACK_HEAD_FRAMES = 6

  /**
   * Best-effort reset of Compose's latched live-edit errors at the start of a reload (Compose never
   * clears them itself). No-op when this Compose version has no `clearErrors`.
   */
  public fun clearCaughtLiveEditErrors(classLoader: ClassLoader) {
    try {
      // resolveCompanionMethod throws when absent, making this a no-op.
      val cached = clearErrorsCache
        ?: resolveCompanionMethod(classLoader, "clearErrors").also { clearErrorsCache = it }
      cached.method.invoke(cached.receiver)
    } catch (_: Throwable) {
      // Best-effort: an observability reset must never break a reload.
    }
  }

  private fun resolveSetHotReloadEnabled(classLoader: ClassLoader): CachedCall {
    val recomposer = try {
      Class.forName("androidx.compose.runtime.Recomposer", false, classLoader)
    } catch (e: ClassNotFoundException) {
      throw IllegalStateException("Compose runtime: androidx.compose.runtime.Recomposer not on classpath", e)
    }
    // The `Companion` static field lives on the outer Recomposer class.
    val companionInstance = recomposer.getDeclaredField("Companion")
      .apply { isAccessible = true }
      .get(null)
      ?: throw IllegalStateException("Compose runtime: Recomposer.Companion field returned null")
    val companionClass = recomposer.declaredClasses.firstOrNull { it.simpleName == "Companion" }
      ?: throw IllegalStateException("Compose runtime: Recomposer.Companion class not found (Compose Runtime version mismatch)")
    val method = companionClass.declaredMethods.firstOrNull {
      // `internal` may be mangled to `setHotReloadEnabled$runtime`: match the exact name or a `$`
      // suffix, not any prefix.
      it.name == "setHotReloadEnabled" || it.name.startsWith("setHotReloadEnabled\$")
    } ?: throw IllegalStateException(
      "Compose runtime: Recomposer.Companion.setHotReloadEnabled not found. " +
        "Available: ${companionClass.declaredMethods.joinToString { it.name }}",
    )
    method.isAccessible = true
    return CachedCall(method, companionInstance)
  }

  private fun resolveInvalidateGroupsWithKey(classLoader: ClassLoader): CachedCall {
    val hotReloaderKt = try {
      Class.forName("androidx.compose.runtime.HotReloaderKt", false, classLoader)
    } catch (e: ClassNotFoundException) {
      throw IllegalStateException(
        "Compose runtime: HotReloaderKt not on classpath — Compose Runtime ≥1.10 required for the public alias.",
        e,
      )
    }
    val method = hotReloaderKt.declaredMethods.firstOrNull { it.name == "invalidateGroupsWithKey" }
      ?: throw IllegalStateException(
        "Compose runtime: HotReloaderKt.invalidateGroupsWithKey not found. " +
          "Available: ${hotReloaderKt.declaredMethods.joinToString { it.name }}",
      )
    method.isAccessible = true
    return CachedCall(method, null)
  }

  /** `Recomposer.Companion.saveStateAndDisposeForHotReload` (mangled `internal`, matched by prefix). */
  private fun resolveSaveStateAndDisposeForHotReload(classLoader: ClassLoader): CachedCall =
    resolveCompanionMethod(classLoader, "saveStateAndDisposeForHotReload")

  private fun resolveLoadStateAndComposeForHotReload(classLoader: ClassLoader): CachedCall =
    resolveCompanionMethod(classLoader, "loadStateAndComposeForHotReload")

  /** Resolves `Recomposer.Companion.<name>` or its mangled `<name>$...` form. */
  private fun resolveCompanionMethod(classLoader: ClassLoader, methodName: String): CachedCall {
    val recomposer = try {
      Class.forName("androidx.compose.runtime.Recomposer", false, classLoader)
    } catch (e: ClassNotFoundException) {
      throw IllegalStateException("Compose runtime: androidx.compose.runtime.Recomposer not on classpath", e)
    }
    val companionInstance = recomposer.getDeclaredField("Companion")
      .apply { isAccessible = true }
      .get(null)
      ?: throw IllegalStateException("Compose runtime: Recomposer.Companion field returned null")
    val companionClass = recomposer.declaredClasses.firstOrNull { it.simpleName == "Companion" }
      ?: throw IllegalStateException("Compose runtime: Recomposer.Companion class not found")
    val method = companionClass.declaredMethods.firstOrNull {
      it.name == methodName || it.name.startsWith("$methodName\$")
    } ?: throw IllegalStateException(
      "Compose runtime: Recomposer.Companion.$methodName not found. " +
        "Available: ${companionClass.declaredMethods.joinToString { it.name }}",
    )
    method.isAccessible = true
    return CachedCall(method, companionInstance)
  }

  // ────────────────────────────────────────────────────────────────────────
  //  state-preserving invalidation (forceRecomposeScopes + invalidateAll)
  // ────────────────────────────────────────────────────────────────────────

  private const val TAG: String = "HotSwanV2"

  /** Cached `Recomposer.Companion.getRunningRecomposers()`. */
  @Volatile private var getRunningRecomposersCache: CachedCall? = null

  /** Cached `StateFlow.getValue()`, reused while the flow's runtime class matches. */
  @Volatile private var stateFlowGetValueMethod: Method? = null

  /** Cached `Recomposer._knownCompositions` field (`List<Composition>`). */
  @Volatile private var knownCompositionsField: Field? = null

  /** Cached `RecomposerInfoImpl.this$0`, the outer `Recomposer` of each running info. */
  @Volatile private var recomposerInfoOuterField: Field? = null

  /** Cached `CompositionImpl.composer` field (the `internal` getter is mangled, so read the field). */
  @Volatile private var compositionComposerField: Field? = null

  /** Cached `Composer.forceRecomposeScopes()` (possibly mangled). */
  @Volatile private var forceRecomposeScopesMethod: Method? = null

  /** Cached `CompositionImpl.invalidateAll()` method. Owner-typed cache. */
  @Volatile private var compositionInvalidateAllMethod: Method? = null

  /**
   * For every live root composition, arms [forceRecomposeScopes] and then calls `invalidateAll()`,
   * so the next pass re-runs every restart scope while keeping slot state (`remember`,
   * `rememberSaveable`, effect keys). Returns the number of compositions invalidated; a failure on
   * one is logged and skipped.
   *
   * @throws IllegalStateException if the foundational Recomposer reflection is missing (a Compose
   *   runtime mismatch the caller reports as `Failed`).
   */
  public fun invalidateAllPreservingState(classLoader: ClassLoader): Int {
    val infos = getRunningRecomposerInfos(classLoader)
    if (infos.isEmpty()) {
      HotLog.w(TAG, "invalidateAllPreservingState: no running Recomposers — Compose runtime not yet started?")
      return 0
    }
    var invalidatedCount = 0
    var notForced = 0
    for (info in infos) {
      if (info == null) continue
      val recomposer = try {
        resolveRecomposerInfoOuter(info)
      } catch (e: Exception) {
        HotLog.w(TAG, "invalidateAllPreservingState: outer Recomposer field unresolved on ${info.javaClass.name}", e)
        continue
      } ?: continue
      val compositions = try {
        readKnownCompositions(recomposer)
      } catch (e: Exception) {
        HotLog.w(TAG, "invalidateAllPreservingState: _knownCompositions read failed on ${recomposer.javaClass.name}", e)
        continue
      }
      HotLog.i(TAG, "invalidateAllPreservingState: recomposer=${recomposer.javaClass.simpleName} → ${compositions.size} composition(s)")
      for ((i, composition) in compositions.withIndex()) {
        try {
          val composer = runCatching { resolveComposer(composition) }.getOrNull()
          // Once per process: warns about the upstream LinkComposer node-index defect. Never
          // changes the reload; see ComposeRuntimeAdvisory.
          ComposeRuntimeAdvisory.noteComposer(composer)
          // Force first, then invalidateAll, as Compose pairs them; the reverse order was observed
          // to re-run the tree with stale output. A flag left armed by a throwing invalidateAll is
          // reset at the next endRoot().
          val forced = forceRecomposeScopes(composition)
          if (forced == "FAILED") notForced += 1
          HotLog.i(TAG, "  comp[$i] = ${composition.javaClass.name}  composer=${composer?.javaClass?.simpleName}  forced=$forced  ${describeComposition(composition)}")
          invokeInvalidateAll(composition)
          invalidatedCount += 1
        } catch (e: Exception) {
          val cause = if (e is java.lang.reflect.InvocationTargetException) e.cause ?: e else e
          HotLog.w(TAG, "invalidateAllPreservingState: per-composition step failed on ${composition.javaClass.name}: ${cause.message}")
        }
      }
    }
    if (notForced > 0) {
      // The one-shot guard was consumed and the field re-arm failed: these compositions fell back
      // to plain `invalidateAll()`, which skippable scopes ignore.
      HotLog.w(
        TAG,
        "invalidateAllPreservingState: force re-arm FAILED on $notForced/$invalidatedCount " +
          "composition(s) (one-shot guard consumed + forciblyRecompose field unresolved — Compose " +
          "runtime mismatch?); whole-tree force degraded to plain invalidateAll there",
      )
    }
    return invalidatedCount
  }

  /**
   * Every live root composition, read-only (the walk [invalidateAllPreservingState] does), for
   * [SlotPreservation]. Per-recomposer failures are logged and skipped.
   *
   * @throws IllegalStateException if the foundational Recomposer reflection is missing.
   */
  public fun collectKnownCompositions(classLoader: ClassLoader): List<Any> {
    val infos = getRunningRecomposerInfos(classLoader)
    if (infos.isEmpty()) return emptyList()
    val out = ArrayList<Any>()
    for (info in infos) {
      if (info == null) continue
      val recomposer = try {
        resolveRecomposerInfoOuter(info)
      } catch (e: Exception) {
        HotLog.w(TAG, "collectKnownCompositions: outer Recomposer field unresolved on ${info.javaClass.name}", e)
        continue
      } ?: continue
      try {
        out.addAll(readKnownCompositions(recomposer))
      } catch (e: Exception) {
        HotLog.w(TAG, "collectKnownCompositions: _knownCompositions read failed on ${recomposer.javaClass.name}", e)
      }
    }
    return out
  }

  /**
   * True when every running Recomposer is idle (`Idle`, `hasPendingWork == false` on older builds,
   * or pending work that is only frame awaiters) and no composition has scheduled invalidations:
   * the reload's recompose has drained. Times the post-reload settle. Any reflection failure
   * answers `false`, and the caller polls up to its cap.
   */
  public fun recomposerIdle(classLoader: ClassLoader): Boolean {
    val infos = try { getRunningRecomposerInfos(classLoader) } catch (_: Exception) { return false }
    if (infos.isEmpty()) return false
    for (info in infos) {
      if (info == null) continue
      val recomposer = try { resolveRecomposerInfoOuter(info) } catch (_: Exception) { return false } ?: return false
      // Prefer Recomposer.currentState (StateFlow<State>); State.Idle == "tracking invalidations, nothing to do".
      when (val stateName = recomposerStateName(recomposer)) {
        "Idle" -> Unit
        "PendingWork" -> if (!pendingOnlyOnFrames(recomposer)) return false
        null -> {
          // Fallback for older Compose: Recomposer.hasPendingWork.
          val hasPending = runCatching { recomposer.javaClass.getMethod("getHasPendingWork").invoke(recomposer) as? Boolean }.getOrNull()
          // null (unknown) ⇒ not confidently idle
          if (hasPending != false && !(hasPending == true && pendingOnlyOnFrames(recomposer))) return false
        }
        else -> return false
      }
      val compositions = try { readKnownCompositions(recomposer) } catch (_: Exception) { return false }
      for (c in compositions) {
        if (SlotPreservation.hasInvalidations(c)) return false
      }
    }
    return true
  }

  /**
   * How many of the running compositions observe any of [states] (`ControlledComposition.observesAnyOf`),
   * as `reached to total`. A code-token bump that reached none ran no edited code on screen, which is
   * worth saying rather than reporting a settle that looks like every other. `-1 to -1` when unreadable.
   */
  internal fun countObserving(classLoader: ClassLoader, states: Set<Any>): Pair<Int, Int> = runCatching {
    var reached = 0
    var total = 0
    for (info in getRunningRecomposerInfos(classLoader)) {
      val recomposer = info?.let { resolveRecomposerInfoOuter(it) } ?: continue
      for (composition in readKnownCompositions(recomposer)) {
        total += 1
        val observes = composition.javaClass.getMethod("observesAnyOf", Set::class.java).invoke(composition, states)
        if (observes == true) reached += 1
      }
    }
    reached to total
  }.getOrDefault(-1 to -1)

  /**
   * Hands one live composition's composer to [ComposeRuntimeAdvisory] (at most one advisory per
   * process). The whole-tree pass does this as a side effect of walking every composition; a session of
   * code-token reloads never walks them, and would otherwise never hear about a Compose runtime defect.
   */
  internal fun noteComposeRuntime(classLoader: ClassLoader) {
    runCatching {
      for (info in getRunningRecomposerInfos(classLoader)) {
        val recomposer = info?.let { resolveRecomposerInfoOuter(it) } ?: continue
        val composition = readKnownCompositions(recomposer).firstOrNull() ?: continue
        ComposeRuntimeAdvisory.noteComposer(resolveComposer(composition))
        return
      }
    }.onFailure { HotLog.w(TAG, "noteComposeRuntime: could not read a composition's composer: ${it.message}") }
  }

  /**
   * `Recomposer.currentState.value`'s name, or null. Read through the `StateFlow` interface: the
   * object is a non-public kotlinx class, and a JVM refuses a reflective call through its own
   * `getValue`.
   */
  private fun recomposerStateName(recomposer: Any): String? = runCatching {
    val flow = recomposer.javaClass.getMethod("getCurrentState").invoke(recomposer) ?: return@runCatching null
    val stateFlow = Class.forName("kotlinx.coroutines.flow.StateFlow", false, flow.javaClass.classLoader)
    val v = stateFlow.getMethod("getValue").invoke(flow)
    (v as? Enum<*>)?.name ?: v?.toString()
  }.getOrNull()

  /**
   * Pending work whose only source is coroutines awaiting a frame, i.e. a running animation rather
   * than the reload. Without this, an infinite animation would keep every settle waiting out its
   * cap. Reads Compose's `deriveStateLocked` queues by name (1.7 to 1.11): the three present in
   * every version must be readable, every queue present must be empty, and anything unreadable
   * answers false.
   */
  private fun pendingOnlyOnFrames(recomposer: Any): Boolean {
    var core = 0
    for (name in WORK_QUEUES) {
      val field = declaredFieldInChain(recomposer.javaClass, name) ?: continue
      val queue = runCatching { field.get(recomposer) }.getOrElse { return false }
      if (!isEmptyQueue(queue)) return false
      if (name in CORE_WORK_QUEUES) core++
    }
    if (core < CORE_WORK_QUEUES.size) return false
    val outstanding = declaredFieldInChain(recomposer.javaClass, "concurrentCompositionsOutstanding")
      ?: return true
    return runCatching { outstanding.getInt(recomposer) }.getOrDefault(-1) == 0
  }

  private val WORK_QUEUES = listOf(
    "compositionInvalidations",
    "snapshotInvalidations",
    "compositionsAwaitingApply",
    "movableContentAwaitingInsert",
    "compositionValuesAwaitingInsert",
    "movableContentRemoved",
  )
  private val CORE_WORK_QUEUES = setOf("compositionInvalidations", "snapshotInvalidations", "compositionsAwaitingApply")

  private fun declaredFieldInChain(start: Class<*>, name: String): java.lang.reflect.Field? {
    var c: Class<*>? = start
    while (c != null) {
      c.declaredFields.firstOrNull { it.name == name }?.let { return it.apply { isAccessible = true } }
      c = c.superclass
    }
    return null
  }

  /** Empty by the queue's own `isEmpty()` (`MutableVector`, `ScatterSet`, `ScatterMap`, collections). */
  private fun isEmptyQueue(queue: Any?): Boolean = when (queue) {
    null -> true
    is Collection<*> -> queue.isEmpty()
    is Map<*, *> -> queue.isEmpty()
    else -> runCatching { queue.javaClass.getMethod("isEmpty").invoke(queue) as Boolean }
      .recoverCatching { (queue.javaClass.getMethod("getSize").invoke(queue) as Int) == 0 }
      .getOrDefault(false)
  }

  /**
   * Why [recomposerIdle] is false right now, for a settle that is taking long: each Recomposer's state
   * and its pending-work sources, read by reflection where the field exists, plus how many known
   * compositions still hold invalidations. Diagnostic only; every unreadable piece prints as `?`.
   */
  internal fun describeQuiescence(classLoader: ClassLoader): String = runCatching {
    val infos = getRunningRecomposerInfos(classLoader)
    if (infos.isEmpty()) return@runCatching "no running recomposer"
    infos.filterNotNull().joinToString("; ") { info ->
      val recomposer = runCatching { resolveRecomposerInfoOuter(info) }.getOrNull() ?: return@joinToString "recomposer ?"
      val state = recomposerStateName(recomposer) ?: "?"
      fun field(name: String): String = runCatching {
        var c: Class<*>? = recomposer.javaClass
        var f: java.lang.reflect.Field? = null
        while (c != null && f == null) {
          f = c.declaredFields.firstOrNull { it.name == name }
          c = c.superclass
        }
        val v = f?.apply { isAccessible = true }?.get(recomposer) ?: return@runCatching "?"
        when (v) {
          is Collection<*> -> v.size.toString()
          is Map<*, *> -> v.size.toString()
          is Number, is Boolean -> v.toString()
          else -> runCatching { v.javaClass.getMethod("getHasAwaiters").invoke(v).toString() }
            .recoverCatching { v.javaClass.getMethod("getSize").invoke(v).toString() }
            .getOrDefault(v.javaClass.simpleName)
        }
      }.getOrDefault("?")
      val compositions = runCatching { readKnownCompositions(recomposer) }.getOrDefault(emptyList())
      val invalid = compositions.count { SlotPreservation.hasInvalidations(it) }
      "state=$state frameAwaiters=${field("broadcastFrameClock")} compositionInvalidations=" +
        "${field("compositionInvalidations")} snapshotInvalidations=${field("snapshotInvalidations")} " +
        "awaitingApply=${field("compositionsAwaitingApply")} invalidCompositions=$invalid/${compositions.size}"
    }
  }.getOrElse { "unreadable: ${it::class.java.simpleName}" }

  /** The current value of `Recomposer.Companion.getRunningRecomposers()`. */
  @Suppress("UNCHECKED_CAST")
  private fun getRunningRecomposerInfos(classLoader: ClassLoader): Set<Any?> {
    val cached = getRunningRecomposersCache ?: resolveGetRunningRecomposers(classLoader).also {
      getRunningRecomposersCache = it
    }
    val stateFlow = cached.method.invoke(cached.receiver) ?: return emptySet()
    val getValue = stateFlowGetValueMethod?.takeIf { it.declaringClass.isInstance(stateFlow) }
      ?: try {
        stateFlow.javaClass.getMethod("getValue").apply { isAccessible = true }
      } catch (e: NoSuchMethodException) {
        // Foundational failures surface as IllegalStateException, per
        // [invalidateAllPreservingState].
        throw IllegalStateException(
          "Compose runtime: StateFlow.getValue not found on ${stateFlow.javaClass.name} (kotlinx-coroutines version mismatch?)",
          e,
        )
      }.also { stateFlowGetValueMethod = it }
    return (getValue.invoke(stateFlow) as? Set<Any?>) ?: emptySet()
  }

  private fun resolveGetRunningRecomposers(classLoader: ClassLoader): CachedCall {
    val recomposer = try {
      Class.forName("androidx.compose.runtime.Recomposer", false, classLoader)
    } catch (e: ClassNotFoundException) {
      throw IllegalStateException("Compose runtime: androidx.compose.runtime.Recomposer not on classpath", e)
    }
    val companionInstance = recomposer.getDeclaredField("Companion")
      .apply { isAccessible = true }
      .get(null)
      ?: throw IllegalStateException("Compose runtime: Recomposer.Companion field returned null")
    val method = try {
      companionInstance.javaClass.getMethod("getRunningRecomposers")
    } catch (e: NoSuchMethodException) {
      // Same as above: a named IllegalStateException, not an opaque NoSuchMethodException.
      throw IllegalStateException(
        "Compose runtime: Recomposer.Companion.getRunningRecomposers not found (Compose Runtime version mismatch?)",
        e,
      )
    }
    method.isAccessible = true
    return CachedCall(method, companionInstance)
  }

  private fun resolveRecomposerInfoOuter(info: Any): Any? {
    val cached = recomposerInfoOuterField?.takeIf { it.declaringClass == info.javaClass }
    val field = cached ?: info.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }.also {
      recomposerInfoOuterField = it
    }
    return field.get(info)
  }

  @Suppress("UNCHECKED_CAST")
  private fun readKnownCompositions(recomposer: Any): List<Any> {
    val cached = knownCompositionsField?.takeIf { it.declaringClass.isInstance(recomposer) }
    val field = cached ?: recomposer.javaClass.getDeclaredField("_knownCompositions")
      .apply { isAccessible = true }
      .also { knownCompositionsField = it }
    return ((field.get(recomposer) as? List<Any>) ?: emptyList()).let { ArrayList(it) }
  }

  /**
   * [collectKnownCompositions], and whether that list is every composition the recomposers hold. False when a
   * recomposer could not be read, or holds compositions parked after a failed recompose: Compose keeps those out of
   * `_knownCompositions` (`Recomposer.failedCompositions`, Compose 1.9 to 1.11) with their old slot tables, so a
   * group can be live there and in no list read here. A field this runtime does not have counts as unknown.
   */
  internal fun collectKnownCompositionsWithCoverage(classLoader: ClassLoader): Pair<List<Any>, Boolean> {
    val infos = getRunningRecomposerInfos(classLoader)
    if (infos.isEmpty()) return emptyList<Any>() to false
    val out = ArrayList<Any>()
    var complete = true
    for (info in infos) {
      val recomposer = info?.let { runCatching { resolveRecomposerInfoOuter(it) }.getOrNull() }
      if (recomposer == null) {
        complete = false
        continue
      }
      val known = runCatching { readKnownCompositions(recomposer) }.getOrNull()
      if (known == null) complete = false else out.addAll(known)
      if (parkedCompositionCount(recomposer) != 0) complete = false
    }
    return out to complete
  }

  @Volatile private var failedCompositionsField: java.lang.reflect.Field? = null

  /** How many compositions [recomposer] parked after a failed recompose, or null when this runtime cannot say. */
  internal fun parkedCompositionCount(recomposer: Any): Int? = runCatching {
    val field = failedCompositionsField?.takeIf { it.declaringClass.isInstance(recomposer) }
      ?: recomposer.javaClass.getDeclaredField("failedCompositions")
        .apply { isAccessible = true }
        .also { failedCompositionsField = it }
    when (val parked = field.get(recomposer)) {
      null -> 0
      is Collection<*> -> parked.size
      else -> null
    }
  }.getOrNull()

  /**
   * Calls `Composer.forceRecomposeScopes()` (bare or `$`-mangled name) on [composition]'s composer.
   *
   * Returns "FIRST" when it armed `forciblyRecompose`; "REARMED" when its one-shot guard was
   * already consumed (it stays set while `forciblyRecompose` resets at `endRoot()`) and the private
   * `forciblyRecompose` field was set directly (stable across Compose 1.9 to 1.12, both slot
   * tables); "FAILED" when that also failed and the pass degrades to plain `invalidateAll`; null
   * when there is no composer.
   */
  private fun forceRecomposeScopes(composition: Any): String? {
    val composer = resolveComposer(composition) ?: return null
    val cached = forceRecomposeScopesMethod?.takeIf { it.declaringClass.isInstance(composer) }
    val method = cached ?: findForceRecomposeScopesInChain(composer.javaClass)
      ?.apply { isAccessible = true }
      ?.also { forceRecomposeScopesMethod = it }
      ?: throw NoSuchMethodException(
        "forceRecomposeScopes not found on ${composer.javaClass.name} or any supertype. " +
          "Compose runtime mismatch?",
      )
    return when (method.invoke(composer) as? Boolean) {
      true -> "FIRST"
      // false: the one-shot guard was consumed; null: an unexpected return type. Re-arm directly.
      else -> if (rearmForciblyRecompose(composer)) "REARMED" else "FAILED"
    }
  }

  /** Cached `Composer.forciblyRecompose` private field (superclass-chain resolved). */
  @Volatile private var forciblyRecomposeField: Field? = null

  /** Sets the composer's private `forciblyRecompose` when the one-shot guard blocks the public path. */
  private fun rearmForciblyRecompose(composer: Any): Boolean = runCatching {
    val field = forciblyRecomposeField?.takeIf { it.declaringClass.isInstance(composer) }
      ?: run {
        var c: Class<*>? = composer.javaClass
        var found: Field? = null
        while (c != null && found == null) {
          found = c.declaredFields.firstOrNull { it.name == "forciblyRecompose" }
          c = c.superclass
        }
        found?.apply { isAccessible = true }?.also { forciblyRecomposeField = it }
      } ?: return@runCatching false
    field.setBoolean(composer, true)
    true
  }.getOrDefault(false)

  /** Finds `forceRecomposeScopes` anywhere in the superclass chain, like [resolveComposer]. */
  private fun findForceRecomposeScopesInChain(start: Class<*>): Method? {
    var c: Class<*>? = start
    while (c != null) {
      c.declaredMethods.firstOrNull { m ->
        (m.name == "forceRecomposeScopes" || m.name.startsWith("forceRecomposeScopes\$")) &&
          m.parameterTypes.isEmpty()
      }?.let { return it }
      c = c.superclass
    }
    return null
  }

  private fun resolveComposer(composition: Any): Any? {
    val cached = compositionComposerField?.takeIf { it.declaringClass.isInstance(composition) }
    if (cached != null) return cached.get(composition)
    var c: Class<*>? = composition.javaClass
    while (c != null) {
      val field = try {
        c.getDeclaredField("composer").apply { isAccessible = true }
      } catch (_: NoSuchFieldException) {
        null
      }
      if (field != null) {
        compositionComposerField = field
        return field.get(composition)
      }
      c = c.superclass
    }
    return null
  }

  private fun invokeInvalidateAll(composition: Any) {
    val cached = compositionInvalidateAllMethod?.takeIf { it.declaringClass.isInstance(composition) }
    val method = cached ?: composition.javaClass.getMethod("invalidateAll")
      .apply { isAccessible = true }
      .also { compositionInvalidateAllMethod = it }
    method.invoke(composition)
  }

  // ────────────────────────────────────────────────────────────────────────
  //  state-preserving re-run of body-changed @Composable scopes
  // ────────────────────────────────────────────────────────────────────────

  /**
   * Re-runs exactly the `@Composable` scopes with the given `@FunctionKeyMeta` keys, keeping every
   * slot. Unlike `invalidateGroupsWithKey`, which rewrites the group key so the group is re-created
   * and its state lost, this invalidates the matched `RecomposeScope`s through a read-only walk
   * ([SlotPreservation.invalidateRestartScopesWithKeys]). Pair with [invalidateAllPreservingState]
   * so the re-run is not skipped. Returns the number of scopes invalidated.
   */
  public fun invalidateScopesWithKey(classLoader: ClassLoader, keys: Collection<Int>): Int =
    SlotPreservation.invalidateRestartScopesWithKeys(classLoader, keys.toHashSet())

  /** [invalidateScopesWithKey] that also reports matched and ignored counts, so the caller can escalate. */
  internal fun invalidateScopesWithKeyStats(classLoader: ClassLoader, keys: Collection<Int>): SlotPreservation.KeyInvalidationStats =
    SlotPreservation.invalidateRestartScopesWithKeysStats(classLoader, keys.toHashSet())

  /**
   * Re-runs every restart scope of every composition, for a literal patch without precise group
   * keys. Safe because a literal patch never changes slot-table shape. Returns the number
   * invalidated.
   */
  public fun invalidateAllRestartScopes(classLoader: ClassLoader): Int =
    SlotPreservation.invalidateAllRestartScopes(classLoader)

  /**
   * Synchronously finishes the measure and layout Compose already scheduled for the reload, before
   * the settle is published, so "settled" means the new layout has been applied.
   *
   * Calls `Owner.measureAndLayout(sendPointerUpdate = false)`, the entry point Compose's own frame
   * uses, once per distinct `Owner`. It forces nothing: it is a no-op when a frame already drained
   * the work. Deliberately not a `forceRemeasure()` walk over every node, which blocks the main
   * thread and misbehaves on the root, never-measured, lookahead and unplaced nodes.
   *
   * Returns the number of Owners drained. Best-effort: failures are logged and skipped.
   */
  public fun drainPendingMeasureAndLayout(classLoader: ClassLoader): Int {
    val compositions = try {
      collectKnownCompositions(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "drainPendingMeasureAndLayout: cannot enumerate compositions: ${e.message}")
      return 0
    }
    if (compositions.isEmpty()) return 0
    val nodes = compositions.map { composition ->
      runCatching { readApplier(composition)?.let { readApplierCurrent(it) } }.getOrNull()
    }
    return drainOwnersOf(nodes)
  }

  /** The Owner half of [drainPendingMeasureAndLayout], split out for `PendingLayoutDrainTest`. */
  private fun drainOwnersOf(nodes: List<Any?>): Int {
    // Every subcomposition of a window shares one Owner and its queue, so dedupe by identity.
    val owners = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    for (node in nodes) {
      if (node == null) continue
      val owner = runCatching { resolveOwner(node) }.getOrNull() ?: continue
      owners.add(owner)
    }
    var drained = 0
    for (owner in owners) {
      val ok = runCatching {
        val (m, takesFlag) = measureAndLayoutOf(owner.javaClass) ?: return@runCatching false
        if (takesFlag) m.invoke(owner, false) else m.invoke(owner)
        true
      }.onFailure {
        HotLog.w(TAG, "drainPendingMeasureAndLayout: ${owner.javaClass.name} failed: ${it.message}")
      }.getOrDefault(false)
      if (ok) drained += 1
    }
    if (drained > 0) {
      HotLog.i(TAG, "drainPendingMeasureAndLayout: drained $drained Owner(s)")
    }
    return drained
  }

  /**
   * The `Owner` of a `LayoutNode` (`getOwner$ui()`), or null for a detached node or a platform
   * without one. The Owner, not the root node, because its pending-layout queue also covers
   * `SubcomposeLayout` content, which the per-composition applier trees do not.
   */
  private fun resolveOwner(node: Any): Any? =
    ownerGetters.getOrPut(node.javaClass) {
      node.javaClass.methods.firstOrNull {
        (it.name == "getOwner\$ui" || it.name == "getOwner") && it.parameterCount == 0
      }?.apply { isAccessible = true } ?: NO_METHOD
    }.takeIf { it !== NO_METHOD }?.invoke(node)

  /**
   * `Owner.measureAndLayout(Boolean)`, or the no-argument form, per Owner class. Cached:
   * `getMethods()` copies every public method, and `AndroidComposeView` inherits all of `View`'s.
   */
  private fun measureAndLayoutOf(ownerClass: Class<*>): Pair<Method, Boolean>? {
    val m = measureAndLayoutMethods.getOrPut(ownerClass) {
      val methods = ownerClass.methods
      (
        methods.firstOrNull {
          it.name == "measureAndLayout" && it.parameterCount == 1 &&
            (it.parameterTypes[0] == java.lang.Boolean.TYPE || it.parameterTypes[0] == java.lang.Boolean::class.java)
        } ?: methods.firstOrNull { it.name == "measureAndLayout" && it.parameterCount == 0 }
        )?.apply { isAccessible = true } ?: NO_METHOD
    }
    return if (m === NO_METHOD) null else m to (m.parameterCount == 1)
  }

  private val ownerGetters = java.util.concurrent.ConcurrentHashMap<Class<*>, Method>()
  private val measureAndLayoutMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, Method>()

  /** The cached answer "this class has no such method" (a `ConcurrentHashMap` holds no nulls). */
  private val NO_METHOD: Method = Any::class.java.getMethod("hashCode")

  /** `CompositionImpl.applier` (an `internal val`; the field name is stable). */
  private fun readApplier(composition: Any): Any? {
    var c: Class<*>? = composition.javaClass
    while (c != null) {
      try {
        return c.getDeclaredField("applier").apply { isAccessible = true }.get(composition)
      } catch (_: NoSuchFieldException) {
      }
      c = c.superclass
    }
    return null
  }

  /** `AbstractApplier.getCurrent()`; for Android UI, the root `LayoutNode`. */
  private fun readApplierCurrent(applier: Any): Any? {
    return runCatching {
      applier.javaClass.getMethod("getCurrent").apply { isAccessible = true }.invoke(applier)
    }.getOrElse {
      // Fallback: `current` field directly
      var c: Class<*>? = applier.javaClass
      while (c != null) {
        try {
          return c.getDeclaredField("current").apply { isAccessible = true }.get(applier)
        } catch (_: NoSuchFieldException) {
        }
        c = c.superclass
      }
      null
    }
  }

  /** Diagnostic only: whether a composition is a root or a subcomposition, and whether it is disposed. */
  private fun describeComposition(composition: Any): String {
    fun readField(name: String): Any? {
      var c: Class<*>? = composition.javaClass
      while (c != null) {
        try {
          return c.getDeclaredField(name).apply { isAccessible = true }.get(composition)
        } catch (_: NoSuchFieldException) {
        }
        c = c.superclass
      }
      return null
    }
    val parent = readField("parent")
    val parentKind = when {
      parent == null -> "parent=?"
      parent.javaClass.simpleName.contains("Recomposer") -> "ROOT"
      else -> "SUB(parent=${parent.javaClass.simpleName})"
    }
    val disposed = readField("disposed")
    return "$parentKind disposed=$disposed"
  }
}
