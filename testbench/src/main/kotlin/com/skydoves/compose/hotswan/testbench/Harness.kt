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
@file:OptIn(InternalComposeApi::class, ExperimentalComposeRuntimeApi::class)

package com.skydoves.compose.hotswan.testbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.ControlledComposition
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A genuine headless Compose composition: no window, device or Skia.
 *
 * ```
 * start()    -> Composition(TreeApplier(), Recomposer(EmptyCoroutineContext)), observers, setContent, snapshot()
 * pump()     -> one hand-driven recomposition step, logged to [pumpLog]
 * settle()   -> pump until quiescence is observed, or fail
 * snapshot() -> record [groupDump], [trees] and [rendered]
 * mark()/workSince() -> the tree, state and work oracles across a window
 * ```
 *
 * Fixtures compiled at test time by `:interpreter-compiler`'s `RealComposeK2Compiler` reach this class as a classpath
 * (`-Dhotswan.test.testbenchClasspath`, read by `RealComposeK2Compiler.testbenchJars()`), passed to both the compile and
 * the class loader; `:testbench` stays off that module's Compose-free `testImplementation`.
 *
 * [pump] runs `recompose()` inside a read-observing snapshot, as `Recomposer.performRecompose` does; otherwise the
 * scope's subscription is dropped after its first cycle. `recomposed=` in [pumpLog] reports applier changes, not body
 * runs; [Work.happened], [bodyRuns] and [TreeApplier.opCount] are the oracle.
 *
 * [groupDump] always includes the restart group of [content], whose key depends on this file's source offsets, so assert
 * by key or by [GroupBalance] delta, never by whole-dump equality or raw counts.
 *
 * @param render the settled output sampled into [rendered]; required so assertions cannot pass on blanks.
 * @param applier the node tree the content emits into.
 * @param content the composition root.
 */
