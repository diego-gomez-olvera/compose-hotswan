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
@file:OptIn(ComposeToolingApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.tooling.ComposeToolingApi
import kotlin.coroutines.cancellation.CancellationException

/**
 * Reads the composition errors Compose itself has captured, so the reload gate can tell a body whose slot shape
 * legitimately changed from a broken one (both look the same to [SlotKeyDiffer]).
 *
 * The recomposer captures a composition throwable (`Recomposer.processCompositionError`) and publishes it on
 * `RecomposerInfo.errorState`; this object only reads that state and flattens it to strings. It only captures while
 * Compose's hot-reload mode is armed (by `invalidateGroupsWithKey`), so a clean reading alone proves nothing, and throws
 * inside a body's own extent are caught earlier by `runContained` / `HotSwanNativeBlocks.contain`. The APIs are
 * `commonMain` in `androidx.compose.runtime`, so Kotlin/Native reads them directly.
 */
internal object ComposeErrorProbe {

  /** Logged once per process: the failure is a property of the consumer's Compose runtime, not of a reload. */
  private var announcedFailure = false

  /** One caught composition error, flattened so no Compose type escapes this file. */
  internal data class Caught(val cause: String, val recoverable: Boolean)

  /**
   * Every error Compose is holding, across all running recomposers. Per recomposer, not per funKey, so the caller
   * attributes it against a snapshot taken at install time.
   */
  fun caught(): List<Caught> =
    Recomposer.runningRecomposers.value.mapNotNull { info ->
      info.errorState.value?.let { e ->
        Caught(
          cause = "${e.cause::class.simpleName ?: "Throwable"}: ${(e.cause.message ?: "").take(160)}",
          recoverable = e.isRecoverable,
        )
      }
    }

  /** The [render] value meaning "Compose is holding nothing"; compare against it, never re-spell it. */
  const val NONE: String = "none"

  /**
   * A one-line rendering for a log, or [NONE]. Fails closed: callers keep a reload only on [NONE], so a failed read
   * returns something else. `CancellationException` is rethrown.
   */
  fun render(): String {
    val c = try {
      caught()
    } catch (t: Throwable) {
      if (t is CancellationException) throw t
      if (!announcedFailure) {
        announcedFailure = true
        HotSwanReloadDiag.logUnconditional(
          "HOTSWAN could not read Compose's caught-error state (${t::class.simpleName}: " +
            "${(t.message ?: "").take(160)}) — this app's Compose runtime does not expose it, so HotSwan " +
            "falls back to reverting every reload whose slot shape moves, because it cannot tell a redesign " +
            "from corruption. Reloads still land; the ones that change a composable's slot shape take the " +
            "full reload instead of the fast path. `RecomposerInfo.errorState` arrived in " +
            "androidx.compose.runtime 1.11.",
        )
      }
      return "probe-failed(${t::class.simpleName})"
    }
    if (c.isEmpty()) return NONE
    return c.joinToString("; ") { "${if (it.recoverable) "recoverable" else "FATAL"}=${it.cause}" }
  }
}
