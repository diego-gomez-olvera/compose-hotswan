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

import androidx.compose.runtime.Composer
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Invokes one compiled value-returning `@Composable` (`collectAsStateWithLifecycle()`, ...) with the interpreter's
 * [args], the live [composer] and `$changed`, and returns its result. Generated in the app module, since the lowered
 * call cannot be written from the interpreter's non-composable position.
 */
typealias HotSwanValueExitInvoker = (args: Array<Any?>, composer: Composer, changed: Int) -> Any?

/**
 * The [HotSwanExitRegistry] counterpart for value-returning composables, used by [OP_INVOKE_COMPOSABLE_VALUE]. Invoked
 * with the block's live composer, so the target's own slots survive a same-stream reload. An unregistered id has no
 * fallback (the op must push a result), so `validateOpStream` rejects the stream. Copy-on-write map behind an
 * [AtomicReference]; [register] is an idempotent CAS.
 */
object HotSwanValueExitRegistry {

  private val invokers = AtomicReference<Map<Int, HotSwanValueExitInvoker>>(emptyMap())

  /** Registers (or re-registers) the value-returning invoker for composable [id]. Idempotent and thread-safe. */
  fun register(id: Int, invoker: HotSwanValueExitInvoker) {
    while (true) {
      val cur = invokers.load()
      if (cur[id] === invoker) return
      if (invokers.compareAndSet(cur, cur + (id to invoker))) return
    }
  }

  /** The invoker for [id], or null; the install-time gate rejects a stream that references a missing id. */
  fun lookup(id: Int): HotSwanValueExitInvoker? = invokers.load()[id]

  /** Whether [id] is registered: the `validateOpStream` predicate for [OP_INVOKE_COMPOSABLE_VALUE]. */
  fun isRegistered(id: Int): Boolean = invokers.load().containsKey(id)

  /** Test hook: drops every registration. */
  fun clear() {
    invokers.store(emptyMap())
  }
}
