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

import androidx.compose.runtime.MutableDoubleState
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Compile-time-resolved property writes for [OP_INVOKE_SETTER], the write half of [HotSwanGetterRegistry]; mainly an
 * event lambda assigning an outer delegated local such as `var focused by remember { mutableStateOf(false) }`.
 *
 * The State-family setters are registered by this object itself (and kept by [clear]), since every delegate write needs
 * them. Their id formula `"<classFq>.<prop>=".hashCode()` is shared with the producer and `OpStreamIdParityAudit`. An
 * unregistered id has no fallback, so `validateOpStream` rejects the stream.
 */
object HotSwanSetterRegistry {

  /** `"androidx.compose.runtime.MutableState.value=".hashCode()`: the setter behind every delegate write. */
  val MUTABLE_STATE_VALUE_SET: Int = "androidx.compose.runtime.MutableState.value=".hashCode()

  /** Primitive-State setters, same `"<classFq>.<prop>=".hashCode()` formula. */
  val MUTABLE_INT_STATE_SET: Int = "androidx.compose.runtime.MutableIntState.intValue=".hashCode()
  val MUTABLE_LONG_STATE_SET: Int = "androidx.compose.runtime.MutableLongState.longValue=".hashCode()
  val MUTABLE_FLOAT_STATE_SET: Int = "androidx.compose.runtime.MutableFloatState.floatValue=".hashCode()
  val MUTABLE_DOUBLE_STATE_SET: Int = "androidx.compose.runtime.MutableDoubleState.doubleValue=".hashCode()

  /** The universal ids registered by this object; must match `OpStreamIdParityAudit.UNIVERSAL_SETTER_IDS`. */
  val universalIds: Set<Int>
    get() = setOf(
      MUTABLE_STATE_VALUE_SET,
      MUTABLE_INT_STATE_SET,
      MUTABLE_LONG_STATE_SET,
      MUTABLE_FLOAT_STATE_SET,
      MUTABLE_DOUBLE_STATE_SET,
    )

  private val setters = AtomicReference<Map<Int, (Any?, Any?) -> Unit>>(universalSetters())

  @Suppress("UNCHECKED_CAST")
  private fun universalSetters(): Map<Int, (Any?, Any?) -> Unit> = mapOf(
    MUTABLE_STATE_VALUE_SET to { r, v -> (r as MutableState<Any?>).value = v },
    MUTABLE_INT_STATE_SET to { r, v -> (r as MutableIntState).intValue = v as Int },
    MUTABLE_LONG_STATE_SET to { r, v -> (r as MutableLongState).longValue = v as Long },
    MUTABLE_FLOAT_STATE_SET to { r, v -> (r as MutableFloatState).floatValue = v as Float },
    MUTABLE_DOUBLE_STATE_SET to { r, v -> (r as MutableDoubleState).doubleValue = v as Double },
  )

  /** Registers (or re-registers) the compiled setter closure for [id]. Idempotent and thread-safe. */
  fun register(id: Int, setter: (Any?, Any?) -> Unit) {
    while (true) {
      val cur = setters.load()
      if (cur[id] === setter) return
      if (setters.compareAndSet(cur, cur + (id to setter))) return
    }
  }

  /** The setter for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): ((Any?, Any?) -> Unit)? = setters.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_INVOKE_SETTER]. */
  fun isRegistered(id: Int): Boolean = setters.load().containsKey(id)

  /** Test hook: drops custom registrations but keeps the universal State-family setters. */
  fun clear() {
    setters.store(universalSetters())
  }
}
