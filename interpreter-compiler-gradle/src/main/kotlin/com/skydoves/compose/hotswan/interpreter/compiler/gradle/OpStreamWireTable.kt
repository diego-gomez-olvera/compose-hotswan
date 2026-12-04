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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

/**
 * The op-stream wire table: each opcode's operand width, which operands are registered ids, and which are
 * nested streams.
 *
 * Transcribed from the runtime's `Interpreter` dispatch, which is the authority; every entry is checkable
 * against a `when (op)` branch there. A wrong width silently desynchronises a stream walk and turns unrelated
 * operands into false findings.
 *
 * - width: the stream is a flat `Int` array, so nothing can be located without it. [OP_INVOKE_COMPOSABLE]
 *   (the most common opcode) is variable width (`2 + argCount`), which is why this is a function, not a map.
 * - id operands: operands that must resolve against the registrar's registries. A stream carrying an
 *   unregistered id is rejected on device while the build reports the composable covered.
 * - nested operands: a const index holding a whole sub-stream (`if` arms, `elvis`, `forEach` bodies, inline
 *   callees, content lambdas). These must be recursed into; a walk that stops at the top level inspects only a
 *   fraction of the real ids and reports a meaningless zero.
 *
 * The table must be complete: an opcode missing here makes every stream using it decline the walk, and the
 * audit's `declined` counter is what keeps that from reading as a clean result.
 */
internal object OpStreamWireTable {

  /** What one opcode's operands mean. `width` excludes the opcode itself. */
  data class Shape(
    val width: Int,
    /** 1-based operand slots holding a registered id. */
    val idSlots: List<Int> = emptyList(),
    /** 1-based operand slots holding a const index that resolves to a nested stream. */
    val nestedSlots: List<Int> = emptyList(),
  )

  /**
   * The shape of [op] given the stream and the opcode's position, or null when the opcode is unknown.
   *
   * Takes `ops`/`at` because [OP_INVOKE_COMPOSABLE]'s width depends on its own `argCount` operand. Returns null
   * rather than a guess: an unknown opcode must disable the walk for that stream, never be assumed zero-width.
   */
  fun shapeAt(ops: List<Int>, at: Int): Shape? {
    val op = ops[at]
    if (op == OP_INVOKE_COMPOSABLE) {
      // `[4, composableId, argCount, argConst0, …, argConst(argCount-1)]`: the arg consts are constants, not
      // nested streams, so they are walked over but not descended into.
      val argCount = ops.getOrNull(at + 2) ?: return null
      if (argCount < 0) return null // a negative count cannot be trusted to advance the walk
      return Shape(width = 2 + argCount, idSlots = listOf(1))
    }
    if (op == OP_INVOKE_COMPOSABLE_MULTI_CONTENT) {
      // `[37, id, n, s1, c1, …, sn, cn]`: n (shape, const) slot pairs. Each non-negative const is a nested
      // stream and is descended into (as for op 6); a -1 const is an omitted defaulted slot and is skipped.
      // Shape flags are never ids.
      val n = ops.getOrNull(at + 2) ?: return null
      if (n < 0) return null
      val nested = (0 until n).map { 4 + 2 * it }.filter { ops.getOrNull(at + it) != -1 }
      return Shape(width = 2 + 2 * n, idSlots = listOf(1), nestedSlots = nested)
    }
    if (op == OP_MEMO_SLOTS) {
      // `[48, n, d0 … d(n-1)]`: n slot descriptors (stack depths or negative kinds). No id, no nested stream.
      val n = ops.getOrNull(at + 1) ?: return null
      if (n < 0) return null
      return Shape(width = 1 + n)
    }
    return SHAPES[op]
  }

