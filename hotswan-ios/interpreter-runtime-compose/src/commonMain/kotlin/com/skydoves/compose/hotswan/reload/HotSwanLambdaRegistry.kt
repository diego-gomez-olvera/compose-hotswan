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
 * Compiled factories for non-composable lambda literals, keyed by body fingerprint.
 *
 * [OP_MAKE_LAMBDA] pops `captureCount` values and calls the factory for an id with them (first-pushed value at
 * `args[0]`); the compiler registers every eligible literal at baseline compile, since an interpreter-allocated lambda
 * would capture the interpreter frame. The id hashes the enclosing declaration's fqName, the literal's source span and
 * its capture signature, so an unchanged lambda is reused with fresh captures and an edited one has no registered id,
 * which makes `validateOpStream` reject the stream (no fallback exists). Copy-on-write map behind an
 * [AtomicReference]; [register] is an idempotent CAS.
 */
object HotSwanLambdaRegistry {

  private val factories = AtomicReference<Map<Int, (Array<Any?>) -> Any?>>(emptyMap())

  /** Registers (or re-registers) the compiled lambda factory for [id]. Idempotent and thread-safe. */
  fun register(id: Int, factory: (Array<Any?>) -> Any?) {
    while (true) {
      val cur = factories.load()
      if (cur[id] === factory) return
      if (factories.compareAndSet(cur, cur + (id to factory))) return
    }
  }

  /** The factory for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): ((Array<Any?>) -> Any?)? = factories.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_MAKE_LAMBDA]. */
  fun isRegistered(id: Int): Boolean = factories.load().containsKey(id)

  /** Test hook: drops every registration. */
  fun clear() {
    factories.store(emptyMap())
  }
}