public class Harness(
  private val render: () -> String,
  public val applier: TreeApplier = TreeApplier(),
  private val content: @Composable () -> Unit,
) {

  /** The live [CompositionData], captured inside the composition as `HotSwanBlocks.recordComposition` does on device. */
  public var data: CompositionData? = null
    private set

  /** One `"<groupKey>|<ownSlotType>,<ownSlotType>..."` line per group, in composition order. */
  public val groupDump: MutableList<String> = ArrayList()

  /** [render]'s value after each settled pass: the rendered result of the composition. */
  public val rendered: MutableList<String> = ArrayList()

  /** [TreeApplier.dump] after each settled pass: what is on screen. */
  public val trees: MutableList<String> = ArrayList()

  /** One line per recomposition pump, so a pass that silently did nothing cannot look like a pass. */
  public val pumpLog: MutableList<String> = ArrayList()

  /** Recompose-scope bodies entered since [start], counted by a `CompositionObserver`: did a body run? */
  public var bodyRuns: Int = 0
    private set

  /** Recompose scopes invalidated since [start]; a reload that invalidates nothing can never reflect. */
  public var scopeInvalidations: Int = 0
    private set

  /** Recompose scopes disposed since [start]: a group leaving the composition. */
  public var scopesDisposed: Int = 0
    private set

  /** Composition passes (initial + recompositions) begun since [start]. */
  public var compositions: Int = 0
    private set

  /** [pump] calls since [start]. */
  public var pumps: Int = 0
    private set

  private var composition: ControlledComposition? = null
  private var handle: ObserverHandle? = null
  private var observerHandle: CompositionObserverHandle? = null
  private val pending = LinkedHashSet<Any>()

  private val observer = object : CompositionObserver {
    override fun onBeginComposition(composition: ObservableComposition) {
      compositions++
    }

    override fun onScopeEnter(scope: RecomposeScope) {
      bodyRuns++
    }

    override fun onReadInScope(scope: RecomposeScope, value: Any) = Unit

    override fun onScopeExit(scope: RecomposeScope) = Unit

    override fun onEndComposition(composition: ObservableComposition) = Unit

    override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) {
      scopeInvalidations++
    }

    override fun onScopeDisposed(scope: RecomposeScope) {
      scopesDisposed++
    }
  }

  /** Compose [content] for the first time, then [snapshot] the settled result. */
  public fun start() {
    applier.reset()
    bodyRuns = 0
    scopeInvalidations = 0
    scopesDisposed = 0
    compositions = 0
    pumps = 0
    val c = Composition(applier, Recomposer(EmptyCoroutineContext)) as ControlledComposition
    composition = c
    // Before `setContent`, so initial body runs count; a null handle would silently zero `bodyRuns`, so fail instead.
    observerHandle = requireNotNull((c as Composition).setObserver(observer)) {
      "this composition cannot be observed, so `bodyRuns` would silently read 0 — refusing to run with a " +
        "dead oracle (androidx.compose.runtime.tooling.CompositionObserver)"
    }
    handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
    c.setContent {
      data = currentComposer.compositionData
      content()
    }
    snapshot()
  }

  /** One recomposition step: drain pending modifications, recompose inside a read-observing snapshot, apply, log. */
  public fun pump() {
    Snapshot.sendApplyNotifications()
    val c = composition ?: return
    val had = pending.size
    val runsBefore = bodyRuns
    val opsBefore = applier.opCount
    if (pending.isNotEmpty()) {
      val changed = LinkedHashSet<Any>(pending)
      pending.clear()
      c.recordModificationsOf(changed)
    }
    var did = false
    val snapshot = Snapshot.takeMutableSnapshot({ c.recordReadOf(it) }, { c.recordWriteOf(it) })
    try {
      snapshot.enter { did = c.recompose() }
      snapshot.apply().check()
    } finally {
      snapshot.dispose()
    }
    // A false `recompose()` already drained the changes; `applyChanges` then would be a concurrent-use error.
    if (did) c.applyChanges()
    pumps++
    pumpLog.add(
      "pending=" + had + " recomposed=" + did +
        " bodyRuns=+" + (bodyRuns - runsBefore) +
        " treeOps=+" + (applier.opCount - opsBefore),
    )
  }

  /**
   * Pumps until a pump does no work (no body run, no applier operation) with nothing pending, and throws if that never
   * happens. `hasPendingChanges` is not used: it reports unapplied applier changes, not invalidated scopes.
   *
   * @return the pumps spent, including the final workless one.
   */
  public fun settle(maxPumps: Int = DEFAULT_MAX_PUMPS): Int {
    var used = 0
    while (used < maxPumps) {
      val runsBefore = bodyRuns
      val opsBefore = applier.opCount
      pump()
      used++
      Snapshot.sendApplyNotifications()
      val worked = bodyRuns != runsBefore || applier.opCount != opsBefore
      if (!worked && pending.isEmpty()) return used
    }
    throw IllegalStateException(
      "the composition did not settle within $maxPumps pumps — it is recomposing forever, which is a " +
        "finding, not a timeout to raise. pumpLog=${pumpLog.takeLast(maxPumps)}",
    )
  }

  /** Re-reads [groupDump] and records the tree and [render]. */
  public fun snapshot() {
    groupDump.clear()
    collect(requireNotNull(data) { "no CompositionData captured" }.compositionGroups, groupDump)
    trees.add(applier.dump())
    rendered.add(render())
  }

  /** The current node tree, live rather than historical. */
  public fun treeDump(): String = applier.dump()

  /** The current slot-identity fingerprint. */
  public fun fingerprint(): StateFingerprint =
    StateFingerprint.of(requireNotNull(data) { "no CompositionData captured" })

  /** Freezes every oracle's "before" reading, taken fresh so a forgotten [snapshot] cannot fake a no-op. */
  public fun mark(): Mark = Mark(
    bodyRuns = bodyRuns,
    treeOps = applier.opCount,
    pumps = pumps,
    tree = applier.dump(),
    groupDump = groups(),
    state = fingerprint(),
    rendered = render(),
  )

  /** The tree, state and work oracles across the window since [mark]. */
  public fun workSince(mark: Mark): Work = Work(
    bodyRuns = bodyRuns - mark.bodyRuns,
    treeOps = applier.opCount - mark.treeOps,
    pumps = pumps - mark.pumps,
    tree = TreeDiff.of(mark.tree, applier.dump()),
    groups = GroupBalance(mark.groupDump, groups()),
    state = mark.state.diff(fingerprint()),
    renderedBefore = mark.rendered,
    renderedAfter = render(),
  )

  /** The live slot table as `groupDump` lines, without disturbing [groupDump] itself. */
  private fun groups(): List<String> = ArrayList<String>().also { out ->
    collect(requireNotNull(data) { "no CompositionData captured" }.compositionGroups, out)
  }

  private fun collect(groups: Iterable<CompositionGroup>, into: MutableList<String>) {
    for (g in groups) {
      val slots = g.data.toList().joinToString(",") { it?.javaClass?.simpleName ?: "null" }
      into.add(g.key.toString() + "|" + slots)
      collect(g.compositionGroups, into)
    }
  }

  /**
   * The product's forced recomposition, applied to this composition: a reloaded body's static arguments are never
   * compared, so `skipToGroupEnd()` would keep old props. Mirrors the per-composition part of
   * `RecomposerInvalidator.invalidateAllPreservingState`: force first (`forceRecomposeScopes$runtime()`, or re-arming the
   * private `forciblyRecompose` field once the one-shot guard is consumed), then `invalidateAll()`. The product's
   * discovery of running compositions is not exercised.
   *
   * @return `"FIRST"`, `"REARMED"`, `"FAILED"` (plain `invalidateAll` only) or `"NO-COMPOSER"`.
   */
  public fun forceRecompose(): String {
    val c = composition ?: return "NO-COMPOSER"
    val composer = resolveComposer(c)
    val verdict = if (composer == null) {
      "NO-COMPOSER"
    } else {
      when (invokeForceRecomposeScopes(composer)) {
        true -> "FIRST"
        else -> if (rearmForciblyRecompose(composer)) "REARMED" else "FAILED"
      }
    }
    // Unconditionally, as `RecomposerInvalidator` does.
    c.invalidateAll()
    return verdict
  }

  private fun resolveComposer(composition: Any): Any? {
    var k: Class<*>? = composition.javaClass
    while (k != null) {
      // Only `NoSuchFieldException`: a broader catch would silently disable the forced pass.
      val field = try {
        k.getDeclaredField("composer").apply { isAccessible = true }
      } catch (_: NoSuchFieldException) {
        null
      }
      if (field != null) return field.get(composition)
      k = k.superclass
    }
    return null
  }

  /** `forceRecomposeScopes$runtime()`, matched by name prefix because `internal` names are JVM-mangled. */
  private fun invokeForceRecomposeScopes(composer: Any): Boolean? {
    var k: Class<*>? = composer.javaClass
    while (k != null) {
      val m = k.declaredMethods.firstOrNull {
        (it.name == "forceRecomposeScopes" || it.name.startsWith("forceRecomposeScopes$")) &&
          it.parameterTypes.isEmpty()
      }
      if (m != null) return m.apply { isAccessible = true }.invoke(composer) as? Boolean
      k = k.superclass
    }
    throw NoSuchMethodException(
      "forceRecomposeScopes not found on ${composer.javaClass.name} or any supertype — the oracle " +
        "would silently degrade to a plain invalidateAll, so this fails loudly instead.",
    )
  }

  private fun rearmForciblyRecompose(composer: Any): Boolean = runCatching {
    var k: Class<*>? = composer.javaClass
    while (k != null) {
      val f = k.declaredFields.firstOrNull { it.name == "forciblyRecompose" }
      if (f != null) {
        f.isAccessible = true
        f.setBoolean(composer, true)
        return@runCatching true
      }
      k = k.superclass
    }
    false
  }.getOrDefault(false)

  /** Drop the observers and the composition. [start] may be called again afterwards. */
  public fun dispose() {
    observerHandle?.dispose()
    observerHandle = null
    handle?.dispose()
    handle = null
    composition?.dispose()
    composition = null
  }

  private companion object {
    /** Far above any legitimate settle, low enough that a runaway composition fails fast. */
    const val DEFAULT_MAX_PUMPS = 64
  }
}