  /**
   * Fixed-width opcodes. An opcode absent here makes the walk decline the stream.
   *
   * Group keys ([OP_START_REPLACE_GROUP], [OP_START_MOVABLE_GROUP]) and local slots are deliberately not id
   * slots: they are Compose composite keys and array indices, and checking them against the registry would
   * report every stream as broken.
   */
  private val SHAPES: Map<Int, Shape> = buildMap {
    put(OP_REMEMBER_STATE, Shape(1))
    put(OP_EMIT, Shape(1))
    put(OP_INVOKE_EMIT, Shape(2, idSlots = listOf(1))) // thunkId
    // OP_INVOKE_COMPOSABLE (4) is variable-width, handled in [shapeAt].
    put(OP_REMEMBER_VALUE, Shape(1))
    put(OP_INVOKE_COMPOSABLE_CONTENT, Shape(2, idSlots = listOf(1), nestedSlots = listOf(2)))
    put(OP_LOAD_CONST, Shape(1))
    put(OP_LOAD_PARAM, Shape(1))
    put(OP_INVOKE_COMPOSABLE_STACK, Shape(2, idSlots = listOf(1)))
    put(OP_CONSUME_COMPOSITION_LOCAL, Shape(1, idSlots = listOf(1)))
    put(OP_INVOKE_GETTER, Shape(1, idSlots = listOf(1)))
    put(OP_PUSH_DEFAULT_OMITTED, Shape(0))
    put(OP_INVOKE_REGISTERED, Shape(2, idSlots = listOf(1)))
    put(OP_INVOKE_COMPOSABLE_VALUE, Shape(2, idSlots = listOf(1))) // slot 2 is an arg count, not an id
    put(OP_STORE_LOCAL, Shape(1))
    put(OP_LOAD_LOCAL, Shape(1))
    put(OP_REMEMBER_STATE_CONST, Shape(1))
    put(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, Shape(2, idSlots = listOf(1), nestedSlots = listOf(2)))
    put(OP_MAKE_LAMBDA, Shape(2, idSlots = listOf(1))) // slot 2 is a capture count
    put(OP_INVOKE_INLINE_COMPOSABLE, Shape(2, nestedSlots = listOf(1))) // inlined body: no id of its own
    put(OP_NOT, Shape(0))
    put(OP_IF_VALUE, Shape(2, nestedSlots = listOf(1, 2)))
    put(OP_CMP_EQ, Shape(0))
    put(OP_CMP_NE, Shape(0))
    put(OP_PUSH_NULL, Shape(0))
    put(OP_ELVIS, Shape(1, nestedSlots = listOf(1)))
    put(OP_START_REPLACE_GROUP, Shape(1)) // a Compose group key, not a registered id
    put(OP_END_REPLACE_GROUP, Shape(0))
    put(OP_IF, Shape(4, nestedSlots = listOf(2, 4))) // [29, thenKey, thenNested, elseKey, elseNested]
    put(OP_FOREACH, Shape(4, nestedSlots = listOf(2))) // [30, groupKey, bodyNested, itemSlot, indexSlot]
    put(OP_REPEAT, Shape(3, nestedSlots = listOf(2))) // [49, groupKey, bodyNested, indexSlot]: op 30 without
    // the element slot; the group key is a Compose key and the index a local, so neither is an id.
    put(OP_START_MOVABLE_GROUP, Shape(1)) // a group key
    put(OP_END_MOVABLE_GROUP, Shape(0))
    put(OP_INVOKE_PARAM_CONTENT, Shape(1)) // invokes a live params[i] lambda, deliberately id-free
    put(OP_REMEMBER_VALUE_SLOT, Shape(1)) // [34, slot]: slot operand, no id (the factory id is carried by op 19)
    put(OP_BUILD_LIST, Shape(1)) // [35, n]: element count, no id
    put(OP_REMEMBER_KEYED_VALUE_SLOT, Shape(2)) // [36, n, slot]: key count + slot, no id
    put(OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, Shape(3, idSlots = listOf(1), nestedSlots = listOf(2)))
    put(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, Shape(3, idSlots = listOf(1), nestedSlots = listOf(2)))
    put(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2, Shape(3, idSlots = listOf(1), nestedSlots = listOf(2)))
    put(OP_BUILD_SET, Shape(1)) // [41, n]: element count, no id
    // [42, nestedConstIdx, arity, capCount]: the suspend-lambda body is a nested stream; no id of its own.
    put(OP_PUSH_SUSPEND_LAMBDA, Shape(3, nestedSlots = listOf(1)))
    // [43, setterId]: the id may be a runtime-primed universal (State-family `value=`), which no registrar
    // sidecar carries, so the audit unions [UNIVERSAL_SETTER_IDS] into its registered set.
    put(OP_INVOKE_SETTER, Shape(1, idSlots = listOf(1)))
    put(OP_POP, Shape(0)) // statement-position discard
    put(OP_RETURN_VALUE, Shape(0)) // pop-as-stream-return, top-level tail only
    put(OP_PUSH_PLAIN_LAMBDA0, Shape(2, nestedSlots = listOf(1))) // ops-encoded remember factory
    // [47, nestedConstIdx, arity, capCount]: an n-ary event lambda as data. The body is a nested plain stream
    // (params = invocation args + captures); no id of its own. Same shape as op 42 without the suspend bit.
    put(OP_PUSH_PLAIN_LAMBDA_N, Shape(3, nestedSlots = listOf(1)))
    // [50, argCount]: invoking a plain function value the stream loaded. No id, the receiver is a live lambda.
    put(OP_INVOKE_FUNCTION_VALUE, Shape(1))
    // [51]: an early `return` from a Unit body. It ends the frame and carries nothing.
    put(OP_RETURN, Shape(0))
    // [52, argCount]: invoking a `@Composable` lambda value the stream loaded (and its scope). No id.
    put(OP_INVOKE_CONTENT_VALUE, Shape(1))
    // [53, nestedConstIdx, capCount, cached, key]: a local `@Composable` lambda built from its body stream. No id.
    put(OP_MAKE_COMPOSABLE_LAMBDA, Shape(4, nestedSlots = listOf(1)))
    // [54, key, tracked]: the key of the next content op's lambda. No id.
    put(OP_CONTENT_LAMBDA_KEY, Shape(2))
    // [55, keyConstIdx, defaultConstIdx, kind]: a literal read through the patch overlay. No id, nothing nested.
    put(OP_LOAD_LITERAL, Shape(3))
  }

