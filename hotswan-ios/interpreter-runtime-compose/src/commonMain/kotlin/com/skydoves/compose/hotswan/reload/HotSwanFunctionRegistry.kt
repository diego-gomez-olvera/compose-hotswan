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
 * Compile-time-resolved plain calls for [OP_INVOKE_REGISTERED], such as `Modifier` factories:
 * `register(<id>) { args -> (args[0] as Modifier).padding(args[1] as Dp) }`. Arguments arrive in push order, with an
 * extension receiver at `args[0]`. An unregistered id has no fallback, so `validateOpStream` rejects the stream.
 * Copy-on-write map behind an [AtomicReference]; [register] is an idempotent CAS.
 */
object HotSwanFunctionRegistry {

  private val functions = AtomicReference<Map<Int, (Array<Any?>) -> Any?>>(emptyMap())

  /** Registers (or re-registers) the compiled function closure for [id]. Idempotent and thread-safe. */
  fun register(id: Int, fn: (Array<Any?>) -> Any?) {
    while (true) {
      val cur = functions.load()
      if (cur[id] === fn) return
      if (functions.compareAndSet(cur, cur + (id to fn))) return
    }
  }

  /** The function for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): ((Array<Any?>) -> Any?)? = functions.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_INVOKE_REGISTERED]. */
  fun isRegistered(id: Int): Boolean = functions.load().containsKey(id)

  /** Test hook: drops every registration. */
  fun clear() {
    functions.store(emptyMap())
  }
}
