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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot

/**
 * Invalidation seam for the literal fast path: Compose invalidates the readers instead of HotSwan
 * walking the tree.
 *
 * `Interpreter.literalXxx`/`resourceXxx` call [observe] on every read, and
 * `HotSwanV2Server.handleLiteralPatch` calls [bump] once per patch on the main thread. A state read
 * during composition subscribes the enclosing recompose scope, so a bump invalidates exactly the
 * scope instances that read a changed literal and nothing else. A tree walk (forcing every restart
 * scope) costs seconds on a real screen, and a per-key scope search can match a retained instance
 * while the visible one stays stale; here every reader subscribes itself when it reads.
 *
 * There is one token per key plus a shared token for keys without their own yet, so a patch costs
 * its own readers rather than every literal reader in the app. The key set is never enumerated (the
 * compiler's key manifest stays on the host, and scanning the shipped classes is slow and
 * incomplete): a key gets a token when it is first patched. Readers that subscribed before then are
 * on the shared token, so the patch that creates a token also bumps the shared one. An unknown or
 * never-read key takes the same path.
 *
 * An interface with a separate implementation because this module reaches Compose only by
 * reflection and must load where `androidx.compose.runtime` is absent. `Interpreter` references only
 * this interface; [SnapshotLiteralInvalidationSignal], the one class naming a Compose type, is
 * created inside `runCatching`. Compose is a `compileOnly` dependency, so nothing is added to the
 * published POM.
 *
 * The read is not free on ART (roughly 50 ns outside composition and 135 ns inside, per read), but
 * it stays unconditional: even thousands of reads in a full recomposition cost far less than one
 * forced pass, and reading only after a first patch would leave scopes composed earlier unsubscribed.
 */
internal interface LiteralInvalidationSignal {

  /**
   * Called by every literal and resource wrapper before its map lookup, including on the
   * `?: return default` path: the subscription must not depend on there being a patched value.
   *
   * Outside composition (a wrapper can run on any thread) a snapshot read subscribes nothing,
   * allocates nothing and cannot throw.
   *
   * [key] selects which state is read: the key's own if it has one, the shared one otherwise.
   */
  fun observe(key: String)

  /**
   * Invalidates every scope that [observe]d one of [keys]. Must be called on the Compose main thread
   * (see `Interpreter.bumpLiteralVersion`).
   */
  fun bump(keys: Set<String>)
}

/**
 * The one class in this module that names a Compose type. `Interpreter` instantiates it inside
 * `runCatching`, so without `androidx.compose.runtime` it fails to load and the runtime falls back to
 * the whole-tree pass (`Interpreter.literalSnapshotInvalidationActive`).
 */
internal class SnapshotLiteralInvalidationSignal : LiteralInvalidationSignal {

  /**
   * Fallback token, read by every wrapper whose key has no state of its own. Only the read and the
   * write matter, not the value. `mutableStateOf` rather than `mutableIntStateOf` because the app's
   * Compose version is the one that runs, and `mutableIntStateOf` only exists since 1.6.
   */
  private val shared: MutableState<Int> = mutableStateOf(0)

  /**
   * Key to its own token, created by [bump] on the key's first patch and never removed. Copy-on-write
   * so [observe], which runs under every wrapped literal on arbitrary threads, reads it without a
   * lock. Empty in a process that never receives a literal patch.
   *
   * Not pruned by a class reload: these are subscriptions, not values, and dropping one would only
   * move its readers back onto [shared].
   */
  @Volatile private var perKey: Map<String, MutableState<Int>> = emptyMap()

  override fun observe(key: String) {
    val states = perKey
    // Without any patch this costs one volatile read and an `isEmpty`; afterwards one more
    // `HashMap.get` on the key the wrapper is about to hash anyway.
    if (states.isEmpty()) {
      shared.value
      return
    }
    (states[key] ?: shared).value
  }

  override fun bump(keys: Set<String>) {
    val states = perKey
    val fresh = keys.filterTo(HashSet()) { it !in states }
    if (fresh.isNotEmpty()) {
      // A key's first patch is the coarse one: its readers subscribed to [shared] before its state
      // existed. Publish the states before the bump so the recomposition it triggers re-subscribes
      // those readers to their own token.
      perKey = HashMap(states).apply { fresh.forEach { put(it, mutableStateOf(0)) } }
      shared.value = shared.value + 1
    }
    val now = perKey
    // Tokens created in this call are skipped: nobody has read them yet.
    //
    // The shared bump above is load-bearing beyond the first patch: Compose notifies only for a write
    // that lands in a later global snapshot than the record it overwrites, so a token written in the
    // generation it was created in would reach nobody. The shared bump plus `sendApplyNotifications`
    // advances the global snapshot past the fresh records, so the next patch of the same key notifies
    // (`SnapshotLiteralInvalidationTest` covers this).
    for (key in keys) if (key !in fresh) now[key]?.let { it.value = it.value + 1 }
    // Flush now instead of waiting for the platform's write observer: `sendApplyNotifications` runs
    // the apply observers synchronously, so every subscribed scope is invalidated (and the recomposer
    // busy) by the time this returns, which also keeps the caller's drain poll meaningful.
    Snapshot.sendApplyNotifications()
  }

  /** Test seam: forgets every per-key token, restoring the pre-first-patch state. */
  internal fun forgetKeysForTesting() {
    perKey = emptyMap()
  }
}
