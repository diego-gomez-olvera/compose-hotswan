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

import org.objectweb.asm.Opcodes.AALOAD
import org.objectweb.asm.Opcodes.AASTORE
import org.objectweb.asm.Opcodes.ACONST_NULL
import org.objectweb.asm.Opcodes.ALOAD
import org.objectweb.asm.Opcodes.ANEWARRAY
import org.objectweb.asm.Opcodes.ARETURN
import org.objectweb.asm.Opcodes.ARRAYLENGTH
import org.objectweb.asm.Opcodes.ASTORE
import org.objectweb.asm.Opcodes.ATHROW
import org.objectweb.asm.Opcodes.BALOAD
import org.objectweb.asm.Opcodes.BASTORE
import org.objectweb.asm.Opcodes.BIPUSH
import org.objectweb.asm.Opcodes.CALOAD
import org.objectweb.asm.Opcodes.CASTORE
import org.objectweb.asm.Opcodes.CHECKCAST
import org.objectweb.asm.Opcodes.D2F
import org.objectweb.asm.Opcodes.D2I
import org.objectweb.asm.Opcodes.D2L
import org.objectweb.asm.Opcodes.DADD
import org.objectweb.asm.Opcodes.DALOAD
import org.objectweb.asm.Opcodes.DASTORE
import org.objectweb.asm.Opcodes.DCMPG
import org.objectweb.asm.Opcodes.DCMPL
import org.objectweb.asm.Opcodes.DCONST_0
import org.objectweb.asm.Opcodes.DCONST_1
import org.objectweb.asm.Opcodes.DDIV
import org.objectweb.asm.Opcodes.DLOAD
import org.objectweb.asm.Opcodes.DMUL
import org.objectweb.asm.Opcodes.DNEG
import org.objectweb.asm.Opcodes.DREM
import org.objectweb.asm.Opcodes.DRETURN
import org.objectweb.asm.Opcodes.DSTORE
import org.objectweb.asm.Opcodes.DSUB
import org.objectweb.asm.Opcodes.DUP
import org.objectweb.asm.Opcodes.DUP2
import org.objectweb.asm.Opcodes.DUP2_X1
import org.objectweb.asm.Opcodes.DUP2_X2
import org.objectweb.asm.Opcodes.DUP_X1
import org.objectweb.asm.Opcodes.DUP_X2
import org.objectweb.asm.Opcodes.F2D
import org.objectweb.asm.Opcodes.F2I
import org.objectweb.asm.Opcodes.F2L
import org.objectweb.asm.Opcodes.FADD
import org.objectweb.asm.Opcodes.FALOAD
import org.objectweb.asm.Opcodes.FASTORE
import org.objectweb.asm.Opcodes.FCMPG
import org.objectweb.asm.Opcodes.FCMPL
import org.objectweb.asm.Opcodes.FCONST_0
import org.objectweb.asm.Opcodes.FCONST_1
import org.objectweb.asm.Opcodes.FCONST_2
import org.objectweb.asm.Opcodes.FDIV
import org.objectweb.asm.Opcodes.FLOAD
import org.objectweb.asm.Opcodes.FMUL
import org.objectweb.asm.Opcodes.FNEG
import org.objectweb.asm.Opcodes.FREM
import org.objectweb.asm.Opcodes.FRETURN
import org.objectweb.asm.Opcodes.FSTORE
import org.objectweb.asm.Opcodes.FSUB
import org.objectweb.asm.Opcodes.GETFIELD
import org.objectweb.asm.Opcodes.GETSTATIC
import org.objectweb.asm.Opcodes.GOTO
import org.objectweb.asm.Opcodes.I2B
import org.objectweb.asm.Opcodes.I2C
import org.objectweb.asm.Opcodes.I2D
import org.objectweb.asm.Opcodes.I2F
import org.objectweb.asm.Opcodes.I2L
import org.objectweb.asm.Opcodes.I2S
import org.objectweb.asm.Opcodes.IADD
import org.objectweb.asm.Opcodes.IALOAD
import org.objectweb.asm.Opcodes.IAND
import org.objectweb.asm.Opcodes.IASTORE
import org.objectweb.asm.Opcodes.ICONST_0
import org.objectweb.asm.Opcodes.ICONST_1
import org.objectweb.asm.Opcodes.ICONST_2
import org.objectweb.asm.Opcodes.ICONST_3
import org.objectweb.asm.Opcodes.ICONST_4
import org.objectweb.asm.Opcodes.ICONST_5
import org.objectweb.asm.Opcodes.ICONST_M1
import org.objectweb.asm.Opcodes.IDIV
import org.objectweb.asm.Opcodes.IFEQ
import org.objectweb.asm.Opcodes.IFGE
import org.objectweb.asm.Opcodes.IFGT
import org.objectweb.asm.Opcodes.IFLE
import org.objectweb.asm.Opcodes.IFLT
import org.objectweb.asm.Opcodes.IFNE
import org.objectweb.asm.Opcodes.IFNONNULL
import org.objectweb.asm.Opcodes.IFNULL
import org.objectweb.asm.Opcodes.IF_ACMPEQ
import org.objectweb.asm.Opcodes.IF_ACMPNE
import org.objectweb.asm.Opcodes.IF_ICMPEQ
import org.objectweb.asm.Opcodes.IF_ICMPGE
import org.objectweb.asm.Opcodes.IF_ICMPGT
import org.objectweb.asm.Opcodes.IF_ICMPLE
import org.objectweb.asm.Opcodes.IF_ICMPLT
import org.objectweb.asm.Opcodes.IF_ICMPNE
import org.objectweb.asm.Opcodes.IINC
import org.objectweb.asm.Opcodes.ILOAD
import org.objectweb.asm.Opcodes.IMUL
import org.objectweb.asm.Opcodes.INEG
import org.objectweb.asm.Opcodes.INSTANCEOF
import org.objectweb.asm.Opcodes.INVOKEDYNAMIC
import org.objectweb.asm.Opcodes.INVOKEINTERFACE
import org.objectweb.asm.Opcodes.INVOKESPECIAL
import org.objectweb.asm.Opcodes.INVOKESTATIC
import org.objectweb.asm.Opcodes.INVOKEVIRTUAL
import org.objectweb.asm.Opcodes.IOR
import org.objectweb.asm.Opcodes.IREM
import org.objectweb.asm.Opcodes.IRETURN
import org.objectweb.asm.Opcodes.ISHL
import org.objectweb.asm.Opcodes.ISHR
import org.objectweb.asm.Opcodes.ISTORE
import org.objectweb.asm.Opcodes.ISUB
import org.objectweb.asm.Opcodes.IUSHR
import org.objectweb.asm.Opcodes.IXOR
import org.objectweb.asm.Opcodes.L2D
import org.objectweb.asm.Opcodes.L2F
import org.objectweb.asm.Opcodes.L2I
import org.objectweb.asm.Opcodes.LADD
import org.objectweb.asm.Opcodes.LALOAD
import org.objectweb.asm.Opcodes.LAND
import org.objectweb.asm.Opcodes.LASTORE
import org.objectweb.asm.Opcodes.LCMP
import org.objectweb.asm.Opcodes.LCONST_0
import org.objectweb.asm.Opcodes.LCONST_1
import org.objectweb.asm.Opcodes.LDC
import org.objectweb.asm.Opcodes.LDIV
import org.objectweb.asm.Opcodes.LLOAD
import org.objectweb.asm.Opcodes.LMUL
import org.objectweb.asm.Opcodes.LNEG
import org.objectweb.asm.Opcodes.LOOKUPSWITCH
import org.objectweb.asm.Opcodes.LOR
import org.objectweb.asm.Opcodes.LREM
import org.objectweb.asm.Opcodes.LRETURN
import org.objectweb.asm.Opcodes.LSHL
import org.objectweb.asm.Opcodes.LSHR
import org.objectweb.asm.Opcodes.LSTORE
import org.objectweb.asm.Opcodes.LSUB
import org.objectweb.asm.Opcodes.LUSHR
import org.objectweb.asm.Opcodes.LXOR
import org.objectweb.asm.Opcodes.MONITORENTER
import org.objectweb.asm.Opcodes.MONITOREXIT
import org.objectweb.asm.Opcodes.MULTIANEWARRAY
import org.objectweb.asm.Opcodes.NEW
import org.objectweb.asm.Opcodes.NEWARRAY
import org.objectweb.asm.Opcodes.NOP
import org.objectweb.asm.Opcodes.POP
import org.objectweb.asm.Opcodes.POP2
import org.objectweb.asm.Opcodes.PUTFIELD
import org.objectweb.asm.Opcodes.PUTSTATIC
import org.objectweb.asm.Opcodes.RETURN
import org.objectweb.asm.Opcodes.SALOAD
import org.objectweb.asm.Opcodes.SASTORE
import org.objectweb.asm.Opcodes.SIPUSH
import org.objectweb.asm.Opcodes.SWAP
import org.objectweb.asm.Opcodes.TABLESWITCH
import org.objectweb.asm.Opcodes.T_BOOLEAN
import org.objectweb.asm.Opcodes.T_BYTE
import org.objectweb.asm.Opcodes.T_CHAR
import org.objectweb.asm.Opcodes.T_DOUBLE
import org.objectweb.asm.Opcodes.T_FLOAT
import org.objectweb.asm.Opcodes.T_INT
import org.objectweb.asm.Opcodes.T_LONG
import org.objectweb.asm.Opcodes.T_SHORT
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Per-identity cap on the `remember {}` recorder's `instanceKey -> values` map, keyed by Compose's
 * composite key hash (one entry per positional instance). A reload needs only the instances
 * currently composed (one for a screen, about a viewport's worth for lazy-list items), but every
 * item ever scrolled past would otherwise stay recorded for the session. 256 is far above any
 * viewport, so no live instance is evicted; an evicted one only re-runs its `remember {}` on the
 * next structural reload, as after navigating away and back.
 */
internal const val MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY: Int = 256

/** `Landroidx/compose/runtime/Composer;`: the marker parameter of the Compose calling convention. */
internal const val COMPOSER_PARAM_DESC = "Landroidx/compose/runtime/Composer;"

/** androidx.compose.compiler `SLOTS_PER_INT`: param-state fields packed into one `$changed`. */
internal const val COMPOSE_SLOTS_PER_INT = 10

/** androidx.compose.compiler `BITS_PER_SLOT`: width of one param-state field. */
internal const val COMPOSE_BITS_PER_SLOT = 3

/** androidx.compose.compiler `BITS_PER_INT`: value params covered by one `$default` int. */
internal const val COMPOSE_BITS_PER_INT = 31

internal const val COMPOSE_PARAM_STATE_MASK = 0b111

/** `ParamState.Static`: "this argument is a compile-time constant and can never differ". */
internal const val COMPOSE_PARAM_STATE_STATIC = 0b011

/**
 * Rewrites the `Static` param-state fields of the `$changed` ints in [args] to `Different`, for a
 * call with the Compose calling convention
 * (`..., Composer, $changed[, $changed1...][, $default...]`). A no-op for any other descriptor and,
 * fail-safe, for a trailing-int count that does not match the convention, so a `$default` int is
 * never touched.
 *
 * @param thisParams 1 when the callee has a dispatch receiver not in the descriptor, else 0;
 *   Compose counts it toward `changedParamCount`.
 */
internal fun voidStaticComposeParamStates(params: List<String>, args: Array<Any?>, thisParams: Int) {
  var composerIdx = -1
  for (i in params.indices) if (params[i] == COMPOSER_PARAM_DESC) composerIdx = i
  if (composerIdx < 0) return
  val trailing = params.size - composerIdx - 1
  if (trailing < 1) return
  for (i in composerIdx + 1 until params.size) if (params[i] != "I") return
  // androidx.compose.compiler `changedParamCount` / `defaultParamCount`.
  val total = composerIdx + thisParams
  val changedCount =
    if (total <= COMPOSE_SLOTS_PER_INT) 1 else (total + COMPOSE_SLOTS_PER_INT - 1) / COMPOSE_SLOTS_PER_INT
  val defaults = trailing - changedCount
  if (defaults < 0) return
  if (defaults != 0 && defaults != (composerIdx + COMPOSE_BITS_PER_INT - 1) / COMPOSE_BITS_PER_INT) return
  for (k in 0 until changedCount) {
    val idx = composerIdx + 1 + k
    val v = args[idx] as? Int ?: return
    args[idx] = voidStaticParamStateFields(v)
  }
}

/**
 * `0b011` (Static) → `0b010` (Different) in each of the 10 param-state fields of one `$changed`
 * int. Bit 0 (the caller's force flag) and every non-Static field are left exactly as they are:
 * `Same`/`Different`/`Uncertain` are runtime facts the caller just computed, not promises.
 */
internal fun voidStaticParamStateFields(changed: Int): Int =
  voidStaticParamStateFieldsBelow(changed, COMPOSE_SLOTS_PER_INT)

/**
 * [voidStaticParamStateFields] restricted to the lowest [slots] fields: in a composable lambda the
 * field just above the real parameters belongs to the lambda instance and must stay untouched (see
 * [voidStaticComposeLambdaParamStates]).
 */
internal fun voidStaticParamStateFieldsBelow(changed: Int, slots: Int): Int {
  var out = changed
  for (slot in 0 until slots) {
    val shift = 1 + slot * COMPOSE_BITS_PER_SLOT
    if ((out ushr shift) and COMPOSE_PARAM_STATE_MASK == COMPOSE_PARAM_STATE_STATIC) {
      out = out xor (1 shl shift) // 0b011 → 0b010
    }
  }
  return out
}

/** The erased parameter of every `kotlin.jvm.functions.FunctionN.invoke` bridge. */
internal const val OBJECT_PARAM_DESC = "Ljava/lang/Object;"

/**
 * `BaseContinuationImpl.invokeSuspend(Object)Object`, the entry point of every kotlinc coroutine
 * state machine, and the one method a live continuation may need pinned against a hot swap. See
 * [StackInterpreter.resolvePinnedInvokeSuspend].
 */
internal const val INVOKE_SUSPEND_NAME_DESC = "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;"

/**
 * `androidx.compose.runtime.internal.ComposableLambda`: public (Kotlin-`internal` only), and the
 * single interface every `composableLambda`/`composableLambdaInstance`/`rememberComposableLambda`
 * result implements.
 */
internal const val COMPOSABLE_LAMBDA_CLASS_NAME = "androidx.compose.runtime.internal.ComposableLambda"

/** `androidx.compose.runtime.Composer`, matched by name; this module has no Compose on its compile path. */
internal const val COMPOSER_CLASS_NAME = "androidx.compose.runtime.Composer"

/** Highest `FunctionN` arity `ComposableLambda` implements (`Function22` = 19 params + `Composer` + 2 ints). */
internal const val COMPOSABLE_LAMBDA_MAX_ARITY = 22

/** Memoised per-`Class` answers for the two Compose types the lambda repair has to recognise. */
internal const val COMPOSE_TYPE_COMPOSABLE_LAMBDA = 1

internal const val COMPOSE_TYPE_COMPOSER = 2

/**
 * The `$changed` repair of [voidStaticComposeParamStates] for a call it cannot see: an interpreted
 * body invoking a composable lambda through the erased `FunctionN.invoke(Object...)` bridge, whose
 * descriptor has no `Composer`. Such calls pass `ParamState.Static` for constant arguments too
 * (`content(26)` compiles to a hardcoded mask), so after a literal patch the lambda's prologue
 * never compares the parameter and a `remember(param) { }` inside it never re-evaluates.
 *
 * The caller only uses this when the receiver is a `ComposableLambda`, whose shape identifies the
 * `$changed` arguments: `Function2..Function11` are `(p1..pN, Composer, changed)` for N <= 9, and
 * `Function13..Function22` are `(p1..pN, Composer, changed, changed1)` for 10 <= N <= 19 (there is
 * no `Function12` form). Any mismatch bails out. Only the real parameters' fields are rewritten;
 * the field above them belongs to the lambda instance, which `ComposableLambdaImpl.invoke` always
 * compares.
 *
 * @param isComposer injected so this stays pure; the interpreter passes a memoised per-class test.
 * @return true when the shape was recognised, whether or not any field changed.
 */
internal fun voidStaticComposeLambdaParamStates(
  params: List<String>,
  args: Array<Any?>,
  isComposer: (Any?) -> Boolean,
): Boolean {
  val n = params.size
  if (n < 2 || n > COMPOSABLE_LAMBDA_MAX_ARITY || args.size != n) return false
  for (p in params) if (p != OBJECT_PARAM_DESC) return false
  val trailing = args[n - 1] as? Int ?: return false
  if (isComposer(args[n - 2])) {
    // `Function2..Function11`: one `$changed`; N real params, the lambda itself in slot N.
    val realParams = n - 2
    if (realParams >= COMPOSE_SLOTS_PER_INT) return false
    if (realParams > 0) args[n - 1] = voidStaticParamStateFieldsBelow(trailing, realParams)
    return true
  }
  // `Function13..Function22`: `changed` covers slots 0-9 and `changed1` slots 10-19 (each field
  // sits at `slot.rem(SLOTS_PER_INT)`, so `changed1`'s field 0 is slot 10).
  val changed = args[n - 2] as? Int ?: return false
  if (n < 4 || !isComposer(args[n - 3])) return false
  val realParams = n - 3
  if (realParams < COMPOSE_SLOTS_PER_INT || realParams >= 2 * COMPOSE_SLOTS_PER_INT) return false
  args[n - 2] = voidStaticParamStateFieldsBelow(changed, COMPOSE_SLOTS_PER_INT)
  args[n - 1] = voidStaticParamStateFieldsBelow(trailing, realParams - COMPOSE_SLOTS_PER_INT)
  return true
}

/**
 * Stack interpreter for the JVM bytecode Kotlin user code compiles to.
 *
 * Frames split primitive and reference slots ([Frame]); the PC walks ASM's linked `InsnList`. Calls
 * into interpreter-resident classes run here; everything else goes to ART through [ArtBridge].
 * `ATHROW` and exceptions from host calls are routed through [ExceptionTable]; an unhandled
 * exception tears down the frame and propagates to the host.
 */
internal class StackInterpreter(
  private val classTable: ClassTable,
  private val artBridge: ArtBridge,
) {

  /**
   * Perf counters: [interpret] calls, wall time in top-level [interpret] frames only (nested calls
   * are not double-counted), and [step] dispatches. Reset and dumped by [HotSwanV2Server] around a
   * reload's recompose. Plain `Long`s: a torn read on the dump path is cosmetic.
   */
  @JvmField var interpretCalls: Long = 0

  @JvmField var interpretNanos: Long = 0

  @JvmField var instructionsExecuted: Long = 0
  private var interpretDepth = 0

  // Native interpreter cache: a [NativeBridge.decodeMethod] handle per [MethodNode], weakly keyed
  // so a swapped-out method can be collected. [nativeIncapableMethods] remembers methods that
  // failed native decode or threw UnsupportedOperationException, so later calls go straight to
  // Kotlin. TODO: free the native handle of a swapped-out method (it currently leaks a few KB per
  // swap).
  private val nativeHandleCache: MutableMap<MethodNode, Long> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())
  private val nativeIncapableMethods: MutableSet<MethodNode> =
    java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap()))

  fun resetPerfCounters() {
    interpretCalls = 0
    interpretNanos = 0
    instructionsExecuted = 0
  }

  // Re-initialization of `remember {}` slots whose initializer changed in a reload. Compose would
  // hand back the old slot (`rememberedValue() !== Empty`), so the factory would never re-run. For
  // one reload recompose the server installs `identity -> ordinals` (the i-th
  // `Composer.rememberedValue()` call site, in instruction order), and [invokeWithReceiver] returns
  // `Composer.Empty` for those calls, so the factory re-runs and `updateRememberedValue` stores the
  // new value; every other `remember` is untouched. The identity matches
  // [ClassTable.ComposableKeyDelta.changedCacheOrdinals]. `null` means no interception (the common
  // case: one volatile read on the invoke path).
  @Volatile var hotReloadCacheReinit: Map<Any, IntArray>? = null

  /**
   * For a reload that re-creates groups: recorded `remember {}` values,
   * `identity -> (compositeKeyHash -> values[ordinal])`, a frozen copy of
   * [recordedCacheValuesByIdentity]. When a re-created group's body re-runs, the interpreter writes
   * its own instance's values back into the re-inserted slots, except the ordinals in
   * [hotReloadCacheReinit]. Keying by instance gives each `LazyColumn` sibling its own values; an
   * instance with no entry recomputes, as after navigating away and back. `null` means no restore.
   */
  @Volatile var hotReloadCacheRestore: Map<Any, Map<Long, Array<Any?>>>? = null

  /**
   * One-shot: skip writing recorded values back for this reload's first recompose, even when
   * [hotReloadCacheRestore] is armed. Armed when a body changed shape: the snapshot is keyed by
   * ordinal, and after a parent's body changes an ordinal can hold a value with a different role,
   * which a later `CHECKCAST` would reject. Recording continues, so the next reload sees fresh
   * values. The cost is that plain `remember {}` state of affected composables resets, as after
   * navigating away and back. Cleared in [HotSwanV2Server.finishReloadSettle].
   */
  @Volatile var hotReloadSkipCacheRestore: Boolean = false

  /**
   * Continuous recording (when [cacheRecordingEnabled]) of each interpreted body's
   * `rememberedValue()` results: `identity -> (compositeKeyHash -> values[ordinal])`, overwritten
   * per instance on every pass, so it holds the pre-reload values a structural reload restores.
   * Keying by [composerCompositeKeyHash] gives each instance of a repeated composable (lazy-list
   * items, `repeat {}`) its own array.
   *
   * Recording lasts the whole session and the values can capture an `Activity` (through interpreted
   * lambdas), so the store is bounded per identity ([RecordedInstanceCache]) and cleared when an
   * Activity is destroyed ([clearRecordedCacheValues]). Values are held strongly: soft references
   * would not clear LeakCanary's weak-reference watch, would hide the leak trace, and cost an
   * allocation on every body return. An evicted entry just means no restore for that instance.
   */
  private val recordedCacheValuesByIdentity =
    java.util.concurrent.ConcurrentHashMap<Any, RecordedInstanceCache>()

  @Volatile private var cacheRecordingEnabled: Boolean = false

  /** Called by [HotSwanV2Server.start]: turns on the continuous cache-value recording. */
  fun enableCacheRecording() { cacheRecordingEnabled = true }

  /**
   * The single write path into [recordedCacheValuesByIdentity], called when an interpreted body
   * returns. `computeIfAbsent`, not `getOrPut`, because only the former is atomic on
   * `ConcurrentHashMap`; concurrent recordings of one identity could otherwise lose a write.
   */
  fun recordCacheValues(identity: Any, instanceKey: Long, values: Array<Any?>) {
    val byInstance = recordedCacheValuesByIdentity.computeIfAbsent(identity) { RecordedInstanceCache() }
    synchronized(byInstance) { byInstance.put(instanceKey, values) }
  }

  /**
   * A copy of the recorded values for [HotSwanV2Server] to arm [hotReloadCacheRestore]. Both map
   * levels are fresh (the value arrays are shared and read-only), and each inner copy is taken
   * under the bucket's monitor, so a concurrent recording can neither break nor be half-observed by
   * the walk.
   */
  fun snapshotRecordedCacheValues(): Map<Any, Map<Long, Array<Any?>>> {
    val out = HashMap<Any, Map<Long, Array<Any?>>>(recordedCacheValuesByIdentity.size)
    for ((id, byInstance) in recordedCacheValuesByIdentity) {
      out[id] = synchronized(byInstance) { HashMap(byInstance) }
    }
    return out
  }

  /**
   * Drops every recorded value. Called when an Activity is destroyed (via
   * [InterpreterDispatcher.clearRecordedCacheValues]), so a destroyed Activity captured by a
   * recorded lambda is released immediately. Clearing everything is safe: composing screens
   * re-record on their next pass, and a missing entry only means a fresh recompute. An already
   * armed [hotReloadCacheRestore] is a separate copy, so an in-flight restore is unaffected.
   */
  fun clearRecordedCacheValues() {
    recordedCacheValuesByIdentity.clear()
  }

  /**
   * One identity's `instanceKey -> values`, capped at [MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY].
   * Access-ordered, and the recorder re-puts every instance that recomposes, so the evicted entry
   * is the one longest out of composition (insertion order would evict the first item, often still
   * on screen). Guarded by its own monitor in [recordCacheValues] / [snapshotRecordedCacheValues],
   * since Compose can run interpreted work off the main thread; eviction happens inside `put`,
   * under that monitor. Initial capacity 16 because most identities hold a single instance.
   */
  private class RecordedInstanceCache : LinkedHashMap<Long, Array<Any?>>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Array<Any?>>): Boolean =
      size > MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY
  }

  /**
   * Element types of `Object[]` arrays allocated by [ANEWARRAY] for a class that exists only in the
   * interpreter (for example a brand-new `enum class` added by a reload). ART has no `[L<name>;`
   * class for it, so [isInstanceOfDescriptor] uses this to check `CHECKCAST`/`INSTANCEOF` on those
   * arrays. Weak identity keys, so arrays are not pinned; synchronized because interpreted work can
   * run off the main thread.
   */
  private val interpArrayElementType: MutableMap<Any, String> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())

  /** `Composer.Companion.Empty` sentinel, resolved once. `null` if Compose isn't on the classpath. */
  @Volatile private var composerEmptyCache: Any? = null

  @Volatile private var composerEmptyResolved: Boolean = false

  private fun composerEmptySentinel(): Any? {
    if (composerEmptyResolved) return composerEmptyCache
    composerEmptyResolved = true
    composerEmptyCache = try {
      val composerCls = Class.forName("androidx.compose.runtime.Composer", false, classTable.javaClass.classLoader)
      val companion = composerCls.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
      companion.javaClass.getMethod("getEmpty").apply { isAccessible = true }.invoke(companion)
    } catch (e: Exception) {
      HotLog.w("HotSwanV2", "StackInterpreter: Composer.Companion.Empty unresolved (${e.message}); remember-reinit disabled")
      null
    }
    return composerEmptyCache
  }

  /**
   * Compose's positional identity of the current group (`Composer.compoundKeyHash`), used to scope
   * the `remember {}` record and restore per instance. Without it, N instances of one composable in
   * a pass (lazy-list items) would share one recorded array, and a structural reload would restore
   * the last item's values into every item. Newer Compose exposes `getCompositeKeyHashCode$runtime`
   * (`long`), 1.10.x and earlier `getCompoundKeyHash` (`int`); `0L` when neither resolves
   * (per-identity fallback).
   */
  @Volatile private var compositeKeyHashGetter: java.lang.reflect.Method? = null

  @Volatile private var compositeKeyHashResolveFailed: Boolean = false

  private fun composerCompositeKeyHash(composer: Any?): Long {
    if (composer == null || compositeKeyHashResolveFailed) return 0L
    var getter = compositeKeyHashGetter
    if (getter == null || !getter.declaringClass.isInstance(composer)) {
      getter = findCompositeKeyHashGetter(composer.javaClass)
      if (getter == null) {
        compositeKeyHashResolveFailed = true
        HotLog.w("HotSwanV2", "StackInterpreter: composite-key-hash getter unresolved on ${composer.javaClass.name}; per-instance scoping disabled (per-identity fallback)")
        return 0L
      }
      compositeKeyHashGetter = getter
    }
    return try {
      when (val v = getter.invoke(composer)) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        else -> 0L
      }
    } catch (_: Exception) {
      0L
    }
  }

  private fun findCompositeKeyHashGetter(start: Class<*>): java.lang.reflect.Method? {
    // Kotlin `internal` property accessors get a `$<module>` mangle; match by base name.
    // Prefer the higher-precision `compositeKeyHashCode` (newer); fall back to the
    // deprecated `compoundKeyHash` (≤1.10.x). No-arg, non-void.
    for (base in arrayOf("getCompositeKeyHashCode", "getCompoundKeyHash")) {
      var c: Class<*>? = start
      while (c != null) {
        c.declaredMethods.firstOrNull { m ->
          (m.name == base || (m.name.startsWith("$base\$") && !m.name.endsWith("\$annotations"))) &&
            m.parameterTypes.isEmpty() && m.returnType != Void.TYPE
        }?.let {
          it.isAccessible = true
          return it
        }
        c = c.superclass
      }
    }
    return null
  }

  /**
   * Per [MethodNode]: each `Composer.rememberedValue()` / `updateRememberedValue(...)` call to its
   * 0-based ordinal among same-name calls. For compiler output the i-th of each and the i-th
   * `remember` ([ClassTable.ComposableKeyDelta.changedCacheOrdinals]) coincide.
   *
   * Weakly keyed: every reload installs new [MethodNode]s, and strong keys would pin every previous
   * generation's bytecode for the life of the process. An entry is needed exactly while its method
   * is installed, i.e. while the key is strongly reachable anyway (`OrdinalCacheRetentionTest`
   * checks that values do not keep their keys alive). `getOrPut` under `synchronizedMap` is not
   * atomic, but a duplicate computation is identical and harmless, and it keeps the scan outside
   * the monitor.
   */
  private val rememberedValueOrdinalCache: MutableMap<MethodNode, Map<MethodInsnNode, Int>> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())
  private val updateRememberedValueOrdinalCache: MutableMap<MethodNode, Map<MethodInsnNode, Int>> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())

  private fun composerCallSiteOrdinals(method: MethodNode, name: String, desc: String): Map<MethodInsnNode, Int> {
    val out = HashMap<MethodInsnNode, Int>()
    var n = 0
    val it = method.instructions.iterator()
    while (it.hasNext()) {
      val insn = it.next()
      if (insn is MethodInsnNode && insn.name == name && insn.owner == COMPOSER_INTERNAL_NAME && insn.desc == desc) {
        out[insn] = n++
      }
    }
    return out
  }

  private fun rememberedValueOrdinals(method: MethodNode): Map<MethodInsnNode, Int> =
    rememberedValueOrdinalCache.getOrPut(method) { composerCallSiteOrdinals(method, REMEMBERED_VALUE_NAME, "()Ljava/lang/Object;") }

  private fun updateRememberedValueOrdinals(method: MethodNode): Map<MethodInsnNode, Int> =
    updateRememberedValueOrdinalCache.getOrPut(method) { composerCallSiteOrdinals(method, UPDATE_REMEMBERED_VALUE_NAME, "(Ljava/lang/Object;)V") }

  /** `@androidx.compose.runtime.internal.FunctionKeyMeta(key=…)` on [m], or null. (Binary retention → `invisibleAnnotations`; check both.) */
  private fun functionKeyMetaKeyOf(m: MethodNode): Int? {
    val anns = (m.visibleAnnotations ?: emptyList()) + (m.invisibleAnnotations ?: emptyList())
    for (a in anns) {
      if (a.desc != FUNCTION_KEY_META_DESC) continue
      val values = a.values ?: continue
      var i = 0
      while (i + 1 < values.size) {
        if (values[i] == "key") (values[i + 1] as? Int)?.let { return it }
        i += 2
      }
    }
    return null
  }

  /**
   * Execute [method] on [owner]. [args] are the *parameter slots* in declaration order
   * (boxed primitives + refs). For non-static methods, args[0] must be the `this` ref.
   *
   * Returns the boxed return value, or `Unit` for void.
   */
  fun interpret(owner: InterpretedClass, method: MethodNode, args: Array<Any?>): Any? {
    interpretCalls++
    // Subscribes the scope executing this call to the method's code token
    // ([CodeInvalidationSignal]): the caller's, or a composable lambda's own. A restartable
    // composable subscribes its own scope again after `startRestartGroup` (see [step]). Outside an
    // observed read it subscribes nothing. [owner] is the declaring class at every call site, which
    // is what the token is keyed by.
    Interpreter.observeCode(owner, method)
    // Trace hook (level >= 1); the string is built only when tracing is enabled.
    val traceNameAndDesc: String? = if (InterpreterTrace.enabled) method.name + method.desc else null
    if (traceNameAndDesc != null) InterpreterTrace.onMethodEntry(owner.internalName, traceNameAndDesc, args)
    var traceReturn: Any? = null
    var traceThrew: Throwable? = null
    try {
      val result = if (interpretDepth == 0) {
        interpretDepth = 1
        val t0 = System.nanoTime()
        try {
          // Native path when enabled, with a per-method fallback to Kotlin
          // ([tryNativeOrInterpret]).
          tryNativeOrInterpret(owner, method, args)
        } finally {
          // INTERPRET stage latency.
          val elapsed = System.nanoTime() - t0
          interpretNanos += elapsed
          LatencyStats.record(LatencyStats.Stage.INTERPRET, elapsed)
          interpretDepth = 0
        }
      } else {
        tryNativeOrInterpret(owner, method, args)
      }
      traceReturn = result
      return result
    } catch (t: Throwable) {
      traceThrew = t
      throw t
    } finally {
      if (traceNameAndDesc != null) {
        InterpreterTrace.onMethodExit(owner.internalName, traceNameAndDesc, traceReturn, traceThrew)
      }
    }
  }

  /**
   * Runs [method] natively or through [interpretInner], per [NativeMode.current]:
   *   - OFF (default): Kotlin only.
   *   - SHADOW: Kotlin is authoritative; native also runs for trace comparison and is discarded.
   *   - FULL: native is authoritative; on `UnsupportedOperationException` it falls back to Kotlin
   *     and remembers the method as native-incapable.
   */
  private fun tryNativeOrInterpret(owner: InterpretedClass, method: MethodNode, args: Array<Any?>): Any? {
    val mode = NativeMode.current
    if (mode == NativeMode.Mode.OFF) {
      return interpretInner(owner, method, args)
    }
    // SHADOW or FULL: skip the decode for methods already known to be native-incapable.
    if (nativeIncapableMethods.contains(method)) {
      return interpretInner(owner, method, args)
    }
    val nativeHandle = nativeHandleCache[method] ?: run {
      val encoded = CompactIrDecoder.encode(method)
      when (encoded) {
        is CompactIrDecoder.Result.Ok -> {
          val h = NativeBridge.decodeMethod(
            opcodes = encoded.opcodes,
            operands = encoded.operands,
            operandOffsets = encoded.operandOffsets,
            maxLocals = encoded.maxLocals,
            maxStack = encoded.maxStack,
          )
          if (h == 0L) {
            // Native library not loaded or decode failed: mark incapable and fall back.
            nativeIncapableMethods.add(method)
            return interpretInner(owner, method, args)
          }
          nativeHandleCache[method] = h
          h
        }
        else -> {
          nativeIncapableMethods.add(method)
          return interpretInner(owner, method, args)
        }
      }
    }
    return try {
      val nativeResult = NativeBridge.run(nativeHandle, args)
      if (mode == NativeMode.Mode.SHADOW) {
        // Kotlin is authoritative; the native result is discarded (it reached InterpreterTrace).
        interpretInner(owner, method, args)
      } else {
        nativeResult
      }
    } catch (uoe: UnsupportedOperationException) {
      // Unsupported opcode mid-run: never try this method natively again.
      nativeIncapableMethods.add(method)
      interpretInner(owner, method, args)
    }
  }

  private fun interpretInner(owner: InterpretedClass, method: MethodNode, args: Array<Any?>): Any? {
    // Trust kotlinc-emitted method.maxLocals / method.maxStack verbatim. They are
    // verifier-correct for any well-formed classfile; coercing to a floor would mask
    // codegen bugs. If a malformed input slips through, surfacing the AIOOBE is
    // preferable to silently allocating extra slots.
    val frame = Frame(maxLocals = method.maxLocals, maxStack = method.maxStack)
    loadArgsIntoLocals(method, args, frame)

    // Arm the frame for `remember {}` slot re-init, restore and recording. The identity matches
    // [ClassTable.ComposableKeyDelta.changedCacheOrdinals]. A cheap no-op for methods with no
    // `rememberedValue()` call.
    val cacheReinit = hotReloadCacheReinit
    val cacheRestore = hotReloadCacheRestore
    val cacheRecording = cacheRecordingEnabled
    val cacheIdentity: Any? = if (cacheReinit != null || cacheRestore != null || cacheRecording) {
      val rvOrds = rememberedValueOrdinals(method)
      if (rvOrds.isEmpty()) {
        null
      } else {
        val id: Any = functionKeyMetaKeyOf(method) ?: owner.internalName
        if (cacheReinit != null) frame.cacheReinitOrdinals = cacheReinit[id]
        if (cacheRestore != null) {
          // The per-instance array is picked at the first intercepted `rememberedValue`
          // (`selectCacheRestoreForInstance`), because the composite key hash is only meaningful
          // inside the group; the size check against the ordinals happens there too.
          frame.cacheRestoreByKey = cacheRestore[id]
        }
        if (cacheRecording) frame.recordedCacheValues = arrayOfNulls(rvOrds.size)
        id
      }
    } else {
      null
    }

    val instructions = method.instructions
      ?: internalError("method ${owner.internalName}.${method.name}${method.desc} has no instructions")

    var node: AbstractInsnNode? = instructions.first
    var localInsnCount = 0L
    while (node != null) {
      try {
        // Invariant: when step() throws, `node` keeps the throwing instruction, which
        // ExceptionTable needs to find the handler. Do not capture node.next before step() runs.
        localInsnCount++
        node = step(owner, method, node, frame)
      } catch (e: InterpreterReturnSignal) {
        instructionsExecuted += localInsnCount
        // Must stay above the Throwable catch: InterpreterReturnSignal is a RuntimeException.
        // Publish this body's recorded `remember {}` values (only on a normal return; an abnormal
        // exit leaves them incomplete), then coerce the value to the declared return type (IRETURN
        // always yields an Int, but callers expect the declared boxed type).
        cacheIdentity?.let { id ->
          frame.recordedCacheValues?.let { rcv ->
            // Keyed by the instance's composite key hash; unresolved means no slot was touched, so
            // bucket under 0L.
            val instKey = frame.cacheInstanceKey.let { if (it == UNRESOLVED_CACHE_INSTANCE_KEY) 0L else it }
            recordCacheValues(id, instKey, rcv)
          }
        }
        return coerceReturnToDescriptor(e.value, method.desc)
      } catch (host: Throwable) {
        // Either an ATHROW we threw, or a host exception bubbled out of an INVOKE.
        val current = node ?: internalError("null instruction with thrown $host")
        val handler = ExceptionTable.findHandler(method, current, host, classTable)
        if (handler != null) {
          frame.resetStackForExceptionHandler(host)
          node = handler.handler // jump to the handler label
        } else {
          instructionsExecuted += localInsnCount
          throw host
        }
      }
    }
    // Fell off the end without RETURN: the verifier rejects this on a real JVM, so it is a codegen
    // error.
    internalError("method ${owner.internalName}.${method.name}${method.desc} reached end without returning")
  }

  /**
   * Execute a single instruction. Returns the next instruction to execute, or throws
   * [InterpreterReturnSignal] (signalling RETURN family) or a host throwable (signalling ATHROW
   * or an INVOKE-induced exception).
   *
   * For non-branching ops the next node is [AbstractInsnNode.getNext]. For branches,
   * it's the target label. LabelNode / FrameNode / LineNumberNode are no-ops (skipped
   * by stepping over them via getNext).
   */
  private fun step(
    owner: InterpretedClass,
    method: MethodNode,
    node: AbstractInsnNode,
    frame: Frame,
  ): AbstractInsnNode? {
    val op = node.opcode
    // Trace hook (level >= 3); the PC lookup is O(n), but only in that mode.
    if (InterpreterTrace.enabled && InterpreterTrace.level >= 3) {
      InterpreterTrace.onStep(owner.internalName, method.name, method.instructions.indexOf(node), op)
    }
    when (op) {
      // Pseudo-nodes (LabelNode, FrameNode, LineNumberNode) report opcode = -1; just step over.
      -1 -> return node.next

      NOP -> Unit

      // ─── Constant push ───────────────────────────────────────────────────
      ACONST_NULL -> frame.pushRef(null)
      ICONST_M1 -> frame.pushInt(-1)
      ICONST_0 -> frame.pushInt(0)
      ICONST_1 -> frame.pushInt(1)
      ICONST_2 -> frame.pushInt(2)
      ICONST_3 -> frame.pushInt(3)
      ICONST_4 -> frame.pushInt(4)
      ICONST_5 -> frame.pushInt(5)
      LCONST_0 -> frame.pushLong(0L)
      LCONST_1 -> frame.pushLong(1L)
      FCONST_0 -> frame.pushFloat(0f)
      FCONST_1 -> frame.pushFloat(1f)
      FCONST_2 -> frame.pushFloat(2f)
      DCONST_0 -> frame.pushDouble(0.0)
      DCONST_1 -> frame.pushDouble(1.0)
      BIPUSH -> frame.pushInt((node as IntInsnNode).operand)
      SIPUSH -> frame.pushInt((node as IntInsnNode).operand)
      LDC -> pushLdc(frame, (node as LdcInsnNode).cst)

      // ─── Local ↔ stack ───────────────────────────────────────────────────
      ILOAD -> frame.pushInt(frame.getLocalInt((node as VarInsnNode).`var`))
      LLOAD -> frame.pushLong(frame.getLocalLong((node as VarInsnNode).`var`))
      FLOAD -> frame.pushFloat(frame.getLocalFloat((node as VarInsnNode).`var`))
      DLOAD -> frame.pushDouble(frame.getLocalDouble((node as VarInsnNode).`var`))
      ALOAD -> frame.pushRef(frame.getLocalRef((node as VarInsnNode).`var`))
      ISTORE -> frame.setLocalInt((node as VarInsnNode).`var`, frame.popInt())
      LSTORE -> frame.setLocalLong((node as VarInsnNode).`var`, frame.popLong())
      FSTORE -> frame.setLocalFloat((node as VarInsnNode).`var`, frame.popFloat())
      DSTORE -> frame.setLocalDouble((node as VarInsnNode).`var`, frame.popDouble())
      ASTORE -> frame.setLocalRef((node as VarInsnNode).`var`, frame.popRef())
      IINC -> {
        val n = node as IincInsnNode
        frame.setLocalInt(n.`var`, frame.getLocalInt(n.`var`) + n.incr)
      }

      // ─── Arithmetic / shift / logic ──────────────────────────────────────
      IADD -> frame.pushInt(frame.popInt().let { b -> frame.popInt() + b })
      ISUB -> frame.pushInt(frame.popInt().let { b -> frame.popInt() - b })
      IMUL -> frame.pushInt(frame.popInt().let { b -> frame.popInt() * b })
      IDIV -> frame.pushInt(frame.popInt().let { b -> frame.popInt() / b })
      IREM -> frame.pushInt(frame.popInt().let { b -> frame.popInt() % b })
      INEG -> frame.pushInt(-frame.popInt())
      LADD -> frame.pushLong(frame.popLong().let { b -> frame.popLong() + b })
      LSUB -> frame.pushLong(frame.popLong().let { b -> frame.popLong() - b })
      LMUL -> frame.pushLong(frame.popLong().let { b -> frame.popLong() * b })
      LDIV -> frame.pushLong(frame.popLong().let { b -> frame.popLong() / b })
      LREM -> frame.pushLong(frame.popLong().let { b -> frame.popLong() % b })
      LNEG -> frame.pushLong(-frame.popLong())
      FADD -> frame.pushFloat(frame.popFloat().let { b -> frame.popFloat() + b })
      FSUB -> frame.pushFloat(frame.popFloat().let { b -> frame.popFloat() - b })
      FMUL -> frame.pushFloat(frame.popFloat().let { b -> frame.popFloat() * b })
      FDIV -> frame.pushFloat(frame.popFloat().let { b -> frame.popFloat() / b })
      FREM -> frame.pushFloat(frame.popFloat().let { b -> frame.popFloat() % b })
      FNEG -> frame.pushFloat(-frame.popFloat())
      DADD -> frame.pushDouble(frame.popDouble().let { b -> frame.popDouble() + b })
      DSUB -> frame.pushDouble(frame.popDouble().let { b -> frame.popDouble() - b })
      DMUL -> frame.pushDouble(frame.popDouble().let { b -> frame.popDouble() * b })
      DDIV -> frame.pushDouble(frame.popDouble().let { b -> frame.popDouble() / b })
      DREM -> frame.pushDouble(frame.popDouble().let { b -> frame.popDouble() % b })
      DNEG -> frame.pushDouble(-frame.popDouble())
      ISHL -> frame.pushInt(frame.popInt().let { sh -> frame.popInt() shl (sh and 0x1F) })
      ISHR -> frame.pushInt(frame.popInt().let { sh -> frame.popInt() shr (sh and 0x1F) })
      IUSHR -> frame.pushInt(frame.popInt().let { sh -> frame.popInt() ushr (sh and 0x1F) })
      LSHL -> frame.pushLong(frame.popInt().let { sh -> frame.popLong() shl (sh and 0x3F) })
      LSHR -> frame.pushLong(frame.popInt().let { sh -> frame.popLong() shr (sh and 0x3F) })
      LUSHR -> frame.pushLong(frame.popInt().let { sh -> frame.popLong() ushr (sh and 0x3F) })
      IAND -> frame.pushInt(frame.popInt().let { b -> frame.popInt() and b })
      IOR -> frame.pushInt(frame.popInt().let { b -> frame.popInt() or b })
      IXOR -> frame.pushInt(frame.popInt().let { b -> frame.popInt() xor b })
      LAND -> frame.pushLong(frame.popLong().let { b -> frame.popLong() and b })
      LOR -> frame.pushLong(frame.popLong().let { b -> frame.popLong() or b })
      LXOR -> frame.pushLong(frame.popLong().let { b -> frame.popLong() xor b })

      // ─── Conversions ─────────────────────────────────────────────────────
      I2L -> frame.pushLong(frame.popInt().toLong())
      I2F -> frame.pushFloat(frame.popInt().toFloat())
      I2D -> frame.pushDouble(frame.popInt().toDouble())
      L2I -> frame.pushInt(frame.popLong().toInt())
      L2F -> frame.pushFloat(frame.popLong().toFloat())
      L2D -> frame.pushDouble(frame.popLong().toDouble())
      F2I -> frame.pushInt(frame.popFloat().toInt())
      F2L -> frame.pushLong(frame.popFloat().toLong())
      F2D -> frame.pushDouble(frame.popFloat().toDouble())
      D2I -> frame.pushInt(frame.popDouble().toInt())
      D2L -> frame.pushLong(frame.popDouble().toLong())
      D2F -> frame.pushFloat(frame.popDouble().toFloat())
      I2B -> frame.pushInt(frame.popInt().toByte().toInt())
      I2C -> frame.pushInt(frame.popInt().toChar().code)
      I2S -> frame.pushInt(frame.popInt().toShort().toInt())

      // ─── Comparisons that produce -1/0/+1 ────────────────────────────────
      LCMP -> {
        val b = frame.popLong()
        val a = frame.popLong()
        frame.pushInt(if (a > b) 1 else if (a < b) -1 else 0)
      }
      FCMPL -> {
        val b = frame.popFloat()
        val a = frame.popFloat()
        frame.pushInt(
          when { a.isNaN() || b.isNaN() -> -1
            a > b -> 1
            a < b -> -1
            else -> 0 },
        )
      }
      FCMPG -> {
        val b = frame.popFloat()
        val a = frame.popFloat()
        frame.pushInt(
          when { a.isNaN() || b.isNaN() -> 1
            a > b -> 1
            a < b -> -1
            else -> 0 },
        )
      }
      DCMPL -> {
        val b = frame.popDouble()
        val a = frame.popDouble()
        frame.pushInt(
          when { a.isNaN() || b.isNaN() -> -1
            a > b -> 1
            a < b -> -1
            else -> 0 },
        )
      }
      DCMPG -> {
        val b = frame.popDouble()
        val a = frame.popDouble()
        frame.pushInt(
          when { a.isNaN() || b.isNaN() -> 1
            a > b -> 1
            a < b -> -1
            else -> 0 },
        )
      }

      // ─── Conditional branches ────────────────────────────────────────────
      IFEQ -> if (frame.popInt() == 0) return (node as JumpInsnNode).label
      IFNE -> if (frame.popInt() != 0) return (node as JumpInsnNode).label
      IFLT -> if (frame.popInt() < 0) return (node as JumpInsnNode).label
      IFGE -> if (frame.popInt() >= 0) return (node as JumpInsnNode).label
      IFGT -> if (frame.popInt() > 0) return (node as JumpInsnNode).label
      IFLE -> if (frame.popInt() <= 0) return (node as JumpInsnNode).label
      IF_ICMPEQ -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a == b) return (node as JumpInsnNode).label
      }
      IF_ICMPNE -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a != b) return (node as JumpInsnNode).label
      }
      IF_ICMPLT -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a < b) return (node as JumpInsnNode).label
      }
      IF_ICMPGE -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a >= b) return (node as JumpInsnNode).label
      }
      IF_ICMPGT -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a > b) return (node as JumpInsnNode).label
      }
      IF_ICMPLE -> {
        val b = frame.popInt()
        val a = frame.popInt()
        if (a <= b) return (node as JumpInsnNode).label
      }
      IF_ACMPEQ -> {
        val b = frame.popRef()
        val a = frame.popRef()
        if (a === b) return (node as JumpInsnNode).label
      }
      IF_ACMPNE -> {
        val b = frame.popRef()
        val a = frame.popRef()
        if (a !== b) return (node as JumpInsnNode).label
      }
      IFNULL -> if (frame.popRef() == null) return (node as JumpInsnNode).label
      IFNONNULL -> if (frame.popRef() != null) return (node as JumpInsnNode).label

      // ─── Unconditional branches ──────────────────────────────────────────
      GOTO -> return (node as JumpInsnNode).label

      // ─── Switches ────────────────────────────────────────────────────────
      TABLESWITCH -> {
        val n = node as TableSwitchInsnNode
        val key = frame.popInt()
        return if (key in n.min..n.max) n.labels[key - n.min] else n.dflt
      }
      LOOKUPSWITCH -> {
        val n = node as LookupSwitchInsnNode
        val key = frame.popInt()
        val idx = n.keys.indexOf(key)
        return if (idx >= 0) n.labels[idx] else n.dflt
      }

      // ─── Method invocation ───────────────────────────────────────────────
      INVOKEVIRTUAL, INVOKESPECIAL, INVOKEINTERFACE -> {
        val call = node as MethodInsnNode
        invokeWithReceiver(call, method, frame, op)
        // The method-entry read subscribed the caller's scope; a restartable composable's own scope
        // exists only once this call returns. Without this second read a bump re-runs the caller,
        // the caller passes unchanged arguments, and the edited body skips.
        if (call.name == START_RESTART_GROUP && (call.owner == COMPOSER_INTERNAL_NAME || call.owner.endsWith("/Composer"))) {
          Interpreter.observeCodeInOwnScope(owner, method)
        }
      }
      INVOKESTATIC -> invokeStatic(node as MethodInsnNode, method, frame)
      INVOKEDYNAMIC -> invokeDynamic(node as InvokeDynamicInsnNode, frame)

      // ─── Field access ────────────────────────────────────────────────────
      GETSTATIC -> getStatic(node as FieldInsnNode, frame)
      PUTSTATIC -> putStatic(node as FieldInsnNode, frame)
      GETFIELD -> getField(node as FieldInsnNode, frame)
      PUTFIELD -> putField(node as FieldInsnNode, frame)

      // ─── Object / array creation, casts ──────────────────────────────────
      // NEW of an ART class pushes an UninitializedToken that INVOKESPECIAL <init> rebinds to the
      // real instance (see UninitializedToken). An `InterpreterInstance` is allocated only for an
      // interpreter-resident class absent from the DEX (such as a composable-lambda class the build
      // transform stripped); a class also in the DEX must be a real ART instance, since ART code
      // may need it as a Continuation or SuspendLambda.
      NEW -> {
        val newDesc = (node as TypeInsnNode).desc
        val ic = classTable.findInterpretedClass(newDesc)
        val useInterpInstance = ic != null && run {
          ic.absentFromArt ?: runCatching { artBridge.loadArtClass(newDesc) }.isFailure
            .also { ic.absentFromArt = it }
        }
        frame.pushRef(if (useInterpInstance) InterpreterInstance(ic!!) else UninitializedToken(newDesc))
      }
      NEWARRAY -> {
        val length = frame.popInt()
        val arrayType = (node as IntInsnNode).operand
        frame.pushRef(allocatePrimitiveArray(arrayType, length))
      }
      ANEWARRAY -> {
        val length = frame.popInt()
        val componentInternalName = (node as TypeInsnNode).desc
        // A brand-new interpreter-only class (a new `enum class`, whose `values()` emits
        // `ANEWARRAY <EnumName>`) has no ART class, so allocate an `Object[]` tagged in
        // [interpArrayElementType]; array opcodes work on it natively and [isInstanceOfDescriptor]
        // checks casts against the tag.
        val interpComponent = run {
          // An interpreter-only element type is always a plain internal name, never an array or
          // `L...;` descriptor.
          if (componentInternalName.startsWith("[") || componentInternalName.startsWith("L")) {
            null
          } else {
            classTable.findInterpretedClass(componentInternalName)?.let { ic ->
              val absent = ic.absentFromArt ?: runCatching { artBridge.loadArtClass(componentInternalName) }
                .isFailure.also { ic.absentFromArt = it }
              if (absent) ic else null
            }
          }
        }
        val arr: Any = if (interpComponent != null) {
          val carrier = arrayOfNulls<Any?>(length)
          interpArrayElementType[carrier] = componentInternalName
          carrier
        } else {
          val componentClass = artBridge.loadArtClass(componentInternalName)
          java.lang.reflect.Array.newInstance(componentClass, length)
        }
        frame.pushRef(arr)
      }
      ARRAYLENGTH -> {
        val ref = frame.popRef() ?: throw NullPointerException("ARRAYLENGTH on null")
        frame.pushInt(java.lang.reflect.Array.getLength(ref))
      }
      CHECKCAST -> {
        val ref = frame.popRef()
        if (ref != null) {
          val targetDesc = (node as TypeInsnNode).desc
          // A value that crossed into ART as a Proxy (e.g. stored by `updateRememberedValue`) is
          // unwrapped back to its InterpreterInstance, so a `CHECKCAST` to the concrete anonymous
          // class matches and later opcodes see the raw carrier. Otherwise an `object : Iface { }`
          // returned from a `@Composable` fails on the second recomposition.
          val unwrapped = InterpreterInstance.resolveInstance(ref)
          val coerced: Any = if (unwrapped != null && unwrapped !== ref) unwrapped else ref
          if (!isInstanceOfDescriptor(coerced, targetDesc)) {
            // A carrier proxy missing an expected interface points at a gap in
            // transitiveArtInterfacesOf: include the proxy's interfaces and the interpreted site.
            val extra = if (java.lang.reflect.Proxy.isProxyClass(ref.javaClass)) {
              " (java.lang.reflect.Proxy over [${ref.javaClass.interfaces.joinToString { it.name }}])"
            } else {
              ""
            }
            throw ClassCastException(
              "${ref.javaClass.name} cannot be cast to $targetDesc$extra " +
                "[at ${owner.internalName}.${method.name}${method.desc}]",
            )
          }
          frame.pushRef(coerced)
        } else {
          frame.pushRef(null)
        }
      }
      INSTANCEOF -> {
        val ref = frame.popRef()
        // Same Proxy unwrap as CHECKCAST.
        val coerced = ref?.let { InterpreterInstance.resolveInstance(it) ?: it }
        val match = coerced != null && isInstanceOfDescriptor(coerced, (node as TypeInsnNode).desc)
        frame.pushInt(if (match) 1 else 0)
      }
      MULTIANEWARRAY -> notImplemented("MULTIANEWARRAY", "nested array allocation")

      // ─── Array element access ────────────────────────────────────────────
      IALOAD, BALOAD, CALOAD, SALOAD -> {
        val idx = frame.popInt()
        val arr = frame.popRef() ?: throw NullPointerException("array load on null")
        frame.pushInt(arrayLoadIntFamily(arr, idx, op))
      }
      LALOAD -> {
        val idx = frame.popInt()
        val arr = frame.popRef() as? LongArray ?: throw NullPointerException("LALOAD on null")
        frame.pushLong(arr[idx])
      }
      FALOAD -> {
        val idx = frame.popInt()
        val arr = frame.popRef() as? FloatArray ?: throw NullPointerException("FALOAD on null")
        frame.pushFloat(arr[idx])
      }
      DALOAD -> {
        val idx = frame.popInt()
        val arr = frame.popRef() as? DoubleArray ?: throw NullPointerException("DALOAD on null")
        frame.pushDouble(arr[idx])
      }
      AALOAD -> {
        val idx = frame.popInt()
        val arr = frame.popRef() as? Array<*> ?: throw NullPointerException("AALOAD on null")
        frame.pushRef(arr[idx])
      }
      IASTORE, BASTORE, CASTORE, SASTORE -> {
        val v = frame.popInt()
        val idx = frame.popInt()
        val arr = frame.popRef()
          ?: throw NullPointerException("array store on null")
        arrayStoreIntFamily(arr, idx, v, op)
      }
      LASTORE -> {
        val v = frame.popLong()
        val idx = frame.popInt()
        val arr = frame.popRef() as? LongArray ?: throw NullPointerException("LASTORE on null")
        arr[idx] = v
      }
      FASTORE -> {
        val v = frame.popFloat()
        val idx = frame.popInt()
        val arr = frame.popRef() as? FloatArray ?: throw NullPointerException("FASTORE on null")
        arr[idx] = v
      }
      DASTORE -> {
        val v = frame.popDouble()
        val idx = frame.popInt()
        val arr = frame.popRef() as? DoubleArray ?: throw NullPointerException("DASTORE on null")
        arr[idx] = v
      }
      AASTORE -> {
        val v = frame.popRef()
        val idx = frame.popInt()

        // JVMS 6.5 aastore: the JVM's own element-type check throws ArrayStoreException for an
        // incompatible value; the unchecked cast is fine because Object[] subsumes any Array<T?>.
        @Suppress("UNCHECKED_CAST")
        val arr = frame.popRef() as? Array<Any?> ?: throw NullPointerException("AASTORE on null")
        // An interpreter carrier cannot be stored into a typed array: ART checks the element type
        // on every `aastore` (a `Flow[]` built for `combine(...)`, for example), so convert it like
        // every other interpreter-to-ART boundary. Only when the destination rejects the value; if
        // the converted proxy cannot satisfy the component type either, ART still throws.
        arr[idx] = if (v is InterpreterInstance && !arr.javaClass.componentType.isInstance(v)) {
          coerceForArtBoundary(v)
        } else {
          v
        }
      }

      // ─── Stack manipulation ──────────────────────────────────────────────
      POP -> frame.pop1()
      POP2 -> frame.pop2()
      DUP -> frame.dup()
      DUP_X1 -> frame.dupX1()
      DUP_X2 -> frame.dupX2()
      DUP2 -> frame.dup2()
      DUP2_X1 -> frame.dup2X1()
      DUP2_X2 -> frame.dup2X2()
      SWAP -> frame.swap()

      // ─── Returns ─────────────────────────────────────────────────────────
      RETURN -> throw InterpreterReturnSignal(Unit)
      IRETURN -> throw InterpreterReturnSignal(frame.popInt())
      LRETURN -> throw InterpreterReturnSignal(frame.popLong())
      FRETURN -> throw InterpreterReturnSignal(frame.popFloat())
      DRETURN -> throw InterpreterReturnSignal(frame.popDouble())
      ARETURN -> throw InterpreterReturnSignal(frame.popRef())

      // ─── Exception ───────────────────────────────────────────────────────
      ATHROW -> {
        val thrown = frame.popRef() as? Throwable ?: throw NullPointerException("ATHROW with null")
        throw thrown
      }

      // ─── Synchronization ─────────────────────────────────────────────────
      // `synchronized(obj) { body }` compiles to MONITORENTER/MONITOREXIT plus a synthetic handler
      // that releases the monitor and rethrows. ExceptionTable walks that handler like any other,
      // so unwinding needs no extra logic here.
      MONITORENTER -> {
        val obj = frame.popRef() ?: throw NullPointerException("MONITORENTER on null")
        MonitorTable.enter(obj)
      }
      MONITOREXIT -> {
        val obj = frame.popRef() ?: throw NullPointerException("MONITOREXIT on null")
        MonitorTable.exit(obj)
      }

      else -> internalError("unsupported opcode $op at instruction ${node.javaClass.simpleName}")
    }
    return node.next
  }

  // ─── Helpers ───────────────────────────────────────────────────────────────

  private fun pushLdc(frame: Frame, value: Any?) {
    when (value) {
      is Int -> frame.pushInt(value)
      is Long -> frame.pushLong(value)
      is Float -> frame.pushFloat(value)
      is Double -> frame.pushDouble(value)
      is String -> frame.pushRef(value)
      // `LDC <classref>`: a class literal (`Foo::class.java`, a reified `T::class`), resolved to
      // the ART-loaded class; interpreted user classes also have an ART class.
      is Type -> when (value.sort) {
        Type.OBJECT -> frame.pushRef(artBridge.loadArtClass(value.internalName))
        Type.ARRAY -> frame.pushRef(artBridge.loadArtClass(value.descriptor))
        else -> notImplemented(
          "LDC of $value-sort Type",
          "primitive/method-type class literals (e.g. int.class) — rare in Kotlin user code",
        )
      }
      // Handle / ConstantDynamic: not seen in user code.
      else -> notImplemented("LDC of ${value?.javaClass?.name ?: "null"}", "— non-trivial constant pool")
    }
  }

  private fun loadArgsIntoLocals(method: MethodNode, args: Array<Any?>, frame: Frame) {
    val isStatic = (method.access and 0x0008) != 0
    val params = Descriptors.parseParameterDescriptors(method.desc)

    var localIndex = 0
    var argIndex = 0
    if (!isStatic) {
      // `this` goes into local 0 by reference, never a copy. For a coroutine's `invokeSuspend`,
      // args[0] is the live state machine whose `label` and spilled fields the body reads and
      // writes through getfield/putfield; a copy would restart every resume from `label = 0`.
      frame.setLocalRef(0, args[argIndex++])
      localIndex = 1
    }
    for (p in params) {
      // A value-class parameter is erased to its underlying type, but the dispatch stub's
      // `arrayOf(...)` boxes it (`Color.box-impl(j)`), so unbox it back for primitive slots.
      val raw = args[argIndex++]
      val arg = if (p[0] != 'L' && p[0] != '[') unwrapValueClassBox(raw) else raw
      when (p[0]) {
        'B', 'S', 'I', 'C', 'Z' -> {
          // Probe `Char` first: a boxed char is a `java.lang.Character`, neither a `Number` nor a
          // `Boolean`, and would otherwise be bound as 0. Same order as `pushReturnValue`.
          val v = (arg as? Char)?.code
            ?: (arg as? Number)?.toInt()
            ?: ((arg as? Boolean)?.let { if (it) 1 else 0 } ?: 0)
          frame.setLocalInt(localIndex, v)
          localIndex += 1
        }
        'J' -> {
          frame.setLocalLong(localIndex, (arg as Number).toLong())
          localIndex += 2
        }
        'F' -> {
          frame.setLocalFloat(localIndex, (arg as Number).toFloat())
          localIndex += 1
        }
        'D' -> {
          frame.setLocalDouble(localIndex, (arg as Number).toDouble())
          localIndex += 2
        }
        'L', '[' -> {
          frame.setLocalRef(localIndex, arg)
          localIndex += 1
        }
        else -> internalError("bad descriptor char '${p[0]}' in ${method.desc}")
      }
    }
  }

  /**
   * Unwraps a boxed `@JvmInline value class` instance (its class declares `unbox-impl()`) to the
   * underlying value, recursively (`Color` to `ULong` to `Long`). Returns anything else unchanged.
   */
  private fun unwrapValueClassBox(v: Any?): Any? {
    if (v == null || v is Number || v is Boolean || v is Char) return v
    val cls = v.javaClass
    val m = unboxImplCache.getOrPut(cls) {
      runCatching { cls.getDeclaredMethod("unbox-impl").apply { isAccessible = true } }.getOrNull() ?: NO_UNBOX_SENTINEL
    }
    if (m === NO_UNBOX_SENTINEL) return v
    return unwrapValueClassBox(m.invoke(v))
  }

  private val unboxImplCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method>()
  private val NO_UNBOX_SENTINEL: java.lang.reflect.Method = Any::class.java.getMethod("hashCode")

  private fun invokeWithReceiver(node: MethodInsnNode, method: MethodNode, frame: Frame, opcode: Int) {
    val parsed = Descriptors.parsed(node.desc)
    val args = popArgsBoxed(parsed.params, frame)
    if (composeStaticArgsAreVoid) voidStaticComposeParamStates(parsed.params, args, thisParams = 1)
    val receiver = frame.popRef() ?: throw NullPointerException(
      "invoke ${node.owner}.${node.name}${node.desc} on null receiver",
    )
    // The same repair for a composable lambda invoked through an erased
    // `FunctionN.invoke(Object...)` bridge, gated on the receiver being a `ComposableLambda`; see
    // [voidStaticComposeLambdaParamStates].
    if (composeStaticArgsAreVoid && node.name == "invoke" && isComposableLambda(receiver)) {
      repairComposableLambdaChanged(parsed.params, args)
    }
    // Hot-reload `remember {}` slot handling. `remember { f() }` lowers to
    // `tmp = rememberedValue(); if (tmp === Empty || invalid) { v = f(); updateRememberedValue(v) }`.
    //  - Re-init (the ordinal changed): `rememberedValue()` returns Empty, so `f()` re-runs.
    //  - Restore (the group is being re-created and the ordinal did not change): the recorded old
    //    value replaces `v` in `updateRememberedValue`, so the re-inserted slot keeps it (this pass
    //    still uses the fresh `v`).
    //  - Record: each value by ordinal, for the next structural reload.
    // Inactive unless the frame was armed for it.
    if (node.owner == COMPOSER_INTERNAL_NAME &&
      (frame.cacheReinitOrdinals != null || frame.cacheRestoreByKey != null || frame.recordedCacheValues != null)
    ) {
      // Resolve the instance's composite key hash once, inside the group (where it is meaningful),
      // and pick its restore array; no recorded entry means a fresh recompute.
      if (frame.cacheInstanceKey == UNRESOLVED_CACHE_INSTANCE_KEY &&
        (node.name == REMEMBERED_VALUE_NAME || node.name == UPDATE_REMEMBERED_VALUE_NAME)
      ) {
        val instKey = composerCompositeKeyHash(receiver)
        frame.cacheInstanceKey = instKey
        frame.cacheRestoreByKey?.let { byKey ->
          // Skipped when this reload changed a body's shape; see [hotReloadSkipCacheRestore].
          if (!hotReloadSkipCacheRestore) {
            val rvSize = rememberedValueOrdinals(method).size
            // Size guard: an inserted or removed `remember {}` shifts ordinals.
            frame.cacheRestoreValues = byKey[instKey]?.takeIf { it.size == rvSize }
          }
        }
      }
      if (node.name == REMEMBERED_VALUE_NAME && node.desc == "()Ljava/lang/Object;") {
        val ord = rememberedValueOrdinals(method)[node]
        if (ord != null) {
          // Always call the real `rememberedValue()`: it advances the slot cursor, and
          // `updateRememberedValue` then writes the slot it just passed. Returning Empty without
          // advancing would desync the slot table. For a re-init ordinal, push Empty instead of its
          // result so the factory re-runs.
          val real = invokeArtOrIgnoreUnknown(opcode, node.owner, node.name, node.desc, receiver, args, parsed.returnDesc)
          val reinit = frame.cacheReinitOrdinals?.contains(ord) == true
          val empty = if (reinit) composerEmptySentinel() else null
          val toPush = if (reinit && empty != null) empty else real
          frame.recordedCacheValues?.let { if (ord < it.size) it[ord] = toPush }
          frame.pushRef(toPush)
          return
        }
      } else if (node.name == UPDATE_REMEMBERED_VALUE_NAME && node.desc == "(Ljava/lang/Object;)V") {
        val ord = updateRememberedValueOrdinals(method)[node]
        val restoreVals = frame.cacheRestoreValues
        if (ord != null && restoreVals != null && ord < restoreVals.size) {
          val old = restoreVals[ord]
          val empty = composerEmptySentinel()
          if (old != null && old !== empty && frame.cacheReinitOrdinals?.contains(ord) != true) {
            val inserting = runCatching {
              invokeArtOrIgnoreUnknown(INVOKEINTERFACE, COMPOSER_INTERNAL_NAME, "getInserting", "()Z", receiver, emptyArray(), "Z") as? Boolean
            }.getOrNull() == true
            if (inserting) {
              invokeArtOrIgnoreUnknown(opcode, node.owner, node.name, node.desc, receiver, arrayOf<Any?>(old), parsed.returnDesc)
              frame.recordedCacheValues?.let { if (ord < it.size) it[ord] = old }
              return // void
            }
          }
        }
        if (ord != null) frame.recordedCacheValues?.let { if (ord < it.size) it[ord] = args.getOrNull(0) }
        // fall through to the normal `updateRememberedValue(args[0])` below
      }
    }
    // Constructor interception for re-pushed DEX-resident classes: run the reloaded `<init>` body
    // against the ART instance instead of ART's stale `<init>`, so changed default arguments and
    // field initializers (a theme's `data class` colours, for example) take effect. The instance is
    // allocated with Unsafe so ART's `<init>` never runs; PUTFIELDs go to the real ART fields, so
    // `instanceof`, `javaClass` and equals/hashCode behave normally.
    //
    // Two entry points: an UninitializedToken receiver (a direct NEW + `<init>`: allocate, replace
    // the token, run the body), or a real instance (a `this(...)` delegation inside an interpreted
    // `<init>`: run against it). Only for `java/lang/Object` superclasses; anything richer falls
    // back to ART's `<init>` below.
    if (opcode == INVOKESPECIAL && node.name == "<init>") {
      val ic = classTable.findInterpretedClass(node.owner)
      // The constructor body: the sibling's own `<init>`, or, for data classes (whose `<init>` the
      // build keeps out of the `_INTERP` sibling), the static helper `hotswanInit` taking the
      // receiver first, `(L<owner>;<ctorArgs>)V`. `node.desc` already ends in `)V`, so only the
      // receiver is prepended. Which form matched matters for the shell-collision guard below.
      val siblingInitCtor = ic?.findDeclaredMethod(node.name + node.desc)
      val interpCtor = siblingInitCtor
        ?: ic?.findDeclaredMethod(
          CTOR_STATIC_HELPER_NAME + "(L" + node.owner + ";" + node.desc.removePrefix("("),
        )
      // Shell-collision guard. The `_INTERP` shell always has a trivial `<init>()V`; when the real
      // class also has a no-arg constructor, that shell constructor is what resolves, and running
      // it on a real ART instance would leave every constructor-initialised field null (a DI-built
      // ViewModel's state, for example). So when the resolved constructor is the sibling's own
      // `<init>` (not the `hotswanInit` helper), its body is the trivial shell, and the ART class
      // has a non-`Object` superclass, use ART's native `<init>` instead.
      val shellCtorCannotInitRealInstance =
        interpCtor != null &&
          interpCtor === siblingInitCtor &&
          isTrivialShellCtor(interpCtor) &&
          ic != null &&
          ic.absentFromArt != true &&
          run {
            val artSuper = runCatching { artBridge.loadArtClass(node.owner).superclass }.getOrNull()
            artSuper != null && artSuper != java.lang.Object::class.java
          }
      if (ic != null && interpCtor != null &&
        !shellCtorCannotInitRealInstance &&
        ic.absentFromArt != true &&
        ic.superName == "java/lang/Object"
      ) {
        val instance: Any = when (receiver) {
          is UninitializedToken -> {
            val artClass = artBridge.loadArtClass(node.owner)
            val inst = UnsafeAccess.unsafe.allocateInstance(artClass)
            frame.replaceAllRefs(receiver, inst)
            inst
          }
          null -> internalError("INVOKESPECIAL <init> ${node.owner}.${node.desc} with null receiver")
          else -> receiver
        }
        ensureClassInitialized(ic)
        // Coerce carrier args (DEX-stripped lambdas implementing a SAM interface) to their ART
        // proxies: the body's PUTFIELD goes through reflection on a real ART instance, which
        // rejects a carrier.
        interpret(ic, interpCtor, prependReceiver(instance, coerceArgsForArt(args)))
        if (receiver is UninitializedToken) rememberCoroutineBody(instance, ic)
        return
      }
      // Inside an intercepted `<init>`, `super.<init>()` is `Object.<init>()V` on an
      // Unsafe-allocated instance. Skip it (verifier-required but a no-op); routing it to
      // `Constructor.newInstance` would allocate a different object.
      if (node.owner == "java/lang/Object" && node.desc == "()V" &&
        receiver !is UninitializedToken && receiver !is InterpreterInstance && receiver != null
      ) {
        return
      }
    }
    if (opcode == INVOKESPECIAL && node.name == "<init>" && receiver is UninitializedToken) {
      // NEW + DUP + INVOKESPECIAL <init>: ArtBridge constructs the real instance, and every
      // reference to the token in this frame is replaced (JVMS guarantees the token lives only in
      // this frame). Carrier args are coerced to their ART proxies, since a raw carrier is not an
      // instance of the SAM parameter type.
      val realInstance = artBridge.invoke(opcode, node.owner, node.name, node.desc, null, coerceArgsForArt(args))
        ?: internalError("constructor ${node.owner}.${node.desc} returned null")
      frame.replaceAllRefs(receiver, realInstance)
      classTable.findInterpretedClass(node.owner)?.let { rememberCoroutineBody(realInstance, it) }
      // <init> descriptor returns void; nothing to push.
      return
    }
    // Interpreter-resident instance (allocated by NEW above). INVOKEVIRTUAL / INVOKEINTERFACE
    // dispatch on the carrier's own class (its runtime class); INVOKESPECIAL on the declared owner,
    // as the opcode requires. `<init>` is handled first.
    if (receiver is InterpreterInstance) {
      if (opcode == INVOKESPECIAL && node.name == "<init>") {
        val superIc = classTable.findInterpretedClass(node.owner)
        if (superIc != null) {
          // Chained interpreted constructor: the sibling carries the real `<init><desc>`.
          val directCtor = superIc.findDeclaredMethod(node.name + node.desc)
          if (directCtor != null) {
            ensureClassInitialized(superIc)
            interpret(superIc, directCtor, prependReceiver(receiver, args))
            return
          }
          // A brand-new class added by a reload (absent from ART, so NEW allocated a carrier): its
          // constructor bodies ship as static `hotswanInit` helpers `(L<owner>;<ctorArgs>)V`, one
          // per constructor shape (primary and synthetic `$default` forms). Run the helper with the
          // carrier as `self`; its PUTFIELDs land in the carrier's `fields` map.
          val helperKey =
            CTOR_STATIC_HELPER_NAME + "(L" + node.owner + ";" + node.desc.removePrefix("(")
          val helper = superIc.findDeclaredMethod(helperKey)
          if (helper != null) {
            ensureClassInitialized(superIc)
            // Pass args uncoerced: the helper runs fully interpreted against the carrier, and a
            // carrier argument of another brand-new class must stay a carrier so its GETFIELDs read
            // `arg.fields`; coercing it would send them to ART, where the class does not exist.
            interpret(superIc, helper, prependReceiver(receiver, args))
            return
          }
          internalError("interp <init>: ${node.owner}.${node.desc} not in methodTable")
        } else {
          // ART-superclass constructor: it cannot run on a carrier, but a few arguments the super
          // would record are stashed so the carrier can answer the matching accessors later:
          //  - `CallableReference` / `FunctionReference*`: the bound receiver of `obj::method` ->
          //    "receiver";
          //  - `ContinuationImpl` (every `SuspendLambda`): the completion `Continuation`, which
          //    `getContext()` and `resumeWith()` need when ART drives a stripped suspend lambda ->
          //    "completion" (see dispatchOnInterpreterInstance);
          //  - `Enum.<init>(String, int)` for a brand-new interpreter-only enum ->
          //    "name"/"ordinal".
          val params = Descriptors.parseParameterDescriptors(node.desc)
          if (node.owner == "java/lang/Enum" && node.desc == "(Ljava/lang/String;I)V") {
            receiver.fields["name"] = args[0]
            receiver.fields["ordinal"] = args[1]
          } else {
            params.indexOfFirst { it == "Ljava/lang/Object;" }.let { i -> if (i in args.indices) receiver.fields["receiver"] = args[i] }
          }
          params.indexOfFirst { it == "Lkotlin/coroutines/Continuation;" }.let { i ->
            if (i in args.indices && args[i] != null) receiver.fields["completion"] = args[i]
          }
        }
        return // <init> is void
      }
      val nameAndDesc = node.name + node.desc
      pushReturnValue(
        parsed.returnDesc,
        if (opcode == INVOKESPECIAL) {
          // `super.foo()`, `Iface.super.foo()` or a private call: resolve on the declared owner. A
          // walk starting at the receiver's class would find the override that issued the call and
          // recurse until `StackOverflowError`.
          dispatchSpecialOnInterpreterInstance(receiver, node.owner, nameAndDesc, args)
        } else {
          dispatchOnInterpreterInstance(receiver, nameAndDesc, args)
        },
        frame,
      )
      return
    }
    // `clone()` on an interpreter-only array carrier (a brand-new enum's `values()` does
    // `GETSTATIC $VALUES; INVOKEVIRTUAL [L<Enum>;.clone(); CHECKCAST`): ART has no `[L<Enum>;`, so
    // clone the `Object[]` natively and copy the tag.
    if (opcode == INVOKEVIRTUAL &&
      node.name == "clone" &&
      node.desc == "()Ljava/lang/Object;" &&
      receiver is Array<*>
    ) {
      val tag = interpArrayElementType[receiver]
      if (tag != null) {
        @Suppress("UNCHECKED_CAST")
        val cloned = (receiver as Array<Any?>).copyOf()
        interpArrayElementType[cloned] = tag
        frame.pushRef(cloned)
        return
      }
    }
    // Interpreter-resident dispatch with a super walk. INVOKEVIRTUAL / INVOKEINTERFACE resolve from
    // the receiver's runtime class first, so a subclass override wins (otherwise `shape.area()` on
    // a `Circle` would silently run `Shape.area`), then from the declared owner, because the
    // receiver's interpreted super chain can stop short of it. INVOKESPECIAL resolves on the
    // declared owner only. A method found nowhere falls through to ArtBridge, whose virtual lookup
    // on the receiver is itself correct dispatch.
    val receiverOwner = if (opcode == INVOKEVIRTUAL || opcode == INVOKEINTERFACE) {
      // `receiver` is non-null by construction (the pop above throws NPE on null).
      receiver.javaClass.name.replace('.', '/')
    } else {
      null // INVOKESPECIAL dispatches on the declared owner.
    }
    val resolved = receiverOwner
      ?.takeIf { it != node.owner }
      ?.let { classTable.findInterpretedClass(it) }
      ?.let { walkInterpreterDispatch(it, node.name + node.desc) }
      ?: classTable.findInterpretedClass(node.owner)
        ?.let { walkInterpreterDispatch(it, node.name + node.desc) }
    if (resolved != null) {
      val resolvedClass = resolved.first
      val resolvedMethod = if (node.name + node.desc == INVOKE_SUSPEND_NAME_DESC) {
        coroutineBodyFor(receiver, resolvedClass, resolved.second)
      } else {
        resolved.second
      }
      val callArgs = arrayOfNulls<Any>(args.size + 1).also {
        it[0] = receiver
        args.copyInto(it, destinationOffset = 1)
      }
      val result = interpret(resolvedClass, resolvedMethod, callArgs)
      pushReturnValue(parsed.returnDesc, result, frame)
      return
    }
    // Not declared along either interpreted chain: the method may live on an ART supertype.
    val returnDesc = parsed.returnDesc
    val result = invokeArtOrIgnoreUnknown(opcode, node.owner, node.name, node.desc, receiver, args, returnDesc)
    pushReturnValue(returnDesc, result, frame)
  }

  /**
   * True when [ctor] is the shell's trivial `<init>()V`: exactly
   * `ALOAD 0; INVOKESPECIAL java/lang/Object.<init>()V; RETURN` (metadata ignored). Anything else,
   * such as a PUTFIELD or another call, means real initialization, so the answer is `false`.
   */
  private fun isTrivialShellCtor(ctor: MethodNode): Boolean {
    if (ctor.name != "<init>") return false
    var sawObjectSuperInit = false
    var insn: AbstractInsnNode? = ctor.instructions.first
    while (insn != null) {
      when (insn) {
        is org.objectweb.asm.tree.LabelNode,
        is org.objectweb.asm.tree.LineNumberNode,
        is org.objectweb.asm.tree.FrameNode,
        -> { /* metadata: ignore */ }
        is VarInsnNode -> {
          // The only permitted variable access is `ALOAD 0` (loading `this`
          // as the receiver of the super `<init>` call).
          if (insn.opcode != ALOAD || insn.`var` != 0) return false
        }
        is MethodInsnNode -> {
          // Exactly one call: `INVOKESPECIAL java/lang/Object.<init>()V`.
          if (sawObjectSuperInit) return false
          if (insn.opcode != INVOKESPECIAL ||
            insn.owner != "java/lang/Object" ||
            insn.name != "<init>" ||
            insn.desc != "()V"
          ) {
            return false
          }
          sawObjectSuperInit = true
        }
        is InsnNode -> {
          // Only a plain `RETURN` (void) is allowed as a bare instruction.
          if (insn.opcode != RETURN) return false
        }
        else -> return false // PUTFIELD, LDC, any other insn ⇒ not a shell
      }
      insn = insn.next
    }
    return sawObjectSuperInit
  }

  /**
   * Entry point for a `super.foo(...)` call the IR rewrite folded into the dispatch facade with a
   * `"super#<owner>#<name+desc>"` key (the `_INTERP` sibling extends `Any`, so a raw
   * `invokespecial` to the real super would not verify). Dispatches on the declared owner with no
   * virtual re-dispatch: interprets the method if it resolves along that class's interpreted super
   * chain (the sibling holds the original body, so there is no recursion), otherwise calls ART with
   * a true `findSpecial`; a virtual handle would re-dispatch to the rewritten override and recurse
   * forever.
   */
  internal fun dispatchSuperCall(
    ownerInternalName: String,
    name: String,
    desc: String,
    receiver: Any?,
    args: Array<Any?>,
  ): Any? {
    val nonNullReceiver = receiver ?: throw NullPointerException(
      "super#$ownerInternalName.$name$desc on null receiver",
    )
    classTable.findInterpretedClass(ownerInternalName)?.let { declared ->
      walkInterpreterDispatch(declared, name + desc)?.let { (resolvedClass, resolvedMethod) ->
        val callArgs = arrayOfNulls<Any>(args.size + 1).also {
          it[0] = nonNullReceiver
          args.copyInto(it, destinationOffset = 1)
        }
        val bound = ValueClassCoercion.bindStubArgs(name + desc, resolvedMethod, callArgs)
        // The interpreted body's `RETURN` already yields `Unit` for a void method.
        return boxSuperReturn(desc, resolvedMethod.desc, interpret(resolvedClass, resolvedMethod, bound))
      }
      // Declared along an interpreted super chain but not found: an ART supertype above it must
      // satisfy it.
    }
    // A carrier is not an ART instance, so `findSpecial` would bind against `InterpreterInstance`
    // and throw `NoSuchMethodError`. Resolve it the way a raw INVOKESPECIAL on a carrier does, so
    // the folded and raw routes agree. Void calls still return `Unit`.
    if (nonNullReceiver is InterpreterInstance) {
      val viaCarrier = dispatchSpecialOnInterpreterInstance(nonNullReceiver, ownerInternalName, name + desc, args)
      return if (desc.endsWith(")V")) Unit else viaCarrier
    }
    val result = artBridge.invoke(INVOKESPECIAL, ownerInternalName, name, desc, nonNullReceiver, args)
    // A void super call returns `null` from `invokeWithArguments`; the rewritten caller would
    // coerce that to `Unit` and throw, so return `Unit` (as `pushReturnValue` does for 'V').
    return if (desc.endsWith(")V")) Unit else result
  }

  /**
   * Boxes an interpreted super call's [value] into the value class its `super#` key [keyDesc]
   * returns. The key is pre-`InlineClassLowering` and its stub casts the result `as ItemId`, as it
   * does for the ART route, whose `ReflectionArtBridge.maybeBoxReturn` boxes the same way; the
   * post-lowering body [methodDesc] returns the underlying value.
   */
  private fun boxSuperReturn(keyDesc: String, methodDesc: String, value: Any?): Any? {
    if (value == null) return null
    val keyRet = Descriptors.returnDescriptor(keyDesc)
    if (keyRet == Descriptors.returnDescriptor(methodDesc) || !keyRet.startsWith("L")) return value
    val expected = runCatching { artBridge.loadArtClass(keyRet.substring(1, keyRet.length - 1)) }.getOrNull()
      ?: return value
    return ValueClassCoercion.boxReturnFor(value, expected)
  }

  /**
   * Walks the superName chain from [start] for a method matching [nameAndDesc], returning the
   * resolving class and method, or null once the chain reaches a class that is not interpreted (the
   * caller then falls back to ArtBridge).
   */
  private fun walkInterpreterDispatch(
    start: InterpretedClass,
    nameAndDesc: String,
  ): Pair<InterpretedClass, MethodNode>? {
    var current: InterpretedClass? = start
    while (current != null) {
      current.findDeclaredMethod(nameAndDesc)?.let { return current to it }
      val superName = current.superName ?: return null
      current = classTable.findInterpretedClass(superName)
    }
    return null
  }

  /**
   * Coerces a return value to the boxed type its descriptor implies. `IRETURN` always yields an
   * `Int`, but a `Z`/`B`/`S`/`C` method must return `Boolean`/`Byte`/`Short`/`Char`: the dispatch
   * stub casts (`as Boolean`), and an interpreted caller's `pushReturnValue` expects the declared
   * type.
   */
  private fun coerceReturnToDescriptor(value: Any?, methodDesc: String): Any? {
    val retIdx = methodDesc.lastIndexOf(')') + 1
    if (retIdx <= 0 || retIdx >= methodDesc.length) return value
    return when (methodDesc[retIdx]) {
      'Z' -> (value as? Number)?.let { it.toInt() != 0 } ?: value
      'B' -> (value as? Number)?.toByte() ?: value
      'S' -> (value as? Number)?.toShort() ?: value
      'C' -> (value as? Number)?.let { Char(it.toInt() and 0xFFFF) } ?: value
      else -> value
    }
  }

  /** Build `[receiver, *args]` for an instance-method [interpret] call. */
  private fun prependReceiver(receiver: Any?, args: Array<Any?>): Array<Any?> =
    arrayOfNulls<Any>(args.size + 1).also {
      it[0] = receiver
      args.copyInto(it, destinationOffset = 1)
    }

  /**
   * Whether [ic]'s immediate ART supertype is a Kotlin property-reference base
   * (`PropertyReferenceN(Impl)` or `MutablePropertyReferenceN(Impl)`); see
   * [dispatchInterpreterInstanceMiss].
   */
  private fun isPropertyReferenceClass(ic: InterpretedClass): Boolean {
    val sup = ic.superName ?: return false
    return sup.startsWith("kotlin/jvm/internal/PropertyReference") ||
      sup.startsWith("kotlin/jvm/internal/MutablePropertyReference")
  }

  /**
   * Dispatches [nameAndDesc] on an [InterpreterInstance] with receiver-class semantics (walking its
   * class's interpreted super chain). Used for interpreted INVOKEVIRTUAL/INVOKEINTERFACE on a
   * carrier and for ART calls into the carrier's [InterpreterInstance.toArtProxy] proxy. Misses go
   * to [dispatchInterpreterInstanceMiss].
   */
  internal fun dispatchOnInterpreterInstance(
    inst: InterpreterInstance,
    nameAndDesc: String,
    args: Array<Any?>,
  ): Any? {
    // `invokeSuspend` is the exception: a live coroutine resumes on the body it suspended in, never
    // on one a reload swapped in; see [resolvePinnedInvokeSuspend].
    val resolved = if (nameAndDesc == INVOKE_SUSPEND_NAME_DESC) {
      resolvePinnedInvokeSuspend(inst)
    } else {
      walkInterpreterDispatch(inst.ic, nameAndDesc)
    }
    resolved?.let { (resolvedClass, method) ->
      ensureClassInitialized(resolvedClass)
      return interpret(resolvedClass, method, prependReceiver(inst, args))
    }
    return dispatchInterpreterInstanceMiss(inst, nameAndDesc, args)
  }

  /**
   * `invokeSuspend(Object)Object` for [inst], pinned to the body version its coroutine started on:
   * resolved once, cached on the carrier, and reused for every later resume even after a reload
   * replaced the method table. A suspended coroutine's `label` state only means something to the
   * body that wrote it; the new body would throw "call to 'resume' before 'invoke' with coroutine".
   * See [InterpreterInstance.pinnedInvokeSuspend]. Double-checked under the carrier's monitor, so
   * racing first resumes cannot pin different versions.
   */
  private fun resolvePinnedInvokeSuspend(inst: InterpreterInstance): Pair<InterpretedClass, MethodNode>? {
    inst.pinnedInvokeSuspend?.let { return it }
    synchronized(inst) {
      inst.pinnedInvokeSuspend?.let { return it }
      val resolved = walkInterpreterDispatch(inst.ic, INVOKE_SUSPEND_NAME_DESC) ?: return null
      inst.pinnedInvokeSuspend = resolved
      return resolved
    }
  }

  /**
   * The fallbacks after a carrier's method-table walk missed: the property-reference bridge, the
   * stdlib carrier shapes (`Lambda`, `Continuation`, `CallableReference`, `Enum`), platform
   * supertype defaults, then a loud failure. Separate so [dispatchSpecialOnInterpreterInstance] can
   * use it without the receiver-rooted walk, which would turn `super.foo()` into infinite
   * recursion.
   */
  private fun dispatchInterpreterInstanceMiss(
    inst: InterpreterInstance,
    nameAndDesc: String,
    args: Array<Any?>,
  ): Any? {
    // `Foo::bar` compiles to a `PropertyReferenceNImpl` subclass that overrides `get(...)` but not
    // `invoke(...)`; the `invoke -> get` bridge lives on the ART base class, which the interpreted
    // walk never reaches. So route `FunctionN.invoke(...)` on such a reference to `get(...)`.
    if (nameAndDesc.startsWith("invoke(") && isPropertyReferenceClass(inst.ic)) {
      val getDesc = "get" + nameAndDesc.substring("invoke".length)
      walkInterpreterDispatch(inst.ic, getDesc)?.let { (resolvedClass, method) ->
        ensureClassInitialized(resolvedClass)
        return interpret(resolvedClass, method, prependReceiver(inst, args))
      }
    }

    // Not found among interpreted classes, so an ART supertype method. Handle the harmless common
    // cases; surface anything else (e.g. a real missing override).
    return when (nameAndDesc) {
      // A brand-new interpreter-only enum: `name`/`ordinal` were stashed by its `Enum.<init>`, and
      // `toString()` defaults to the name. Non-enum carriers fall back to the defaults.
      "name()Ljava/lang/String;" -> inst.fields["name"] as? String ?: inst.toString()
      "ordinal()I" -> inst.fields["ordinal"] as? Int ?: 0
      "toString()Ljava/lang/String;" -> inst.fields["name"] as? String ?: inst.toString()
      "hashCode()I" -> System.identityHashCode(inst)
      "equals(Ljava/lang/Object;)Z" -> inst === args.getOrNull(0)
      "getArity()I" -> {
        // kotlin.jvm.internal.Lambda stores arity; we don't model it precisely, derive
        // it from the (single) FunctionN interface the class declares.
        inst.ic.interfaces.firstNotNullOfOrNull { fn ->
          Regex("^kotlin/jvm/functions/Function(\\d+)$").find(fn)?.groupValues?.get(1)?.toIntOrNull()
        } ?: 0
      }
      // `CallableReference.getReceiver()`: the bound receiver of `obj::method`, stashed at
      // construction.
      "getReceiver()Ljava/lang/Object;" -> inst.fields["receiver"]
      // Continuation methods for a suspend-lambda carrier; its `completion` was stashed at
      // construction, and its `invokeSuspend` body is interpreted.
      "getContext()Lkotlin/coroutines/CoroutineContext;" -> contextOfCompletion(inst)
      "getCallerFrame()Lkotlin/coroutines/jvm/internal/CoroutineStackFrame;" ->
        when (val c = inst.fields["completion"]) {
          is kotlin.coroutines.jvm.internal.CoroutineStackFrame -> c
          is InterpreterInstance -> c.toArtProxy({ transitiveArtInterfacesOf(c.ic) }, ::artProxyDispatch)
            as? kotlin.coroutines.jvm.internal.CoroutineStackFrame
          else -> null
        }
      "getStackTraceElement()Ljava/lang/StackTraceElement;" -> null
      "resumeWith(Ljava/lang/Object;)V" -> {
        driveContinuationResume(inst, args.getOrNull(0))
        Unit
      }
      "intercepted()Lkotlin/coroutines/Continuation;" -> inst.toArtProxy({ transitiveArtInterfacesOf(inst.ic) }, ::artProxyDispatch)
      "releaseIntercepted()V" -> Unit
      else -> {
        // A non-abstract method declared by a platform interface the carrier implements, such as an
        // API-level default (`onActivityPreCreated`) an anonymous callback never overrode: answer
        // with the return type's default ([tryArtSupertypeDefault]). A genuinely missing user
        // override still fails loudly below.
        val resolved = tryArtSupertypeDefault(inst, nameAndDesc)
        if (resolved !== ART_SUPERTYPE_UNRESOLVED) {
          resolved
        } else {
          internalError(
            "interpreter-instance dispatch: ${inst.ic.internalName}.$nameAndDesc not in interp " +
              "methodTable and not a resolvable ART-supertype default method",
          )
        }
      }
    }
  }

  /** Sentinel: [tryArtSupertypeDefault] could not resolve a native ART default. */
  private val ART_SUPERTYPE_UNRESOLVED = Any()

  /**
   * Dispatches a non-`<init>` INVOKESPECIAL on a carrier: `super.foo(...)`, `Iface.super.foo(...)`,
   * or a private member call.
   *
   * Separate from [dispatchOnInterpreterInstance] because `invokespecial` resolves from the
   * declared owner and never re-dispatches to a more-derived override, which is the frame that
   * issued the call; a receiver-rooted walk would re-enter it forever. Most `super.` calls are
   * folded into [dispatchSuperCall] at build time; the raw opcode survives in property initializers
   * and in anonymous objects inside a constructor or `init` body.
   *
   * Resolution order:
   *  1. Declared owner is interpreted: walk from it (an interpreted superclass, an interpreted
   *     interface default, or the carrier's own private member).
   *  2. Declared owner is an ART interface with a `default` body: run it against the carrier's
   *     proxy through [InterfaceDefaultInvoker], which gives true `invokespecial` semantics (a
   *     plain `Method.invoke` on the proxy would dispatch virtually back into the handler).
   *  3. Anything else (an ART class super, an abstract declarer): no native body can bind to a
   *     carrier, so fall back to [dispatchInterpreterInstanceMiss].
   */
  private fun dispatchSpecialOnInterpreterInstance(
    inst: InterpreterInstance,
    ownerInternalName: String,
    nameAndDesc: String,
    args: Array<Any?>,
  ): Any? {
    classTable.findInterpretedClass(ownerInternalName)?.let { declared ->
      walkInterpreterDispatch(declared, nameAndDesc)?.let { (resolvedClass, method) ->
        ensureClassInitialized(resolvedClass)
        return interpret(resolvedClass, method, prependReceiver(inst, args))
      }
      // Declared along an interpreted chain but not found: an ART supertype must satisfy it.
    }
    val viaDefault = tryArtInterfaceSuperDefault(inst, ownerInternalName, nameAndDesc, args)
    if (viaDefault !== ART_SUPERTYPE_UNRESOLVED) return viaDefault
    return dispatchInterpreterInstanceMiss(inst, nameAndDesc, args)
  }

  /**
   * Runs the `default` body for [nameAndDesc] declared on ART interface [ownerInternalName] (or a
   * superinterface) against [inst]'s proxy with `invokespecial` semantics;
   * [ART_SUPERTYPE_UNRESOLVED] when there is no such body or the proxy does not implement its
   * interface. Only `default` methods qualify (static ones are never `invokespecial` targets;
   * abstract ones have no body). Exceptions propagate unwrapped. kotlinc names the direct supertype
   * as owner even when the body lives higher up, so the search walks superinterfaces
   * ([findInterfaceDefault]).
   */
  private fun tryArtInterfaceSuperDefault(
    inst: InterpreterInstance,
    ownerInternalName: String,
    nameAndDesc: String,
    args: Array<Any?>,
  ): Any? {
    val paren = nameAndDesc.indexOf('(')
    if (paren <= 0) return ART_SUPERTYPE_UNRESOLVED
    val mDesc = nameAndDesc.substring(paren)
    val owner = runCatching { artBridge.loadArtClass(ownerInternalName) }.getOrNull()
      ?: return ART_SUPERTYPE_UNRESOLVED
    val declared = findInterfaceDefault(owner, nameAndDesc) ?: return ART_SUPERTYPE_UNRESOLVED
    // The carrier's Proxy, not [coerceForArtBoundary]: for a suspend-continuation carrier that
    // returns the continuation bridge, which implements only the coroutine interfaces and would
    // fail the `isInstance` check below.
    val artSelf = inst.toArtProxy({ transitiveArtInterfacesOf(inst.ic) }, ::artProxyDispatch)
    // `unreflectSpecial` binds against the declaring interface. A carrier with no resolvable
    // interface crosses as an [InterpreterOpaqueHolder], fails here and degrades.
    if (!declared.declaringClass.isInstance(artSelf)) return ART_SUPERTYPE_UNRESOLVED
    return InterfaceDefaultInvoker.invoke(artSelf, declared, coerceArgsForArtWithDescriptor(mDesc, args))
  }

  /** Sentinel: [findInterfaceDefault] proved there is no `default` body for this signature. */
  private val NO_INTERFACE_DEFAULT = Any()

  /**
   * `(declared owner, name+desc)` to the resolved `default` method or [NO_INTERFACE_DEFAULT];
   * negative results are cached too. Such a call can fire on every pointer move during a scroll,
   * and the uncached lookup copies `getDeclaredMethods()` per interface. Keyed by `Class` identity,
   * so two class loaders cannot collide.
   */
  private val interfaceDefaultCache =
    java.util.concurrent.ConcurrentHashMap<Pair<Class<*>, String>, Any>()

  /** Cached breadth-first `default` lookup for [nameAndDesc] from [start] up its superinterfaces. */
  private fun findInterfaceDefault(start: Class<*>, nameAndDesc: String): java.lang.reflect.Method? {
    val resolved = interfaceDefaultCache.computeIfAbsent(start to nameAndDesc) {
      val paren = nameAndDesc.indexOf('(')
      searchInterfaceDefault(
        start,
        nameAndDesc.substring(0, paren),
        nameAndDesc.substring(paren),
      ) ?: NO_INTERFACE_DEFAULT
    }
    return resolved as? java.lang.reflect.Method
  }

  /**
   * Uncached resolution backing [findInterfaceDefault], following JVMS 5.4.3.3 and 5.4.3.4. Two
   * rules a naive "first match up the graph" gets wrong, both yielding a wrong value rather than a
   * failure:
   *  1. A concrete method on the declared class's chain outranks every interface default. It cannot
   *     run on a carrier, so its presence means "degrade" (null), never "run the interface body
   *     instead".
   *  2. The maximally-specific declarer wins, not the nearest. Breadth-first order follows
   *     `getInterfaces()` source order: for `interface X : A, B` with `B : A` overriding `f`, the
   *     JVM resolves `B.f` while a breadth-first walk reaches `A.f` first. So all candidates are
   *     collected and only those no other candidate overrides are kept; an ambiguity (several
   *     survivors) degrades.
   *
   * [start] may be an interface (`Iface.super.f()`) or a class (`super.f()` inherited from an
   * interface).
   */
  private fun searchInterfaceDefault(start: Class<*>, name: String, desc: String): java.lang.reflect.Method? {
    // A concrete method anywhere on the class chain wins, and cannot run on a carrier.
    var klass: Class<*>? = if (start.isInterface) null else start
    while (klass != null) {
      val concrete = klass.declaredMethods.any { dm ->
        dm.name == name &&
          !java.lang.reflect.Modifier.isStatic(dm.modifiers) &&
          !java.lang.reflect.Modifier.isAbstract(dm.modifiers) &&
          Type.getMethodDescriptor(dm) == desc
      }
      if (concrete) return null
      klass = klass.superclass
    }
    // Every `default` candidate in the superinterface closure.
    val candidates = ArrayList<java.lang.reflect.Method>()
    val queue = ArrayDeque<Class<*>>().apply { add(start) }
    val seen = HashSet<Class<*>>()
    while (queue.isNotEmpty()) {
      val c = queue.removeFirst()
      if (!seen.add(c)) continue
      if (c.isInterface) {
        c.declaredMethods.firstOrNull { dm ->
          dm.name == name && dm.isDefault && Type.getMethodDescriptor(dm) == desc
        }?.let { candidates.add(it) }
      } else {
        c.superclass?.let { queue.add(it) }
      }
      queue.addAll(c.interfaces)
    }
    if (candidates.size == 1) return candidates[0]
    // Keep only the maximally-specific declarers, and accept only an unambiguous winner.
    return candidates.filter { a ->
      candidates.none { b -> b !== a && a.declaringClass.isAssignableFrom(b.declaringClass) }
    }.singleOrNull()
  }

  /**
   * After a method-table miss on a carrier: if [nameAndDesc] is a non-abstract method declared by a
   * platform interface the carrier implements (`android/`, `androidx/`, `java/`, `javax/`,
   * `kotlin/`), answer with the return type's default value; otherwise [ART_SUPERTYPE_UNRESOLVED],
   * so a genuinely missing user override still fails loudly. Abstract platform methods are skipped:
   * an unoverridden one would not have compiled.
   *
   * Soft-degrading rather than running the real default body: calling the method on the carrier's
   * proxy would re-enter this dispatch and recurse forever, `InvocationHandler.invokeDefault` does
   * not exist on ART, and the methods reached here are back-compat defaults with empty bodies and
   * `void` returns (`ActivityLifecycleCallbacks.onActivityPreCreated` and similar listener
   * defaults), so the type default is correct. The INVOKESPECIAL path
   * ([tryArtInterfaceSuperDefault]) does run the body, because `super.foo()` must execute the
   * parent's code.
   */
  private fun tryArtSupertypeDefault(
    inst: InterpreterInstance,
    nameAndDesc: String,
  ): Any? {
    val paren = nameAndDesc.indexOf('(')
    if (paren <= 0) return ART_SUPERTYPE_UNRESOLVED
    val mName = nameAndDesc.substring(0, paren)
    val mDesc = nameAndDesc.substring(paren)
    for (iface in transitiveArtInterfacesOf(inst.ic)) {
      if (!isPlatformDeclarer(iface.name.replace('.', '/'))) continue
      val resolved = iface.declaredMethods.any { dm ->
        dm.name == mName &&
          !java.lang.reflect.Modifier.isAbstract(dm.modifiers) &&
          !java.lang.reflect.Modifier.isStatic(dm.modifiers) &&
          Type.getMethodDescriptor(dm) == mDesc
      }
      if (resolved) {
        val rparen = mDesc.lastIndexOf(')')
        val returnDesc = mDesc.substring(rparen + 1)
        return ArtBridgePolicy.defaultForReturnDescriptor(returnDesc)
      }
    }
    return ART_SUPERTYPE_UNRESOLVED
  }

  /** Platform and stdlib package roots whose default methods [tryArtSupertypeDefault] may soft-degrade. */
  private fun isPlatformDeclarer(internalName: String): Boolean =
    internalName.startsWith("android/") ||
      internalName.startsWith("androidx/") ||
      internalName.startsWith("java/") ||
      internalName.startsWith("javax/") ||
      internalName.startsWith("kotlin/")

  // ─── Suspend-lambda carrier support ────────────────────────────────────────
  // A suspend continuation whose class the build transform stripped from the DEX (a
  // `LaunchedEffect`, `launch { }` or `Flow.collect { }` body) is NEW-ed as an InterpreterInstance,
  // and ART drives it through its `Continuation` proxy (`getContext()`, `resumeWith(Result)`). This
  // emulates `BaseContinuationImpl`'s resume loop against the interpreted `invokeSuspend`; the
  // `Result` is passed through, since `invokeSuspend` itself calls `throwOnFailure`.

  /** `COROUTINE_SUSPENDED`, the sentinel `invokeSuspend` returns when it parks. */
  private val coroutineSuspendedSentinel: Any by lazy {
    artBridge.invoke(
      INVOKESTATIC, "kotlin/coroutines/intrinsics/IntrinsicsKt", "getCOROUTINE_SUSPENDED",
      "()Ljava/lang/Object;", null, emptyArray(),
    ) ?: internalError("COROUTINE_SUSPENDED resolved to null")
  }

  /**
   * The `completion` a suspend-lambda carrier stashed at construction: an ART `Continuation`, or
   * another carrier when the parent suspend frame is also interpreted. Callers handle both.
   */
  private fun rawCompletionOf(inst: InterpreterInstance): Any =
    inst.fields["completion"]
      ?: internalError(
        "suspend-lambda carrier ${inst.ic.internalName} has no stashed `completion` Continuation " +
          "(was its <init> not interpreted, or was <init> called with a null completion?)",
      )

  /**
   * `Continuation.getContext()` for a suspend-lambda carrier, delegated to its completion (read
   * directly, or through carrier dispatch when the completion is itself a carrier).
   */
  private fun contextOfCompletion(inst: InterpreterInstance): kotlin.coroutines.CoroutineContext =
    when (val c = rawCompletionOf(inst)) {
      is InterpreterInstance ->
        dispatchOnInterpreterInstance(c, "getContext()Lkotlin/coroutines/CoroutineContext;", emptyArray())
          as kotlin.coroutines.CoroutineContext
      is kotlin.coroutines.Continuation<*> -> c.context
      else -> internalError("carrier ${inst.ic.internalName} completion is neither a Continuation nor an InterpreterInstance: ${c::class.java}")
    }

  /** Emulates `BaseContinuationImpl.resumeWith` for an InterpreterInstance suspend-lambda carrier chain. */
  private fun driveContinuationResume(start: InterpreterInstance, initialResult: Any?) {
    var current: InterpreterInstance = start
    var param: Any? = initialResult // a boxed kotlin.Result<Any?>
    while (true) {
      // Pinned like the bridge path: resume on the body the coroutine suspended in.
      val invokeSuspend = resolvePinnedInvokeSuspend(current)
        ?: internalError("suspend-lambda carrier ${current.ic.internalName} has no invokeSuspend(Object)Object")
      ensureClassInitialized(invokeSuspend.first)
      val completion = rawCompletionOf(current)
      val outcomeResult: Any? = try {
        val outcome = interpret(invokeSuspend.first, invokeSuspend.second, arrayOf(current, param))
        if (outcome === coroutineSuspendedSentinel) return // parked again; nothing to resume
        Result.success(outcome)
      } catch (t: Throwable) {
        Result.failure<Any?>(t)
      }
      when (completion) {
        is InterpreterInstance -> {
          current = completion
          param = outcomeResult
        }
        is kotlin.coroutines.Continuation<*> -> {
          @Suppress("UNCHECKED_CAST")
          (completion as kotlin.coroutines.Continuation<Any?>).resumeWith(outcomeResult as Result<Any?>)
          return
        }
        else -> internalError("carrier ${current.ic.internalName} completion is neither a Continuation nor an InterpreterInstance: ${completion::class.java}")
      }
    }
  }

  /**
   * Converts each [InterpreterInstance] in [args] to its ART proxy, so an ART callee (such as
   * Compose's `composableLambda`) gets a real `FunctionN`. Returns [args] itself when nothing needs
   * converting, so the common case allocates nothing.
   */
  private fun coerceArgsForArt(args: Array<Any?>): Array<Any?> {
    var needsCopy = false
    for (a in args) if (a is InterpreterInstance) {
      needsCopy = true
      break
    }
    if (!needsCopy) return args
    return Array(args.size) { i -> coerceForArtBoundary(args[i]) }
  }

  /**
   * [coerceArgsForArt] that also converts tagged interpreter-only `Object[]` carriers into real
   * typed arrays matching the declared parameter type, so the MethodHandle's `asType` cast succeeds
   * (for example `Enum[]` for `enumEntries`). Elements that do not fit the component type are left
   * null; the call sites seen ("store the array, read it lazily") do not read them eagerly.
   */
  private fun coerceArgsForArtWithDescriptor(desc: String, args: Array<Any?>): Array<Any?> {
    val paramDescs = Descriptors.parseParameterDescriptors(desc)
    if (paramDescs.size != args.size) return coerceArgsForArt(args)
    var needsCopy = false
    for (i in args.indices) {
      val a = args[i]
      if (a is InterpreterInstance) {
        needsCopy = true
        break
      }
      if (a is Array<*> && paramDescs[i].startsWith("[L") && a in interpArrayElementType) {
        needsCopy = true
        break
      }
    }
    if (!needsCopy) return args
    return Array(args.size) { i ->
      val a = args[i]
      val pd = paramDescs[i]
      when {
        a is InterpreterInstance -> coerceForArtBoundary(a)
        a is Array<*> && pd.startsWith("[L") && pd.endsWith(";") && a in interpArrayElementType -> {
          coerceArrayForArtBoundary(a, pd)
        }
        else -> a
      }
    }
  }

  /**
   * A real array of the component type declared by [paramDesc] holding [src]'s elements, or [src]
   * itself when that component class does not exist on ART.
   */
  private fun coerceArrayForArtBoundary(src: Array<*>, paramDesc: String): Any {
    val componentInternalName = paramDesc.substring(2, paramDesc.length - 1)
    val componentArtClass = runCatching { artBridge.loadArtClass(componentInternalName) }.getOrNull()
      ?: return src
    val dest = java.lang.reflect.Array.newInstance(componentArtClass, src.size)
    // `Array.set` rejects carrier elements that do not fit the component type; those stay null,
    // which suits lazily-read sites such as `enumEntries`.
    for (i in src.indices) {
      val v = src[i]
      if (v == null) continue
      try {
        java.lang.reflect.Array.set(dest, i, v)
      } catch (_: IllegalArgumentException) {
        // Not castable to the component type: leave null.
      }
    }
    // Copy the tag, in case the retyped array comes back into the interpreter.
    interpArrayElementType[src]?.let { interpArrayElementType[dest] = it }
    return dest
  }

  /** Box a single value crossing into ART: [InterpreterInstance] -> its proxy; else unchanged. */
  internal fun coerceForArtBoundary(value: Any?): Any? =
    if (value is InterpreterInstance) {
      // A suspend-continuation carrier must cross as a real `ContinuationImpl` subclass, not a
      // proxy over the `Continuation` interface: `intercepted()` only intercepts a
      // `ContinuationImpl`, so a proxy would resume undispatched (`delay()` resuming on
      // `DefaultExecutor` and touching views from the wrong thread). See
      // [InterpreterContinuationBridge]. Disable with `-Dhotswan.continuationBridge=false`.
      continuationBridgeFor(value)
        // Built once per instance; the lazy interface supplier keeps the reflective walk off every
        // later crossing.
        ?: value.toArtProxy({ transitiveArtInterfacesOf(value.ic) }, ::artProxyDispatch)
    } else {
      value
    }

  /** `false` (bridge disabled) only when `-Dhotswan.continuationBridge=false` is set. */
  private val continuationBridgeEnabled: Boolean =
    System.getProperty("hotswan.continuationBridge") != "false"

  /**
   * The [InterpreterContinuationBridge] (or restricted twin) [value] should cross ART as, built
   * once and cached on [InterpreterInstance.continuationBridge]; `null` when the bridge is
   * disabled, [value] is not a suspend continuation, or it has no completion yet, and
   * [coerceForArtBoundary] then uses the proxy. `ContinuationImpl(completion)` reads
   * `completion.context` in its constructor, so the completion is coerced first (a nested carrier
   * becomes its own bridge). A prototype carrier, which has no completion until `create`, is only
   * ever `create`-d, so the proxy is fine for it.
   */
  private fun continuationBridgeFor(value: InterpreterInstance): Any? {
    if (!continuationBridgeEnabled) return null
    value.continuationBridge?.let { return it }
    if (!isSuspendContinuationCarrier(value.ic)) return null
    synchronized(value) {
      value.continuationBridge?.let { return it }
      val rawCompletion = value.fields["completion"] ?: return null
      // Coerce the completion to a real ART Continuation (a nested carrier → its own bridge).
      val coercedCompletion = coerceForArtBoundary(rawCompletion) as? kotlin.coroutines.Continuation<*>
        ?: return null

      @Suppress("UNCHECKED_CAST")
      val completion = coercedCompletion as kotlin.coroutines.Continuation<Any?>
      // One `Any`-typed local per branch, not an `if` expression: the bridges' common supertype is
      // the stdlib-internal `BaseContinuationImpl`, which would trigger a visibility warning here
      // (KTLC-14). Lambdas rather than `::method` references, so the Java SAM's `Object[]` adapts
      // to `Array<Any?>`.
      val dispatch = InterpreterContinuationBridge.Dispatch { c, nameAndDesc, args ->
        dispatchOnInterpreterInstance(c, nameAndDesc, @Suppress("UNCHECKED_CAST") (args as Array<Any?>))
      }
      val createOrNull = InterpreterContinuationBridge.CreateOrNull { c, v, comp ->
        createBridgeContinuation(c, v, comp)
      }
      val bridge: Any = try {
        if (isRestrictedSuspendCarrier(value.ic)) {
          InterpreterRestrictedContinuationBridge(value, completion, dispatch, createOrNull)
        } else {
          InterpreterContinuationBridge(value, completion, dispatch, createOrNull)
        }
      } catch (_: Throwable) {
        // `RestrictedContinuationImpl` requires an `EmptyCoroutineContext` completion; anything
        // else would throw here, inside the lock. Fall back to the proxy (no native interception)
        // instead.
        return null
      }
      value.continuationBridge = bridge
      return bridge
    }
  }

  /**
   * The `create` override shared by both bridges: runs the carrier's own
   * `create(value, completion)` or `create(completion)` and coerces the result, so the new
   * continuation is also a bridge (keeping `createCoroutineUnintercepted`'s `BaseContinuationImpl`
   * fast path). `null` when the carrier has no such `create`, falling through to the inherited
   * default (never reached for a plain `suspend fun` continuation, which is never `create`-d).
   *
   * @param value the lambda receiver, or [InterpreterContinuationBridge.NO_VALUE] for the 1-arg
   *   form.
   */
  private fun createBridgeContinuation(
    carrier: InterpreterInstance,
    value: Any?,
    completion: kotlin.coroutines.Continuation<*>,
  ): kotlin.coroutines.Continuation<*>? {
    val twoArg = "create(Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Lkotlin/coroutines/Continuation;"
    val oneArg = "create(Lkotlin/coroutines/Continuation;)Lkotlin/coroutines/Continuation;"
    // The completion arg is an ART Continuation already (the caller passes the native completion);
    // the interpreter accepts it as an opaque ref and re-stashes it on the fresh carrier's `<init>`.
    val (desc, args) = if (value !== InterpreterContinuationBridge.NO_VALUE) {
      twoArg to arrayOf<Any?>(value, completion)
    } else {
      oneArg to arrayOf<Any?>(completion)
    }
    if (walkInterpreterDispatch(carrier.ic, desc) == null) return null
    return coerceForArtBoundary(dispatchOnInterpreterInstance(carrier, desc, args)) as? kotlin.coroutines.Continuation<*>
  }

  /**
   * Whether [ic]'s super chain reaches `ContinuationImpl` or `BaseContinuationImpl`: a DEX-stripped
   * suspend continuation. [interpClassIsAssignableTo] consults ART once the chain leaves
   * interpreted classes.
   */
  private fun isSuspendContinuationCarrier(ic: InterpretedClass): Boolean =
    interpClassIsAssignableTo(ic, "kotlin/coroutines/jvm/internal/ContinuationImpl") ||
      interpClassIsAssignableTo(ic, "kotlin/coroutines/jvm/internal/BaseContinuationImpl")

  /**
   * `true` iff [ic]'s super-chain reaches `RestrictedSuspendLambda`/`RestrictedContinuationImpl`
   * (a `sequence { }` / `iterator { }` body). Picks the non-interceptable
   * [InterpreterRestrictedContinuationBridge] (context = `EmptyCoroutineContext`).
   */
  private fun isRestrictedSuspendCarrier(ic: InterpretedClass): Boolean =
    interpClassIsAssignableTo(ic, "kotlin/coroutines/jvm/internal/RestrictedContinuationImpl") ||
      interpClassIsAssignableTo(ic, "kotlin/coroutines/jvm/internal/RestrictedSuspendLambda")

  /**
   * The dispatch callback of a carrier's ART proxy: interprets the call and coerces the result, so
   * an interpreted body returning another carrier (a `DisposableEffectResult` from an effect
   * lambda, for example) never hands a raw [InterpreterInstance] to Compose. Only at this boundary:
   * [dispatchOnInterpreterInstance] stays raw because interpreted callers want the carrier itself.
   */
  private fun artProxyDispatch(inst: InterpreterInstance, nameAndDesc: String, args: Array<Any?>): Any? =
    coerceForArtBoundary(dispatchOnInterpreterInstance(inst, nameAndDesc, args))

  /**
   * The `invokeSuspend` each running ART coroutine resumes on, keyed by coroutine identity. A
   * suspend lambda in non-composable code (a ViewModel's `launch { }`) stays an ART object whose
   * shim calls [InterpreterDispatcher.dispatch]. Lambda classes are named by position, so after a
   * `launch { }` is inserted above a running one, looking the body up by name on every resume would
   * run a state machine that never wrote the coroutine's label. Interpreter-resident carriers have
   * their own pin ([InterpreterInstance.pinnedInvokeSuspend]).
   *
   * Remembered when the interpreter constructs the coroutine, or else on its first resume; both
   * resume routes read it through [coroutineBodyFor].
   */
  private val coroutineBodies = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, CoroutineBody>())

  /** What [coroutineBodies] holds for one coroutine: the body it runs, and the last one it refused to follow. */
  private class CoroutineBody(var running: MethodNode) {
    var refused: MethodNode? = null
  }

  /** Classes [coroutineBodyFor] already reported as keeping a running coroutine on its old body. */
  private val coroutineKeptReported: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /** Remember [instance]'s body if it is a coroutine of the interpreter-resident [ic]. */
  private fun rememberCoroutineBody(instance: Any, ic: InterpretedClass) {
    val body = ic.methodTable[INVOKE_SUSPEND_NAME_DESC] ?: return
    coroutineBodies.putIfAbsent(instance, CoroutineBody(body))
  }

  /**
   * The `invokeSuspend` the ART coroutine [receiver] of [ic] runs, given that the class now holds [current]: the body
   * it was created with, followed to [current] only when that is the same state machine with other constants
   * ([ClassTable.sameStateMachine]), so editing a running ticker's text or loop bound still reaches it on its next
   * resume. Any other body keeps it where it is; coroutines created after the swap run the new one.
   */
  internal fun coroutineBodyFor(receiver: Any, ic: InterpretedClass, current: MethodNode): MethodNode {
    synchronized(coroutineBodies) {
      val body = coroutineBodies.getOrPut(receiver) { CoroutineBody(current) }
      val running = body.running
      if (running === current) return current
      if (body.refused === current) return running
      if (ClassTable.sameStateMachine(running, current)) {
        body.running = current
        return current
      }
      body.refused = current
      if (coroutineKeptReported.add(ic.internalName)) {
        HotLog.w(
          "HotSwanV2",
          "${ic.internalName}: a running coroutine keeps the body it started with; the push gave this class a " +
            "different state machine (a lambda renumbered by an insertion above it, or a structural edit of its " +
            "suspension points). Coroutines started from now on run the new one",
        )
      }
      return running
    }
  }

  /** Per-[InterpretedClass] cache of the transitive ART-interface set; see [transitiveArtInterfacesOf]. */
  private val transitiveArtInterfaceCache = java.util.concurrent.ConcurrentHashMap<InterpretedClass, ArtInterfaceSet>()

  /** A [computeTransitiveArtInterfaces] answer and the [artInterfaceInputsOf] it was computed from. */
  private class ArtInterfaceSet(val inputs: List<Any?>, val interfaces: List<Class<*>>)

  /**
   * Every ART interface an interpreter-resident [ic] satisfies: its declared interfaces plus
   * everything inherited up the super chain (through ART superclasses transitively). The carrier's
   * ART proxy is declared over all of them, so an ART-side cast to an inherited interface
   * (`Continuation` via `BaseContinuationImpl`, `KFunction` via `FunctionReference`) succeeds.
   *
   * Cached per [ic] while its inputs are unchanged ([artInterfaceInputsOf]): a swap keeps the
   * [InterpretedClass] but can change its shape (a renumbered lambda class can become another kind
   * of lambda), and a stale set would make the proxy cross with its predecessor's interfaces.
   */
  private fun transitiveArtInterfacesOf(ic: InterpretedClass): List<Class<*>> {
    val inputs = artInterfaceInputsOf(ic)
    val cached = transitiveArtInterfaceCache[ic]
    if (cached != null && cached.inputs.size == inputs.size && cached.inputs.indices.all { cached.inputs[it] === inputs[it] }) {
      return cached.interfaces
    }
    return computeTransitiveArtInterfaces(ic).also { transitiveArtInterfaceCache[ic] = ArtInterfaceSet(inputs, it) }
  }

  /**
   * What [computeTransitiveArtInterfaces] reads from the class table, compared by identity: each
   * interpreter-resident class up the super chain with its super name, interface list and method table (a swap
   * replaces all three, and [InterpretedClass.replaceMethodTable] always publishes a new map), then the name of
   * the first super that is not interpreter-resident.
   */
  private fun artInterfaceInputsOf(ic: InterpretedClass): List<Any?> {
    val out = ArrayList<Any?>(8)
    var cur: InterpretedClass? = ic
    while (cur != null) {
      val superName = cur.superName
      out.add(cur)
      out.add(superName)
      out.add(cur.interfaces)
      out.add(cur.methodTable)
      cur = if (superName == null || superName == "java/lang/Object") null else classTable.findInterpretedClass(superName)
    }
    return out
  }

  private fun computeTransitiveArtInterfaces(ic: InterpretedClass): List<Class<*>> {
    val out = LinkedHashSet<Class<*>>()
    fun addArtClassInterfaces(c: Class<*>) {
      for (i in c.interfaces) if (out.add(i)) addArtClassInterfaces(i)
      c.superclass?.let { addArtClassInterfaces(it) }
    }
    var cur: InterpretedClass? = ic
    while (cur != null) {
      for (name in cur.interfaces) {
        runCatching { artBridge.loadArtClass(name) }.getOrNull()?.takeIf { it.isInterface }?.let {
          if (out.add(it)) addArtClassInterfaces(it)
        }
      }
      val superName = cur.superName
      if (superName == null || superName == "java/lang/Object") break
      val superIc = classTable.findInterpretedClass(superName)
      if (superIc != null) {
        cur = superIc
        continue
      }
      // An ART superclass (`Lambda`, `FunctionReference`, `SuspendLambda`, ...): add its whole
      // interface hierarchy.
      runCatching { artBridge.loadArtClass(superName) }.getOrNull()?.let { addArtClassInterfaces(it) }
      break
    }
    // A carrier with an `invoke(<n args>)` method is a `FunctionN`; declare it on the proxy even if
    // the class's interface list does not say so, or an interpreted `CHECKCAST` to `Function1` on
    // the proxy fails.
    run {
      var c: InterpretedClass? = ic
      val seen = HashSet<InterpretedClass>()
      while (c != null && seen.add(c)) {
        for (key in c.methodTable.keys) {
          val paren = key.indexOf('(')
          if (paren != "invoke".length || !key.startsWith("invoke(")) continue
          val arity = runCatching { Descriptors.parsed(key.substring(paren)).params.size }.getOrDefault(-1)
          if (arity in 0..22) {
            runCatching { artBridge.loadArtClass("kotlin/jvm/functions/Function$arity") }
              .getOrNull()?.takeIf { it.isInterface }?.let { if (out.add(it)) addArtClassInterfaces(it) }
          }
        }
        val sn = c.superName
        c = if (sn == null || sn == "java/lang/Object") null else classTable.findInterpretedClass(sn)
      }
    }
    return out.toList()
  }

  private fun invokeStatic(node: MethodInsnNode, method: MethodNode, frame: Frame) {
    val parsed = Descriptors.parsed(node.desc)
    val args = popArgsBoxed(parsed.params, frame)
    if (composeStaticArgsAreVoid) voidStaticComposeParamStates(parsed.params, args, thisParams = 0)
    // An interpreter-resident owner dispatches through its own method table: methods a reload added
    // exist only there, so ART reflection would not find them. Statics do not inherit, so there is
    // no super walk.
    val interpreterOwner = classTable.findInterpretedClass(node.owner)
    val returnDesc = parsed.returnDesc
    val ownerMethod = interpreterOwner?.let {
      ensureClassInitialized(it) // INVOKESTATIC is a first-active-use trigger (JVMS 5.5).
      it.findDeclaredMethod(node.name + node.desc)
    }
    val result = if (interpreterOwner != null && ownerMethod != null) {
      interpret(interpreterOwner, ownerMethod, args)
    } else {
      // Not interpreted, or the `_INTERP` sibling lacks this method: the ART class has the full
      // compiled shape, including synthetic accessors (`access$...`) that later compiler lowerings
      // add to the original class but never to the sibling. Route those to ART so they touch the
      // same fields native code does.
      invokeArtOrIgnoreUnknown(INVOKESTATIC, node.owner, node.name, node.desc, null, args, returnDesc)
    }
    pushReturnValue(returnDesc, result, frame)
  }

  /**
   * INVOKEDYNAMIC, by bootstrap method:
   *  - `LambdaMetafactory.metafactory` / `altMetafactory`: Kotlin and Java lambdas, synthesised as
   *    an [InterpreterLambda] proxy that captures the popped values and dispatches back through
   *    [lambdaImplDispatcher].
   *  - `StringConcatFactory.makeConcatWithConstants` / `makeConcat`: string templates and
   *    concatenation, assembled from the recipe.
   *  - `SwitchBootstraps.typeSwitch`: Kotlin 2.4+ / JDK 21+ `when` type switches, matching the
   *    selector against the bootstrap labels from `restartIndex`.
   *  - Anything else fails with a diagnostic naming the bootstrap method.
   */
  private fun invokeDynamic(node: InvokeDynamicInsnNode, frame: Frame) {
    val owner = node.bsm.owner
    val name = node.bsm.name
    val identity = "$owner.$name (callsite ${node.name}${node.desc})"
    when {
      owner == "java/lang/invoke/LambdaMetafactory" && (name == "metafactory" || name == "altMetafactory") -> {
        // bsmArgs: [0] samMethodType, [1] implMethod (an ASM Handle), [2] instantiatedMethodType.
        // node.desc params are the captures; its return type is the SAM interface.
        val implHandle = node.bsmArgs.getOrNull(1) as? org.objectweb.asm.Handle
          ?: internalError("INVOKEDYNAMIC $identity: bsmArgs[1] missing or not a Handle")
        val parsed = Descriptors.parsed(node.desc)
        val captures = popArgsBoxed(parsed.params, frame)
        val samDescriptor = parsed.returnDesc
        require(samDescriptor.startsWith("L") && samDescriptor.endsWith(";")) {
          "INVOKEDYNAMIC $identity: return type must be a class type, got $samDescriptor"
        }
        val samInternalName = samDescriptor.substring(1, samDescriptor.length - 1)
        val samInterface = artBridge.loadArtClass(samInternalName)
        val instance = InterpreterLambda.synthesize(
          samInterface = samInterface,
          implHandle = implHandle,
          captures = captures,
          classLoader = samInterface.classLoader ?: ClassLoader.getSystemClassLoader(),
          dispatcher = lambdaImplDispatcher,
        )
        frame.pushRef(instance)
      }
      owner == "java/lang/invoke/StringConcatFactory" && name == "makeConcatWithConstants" -> {
        // bsmArgs[0] is the recipe, the rest are constants. In the recipe, `\u0001` consumes the
        // next dynamic arg, `\u0002` the next constant, and any other char is literal.
        val recipe = node.bsmArgs.getOrNull(0) as? String
          ?: internalError("INVOKEDYNAMIC $identity: bsmArgs[0] must be a String recipe")
        val constants: List<Any?> = node.bsmArgs.drop(1)
        val dynamicDescs = Descriptors.parseParameterDescriptors(node.desc)
        val dynamicArgs = popArgsBoxed(dynamicDescs, frame)
        frame.pushRef(assembleStringConcat(recipe, constants, dynamicArgs))
      }
      owner == "java/lang/invoke/StringConcatFactory" && name == "makeConcat" -> {
        // No recipe and no constants: concatenate the dynamic args in order.
        val dynamicDescs = Descriptors.parseParameterDescriptors(node.desc)
        val dynamicArgs = popArgsBoxed(dynamicDescs, frame)
        val sb = StringBuilder()
        for (a in dynamicArgs) sb.append(java.lang.String.valueOf(a))
        frame.pushRef(sb.toString())
      }
      owner == "java/lang/runtime/SwitchBootstraps" && name == "typeSwitch" -> {
        val paramDescs = Descriptors.parseParameterDescriptors(node.desc)
        if (paramDescs.size != 2 || paramDescs[1] != "I") {
          internalError("INVOKEDYNAMIC $identity: expected (T, I)I descriptor, got ${node.desc}")
        }
        val args = popArgsBoxed(paramDescs, frame)
        val restartIndex = (args[1] as? Number)?.toInt()
          ?: internalError("INVOKEDYNAMIC $identity: restartIndex must be an int")
        val labels: Array<Any?> = node.bsmArgs ?: emptyArray()
        frame.pushInt(evaluateTypeSwitch(args[0], restartIndex, labels, identity))
      }
      else -> notImplemented("INVOKEDYNAMIC", "unknown BSM ($identity); not in the supported set")
    }
  }

  /**
   * Evaluates `java.lang.runtime.SwitchBootstraps.typeSwitch`: checks [restartIndex] in
   * `0..labels.size`, returns `-1` for a `null` [target], or the first index `>= restartIndex`
   * whose label matches [target] (`Type`, `String`, or `Int`), else `labels.size`.
   */
  private fun evaluateTypeSwitch(
    target: Any?,
    restartIndex: Int,
    labels: Array<Any?>,
    identity: String,
  ): Int {
    if (restartIndex < 0 || restartIndex > labels.size) {
      throw IndexOutOfBoundsException("Index $restartIndex out of bounds for length ${labels.size + 1}")
    }
    if (target == null) return -1
    val coerced = InterpreterInstance.resolveInstance(target) ?: target
    for (i in restartIndex until labels.size) {
      val matched = when (val label = labels[i]) {
        is Type -> {
          val targetDesc = when (label.sort) {
            Type.OBJECT -> label.internalName
            Type.ARRAY -> label.descriptor
            else -> internalError("INVOKEDYNAMIC $identity: unsupported typeSwitch Type label $label")
          }
          isInstanceOfDescriptor(coerced, targetDesc)
        }
        is String -> coerced is String && coerced == label
        // As in the JDK, any Number compares by intValue(), not only Byte, Short and Integer.
        is Int -> when (coerced) {
          is Number -> coerced.toInt() == label
          is Char -> coerced.code == label
          else -> false
        }
        else -> internalError(
          "INVOKEDYNAMIC $identity: unsupported typeSwitch label ${label?.javaClass?.name ?: "null"}",
        )
      }
      if (matched) return i
    }
    return labels.size
  }

  /**
   * The result of `makeConcatWithConstants`: each `\u0001` in [recipe] appends the next of
   * [dynamicArgs], each `\u0002` the next of [constants], anything else is literal. Values convert
   * with `String.valueOf`, as on the JDK.
   */
  private fun assembleStringConcat(
    recipe: String,
    constants: List<Any?>,
    dynamicArgs: Array<Any?>,
  ): String {
    val sb = StringBuilder()
    var argIdx = 0
    var constIdx = 0
    for (ch in recipe) {
      when (ch) {
        '' -> {
          sb.append(java.lang.String.valueOf(dynamicArgs[argIdx]))
          argIdx += 1
        }
        '' -> {
          sb.append(java.lang.String.valueOf(constants[constIdx]))
          constIdx += 1
        }
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }

  /**
   * Routes an [InterpreterLambda]'s invocation to the interpreter for owners in [ClassTable], else
   * to ArtBridge. May run on any thread Compose or coroutines invoke the proxy on.
   */
  private val lambdaImplDispatcher = LambdaImplDispatcher { owner, nameAndDesc, args ->
    val ic = classTable.findInterpretedClass(owner)
    val method = ic?.also { ensureClassInitialized(it) }?.findDeclaredMethod(nameAndDesc)
    if (ic != null && method != null) {
      // The proxy lives in ART; if the interpreted body returns another carrier (a
      // `DisposableEffect`'s `onDispose` result, for example), it must cross back as its proxy or
      // Compose's cast fails.
      return@LambdaImplDispatcher coerceForArtBoundary(interpret(ic, method, args))
    }
    // ART target, as INVOKESTATIC (LambdaMetafactory impls here are static). Reached when the impl
    // owner is not interpreted at all, or when it is but this synthetic method was never copied
    // into the `_INTERP` sibling (such as a `by lazy { }` lambda on a file class); the ART class
    // still has the native body. A brand-new class has every method in its sibling, so it never
    // lands here.
    val parenIdx = nameAndDesc.indexOf('(')
    require(parenIdx > 0) { "malformed nameAndDesc '$nameAndDesc'" }
    val implName = nameAndDesc.substring(0, parenIdx)
    val implDesc = nameAndDesc.substring(parenIdx)
    artBridge.invoke(INVOKESTATIC, owner, implName, implDesc, null, args)
  }

  /**
   * [ArtBridge.invoke] with the unknown-target policy. By default a `NoSuchMethodError` is rethrown
   * so the developer sees the missing method; with `hotswan.v2.ignoreUnknownArt=true`
   * (`-PhotswanV2IgnoreUnknownArt=true`) it is logged and the return type's default is returned.
   * See [ArtBridgePolicy]. Other failures (visibility, a crash in the body) propagate, except a
   * missing class for a registered, DEX-absent owner (see below).
   */
  private fun invokeArtOrIgnoreUnknown(
    opcode: Int,
    owner: String,
    name: String,
    desc: String,
    receiver: Any?,
    args: Array<Any?>,
    returnDesc: String,
  ): Any? = try {
    // Carriers among the args and the receiver cross as their proxies, and tagged interpreter-only
    // arrays as real typed arrays: the MethodHandle's `asType` casts each reference parameter.
    val coercedArgs = coerceArgsForArtWithDescriptor(desc, args)
    artBridge.invoke(opcode, owner, name, desc, coerceForArtBoundary(receiver), coercedArgs)
  } catch (e: NoSuchMethodError) {
    if (ArtBridgePolicy.ignoreUnknownArt) {
      HotLog.w(
        "HotSwanV2",
        "ignoreUnknownArt: $owner.$name$desc — pushing type-default for return ($returnDesc)",
      )
      ArtBridgePolicy.defaultForReturnDescriptor(returnDesc)
    } else {
      throw e
    }
  } catch (e: Throwable) {
    // A brand-new, DEX-absent class whose sibling lacks a method routed to ART (a synthetic
    // accessor, for example) has no ART class at all, so the failure is `ClassNotFoundException` /
    // `NoClassDefFoundError`, not `NoSuchMethodError`. Soft-degrade like above, but only for such a
    // registered owner; a missing real dependency is rethrown.
    val ownerIsRegisteredDexAbsent =
      (e is ClassNotFoundException || e is NoClassDefFoundError) &&
        classTable.findInterpretedClass(owner) != null
    if (ownerIsRegisteredDexAbsent) {
      HotLog.w(
        "HotSwanV2",
        "soft-degrade: registered DEX-absent owner $owner.$name$desc " +
          "(${e.javaClass.simpleName}) — pushing type-default for return ($returnDesc)",
      )
      ArtBridgePolicy.defaultForReturnDescriptor(returnDesc)
    } else {
      throw e
    }
  }

  /**
   * Lazy class initialization (JVMS 5.5) for interpreter-resident classes, called from the
   * first-active-use handlers (INVOKESTATIC, GETSTATIC, PUTSTATIC).
   *
   * Per the [ClinitGuard] contract: `beginInit()` true means this thread runs `<clinit>` and then
   * `endInit()`; false means already done, or a recursive use on the initializing thread, which
   * steps over. If `<clinit>` throws, `markErroneous(t)` makes later `beginInit()` calls throw
   * `ExceptionInInitializerError`; never call `endInit()` after it.
   */
  private fun ensureClassInitialized(ic: InterpretedClass) {
    if (!ic.clinitGuard.beginInit()) return
    try {
      // Initialize the ART class first, so both initialization universes follow the app's native
      // order. The interpreted `<clinit>` runs under its own [ClinitGuard]; without this, ART's
      // `<clinit>` for the same class would run later, nested inside whichever class the
      // interpreted one touched first. That inverts the order, and order changes values: in a
      // static cycle such as
      //
      //     sealed class Route(val path: String) {
      //       object Home : Route("home")
      //       companion object { val all = listOf(Home, Search, Library) }
      //     }
      //
      // initializing `Route$Home` before `Route` makes `all` capture a still-null
      // `Home.INSTANCE`, and since baseline statics are served from ART ([getStatic]), interpreted
      // code would read that null. Best-effort: a DEX-absent class has no ART twin, and an ART
      // `<clinit>` that throws is swallowed, leaving the class erroneous on ART exactly as it would
      // have been.
      forceArtClassInitialization(ic)
      // Never re-run a `<clinit>` without cause ([InterpretedClass.clinitDeferredUntilArtMiss]):
      // the class's bytes were not shown to differ from the ones ART initialized from, and
      // re-running it would repeat side effects such as building a second `DataStore` or DI
      // bootstrap. Mark the guard done; [getStatic] lifts the deferral and resets the guard on the
      // first ART static miss.
      if (ic.clinitDeferredUntilArtMiss) {
        ic.clinitGuard.endInit()
        return
      }
      val clinit = ic.findDeclaredMethod("<clinit>()V")
      if (clinit != null) {
        // ART already ran this class's real `<clinit>`, so the interpreted run is a shadow: every
        // static it writes on an interpreter-resident class, its own or another's, stays in the overlay
        // ([putStatic]). A class the interpreter does not hold, and native code it calls, still run on ART.
        val shadow = ic.absentFromArt == false
        if (shadow) shadowClinitDepth.get()[0]++
        try {
          interpret(ic, clinit, emptyArray())
        } finally {
          if (shadow) shadowClinitDepth.get()[0]--
        }
      }
      // No `<clinit>` is a valid outcome (no static initializer).
      ic.clinitGuard.endInit()
    } catch (t: Throwable) {
      ic.clinitGuard.markErroneous(t)
      throw t
    }
  }

  /**
   * Triggers ART's initialization of [ic]'s DEX twin, if it has one. Called only after
   * `beginInit()` marked our guard running on this thread, so if ART's `<clinit>` re-enters
   * interpreted code touching this class, the re-entry steps over instead of running the
   * interpreted `<clinit>` twice. A class absent from ART costs one lookup miss per process.
   */
  private fun forceArtClassInitialization(ic: InterpretedClass) {
    val dexAbsent = ic.absentFromArt
      ?: runCatching { artBridge.loadArtClass(ic.internalName) }.isFailure
        .also { ic.absentFromArt = it }
    if (dexAbsent) return
    // An ART `<clinit>` failure must not become a new crash: ART marks the class erroneous either
    // way, and the next real ART touch raises the same error.
    runCatching { artBridge.initializeArtClass(ic.internalName) }
  }

  /**
   * Type test covering ART classes (`Class.isInstance`) as well as interpreter-only classes and
   * arrays, which have no ART `Class` to test against. A carrier is matched by its class shape; an
   * ART instance against an interpreter-resident target is tested on the ART class of the same
   * name.
   */
  private fun isInstanceOfDescriptor(ref: Any, targetDesc: String): Boolean {
    // A carrier has no real ART class, so decide from its class shape, whether the target is an
    // interpreted class or an ART one (e.g. `CHECKCAST kotlin/jvm/functions/Function2` on a lambda
    // carrier).
    if (ref is InterpreterInstance && !targetDesc.startsWith("[")) {
      return interpreterInstanceMatches(ref, targetDesc)
    }
    if (!targetDesc.startsWith("[")) {
      // CHECKCAST/INSTANCEOF name plain classes by internal name, the same key ClassTable uses.
      classTable.findInterpretedClass(targetDesc)?.let { target ->
        return interpreterIsInstanceOf(ref, target)
      }
    } else if (targetDesc.startsWith("[L") && targetDesc.endsWith(";") && ref is Array<*>) {
      // An interpreter-only array: its `[L<X>;` class does not exist on ART, and the bytecode also
      // casts it to ART supertypes such as `[Ljava/lang/Enum;` (from `enumEntries(values)`).
      // Validate through the tag and an IS-A walk that crosses into ART supertypes.
      val targetElement = targetDesc.substring(2, targetDesc.length - 1)
      if (ref in interpArrayElementType) {
        return interpreterArrayCarrierMatches(ref, targetElement)
      }
      // Untagged (e.g. cloned outside the `clone()` shim) but the target is interpreted: walk
      // elements.
      classTable.findInterpretedClass(targetElement)?.let { _ ->
        return interpreterArrayCarrierMatches(ref, targetElement)
      }
    }
    return artBridge.loadArtClass(targetDesc).isInstance(ref)
  }

  /**
   * `CHECKCAST`/`INSTANCEOF [L<targetElement>;` on an `Object[]` whose elements belong to
   * interpreter-only classes. [targetElement] may be interpreted or an ART supertype
   * (`java/lang/Enum`, an interface). A tagged array matches when its tagged class is assignable to
   * [targetElement]. An untagged one matches when [targetElement] is interpreted and every non-null
   * element is a carrier of a subtype; it is then tagged so later casts take the fast path.
   */
  private fun interpreterArrayCarrierMatches(arr: Array<*>, targetElement: String): Boolean {
    val tagged = interpArrayElementType[arr]
    if (tagged != null) {
      val taggedIc = classTable.findInterpretedClass(tagged) ?: return false
      return interpClassIsAssignableTo(taggedIc, targetElement)
    }
    // Untagged: only meaningful when [targetElement] is itself interpreted.
    val targetIc = classTable.findInterpretedClass(targetElement) ?: return false
    for (i in arr.indices) {
      val e = arr[i] ?: continue
      if (e !is InterpreterInstance) return false
      if (!isInterpClassSubtypeOf(e.ic, targetIc)) return false
    }
    interpArrayElementType[arr] = targetElement
    return true
  }

  /**
   * Whether interpreted class [sub] is assignable to [targetInternalName], which may be interpreted
   * or an ART class. Walks [sub]'s interpreted super chain and asks ART once it leaves interpreted
   * classes.
   */
  private fun interpClassIsAssignableTo(sub: InterpretedClass, targetInternalName: String): Boolean {
    if (sub.internalName == targetInternalName) return true
    val targetArtClass = runCatching { artBridge.loadArtClass(targetInternalName) }.getOrNull()
    var cur: InterpretedClass? = sub
    while (cur != null) {
      if (cur.internalName == targetInternalName) return true
      for (iface in cur.interfaces) {
        if (iface == targetInternalName) return true
        if (targetArtClass != null) {
          val ifaceArt = runCatching { artBridge.loadArtClass(iface) }.getOrNull()
          if (ifaceArt != null && targetArtClass.isAssignableFrom(ifaceArt)) return true
        }
      }
      val superName = cur.superName ?: return false
      if (superName == "java/lang/Object") {
        return targetInternalName == "java/lang/Object"
      }
      val superIc = classTable.findInterpretedClass(superName)
      if (superIc == null) {
        // Chain exits interp-land (e.g. the enum's super is `java/lang/Enum`). Ask ART.
        if (targetArtClass != null) {
          val superArt = runCatching { artBridge.loadArtClass(superName) }.getOrNull()
          if (superArt != null && targetArtClass.isAssignableFrom(superArt)) return true
        }
        return false
      }
      cur = superIc
    }
    return false
  }

  /** Whether [sub] is a subtype of [sup], walking the interpreted super chain. */
  private fun isInterpClassSubtypeOf(sub: InterpretedClass, sup: InterpretedClass): Boolean {
    if (sub === sup || sub.internalName == sup.internalName) return true
    var cur: InterpretedClass? = sub
    while (cur != null) {
      if (cur.internalName == sup.internalName) return true
      for (iface in cur.interfaces) if (iface == sup.internalName) return true
      val superName = cur.superName ?: return false
      if (superName == "java/lang/Object") return false
      cur = classTable.findInterpretedClass(superName)
    }
    return false
  }

  /**
   * Whether carrier [inst] is an instance of [targetInternalName]: walks its interpreted super
   * chain, using ART interface classes for transitive subtyping (`Function2` extends `Function`).
   */
  private fun interpreterInstanceMatches(inst: InterpreterInstance, targetInternalName: String): Boolean {
    val targetArtClass = runCatching { artBridge.loadArtClass(targetInternalName) }.getOrNull()
    var cur: InterpretedClass? = inst.ic
    while (cur != null) {
      if (cur.internalName == targetInternalName) return true
      for (iface in cur.interfaces) {
        if (iface == targetInternalName) return true
        if (targetArtClass != null) {
          val ifaceArt = runCatching { artBridge.loadArtClass(iface) }.getOrNull()
          if (ifaceArt != null && targetArtClass.isAssignableFrom(ifaceArt)) return true
        }
      }
      // An interpreted class may extend an ART class (e.g. `Lambda`): ask ART about that super.
      val superName = cur.superName
      if (superName == "java/lang/Object" || superName == null) break
      val superIc = classTable.findInterpretedClass(superName)
      if (superIc == null) {
        if (targetArtClass != null) {
          val superArt = runCatching { artBridge.loadArtClass(superName) }.getOrNull()
          if (superArt != null && targetArtClass.isAssignableFrom(superArt)) return true
        }
        break
      }
      cur = superIc
    }
    return false
  }

  /**
   * Whether ART instance [ref] is an instance of interpreter-resident [target]. Every interpreted
   * user class also has an ART class under the same name, so the JVM's own subtype test is
   * authoritative. A target with no ART counterpart cannot have an ART instance, so the answer is
   * `false`.
   */
  private fun interpreterIsInstanceOf(ref: Any, target: InterpretedClass): Boolean {
    // Carriers are handled earlier, in isInstanceOfDescriptor.
    return try {
      artBridge.loadArtClass(target.internalName).isInstance(ref)
    } catch (_: ClassNotFoundException) {
      false
    }
  }

  // ── Compose `$changed` param-state repair over a reload's forced recompose ────────────────────
  //
  // The Compose compiler passes an argument it can prove constant (`PaddingValues(26.dp)`, an
  // `@Immutable` constructor over literals) as `ParamState.Static`, a hardcoded 3-bit field in
  // `$changed`. Static promises the value never differs between passes, and both consumers trust
  // it: the callee's prologue never calls `Composer.changed(p)` for it, and an intrinsic
  // `remember(p) { }` never re-evaluates (`rememberLazyGridMeasurePolicy` keeps the old content
  // padding, for example).
  //
  // Hot reload breaks that promise: any argument expression in an interpreted body can now produce
  // a different value. So while [composeStaticArgsAreVoid] is armed (HotSwan's forced recompose
  // window), every Static (`0b011`) field of every `$changed` this body passes to a composable
  // callee is rewritten to Different (`0b010`). Different is what the caller would emit had the
  // value changed, and like Static (unlike Uncertain) it skips `Composer.changed()`, so the
  // callee's slot layout stays identical; Uncertain would add a slot for one pass and desync the
  // group. Outside the window this is one volatile read on the invoke path.
  @Volatile var composeStaticArgsAreVoid: Boolean = false

  // ── the same repair across a ComposableLambda boundary ─────────────────────
  //
  // Compose types are recognised by walking the runtime class's supertype names, not
  // `Class.forName`: this module has no Compose on its compile path, and the first receiver may
  // come from a loader that cannot see Compose, whose cached miss would disable the repair for the
  // process. Memoised per class, and only reachable while [composeStaticArgsAreVoid] is armed.
  private val composeTypeBitsCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Int>()
  private var loggedComposableLambdaRepair = false

  private fun composeTypeBits(cls: Class<*>): Int = composeTypeBitsCache.getOrPut(cls) {
    var bits = 0
    if (hasTypeNamed(cls, COMPOSABLE_LAMBDA_CLASS_NAME)) bits = bits or COMPOSE_TYPE_COMPOSABLE_LAMBDA
    if (hasTypeNamed(cls, COMPOSER_CLASS_NAME)) bits = bits or COMPOSE_TYPE_COMPOSER
    bits
  }

  /** `name` is [start] itself, one of its superclasses, or any interface either of them implements. */
  private fun hasTypeNamed(start: Class<*>, name: String): Boolean {
    var c: Class<*>? = start
    while (c != null) {
      if (c.name == name) return true
      if (anyInterfaceNamed(c, name)) return true
      c = c.superclass
    }
    return false
  }

  private fun anyInterfaceNamed(c: Class<*>, name: String): Boolean {
    for (i in c.interfaces) if (i.name == name || anyInterfaceNamed(i, name)) return true
    return false
  }

  /** True when [receiver] is a Compose composable-lambda wrapper, the only receiver this repair touches. */
  private fun isComposableLambda(receiver: Any?): Boolean =
    receiver != null && composeTypeBits(receiver.javaClass) and COMPOSE_TYPE_COMPOSABLE_LAMBDA != 0

  private fun repairComposableLambdaChanged(params: List<String>, args: Array<Any?>) {
    if (args.size < 2) return
    val last = args.size - 1
    val before = args[last]
    val before1 = args[last - 1]
    val recognised = voidStaticComposeLambdaParamStates(params, args) { arg ->
      arg != null && composeTypeBits(arg.javaClass) and COMPOSE_TYPE_COMPOSER != 0
    }
    if (!recognised) return
    if (!loggedComposableLambdaRepair && (args[last] != before || args[last - 1] != before1)) {
      loggedComposableLambdaRepair = true
      HotLog.i(
        "HotSwanV2",
        "StackInterpreter: composable-lambda \$changed Static->Different " +
          "(Function${params.size}) $before1,$before -> ${args[last - 1]},${args[last]}",
      )
    }
  }

  /**
   * Pops a call's arguments (the top of the stack is the last parameter), each through
   * [popOneByDescriptor], so value-class handling is the same for call arguments and
   * PUTFIELD/PUTSTATIC.
   */
  private fun popArgsBoxed(paramDescriptors: List<String>, frame: Frame): Array<Any?> {
    val args = arrayOfNulls<Any>(paramDescriptors.size)
    for (i in paramDescriptors.indices.reversed()) {
      args[i] = popOneByDescriptor(paramDescriptors[i], frame)
    }
    return args
  }

  private fun pushReturnValue(returnDesc: String, value: Any?, frame: Frame) {
    // Fail fast on a type mismatch instead of coercing to a default, so an ABI mismatch surfaces at
    // the boundary rather than deeper in the interpreter.
    fun mismatch(): Nothing = internalError(
      "ART boundary returned ${value?.javaClass?.name ?: "null"} but descriptor is $returnDesc",
    )
    when (returnDesc[0]) {
      'V' -> Unit
      'B' -> frame.pushInt((value as? Number)?.toInt() ?: mismatch())
      'S' -> frame.pushInt((value as? Number)?.toInt() ?: mismatch())
      'I' -> frame.pushInt((value as? Number)?.toInt() ?: mismatch())
      'C' -> frame.pushInt((value as? Char)?.code ?: (value as? Number)?.toInt() ?: mismatch())
      'Z' -> frame.pushInt(if (value as? Boolean ?: mismatch()) 1 else 0)
      'J' -> frame.pushLong((value as? Number)?.toLong() ?: mismatch())
      'F' -> frame.pushFloat((value as? Number)?.toFloat() ?: mismatch())
      'D' -> frame.pushDouble((value as? Number)?.toDouble() ?: mismatch())
      'L', '[' -> frame.pushRef(value) // null is legal for reference returns.
      else -> internalError("bad return descriptor '$returnDesc'")
    }
  }

  /**
   * True when [node] accesses [ic]'s own Kotlin `object` self `INSTANCE` field and its class exists
   * on ART, so the field must stay pinned to ART's singleton (GETSTATIC reads ART, PUTSTATIC is
   * dropped). Applies on every registration path and regardless of
   * [InterpretedClass.staticInitReloaded]: an overlay `INSTANCE` is always a second identity. A
   * DEX-absent object keeps its overlay `INSTANCE`, having no ART singleton.
   */
  private fun selfInstancePinnedToArt(ic: InterpretedClass, node: FieldInsnNode): Boolean {
    if (node.name == ic.suppressedSelfInstanceField) return true
    if (node.name != ic.selfInstanceFieldName) return false
    val ownerDexAbsent = ic.absentFromArt
      ?: runCatching { artBridge.loadArtClass(node.owner) }.isFailure.also { ic.absentFromArt = it }
    return !ownerDexAbsent
  }

  private fun getStatic(node: FieldInsnNode, frame: Frame) {
    // An interpreter-resident owner whose `_INTERP` sibling carries the field reads it from
    // staticFields, after the first-active-use initialization. Otherwise read ART: the ART class
    // keeps every static field and its original `<clinit>`, while the sibling often lacks them
    // (constructor-backed fields, companions, `$stable`), and both sides must see the same slot.
    classTable.findInterpretedClass(node.owner)?.let { ic ->
      ensureClassInitialized(ic)
      // A baseline static of an ART-resident owner is read from ART, not the overlay. The
      // interpreted `<clinit>` that just ran minted a second instance of whatever it builds; for
      // `val LocalX = compositionLocalOf { ... }` the native `CompositionLocalProvider` keys its
      // map by ART's instance, so reading the overlay copy would miss it and throw. An edited and
      // reloaded static (`ic.staticInitReloaded`, set only when the `<clinit>` body changed) reads
      // the overlay, so a changed theme token wins. DEX-absent classes keep their overlay. A pinned
      // self `INSTANCE` ([selfInstancePinnedToArt]) skips every overlay branch and reads ART at the
      // bottom.
      val selfInstancePinned = selfInstancePinnedToArt(ic, node)
      if (!selfInstancePinned &&
        !ic.staticInitReloaded &&
        node.name in ic.staticFields
      ) {
        val ownerDexAbsent = ic.absentFromArt
          ?: runCatching { artBridge.loadArtClass(node.owner) }.isFailure.also { ic.absentFromArt = it }
        // The owner is on ART, but this field may not be: a reloaded class can declare a static the
        // installed DEX never had (typically a renamed `ComposableSingletons$<File>Kt.lambda$<key>`
        // after re-parenting a composable lambda). ART cannot gain a static at reload time, so on
        // `NoSuchFieldError` the overlay value (stored by the interpreted `<clinit>`) is served and
        // the miss remembered. R classes are excluded: a missing resource id must keep raising
        // `ReflectionArtBridge`'s "APK reinstall required" error.
        if (!ownerDexAbsent && node.name !in ic.artAbsentStatics) {
          val read = runCatching { artBridge.getStaticField(node.owner, node.name, node.desc) }
          val failure = read.exceptionOrNull()
          if (failure == null) {
            pushReturnValue(node.desc, read.getOrNull(), frame)
            return
          }
          if (failure !is NoSuchFieldError || RFieldRefScanner.isRClassOwner(node.owner)) throw failure
          // The miss proves the class changed, so a deferred `<clinit>`
          // ([InterpretedClass.clinitDeferredUntilArtMiss]) must now run; its value lands in the
          // overlay below. Before the memo, so it runs exactly once.
          if (ic.claimDeferredClinitRun()) {
            ic.clinitGuard.reset()
            ensureClassInitialized(ic)
          }
          ic.artAbsentStatics.add(node.name)
        }
      }
      if (!selfInstancePinned && node.name in ic.staticFields) {
        pushReturnValue(node.desc, ic.staticFields[node.name], frame)
        return
      }
      // A DEX-absent class has no ART counterpart, so `getStaticField` would throw
      // `ClassNotFoundException`. A static its sibling never initialized gets the type default.
      if (ic.absentFromArt == true && !selfInstancePinned) {
        val v = ic.staticFields.getOrPut(node.name) { ArtBridgePolicy.defaultForReturnDescriptor(node.desc) }
        pushReturnValue(node.desc, v, frame)
        return
      }
    }
    val v = artBridge.getStaticField(node.owner, node.name, node.desc)
    pushReturnValue(node.desc, v, frame)
  }

  /** How many shadow `<clinit>` runs ([ensureClassInitialized]) are on this thread's stack. */
  private val shadowClinitDepth: ThreadLocal<IntArray> = ThreadLocal.withInitial { IntArray(1) }

  private fun putStatic(node: FieldInsnNode, frame: Frame) {
    val value = popOneByDescriptor(node.desc, frame)
    classTable.findInterpretedClass(node.owner)?.let { ic ->
      ensureClassInitialized(ic)
      // Drop the interpreted `<clinit>`'s `putstatic INSTANCE` for an ART-resident object (ART
      // already holds the singleton), so `getstatic INSTANCE` keeps resolving to it. A DEX-absent
      // object is not pinned: this write is how its `INSTANCE` is created.
      if (selfInstancePinnedToArt(ic, node)) {
        return
      }
      // A known static is written where `getStatic` reads it. A baseline static of an ART-resident owner
      // is read from ART, so a write goes to ART too: written only to the overlay, the next read
      // returned ART's old value. Kotlin 2.5's Compose creates each `ComposableSingletons` lambda that
      // way (`if (lambda$k == null) lambda$k = …`), and the getter returned null. A shadow `<clinit>`
      // ([shadowClinitDepth]) writes only the overlay of interpreter-resident classes, so its second
      // instances, and side effects on those classes' statics, never replace what ART's own run left. A reloaded static
      // (`staticInitReloaded`) and one ART does not declare or cannot hold are read from the overlay
      // and written there.
      if (node.name in ic.staticFields) {
        if (!ic.staticInitReloaded && node.name !in ic.artAbsentStatics && shadowClinitDepth.get()[0] == 0) {
          val ownerDexAbsent = ic.absentFromArt
            ?: runCatching { artBridge.loadArtClass(node.owner) }.isFailure.also { ic.absentFromArt = it }
          if (!ownerDexAbsent) {
            val failure = runCatching {
              artBridge.putStaticField(node.owner, node.name, node.desc, coerceForArtBoundary(value))
            }.exceptionOrNull()
            when {
              failure == null -> Unit
              // Same as `getStatic`: a missing resource id must keep raising its reinstall error.
              failure is NoSuchFieldError && RFieldRefScanner.isRClassOwner(node.owner) -> throw failure
              failure is NoSuchFieldError -> {
                // The class changed since install, as on a `getStatic` miss: run a deferred `<clinit>`
                // first, so its value cannot later overwrite this write.
                if (ic.claimDeferredClinitRun()) {
                  ic.clinitGuard.reset()
                  ensureClassInitialized(ic)
                }
                ic.artAbsentStatics.add(node.name)
              }
              // ART's field cannot hold the value: a carrier of a class absent from the DEX in a
              // class-typed field, or a field whose type a reload changed.
              failure is IllegalArgumentException -> {
                ic.artAbsentStatics.add(node.name)
                HotLog.w(
                  "HotSwanV2",
                  "${node.owner}.${node.name} cannot hold the value hot-reloaded code wrote " +
                    "(${failure.message}); interpreted code reads and writes it from now on, compiled code " +
                    "keeps the installed value.",
                )
              }
              else -> throw failure
            }
          }
        }
        ic.staticFields[node.name] = value
        return
      }
      // A DEX-absent class has no ART slot to write through.
      if (ic.absentFromArt == true) {
        ic.staticFields[node.name] = value
        return
      }
    }
    artBridge.putStaticField(node.owner, node.name, node.desc, coerceForArtField(node.desc, value))
  }

  private fun getField(node: FieldInsnNode, frame: Frame) {
    val raw = frame.popRef() ?: throw NullPointerException("GETFIELD ${node.owner}.${node.name} on null")
    // A carrier may come back from ART as a Proxy or opaque holder (stored via
    // `updateRememberedValue`, for example); unwrap it like CHECKCAST does. Fields of
    // interpreter-resident owners are read from the carrier's own storage, since an ART lookup of a
    // DEX-absent class would throw.
    val receiver = InterpreterInstance.resolveInstance(raw) ?: raw
    if (receiver is InterpreterInstance) {
      if (node.name in receiver.fields) {
        pushReturnValue(node.desc, receiver.fields[node.name], frame)
        return
      }
      // Not in the carrier's storage:
      //  - a carrier that never crossed into ART, or a DEX-absent owner: serve the type default (a
      //    never-written `int label` reads 0);
      //  - a carrier unwrapped from an ART proxy with a DEX-resident owner: the real value lives on
      //    the ART side (a `LaunchedEffect` key, an animation state), so read ART. A default there
      //    would make `composer.changed(key)` see no change and freeze effects and animations.
      val unwrappedFromBoundary = raw !is InterpreterInstance
      val ownerDexAbsent = receiver.ic.absentFromArt == true ||
        classTable.findInterpretedClass(node.owner)?.absentFromArt == true
      if (!unwrappedFromBoundary || ownerDexAbsent) {
        pushReturnValue(node.desc, ArtBridgePolicy.defaultForReturnDescriptor(node.desc), frame)
        return
      }
      // DEX-resident owner, carrier unwrapped from ART, field not stored here: read ART.
      pushReturnValue(node.desc, artBridge.getInstanceField(node.owner, raw, node.name, node.desc), frame)
      return
    }
    // Pass the bytecode-declared owner so shadowed fields resolve correctly per JVMS.
    val v = artBridge.getInstanceField(node.owner, receiver, node.name, node.desc)
    pushReturnValue(node.desc, v, frame)
  }

  private fun putField(node: FieldInsnNode, frame: Frame) {
    val value = popOneByDescriptor(node.desc, frame)
    val raw = frame.popRef() ?: throw NullPointerException("PUTFIELD ${node.owner}.${node.name} on null")
    // Same unwrap as [getField], so writes to a DEX-absent owner's field land in the carrier.
    val receiver = InterpreterInstance.resolveInstance(raw) ?: raw
    if (receiver is InterpreterInstance) {
      // As in [getField]: an interpreter-only carrier or a DEX-absent owner stores locally; an
      // unwrapped carrier with a DEX-resident owner writes to ART, where native reads expect it.
      val unwrappedFromBoundary = raw !is InterpreterInstance
      val ownerDexAbsent = receiver.ic.absentFromArt == true ||
        classTable.findInterpretedClass(node.owner)?.absentFromArt == true
      if (!unwrappedFromBoundary || ownerDexAbsent) {
        receiver.fields[node.name] = value
        return
      }
      artBridge.putInstanceField(node.owner, raw, node.name, node.desc, coerceForArtField(node.desc, value))
      return
    }
    artBridge.putInstanceField(node.owner, receiver, node.name, node.desc, coerceForArtField(node.desc, value))
  }

  /**
   * [value] as an ART field typed [desc] can hold it. A carrier has no supertype but `Object`, so any other field type
   * takes its proxy, as a call argument does: `callback = object : ComponentCallbacks { … }` stored the carrier itself,
   * and `Field.set` threw (#49). An `Object` field keeps the carrier, like AASTORE into an `Object[]`, so
   * what it held before is unchanged.
   */
  private fun coerceForArtField(desc: String, value: Any?): Any? =
    if (value is InterpreterInstance && desc != "Ljava/lang/Object;") coerceForArtBoundary(value) else value

  /**
   * Pops one value as descriptor [desc] says, for call arguments ([popArgsBoxed]) and
   * PUTFIELD/PUTSTATIC.
   *
   * A `@JvmInline value class` is erased to its underlying type (`Dp` is `F`, `Color` is `J`), but
   * any `Object`-typed position it passes through re-boxes it (a generic return,
   * `Function0.invoke()`, `rememberedValue()`, the dispatch stub's `arrayOf(...)`). If such a box
   * is the operand while the descriptor says primitive, the plain arms would read the zeroed
   * primitive half of the slot (`1.5.dp` silently becoming `0.dp`), and a two-slot `J`/`D` pop
   * would misalign everything below. So when the slot holds a reference ([Frame.peekTopRef] is
   * exact) and the descriptor is primitive, unwrap the box and consume its single slot.
   * [coerceBoxedIntoPrimitiveSlot] returns `null` for anything else, and the plain arms run
   * unchanged.
   */
  private fun popOneByDescriptor(desc: String, frame: Frame): Any? {
    val c = desc[0]
    if (c != 'L' && c != '[') {
      val boxed = frame.peekTopRef()
      if (boxed != null) {
        val coerced = coerceBoxedIntoPrimitiveSlot(boxed, c)
        if (coerced != null) {
          frame.popRef() // a box occupies one slot, even for J/D.
          return coerced
        }
      }
    }
    return when (c) {
      'B' -> frame.popInt().toByte()
      'S' -> frame.popInt().toShort()
      'I' -> frame.popInt()
      'C' -> frame.popInt().toChar()
      'Z' -> frame.popInt() != 0
      'J' -> frame.popLong()
      'F' -> frame.popFloat()
      'D' -> frame.popDouble()
      'L', '[' -> frame.popRef()
      else -> internalError("bad descriptor '$desc'")
    }
  }

  /**
   * Unwraps [boxed] ([unwrapValueClassBox]) and narrows it to the primitive kind [descChar], or
   * `null` when it carries no primitive (a real reference, which the caller handles normally).
   * Probes `Char` before `Number`, like [pushReturnValue], because a boxed char is not a `Number`.
   */
  private fun coerceBoxedIntoPrimitiveSlot(boxed: Any, descChar: Char): Any? {
    val v = unwrapValueClassBox(boxed) ?: return null
    return when (descChar) {
      'B' -> (v as? Number)?.toByte()
      'S' -> (v as? Number)?.toShort()
      'I' -> (v as? Char)?.code ?: (v as? Number)?.toInt()
      'C' -> (v as? Char) ?: (v as? Number)?.toInt()?.toChar()
      'Z' -> (v as? Boolean) ?: (v as? Number)?.let { it.toInt() != 0 }
      'J' -> (v as? Number)?.toLong()
      'F' -> (v as? Number)?.toFloat()
      'D' -> (v as? Number)?.toDouble()
      else -> null
    }
  }

  private fun allocatePrimitiveArray(arrayType: Int, length: Int): Any = when (arrayType) {
    T_BOOLEAN -> BooleanArray(length)
    T_BYTE -> ByteArray(length)
    T_CHAR -> CharArray(length)
    T_SHORT -> ShortArray(length)
    T_INT -> IntArray(length)
    T_LONG -> LongArray(length)
    T_FLOAT -> FloatArray(length)
    T_DOUBLE -> DoubleArray(length)
    else -> internalError("NEWARRAY with unknown element type code $arrayType")
  }

  private fun arrayLoadIntFamily(arr: Any, idx: Int, op: Int): Int = when (op) {
    IALOAD -> (arr as IntArray)[idx]
    BALOAD -> {
      // BALOAD covers both byte[] and boolean[] (JVMS 6.5).
      when (arr) {
        is ByteArray -> arr[idx].toInt()
        is BooleanArray -> if (arr[idx]) 1 else 0
        else -> internalError("BALOAD on ${arr.javaClass.name}")
      }
    }
    CALOAD -> (arr as CharArray)[idx].code
    SALOAD -> (arr as ShortArray)[idx].toInt()
    else -> internalError("not an int-family array load: $op")
  }

  private fun arrayStoreIntFamily(arr: Any, idx: Int, value: Int, op: Int) {
    when (op) {
      IASTORE -> (arr as IntArray)[idx] = value
      BASTORE -> when (arr) {
        is ByteArray -> arr[idx] = value.toByte()
        is BooleanArray -> arr[idx] = (value != 0)
        else -> internalError("BASTORE on ${arr.javaClass.name}")
      }
      CASTORE -> (arr as CharArray)[idx] = value.toChar()
      SASTORE -> (arr as ShortArray)[idx] = value.toShort()
      else -> internalError("not an int-family array store: $op")
    }
  }

  /**
   * Raises a failure of the interpreter itself ([InterpreterInternalError]), so the interpreted
   * program's own catch table cannot swallow it (`ExceptionTable.findHandler` refuses it). Still an
   * [IllegalStateException] with the same message.
   */
  private fun internalError(message: Any?): Nothing = throw InterpreterInternalError(message.toString())

  /**
   * An instruction HotSwan does not implement. Like [internalError], it must not reach the
   * interpreted program's handlers: a user's `runCatching { }` would otherwise run its fallback on
   * an abandoned frame.
   */
  private fun notImplemented(opName: String, deferred: String): Nothing =
    throw InterpreterInternalError("$opName not yet implemented ($deferred)")

  /** Internal control-flow exception that carries a return value out of the dispatch loop. */
  private class InterpreterReturnSignal(val value: Any?) : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this // cheap: no stack trace
  }

  private companion object {
    private const val COMPOSER_INTERNAL_NAME = "androidx/compose/runtime/Composer"
    private const val START_RESTART_GROUP = "startRestartGroup"

    private const val REMEMBERED_VALUE_NAME = "rememberedValue"
    private const val UPDATE_REMEMBERED_VALUE_NAME = "updateRememberedValue"
    private const val FUNCTION_KEY_META_DESC = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"

    /**
     * Name of the static helper the compiler plugin emits on a data class's `_INTERP` sibling with
     * the original constructor body, receiver first: `(L<owner>;<ctorArgs>)V`. Must match
     * `ClassSplitter.CTOR_STATIC_HELPER_NAME`; the modules share no artifact, so the string is the
     * contract.
     */
    private const val CTOR_STATIC_HELPER_NAME = "hotswanInit"
  }
}
