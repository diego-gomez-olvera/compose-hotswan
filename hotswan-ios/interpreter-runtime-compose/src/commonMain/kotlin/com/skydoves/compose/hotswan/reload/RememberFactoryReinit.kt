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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.Volatile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * Re-runs the `remember {}` initialisers a reload actually edited, and only those (the iOS
 * counterpart of Android's changed-cache-ordinal re-init).
 *
 * `remember` keeps its slot forever, which is right for a recomposition but wrong for a reload that
 * edits the factory: the new initialiser arrives and the screen keeps the old value.
 * [OP_REMEMBER_KEYED_VALUE_SLOT] can already re-run a factory; this decides which sites to re-run,
 * on the device at [HotSwanBlocks.install], with no wire or build changes:
 *
 *  - **Stream diff ([armReinit] with a previous stream):** compares the incoming stream with the
 *    one already installed for the key. The first install after launch has no previous stream,
 *    because it replaces compiled code.
 *  - **Declared-constant check ([armChecked]):** a `remember { <literal> }` lowers to
 *    `[OP_LOAD_CONST k, OP_RETURN_VALUE]`, so the stream itself states what the slot must hold. The
 *    interpreter compares the live slot with that literal and re-runs the factory only on a
 *    mismatch ([ReinitCtx.slotIsStale]). This needs no predecessor and writes exactly what a fresh
 *    boot would, so it is armed on every install.
 *
 * A first install whose factory is not a single constant (`remember { compute() }`) is still stale
 * until the second push. `remember { mutableStateOf(<const>) }` is excluded on purpose, because the
 * user mutates that state and a mismatch with the seed is normal. Refusing such installs instead
 * would turn every later push into a full reload, since a refusal never gains a predecessor.
 *
 * Re-initialising a factory that did not change discards user state, so every judgement leans
 * toward not arming: the diff compares sites only when both streams' `ops` are identical (so site k
 * is the same site), and const types without value equality count as unchanged.
 *
 * An arm lasts one composition pass: it is dropped in a
 * [androidx.compose.runtime.Composer.recordSideEffect] scheduled by the first run. A surviving arm
 * would re-run the initialiser on every recomposition and freeze the remembered state.
 */
object RememberFactoryReinit {

  /**
   * Kill switch for the declared-constant slot check ([armChecked]); on by default.
   *
   * `HOTSWAN_REMEMBER_SLOT_CHECK=0` (or `false`/`no`/`off`) in the app's environment disables it,
   * so a first install arms nothing. Read once from the process-wide C environment, like
   * `HOTSWAN_DIAG`, so a reload image sees the same setting. Writable for tests.
   */
  @Volatile
  var slotCheckEnabled: Boolean = slotCheckDefault()

  /**
   * Arms [next] (and its nested sub-streams) against [previous], returning true if anything was
   * armed. [arm] (the stream diff) needs [previous]; [armChecked] (the declared-constant check)
   * needs only [next]. They write different fields, so their order does not matter. A null
   * [previous] means the compiled baseline is being replaced and only the checked arm applies.
   */
  fun armReinit(previous: OpStream?, next: OpStream): Boolean {
    val checked = if (slotCheckEnabled) armChecked(next) else false
    val diffed = if (previous == null) false else arm(previous, next)
    return checked || diffed
  }

  /** Drops every arm in the tree. Idempotent. */
  fun disarmReinit(stream: OpStream) {
    if (stream.reinitConsts != null) stream.reinitConsts = null
    if (stream.reinitCheckedConsts != null) stream.reinitCheckedConsts = null
    for (k in stream.consts) if (k is OpStream) disarmReinit(k)
  }

  /**
   * Marks every const in [stream] (and nested sub-streams) holding a declared-constant factory, to
   * be verified against the live slot at render time, where the slot value exists. Returns true if
   * anything was marked.
   */
  private fun armChecked(stream: OpStream): Boolean {
    var marked: MutableList<Int>? = null
    var armedAnywhere = false
    for (j in stream.consts.indices) {
      val k = stream.consts[j]
      if (k !is OpStream) continue
      if (declaredConstOf(k) !== NOT_DECLARED) {
        (marked ?: ArrayList<Int>().also { marked = it }).add(j)
      }
      // Recurse regardless: nested content streams, loop bodies and branches hold their own sites,
      // indexed into their own const pools.
      if (armChecked(k)) armedAnywhere = true
    }
    val list = marked
    if (list != null) {
      stream.reinitCheckedConsts = list.toIntArray()
      armedAnywhere = true
    }
    return armedAnywhere
  }

  /**
   * The literal a declared-constant factory returns, or [NOT_DECLARED] when [sub] is not one.
   *
   * Only `[OP_LOAD_CONST k, OP_RETURN_VALUE]` (the lowering of `remember { <literal> }`) qualifies,
   * and the literal must pass [isValueComparable]. [NOT_DECLARED] is a sentinel rather than `null`
   * because `remember { null }` is a valid declared constant.
   */
  fun declaredConstOf(sub: OpStream): Any? {
    val ops = sub.ops
    if (ops.size != 3) return NOT_DECLARED
    if (ops[0] != OP_LOAD_CONST || ops[2] != OP_RETURN_VALUE) return NOT_DECLARED
    val k = ops[1]
    if (k < 0 || k >= sub.consts.size) return NOT_DECLARED
    val v = sub.consts[k]
    return if (isValueComparable(v)) v else NOT_DECLARED
  }

