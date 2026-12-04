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
 * Invalidation seam for class-bytes reloads: the [LiteralInvalidationSignal] idea applied to code.
 *
 * Every interpreted composable method [observe]s a token for itself, so the recompose scope that ran
 * it subscribes. A reload whose only effect is changed composable bodies [bump]s those methods'
 * tokens, and Compose invalidates exactly the scopes that ran the old code instead of HotSwan forcing
 * the whole tree. Nothing is searched for, so no instance can be missed.
 *
 * Only composables are tracked; `HotSwanV2Server` sends any reload that changes, adds or removes a
 * non-composable method through the whole-tree pass. Precision fails there: a composable HotSwan
 * does not interpret (an excluded class, a binary module) calling an interpreted helper never
 * subscribes, and a cache such as `remember(key) { transformation.filter(text) }` would keep its old
 * result. Reading on every interpreted call would also slow every composition noticeably.
 *
 * A restartable composable reads twice. The read at method entry lands in the scope current there
 * (the caller's, or a composable lambda's own, since `ComposableLambdaImpl` opens the group before
 * calling the body). A restartable composable opens its own group in its first statement, so
 * [StackInterpreter] reads again right after `startRestartGroup`; otherwise a bump re-runs only the
 * caller, which passes the same arguments, and the edited composable skips.
 *
 * Nothing is force-recomposed: `forciblyRecompose` re-invokes a composition's whole root content,
 * and a subcomposition's invalidation also schedules its parent, so it would turn every bump back
 * into the whole-tree pass. A changed constant argument below an invalidated scope is passed as
 * Different by [StackInterpreter.composeStaticArgsAreVoid].
 *
 * Same rules as the literal seam:
 *  - A token is created at bump time, never on a read. Until a method is first bumped its executions
 *    read [shared], and its first bump writes [shared] (a coarse pass once per method per process).
 *  - Tokens are created inside a mutable snapshot, which gives them a record every snapshot can read.
 *    Created in the global snapshot, a composition or `snapshotFlow` already running on another thread
 *    would throw reading one.
 *  - Tokens are not written in the call that creates them; the [shared] write plus
 *    `sendApplyNotifications` moves the global snapshot past them, so the next bump notifies.
 *
 * A token is keyed by the declaring class's internal name plus the method's `name` and `desc`, which a
 * reload does not change. Keyed by `MethodNode` identity, a scope that ran a freshly swapped node
 * before the tokens were re-pointed would miss the next precise bump.
 */
internal interface CodeInvalidationSignal {

  /**
   * Called at the entry of every interpreted composable method, on any thread; must not throw.
   * [owner] is the internal name of the class that declares the method, as
   * [StackInterpreter.interpret] receives it.
   */
  fun observe(owner: String, name: String, desc: String)

  /**
   * Invalidates every scope that ran one of [changed]. Compose main thread only, like
   * [LiteralInvalidationSignal.bump].
   */
  fun bump(changed: Collection<CodeKey>): CodeBump
}

/** One method across reloads: its declaring class's internal name, its `name` and its `desc`. */
internal data class CodeKey(val owner: String, val name: String, val desc: String) {
  companion object {
    /**
     * From the class table's `name + desc` method key. The descriptor starts at the last `(`: a JVM
     * method name may contain `(`, while a method descriptor contains exactly one, as its first
     * character.
     */
    fun of(owner: String, nameAndDesc: String): CodeKey {
      val split = nameAndDesc.lastIndexOf('(')
      require(split > 0) { "not a name+desc method key: $nameAndDesc" }
      return CodeKey(owner, nameAndDesc.substring(0, split), nameAndDesc.substring(split))
    }
  }
}

/**
 * What a [CodeInvalidationSignal.bump] did: keys bumped precisely, keys bumped coarsely, and the states
 * it wrote, so the caller can ask which compositions were subscribed to any of them.
 */
internal class CodeBump(val precise: Int, val firstTime: Int, val written: Set<Any>)

/** The one class of this seam that names a Compose type; see [LiteralInvalidationSignal] for why. */
internal class SnapshotCodeInvalidationSignal : CodeInvalidationSignal {

  /** Read by every composable execution that has no token of its own. Its value does not matter. */
  private val shared: MutableState<Int> = mutableStateOf(0)

  private class Token(val desc: String, val state: MutableState<Int>)

  /**
   * Declaring class to method name to the tokens of its bumped overloads. Copy-on-write and written
   * only by [bump] on the main thread, so [observe] reads one volatile reference without locking.
   */
  @Volatile private var byClass: Map<String, Map<String, Array<Token>>> = emptyMap()

  @Volatile private var unreadableLogged = false

  override fun observe(owner: String, name: String, desc: String) {
    val classes = byClass
    // A process that never reloads a composable body skips this lookup for its whole life.
    val token = if (classes.isEmpty()) null else classes[owner]?.get(name)?.firstOrNull { it.desc == desc }
    if (token == null) {
      shared.value
      return
    }
    try {
      token.state.value
    } catch (e: IllegalStateException) {
      // Should be unreachable (tokens are readable from every snapshot). Reading [shared] keeps this
      // scope reachable by the next coarse bump.
      if (!unreadableLogged) {
        unreadableLogged = true
        HotLog.w("HotSwanV2", "code token for $owner.$name$desc unreadable in this snapshot: $e")
      }
      shared.value
    }
  }

  override fun bump(changed: Collection<CodeKey>): CodeBump {
    val before = byClass
    val written = HashSet<Any>()
    val existing = ArrayList<MutableState<Int>>(changed.size)
    val firstTime = LinkedHashSet<CodeKey>()
    for (key in changed.toSet()) {
      val token = before[key.owner]?.get(key.name)?.firstOrNull { it.desc == key.desc }
      if (token != null) existing += token.state else firstTime += key
    }
    if (firstTime.isNotEmpty()) {
      val created = Snapshot.withMutableSnapshot { firstTime.map { it to mutableStateOf(0) } }
      val next = HashMap(before)
      for ((key, state) in created) {
        val names = HashMap(next[key.owner] ?: emptyMap())
        names[key.name] = (names[key.name] ?: emptyArray()) + Token(key.desc, state)
        next[key.owner] = names
      }
      // Published before the writes below, so the recomposition they schedule subscribes the
      // re-executing scopes to the new tokens rather than to [shared].
      byClass = next
      shared.value = shared.value + 1
      written += shared
    }
    for (state in existing) {
      state.value = state.value + 1
      written += state
    }
    // Run the apply observers now; the Recomposer is one, so the scopes are invalid on return.
    Snapshot.sendApplyNotifications()
    return CodeBump(precise = existing.size, firstTime = firstTime.size, written = written)
  }
}