  /** Universal getter ids the runtime primes itself in `HotSwanGetterRegistry`'s initializer. */
  val UNIVERSAL_GETTER_IDS: Set<Int> = setOf(
    "kotlin.Enum.ordinal".hashCode(),
  )

  /**
   * Universal setter ids the runtime primes itself (`HotSwanSetterRegistry`'s initializer); no registrar sidecar
   * lists them. The formula mirrors the runtime exactly: `"<classFq>.<prop>=".hashCode()`. The parity audit unions
   * these into its registered-id set so an op 43 carrying one is never reported unregistered.
   */
  val UNIVERSAL_SETTER_IDS: Set<Int> = setOf(
    "androidx.compose.runtime.MutableState.value=".hashCode(),
    "androidx.compose.runtime.MutableIntState.intValue=".hashCode(),
    "androidx.compose.runtime.MutableLongState.longValue=".hashCode(),
    "androidx.compose.runtime.MutableFloatState.floatValue=".hashCode(),
    "androidx.compose.runtime.MutableDoubleState.doubleValue=".hashCode(),
  )

  // The opcode numbers. Hard-coded rather than imported: `:interpreter-compiler-gradle` must not depend on the
  // KN runtime module, and a silent drift in either half should surface as a declined walk, not be followed.
  const val OP_REMEMBER_STATE: Int = 1
  const val OP_EMIT: Int = 2
  const val OP_INVOKE_EMIT: Int = 3
  const val OP_INVOKE_COMPOSABLE: Int = 4
  const val OP_REMEMBER_VALUE: Int = 5
  const val OP_INVOKE_COMPOSABLE_CONTENT: Int = 6
  const val OP_LOAD_CONST: Int = 7
  const val OP_LOAD_PARAM: Int = 8
  const val OP_INVOKE_COMPOSABLE_STACK: Int = 9
  const val OP_CONSUME_COMPOSITION_LOCAL: Int = 10
  const val OP_INVOKE_GETTER: Int = 11
  const val OP_PUSH_DEFAULT_OMITTED: Int = 12
  const val OP_INVOKE_REGISTERED: Int = 13
  const val OP_INVOKE_COMPOSABLE_VALUE: Int = 14
  const val OP_STORE_LOCAL: Int = 15
  const val OP_LOAD_LOCAL: Int = 16
  const val OP_REMEMBER_STATE_CONST: Int = 17
  const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED: Int = 18
  const val OP_MAKE_LAMBDA: Int = 19
  const val OP_INVOKE_INLINE_COMPOSABLE: Int = 20
  const val OP_NOT: Int = 21
  const val OP_IF_VALUE: Int = 22
  const val OP_CMP_EQ: Int = 23
  const val OP_CMP_NE: Int = 24
  const val OP_PUSH_NULL: Int = 25
  const val OP_ELVIS: Int = 26
  const val OP_START_REPLACE_GROUP: Int = 27
  const val OP_END_REPLACE_GROUP: Int = 28
  const val OP_IF: Int = 29
  const val OP_FOREACH: Int = 30
  const val OP_START_MOVABLE_GROUP: Int = 31
  const val OP_END_MOVABLE_GROUP: Int = 32
  const val OP_INVOKE_PARAM_CONTENT: Int = 33
  const val OP_REMEMBER_VALUE_SLOT: Int = 34
  const val OP_BUILD_LIST: Int = 35
  const val OP_REMEMBER_KEYED_VALUE_SLOT: Int = 36
  const val OP_INVOKE_COMPOSABLE_MULTI_CONTENT: Int = 37
  const val OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED: Int = 38
  const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED: Int = 39
  const val OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2: Int = 40
  const val OP_BUILD_SET: Int = 41
  const val OP_PUSH_SUSPEND_LAMBDA: Int = 42
  const val OP_INVOKE_SETTER: Int = 43
  const val OP_POP: Int = 44
  const val OP_RETURN_VALUE: Int = 45
  const val OP_PUSH_PLAIN_LAMBDA0: Int = 46
  const val OP_PUSH_PLAIN_LAMBDA_N: Int = 47

  // Variable-width (its count operand is at `i + 1`), so it lives in [shapeAt] rather than [SHAPES].
  const val OP_MEMO_SLOTS: Int = 48
  const val OP_REPEAT: Int = 49
  const val OP_INVOKE_FUNCTION_VALUE: Int = 50
  const val OP_RETURN: Int = 51
  const val OP_INVOKE_CONTENT_VALUE: Int = 52
  const val OP_MAKE_COMPOSABLE_LAMBDA: Int = 53
  const val OP_CONTENT_LAMBDA_KEY: Int = 54
  const val OP_LOAD_LITERAL: Int = 55

  /**
   * The highest opcode this table knows. A stream using anything above it declines rather than mis-walks.
   *
   * This is a ceiling, not a claim that every value below it is modelled: `shapeAt` returning null is what
   * declines a walk. Raising it does not widen coverage.
   */
  const val HIGHEST_KNOWN_OPCODE: Int = OP_LOAD_LITERAL
}