  /** Sentinel meaning [declaredConstOf] found no declared constant. */
  val NOT_DECLARED: Any = Any()

  /**
   * `HOTSWAN_REMEMBER_SLOT_CHECK`: unset or empty means on; an off word means off. The opposite
   * default to [hotSwanDiagFlagEnabled], because this is shipped behaviour with an escape hatch.
   */
  private fun slotCheckDefault(): Boolean {
    val raw = getenv(HOTSWAN_REMEMBER_SLOT_CHECK_ENV)?.toKString()?.trim() ?: return true
    if (raw.isEmpty()) return true
    return hotSwanDiagFlagEnabled(raw)
  }


  private fun arm(previous: OpStream, next: OpStream): Boolean {
    // Sites correspond only when the ops are identical.
    if (!previous.ops.contentEquals(next.ops)) return false
    if (previous.consts.size != next.consts.size) return false

    var changed: MutableList<Int>? = null
    var armedAnywhere = false
    for (j in next.consts.indices) {
      val before = previous.consts[j]
      val after = next.consts[j]
      if (constMoved(before, after)) {
        (changed ?: ArrayList<Int>().also { changed = it }).add(j)
      }
      // Recurse regardless of the verdict: nested content streams need their own arms.
      if (before is OpStream && after is OpStream && arm(before, after)) armedAnywhere = true
    }
    val list = changed
    if (list != null) {
      next.reinitConsts = list.toIntArray()
      armedAnywhere = true
    }
    return armedAnywhere
  }

  /**
   * Whether this const provably moved: structural comparison for a nested stream, value equality
   * for literals, and false for anything else.
   */
  private fun constMoved(before: Any?, after: Any?): Boolean = when {
    before is OpStream && after is OpStream -> streamMoved(before, after)
    // A stream on only one side is a shape change; treat it as unknown rather than as a move.
    before is OpStream || after is OpStream -> false
    isValueComparable(before) && isValueComparable(after) -> before != after
    else -> false
  }

  /** Whole-stream structural inequality: whether this is a different factory. */
  private fun streamMoved(a: OpStream, b: OpStream): Boolean {
    if (!a.ops.contentEquals(b.ops)) return true
    if (a.consts.size != b.consts.size) return true
    for (j in a.consts.indices) if (constMoved(a.consts[j], b.consts[j])) return true
    return false
  }

}

/**
 * Whether this value has value equality. Shared by the stream diff and [ReinitCtx.slotIsStale]: a
 * type whose `==` is identity would look changed on every push.
 */
private fun isValueComparable(v: Any?): Boolean =
  v == null || v is String || v is Int || v is Long || v is Float || v is Double ||
    v is Boolean || v is Char || v is Short || v is Byte

/**
 * Environment variable that disables [RememberFactoryReinit.slotCheckEnabled]. Unset means on; `0`,
 * `false`, `no` and `off` mean off.
 */
const val HOTSWAN_REMEMBER_SLOT_CHECK_ENV: String = "HOTSWAN_REMEMBER_SLOT_CHECK"

/**
 * Per-run re-init context: the const indices [RememberFactoryReinit] armed for the stream being
 * executed, and the factory lambdas built from them during this run.
 *
 * The slot-binding opcodes ([OP_REMEMBER_VALUE_SLOT], [OP_REMEMBER_KEYED_VALUE_SLOT]) receive their
 * factory on the value stack, so whether it is an edited factory cannot be read off the
 * instruction. [OP_PUSH_PLAIN_LAMBDA0] records the lambda it built from an armed const, and the
 * remember op looks it up by reference. The lists hold a handful of entries at most.
 */
internal class ReinitCtx(
  val consts: IntArray,
  val checkedConsts: IntArray,
  val freshFactories: ArrayList<Any?>,
  /**
   * Declared-constant factories built during this run and, index-parallel, the literal each
   * declares.
   */
  val checkedFactories: ArrayList<Any?>,
  val checkedValues: ArrayList<Any?>,
) {

  fun isArmed(constIndex: Int): Boolean {
    for (v in consts) if (v == constIndex) return true
    return false
  }

  /** Whether this const is a declared-constant factory to verify against its slot. */
  fun isChecked(constIndex: Int): Boolean {
    for (v in checkedConsts) if (v == constIndex) return true
    return false
  }

  fun markFresh(factory: Any?) {
    freshFactories.add(factory)
  }

  /** Records a declared-constant factory with the literal its stream says the slot must hold. */
  fun markChecked(factory: Any?, declared: Any?) {
    checkedFactories.add(factory)
    checkedValues.add(declared)
  }

  /** Reference equality on purpose: equal lambdas from different sites are different sites. */
  fun isFresh(factory: Any?): Boolean {
    for (v in freshFactories) if (v === factory) return true
    return false
  }

  /**
   * Whether the live slot holds something other than what this stream declares for it. False when
   * undecidable: [factory] was not marked, or [slotValue] is `Composer.Empty` or a type without
   * value equality (a `MutableState`, a controller, a lambda). When true, the caller writes the
   * declared literal, exactly what a fresh boot of the pushed source would.
   */
  fun slotIsStale(factory: Any?, slotValue: Any?): Boolean {
    if (!isValueComparable(slotValue)) return false
    for (n in checkedFactories.indices) {
      if (checkedFactories[n] === factory) return checkedValues[n] != slotValue
    }
    return false
  }
}
