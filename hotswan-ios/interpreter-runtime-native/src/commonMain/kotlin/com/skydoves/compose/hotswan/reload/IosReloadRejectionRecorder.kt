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
package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Why a funKey was refused. The installer returns a bare `Boolean`, so it records its reason here keyed by
 * funKey, and [OpStreamReloadHandler.handle] drains the entries for the keys it rejected in the same push.
 * Lives in this module because the dependency points compose -> native. Copy-on-write behind an
 * [AtomicReference], and bounded to [MAX_PENDING] entries in case nothing drains it.
 */
@OptIn(ExperimentalAtomicApi::class)
object IosReloadRejectionRecorder {

  /** Ceiling on undrained entries; far above any real push's stream count. */
  const val MAX_PENDING: Int = 64

  private val pending = AtomicReference<Map<Int, String>>(emptyMap())

  /** Records why [funKey] was refused; the first reason per push wins and blank reasons are ignored. */
  fun record(funKey: Int, reason: String) {
    if (reason.isBlank()) return
    while (true) {
      val cur = pending.load()
      if (funKey in cur || cur.size >= MAX_PENDING) return
      if (pending.compareAndSet(cur, cur + (funKey to reason))) return
    }
  }

  /** Reads and removes [funKey]'s reason, or null when none was recorded for this push. */
  fun consume(funKey: Int): String? {
    while (true) {
      val cur = pending.load()
      val reason = cur[funKey] ?: return null
      if (pending.compareAndSet(cur, cur - funKey)) return reason
    }
  }

  /** Drops everything pending at the end of a push, so a reason never explains a later rejection. */
  fun clear() {
    pending.store(emptyMap())
  }

  /** Test-only reset (process singleton would otherwise leak reasons across unit tests). */
  fun resetForTest() {
    clear()
  }
}
