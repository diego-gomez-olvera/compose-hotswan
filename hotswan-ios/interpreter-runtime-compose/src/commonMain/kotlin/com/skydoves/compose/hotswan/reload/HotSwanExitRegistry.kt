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
@file:OptIn(ExperimentalAtomicApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Invoker for a leaf `@Composable` exit: unpacks the interpreter's [args] and invokes one compiled
 * `@Composable` with the live [composer] and `$changed`. The body is the lowered, composer-explicit
 * call, which only a compiler-generated registrar can write.
 */
typealias HotSwanExitInvoker = (args: Array<Any?>, composer: Composer, changed: Int) -> Unit

/**
 * Invoker for a content-taking `@Composable` exit: also forwards the interpreter-built [content]
 * lambda, already in the lowered `(Composer, Int) -> Unit` shape, so interpreted children run
 * inside the target's group.
 */
typealias HotSwanExitContentInvoker =
  (args: Array<Any?>, content: (Composer, Int) -> Unit, composer: Composer, changed: Int) -> Unit

/**
 * Invoker for an exit whose content parameter is receiver-scoped or takes one value
 * (`@Composable BoxScope.() -> Unit`, `@Composable (T) -> Unit`), lowered to
 * `Function3<ScopeT, Composer, Int, Unit>`. The interpreter builds [content] as
 * `(Any?, Composer, Int) -> Unit`, a subtype of every such `Function3`, and the callee passes the
 * scope, which the nested sub-stream receives as `params[0]` (see
 * `OP_INVOKE_COMPOSABLE_CONTENT_SCOPED`).
 */
typealias HotSwanExitScopedContentInvoker =
  (args: Array<Any?>, content: (Any?, Composer, Int) -> Unit, composer: Composer, changed: Int) -> Unit

/**
 * Invoker for an exit whose content is receiver-scoped with one value parameter
 * (`@Composable AnimatedContentScope.(S) -> Unit`, lowered to a `Function4`). The nested sub-stream
 * receives the scope and the value as `params[0]` and `params[1]`.
 */
typealias HotSwanExitScoped2ContentInvoker =
  (args: Array<Any?>, content: (Any?, Any?, Composer, Int) -> Unit, composer: Composer, changed: Int) -> Unit

/**
 * Invoker for an exit with two or more `@Composable () -> Unit` content parameters. [contents]
 * holds, in declared order, either the interpreter-built lowered lambda or [HotSwanDefaultOmitted]
 * for an omitted defaulted parameter, which the generated invoker masks through the callee's
 * `$default` word; hence `Array<Any?>`.
 */
typealias HotSwanExitMultiContentInvoker =
  (args: Array<Any?>, contents: Array<Any?>, composer: Composer, changed: Int) -> Unit

/**
 * Single-module exit bridge fallback, injected through [installBridgeFallback] by fixtures whose
 * compiler-filled `HotSwanComposableThunks` bridge the runtime cannot reference. Real apps use
 * per-module registrars. With none installed, an unregistered id is a no-op.
 */
typealias HotSwanBridgeFallback = (id: Int, args: Array<Any?>, composer: Composer, changed: Int) -> Unit

/** Content-taking counterpart of [HotSwanBridgeFallback]. */
typealias HotSwanContentBridgeFallback =
  (id: Int, args: Array<Any?>, content: (Composer, Int) -> Unit, composer: Composer, changed: Int) -> Unit

/**
 * Registry of compiled `@Composable` exits the interpreter calls into ([OP_INVOKE_COMPOSABLE] and
 * friends). The targets live in other modules, whose bodies a compiler pass cannot rewrite, so each
 * module's compiler-generated registrar fills this id-to-invoker map at startup (by id, since
 * Kotlin/Native has no reflection).
 *
 * Copy-on-write maps behind [AtomicReference], because registrars may run off the composition
 * thread. An unknown id renders nothing. Registration must complete before any op-stream references
 * an id.
 */
object HotSwanExitRegistry {

  private val invokers = AtomicReference<Map<Int, HotSwanExitInvoker>>(emptyMap())
  private val contentInvokers = AtomicReference<Map<Int, HotSwanExitContentInvoker>>(emptyMap())
  private val multiContentInvokers = AtomicReference<Map<Int, HotSwanExitMultiContentInvoker>>(emptyMap())
  private val scoped2ContentInvokers = AtomicReference<Map<Int, HotSwanExitScoped2ContentInvoker>>(emptyMap())
  private val scopedContentInvokers = AtomicReference<Map<Int, HotSwanExitScopedContentInvoker>>(emptyMap())

  // Injected single-module bridge fallback (see [HotSwanBridgeFallback]). Not a registration, so
  // [lookup] and [isRegistered] ignore it and [clear] leaves it wired.
  private val bridgeFallback = AtomicReference<HotSwanBridgeFallback?>(null)
  private val contentBridgeFallback = AtomicReference<HotSwanContentBridgeFallback?>(null)

  /** Registers or replaces the leaf invoker for composable [id]. Idempotent and thread-safe. */
  fun register(id: Int, invoker: HotSwanExitInvoker) {
    while (true) {
      val cur = invokers.load()
      if (cur[id] === invoker) return
      if (invokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** Registers the content-taking invoker for composable [id]. Idempotent and thread-safe. */
  fun registerContent(id: Int, invoker: HotSwanExitContentInvoker) {
    while (true) {
      val cur = contentInvokers.load()
      if (cur[id] === invoker) return
      if (contentInvokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** Registers the arity-2 scoped-content invoker for composable [id]. */
  fun registerScoped2Content(id: Int, invoker: HotSwanExitScoped2ContentInvoker) {
    while (true) {
      val cur = scoped2ContentInvokers.load()
      if (cur[id] === invoker) return
      if (scoped2ContentInvokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** Registers the multi-content invoker for composable [id]. Idempotent and thread-safe. */
  fun registerMultiContent(id: Int, invoker: HotSwanExitMultiContentInvoker) {
    while (true) {
      val cur = multiContentInvokers.load()
      if (cur[id] === invoker) return
      if (multiContentInvokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** Registers the scoped-content invoker for composable [id]. Idempotent and thread-safe. */
  fun registerScopedContent(id: Int, invoker: HotSwanExitScopedContentInvoker) {
    while (true) {
      val cur = scopedContentInvokers.load()
      if (cur[id] === invoker) return
      if (scopedContentInvokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** The registered leaf invoker for [id], or null (the interpreter then renders nothing). */
  fun lookup(id: Int): HotSwanExitInvoker? = invokers.load()[id]

  /** The registered content-taking invoker for [id], or null. */
  fun lookupContent(id: Int): HotSwanExitContentInvoker? = contentInvokers.load()[id]

  /** The registered scoped-content invoker for [id], or null. */
  fun lookupScopedContent(id: Int): HotSwanExitScopedContentInvoker? = scopedContentInvokers.load()[id]

  /** The registered multi-content invoker for [id], or null (install rejects the id). */
  fun lookupMultiContent(id: Int): HotSwanExitMultiContentInvoker? = multiContentInvokers.load()[id]

  /** The registered arity-2 scoped-content invoker for [id], or null. */
  fun lookupScoped2Content(id: Int): HotSwanExitScoped2ContentInvoker? = scoped2ContentInvokers.load()[id]

  /** True if any map holds [id]. */
  fun isRegistered(id: Int): Boolean =
    invokers.load().containsKey(id) ||
      contentInvokers.load().containsKey(id) ||
      scopedContentInvokers.load().containsKey(id) ||
      multiContentInvokers.load().containsKey(id) ||
      scoped2ContentInvokers.load().containsKey(id)

  /**
   * Injects the single-module bridge as the interpreter's fallback for unregistered ids (see
   * [HotSwanBridgeFallback]). For fixtures only; real apps use per-module registrars.
   */
  fun installBridgeFallback(leaf: HotSwanBridgeFallback, content: HotSwanContentBridgeFallback) {
    bridgeFallback.store(leaf)
    contentBridgeFallback.store(content)
  }

  /** Fallback for an unregistered leaf exit [id]; a no-op when no bridge was injected. */
  fun invokeBridgeFallback(id: Int, args: Array<Any?>, composer: Composer, changed: Int) {
    bridgeFallback.load()?.invoke(id, args, composer, changed)
  }

  /** Fallback for an unregistered content-taking exit [id]; a no-op when no bridge was injected. */
  fun invokeContentBridgeFallback(
    id: Int,
    args: Array<Any?>,
    content: (Composer, Int) -> Unit,
    composer: Composer,
    changed: Int,
  ) {
    contentBridgeFallback.load()?.invoke(id, args, content, composer, changed)
  }

  // Startup exit aggregator. `hotswan-ios` cannot call a consumer module's registrars directly (a
  // reverse dependency), so the Gradle-generated `hotSwanRegisterAllExits()` is installed here and
  // [runStartupAggregator] runs it before the reload socket accepts any op-stream. Re-running it
  // after a warm restart is harmless because registration is idempotent.
  private val startupAggregator = AtomicReference<(() -> Unit)?>(null)

    /**
     * Set once startup exit registration has happened; from then on install validation rejects
     * streams referencing unregistered exit ids (before, fixtures using the bridge fallback have
     * none). Reset by [clear].
     */
  private val aggregatorRan = AtomicReference(false)

  /**
   * True once startup exit registration has happened (see [aggregatorRan]); install validation then
   * rejects unregistered exit ids.
   */
  val aggregatorHasRun: Boolean get() = aggregatorRan.load()

  /**
   * Installs the startup exit aggregator (the Gradle-generated `hotSwanRegisterAllExits()`, which
   * calls every module's `@HotSwanExitRegistrarFn` registrar), before the composition, so
   * [runStartupAggregator] can run it before the first op-stream. Last install wins. Not a
   * registration.
   */
  fun installStartupAggregator(aggregator: () -> Unit) {
    startupAggregator.store(aggregator)
  }

  /**
   * Test hook: drops the installed startup aggregator so a test can exercise the aggregator-less
   * startup shape. Registrations and the [aggregatorRan] latch are untouched.
   */
  fun clearStartupAggregator() {
    startupAggregator.store(null)
  }

    /**
     * Runs the installed startup aggregator, if any, before the reload socket starts; safe to
     * repeat. Real apps usually install none, since `ComposeEntryRootWrapper` injects direct
     * registrar calls at entry creation, so the latch is armed when an aggregator ran or the
     * registry is already populated. A fixture using only the bridge fallback registers nothing and
     * keeps the latch off.
     */
  fun runStartupAggregator() {
    val aggregator = startupAggregator.load()
    aggregator?.invoke()
    if (aggregator != null ||
      invokers.load().isNotEmpty() ||
      contentInvokers.load().isNotEmpty() ||
      scopedContentInvokers.load().isNotEmpty()
    ) {
      aggregatorRan.store(true) // the registry is now the source of truth
    }
  }

  /**
   * Test hook: drops every registration and resets the [aggregatorRan] latch. The injected
   * [bridgeFallback] is wiring, not a registration, so it stays (like [HotSwanBlocks.clear] keeping
   * subscriptions).
   */
  fun clear() {
    invokers.store(emptyMap())
    contentInvokers.store(emptyMap())
    scopedContentInvokers.store(emptyMap())
    multiContentInvokers.store(emptyMap())
    scoped2ContentInvokers.store(emptyMap())
    aggregatorRan.store(false)
  }
}
