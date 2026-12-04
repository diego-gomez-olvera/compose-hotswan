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

import androidx.compose.runtime.CompositionLocal
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * `CompositionLocal`s for [OP_CONSUME_COMPOSITION_LOCAL], keyed by int id. The op consumes the local on device through
 * the live `Composer.consume` rather than shipping a value, so it reads the current provider and a provider change
 * invalidates the interpreted body like compiled `LocalX.current`. An unregistered id has no fallback, so
 * `validateOpStream` rejects the stream. Copy-on-write map behind an [AtomicReference]; [register] is an idempotent CAS.
 */
object HotSwanCompositionLocalRegistry {

  private val locals = AtomicReference<Map<Int, CompositionLocal<*>>>(emptyMap())

  /** Registers (or re-registers) the [CompositionLocal] for [id]. Idempotent and thread-safe. */
  fun register(id: Int, local: CompositionLocal<*>) {
    while (true) {
      val cur = locals.load()
      if (cur[id] === local) return
      if (locals.compareAndSet(cur, cur + (id to local))) return
    }
  }

  /** The local for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): CompositionLocal<*>? = locals.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_CONSUME_COMPOSITION_LOCAL]. */
  fun isRegistered(id: Int): Boolean = locals.load().containsKey(id)

  /** Test hook: drops every registration. */
  fun clear() {
    locals.store(emptyMap())
  }
}
