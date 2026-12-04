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
 * Sentinel for [Frame.cacheInstanceKey]: not yet resolved from the live composer. Compose builds a
 * composite key hash from small group keys, so it never reaches `Long.MIN_VALUE`, and the `0L`
 * fallback for an unresolvable getter is distinct from it too.
 */
internal const val UNRESOLVED_CACHE_INSTANCE_KEY: Long = Long.MIN_VALUE

/**
 * One JVM stack frame (JVMS 2.6), stored as split arrays:
 *   primSlots: long[]   for primitive locals and operand-stack slots
 *   refSlots:  Object[] for reference locals and operand-stack slots
 *   sp:        Int      operand-stack pointer shared by both arrays
 *
 * Locals occupy `[0, maxLocals)` and the operand stack `[maxLocals, maxLocals + maxStack)`, so the
 * absolute index of a stack slot is `maxLocals + sp`. A `long` or `double` takes two consecutive
 * slots (JVMS 2.6.1/2.6.2): the value lives in the first and the second is unused.
 *
 * Tagged objects would box every primitive operation, and a single `Object[]` with a bitset would
 * hide references from the GC; split arrays keep references scannable and primitives unboxed.
 */
internal class Frame(
  val maxLocals: Int,
  val maxStack: Int,
) {
  private val primSlots = LongArray(maxLocals + maxStack)
  private val refSlots = arrayOfNulls<Any>(maxLocals + maxStack)
  private var sp = 0

  /**
   * Reload only: set by [StackInterpreter.interpretInner] when this frame runs a `@Composable` whose
   * `@FunctionKeyMeta` key is in the active reload's
   * [ClassTable.ComposableKeyDelta.changedCacheOrdinals]. Holds the 0-based ordinals (the i-th
   * `Composer.rememberedValue()` call site in instruction order) of the `remember {}` slots whose
   * initializer changed. For those calls [StackInterpreter] returns `Composer.Empty`, so the inline
   * `cache` expansion re-runs the factory and stores the new value. `null` in the common case, and
   * cleared after the reload's recompose drains.
   */
  @JvmField var cacheReinitOrdinals: IntArray? = null

  /**
   * Reload only: old `remember {}` slot values to restore while this body's group is re-created
   * (`Composer.inserting == true`), indexed by `rememberedValue()` call-site ordinal. A
   * `Composer.Empty`, `null` or missing entry leaves the slot fresh, and ordinals in
   * [cacheReinitOrdinals] are never restored. [StackInterpreter] substitutes these for the value
   * passed to `Composer.updateRememberedValue(...)`. `null` outside a re-create restore.
   */
  @JvmField var cacheRestoreValues: Array<Any?>? = null

  /**
   * Reload only: where [StackInterpreter] records this body's `rememberedValue()` results, indexed by
   * call-site ordinal, to serve as the pre-reload snapshot for the next reload. `null` when recording
   * is off or the method has no `remember {}` slots.
   */
  @JvmField var recordedCacheValues: Array<Any?>? = null

  /**
   * Reload only: the `(compositeKeyHash -> recordedValues)` map this body's identity was armed with
   * for a restore. The per-instance [cacheRestoreValues] is picked lazily at the first intercepted
   * `rememberedValue` / `updateRememberedValue`, once [cacheInstanceKey] is known (the composite key
   * hash is only valid inside the group). `null` outside a re-create restore.
   */
  @JvmField var cacheRestoreByKey: Map<Long, Array<Any?>>? = null

  /**
   * The live composer's composite key hash for this invocation (its identity in the slot table),
   * resolved on the first intercepted `Composer` cache call; [UNRESOLVED_CACHE_INSTANCE_KEY] until
   * then. Scopes both restore and recording so sibling lazy-list items do not overwrite each other.
   */
  @JvmField var cacheInstanceKey: Long = UNRESOLVED_CACHE_INSTANCE_KEY

  // ─── Local variable access ───────────────────────────────────────────────

  fun setLocalInt(index: Int, value: Int) {
    primSlots[index] = value.toLong()
    refSlots[index] = null
  }

  fun setLocalLong(index: Int, value: Long) {
    primSlots[index] = value
    refSlots[index] = null
    refSlots[index + 1] = null
  }

  fun setLocalFloat(index: Int, value: Float) {
    primSlots[index] = value.toRawBits().toLong() and 0xFFFFFFFFL
    refSlots[index] = null
  }

  fun setLocalDouble(index: Int, value: Double) {
    primSlots[index] = value.toRawBits()
    refSlots[index] = null
    refSlots[index + 1] = null
  }

  fun setLocalRef(index: Int, value: Any?) {
    refSlots[index] = value
    primSlots[index] = 0L
  }

  fun getLocalInt(index: Int): Int = primSlots[index].toInt()

  fun getLocalLong(index: Int): Long = primSlots[index]

  fun getLocalFloat(index: Int): Float = Float.fromBits(primSlots[index].toInt())

  fun getLocalDouble(index: Int): Double = Double.fromBits(primSlots[index])

  fun getLocalRef(index: Int): Any? = refSlots[index]

  // ─── Operand stack: push ─────────────────────────────────────────────────

  fun pushInt(value: Int) {
    primSlots[maxLocals + sp] = value.toLong()
    refSlots[maxLocals + sp] = null
    sp += 1
  }

  fun pushLong(value: Long) {
    primSlots[maxLocals + sp] = value
    refSlots[maxLocals + sp] = null
    refSlots[maxLocals + sp + 1] = null
    sp += 2
  }

  fun pushFloat(value: Float) {
    primSlots[maxLocals + sp] = value.toRawBits().toLong() and 0xFFFFFFFFL
    refSlots[maxLocals + sp] = null
    sp += 1
  }

  fun pushDouble(value: Double) {
    primSlots[maxLocals + sp] = value.toRawBits()
    refSlots[maxLocals + sp] = null
    refSlots[maxLocals + sp + 1] = null
    sp += 2
  }

  fun pushRef(value: Any?) {
    refSlots[maxLocals + sp] = value
    primSlots[maxLocals + sp] = 0L
    sp += 1
  }

  // ─── Operand stack: pop ──────────────────────────────────────────────────

  fun popInt(): Int {
    sp -= 1
    return primSlots[maxLocals + sp].toInt()
  }

  fun popLong(): Long {
    sp -= 2
    return primSlots[maxLocals + sp]
  }

  fun popFloat(): Float {
    sp -= 1
    return Float.fromBits(primSlots[maxLocals + sp].toInt())
  }

  fun popDouble(): Double {
    sp -= 2
    return Double.fromBits(primSlots[maxLocals + sp])
  }

  fun popRef(): Any? {
    sp -= 1
    val v = refSlots[maxLocals + sp]
    refSlots[maxLocals + sp] = null
    return v
  }

  /**
   * The reference in the top operand-stack slot, or `null` when that slot holds a primitive or the
   * stack is empty. Does not pop.
   *
   * Exact, not a heuristic: `refSlots[i] != null` holds exactly when slot `i` carries a reference.
   * Primitive pushes null their ref slots, [pushRef] zeroes its prim slot, the `dup`/`swap` family
   * copies both arrays together, and pops null the slots they vacate.
   *
   * Used by `StackInterpreter.popOneByDescriptor` to notice a boxed `@JvmInline value class` in a slot
   * whose descriptor says primitive (`Dp`, `Color` and `TextUnit` erase to `F`/`J`/`J` but are
   * re-boxed wherever they pass through an `Object` position). Reading such a slot as a primitive
   * would silently return the zeroed prim half.
   */
  fun peekTopRef(): Any? = if (sp <= 0) null else refSlots[maxLocals + sp - 1]

  // ─── Stack manipulation (dup / pop family) ───────────────────────────────

  /** JVMS dup: duplicates the top single-slot value. */
  fun dup() {
    val src = maxLocals + sp - 1
    val dst = maxLocals + sp
    primSlots[dst] = primSlots[src]
    refSlots[dst] = refSlots[src]
    sp += 1
  }

  /** JVMS dup_x1: duplicates the top single-slot value and inserts it two slots down. */
  fun dupX1() {
    val v1Prim = primSlots[maxLocals + sp - 1]
    val v1Ref = refSlots[maxLocals + sp - 1]
    val v2Prim = primSlots[maxLocals + sp - 2]
    val v2Ref = refSlots[maxLocals + sp - 2]
    primSlots[maxLocals + sp - 2] = v1Prim
    refSlots[maxLocals + sp - 2] = v1Ref
    primSlots[maxLocals + sp - 1] = v2Prim
    refSlots[maxLocals + sp - 1] = v2Ref
    primSlots[maxLocals + sp] = v1Prim
    refSlots[maxLocals + sp] = v1Ref
    sp += 1
  }

  /** JVMS dup2: duplicates the top two single-slot values or the top double-slot value. */
  fun dup2() {
    val src1 = maxLocals + sp - 2
    val src2 = maxLocals + sp - 1
    primSlots[maxLocals + sp] = primSlots[src1]
    refSlots[maxLocals + sp] = refSlots[src1]
    primSlots[maxLocals + sp + 1] = primSlots[src2]
    refSlots[maxLocals + sp + 1] = refSlots[src2]
    sp += 2
  }

  /** JVMS swap: exchanges the top two single-slot values. */
  fun swap() {
    val a = maxLocals + sp - 1
    val b = maxLocals + sp - 2
    val pa = primSlots[a]
    val ra = refSlots[a]
    primSlots[a] = primSlots[b]
    refSlots[a] = refSlots[b]
    primSlots[b] = pa
    refSlots[b] = ra
  }

  /**
   * JVMS dup_x2: `c, b, a -> a, c, b, a` (top of stack on the right), slot-wise, which covers both
   * category forms because a category-2 value occupies two contiguous slots here.
   */
  fun dupX2() {
    val pTop = primSlots[maxLocals + sp - 1]
    val rTop = refSlots[maxLocals + sp - 1]
    for (i in sp - 1 downTo sp - 3) {
      primSlots[maxLocals + i + 1] = primSlots[maxLocals + i]
      refSlots[maxLocals + i + 1] = refSlots[maxLocals + i]
    }
    primSlots[maxLocals + sp - 3] = pTop
    refSlots[maxLocals + sp - 3] = rTop
    sp += 1
  }

  /** JVMS dup2_x1: `c, b, a -> b, a, c, b, a`, slot-wise (covers both category forms). */
  fun dup2X1() {
    val p1 = primSlots[maxLocals + sp - 1]
    val r1 = refSlots[maxLocals + sp - 1]
    val p2 = primSlots[maxLocals + sp - 2]
    val r2 = refSlots[maxLocals + sp - 2]
    val p3 = primSlots[maxLocals + sp - 3]
    val r3 = refSlots[maxLocals + sp - 3]
    primSlots[maxLocals + sp - 3] = p2
    refSlots[maxLocals + sp - 3] = r2
    primSlots[maxLocals + sp - 2] = p1
    refSlots[maxLocals + sp - 2] = r1
    primSlots[maxLocals + sp - 1] = p3
    refSlots[maxLocals + sp - 1] = r3
    primSlots[maxLocals + sp] = p2
    refSlots[maxLocals + sp] = r2
    primSlots[maxLocals + sp + 1] = p1
    refSlots[maxLocals + sp + 1] = r1
    sp += 2
  }

  /** JVMS dup2_x2: `d, c, b, a -> b, a, d, c, b, a`, slot-wise (covers all four forms). */
  fun dup2X2() {
    val p1 = primSlots[maxLocals + sp - 1]
    val r1 = refSlots[maxLocals + sp - 1]
    val p2 = primSlots[maxLocals + sp - 2]
    val r2 = refSlots[maxLocals + sp - 2]
    val p3 = primSlots[maxLocals + sp - 3]
    val r3 = refSlots[maxLocals + sp - 3]
    val p4 = primSlots[maxLocals + sp - 4]
    val r4 = refSlots[maxLocals + sp - 4]
    primSlots[maxLocals + sp - 4] = p2
    refSlots[maxLocals + sp - 4] = r2
    primSlots[maxLocals + sp - 3] = p1
    refSlots[maxLocals + sp - 3] = r1
    primSlots[maxLocals + sp - 2] = p4
    refSlots[maxLocals + sp - 2] = r4
    primSlots[maxLocals + sp - 1] = p3
    refSlots[maxLocals + sp - 1] = r3
    primSlots[maxLocals + sp] = p2
    refSlots[maxLocals + sp] = r2
    primSlots[maxLocals + sp + 1] = p1
    refSlots[maxLocals + sp + 1] = r1
    sp += 2
  }

  /** JVMS pop: discards the top single-slot value. */
  fun pop1() {
    sp -= 1
    refSlots[maxLocals + sp] = null
  }

  /** JVMS pop2: discards the top two single-slot values or the top double-slot value. */
  fun pop2() {
    sp -= 2
    refSlots[maxLocals + sp] = null
    refSlots[maxLocals + sp + 1] = null
  }

  /**
   * Clears the operand stack, keeps the locals, and pushes [exception], as JVMS 6.5 (athrow) requires
   * on entry to a handler. Used by ExceptionTable.
   */
  fun resetStackForExceptionHandler(exception: Throwable) {
    while (sp > 0) {
      sp -= 1
      refSlots[maxLocals + sp] = null
    }
    pushRef(exception)
  }

  /** Current operand stack depth in slot units (longs/doubles count as 2). */
  fun stackDepth(): Int = sp

  /**
   * Replaces every reference identical to [old] with [new] in locals and operand stack. Used for
   * NEW + DUP + INVOKESPECIAL `<init>`: NEW pushes an [UninitializedToken], DUP copies it, and once
   * `<init>` has constructed the real instance every copy is swapped for it. JVMS sequencing
   * guarantees the token is reachable only from this frame.
   */
  fun replaceAllRefs(old: Any, new: Any) {
    for (i in refSlots.indices) {
      if (refSlots[i] === old) refSlots[i] = new
    }
  }
}
