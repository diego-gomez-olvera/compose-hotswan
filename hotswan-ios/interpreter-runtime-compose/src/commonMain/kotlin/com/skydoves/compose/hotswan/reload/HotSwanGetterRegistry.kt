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

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Compile-time-resolved property reads, keyed by int id, for [OP_INVOKE_GETTER] (for example
 * `register(<id>) { r -> (r as AppTheme).h2 }`, registered by the module's `@HotSwanExitRegistrarFn` registrar, since
 * Kotlin/Native has no reflection). An unregistered id has no fallback, so `validateOpStream` rejects the stream.
 * Copy-on-write map behind an [AtomicReference]; [register] is an idempotent CAS.
 */
object HotSwanGetterRegistry {

  /**
   * The universal enum-ordinal getter, registered by this object: a private enum's entries cannot be referenced from a
   * registrar in another file, so the producer's ordinal comparison needs an id only the runtime can provide. Must match
   * `OpStreamWireTable.UNIVERSAL_GETTER_IDS`.
   */
  val ENUM_ORDINAL: Int = "kotlin.Enum.ordinal".hashCode()

  private fun universalGetters(): Map<Int, (Any?) -> Any?> = mapOf(
    ENUM_ORDINAL to { r -> (r as Enum<*>).ordinal },
  )

  private val getters = AtomicReference<Map<Int, (Any?) -> Any?>>(universalGetters())

  /** Registers (or re-registers) the compiled getter closure for [id]. Idempotent and thread-safe. */
  fun register(id: Int, getter: (Any?) -> Any?) {
    while (true) {
      val cur = getters.load()
      if (cur[id] === getter) return
      if (getters.compareAndSet(cur, cur + (id to getter))) return
    }
  }

  /** The getter for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): ((Any?) -> Any?)? = getters.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_INVOKE_GETTER]. */
  fun isRegistered(id: Int): Boolean = getters.load().containsKey(id)

  /** Test hook: drops custom registrations and re-registers the universal getters, which are never cleared. */
  fun clear() {
    getters.store(universalGetters())
  }
}
