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
package com.skydoves.compose.hotswan

import com.intellij.openapi.diagnostic.Logger

/**
 * The plugin's durable log.
 *
 * The tool window's list and the HTTP bridge's ring buffer die with the session, and the plugin collects no
 * analytics, so `idea.log` is the only diagnostic a user can attach to a support request. Every entry that
 * reaches the tool window is mirrored here (one funnel: [HotSwanService.addLogEntry]), plus the raw Gradle
 * stdout of any failed invocation ([gradleFailure], called from `HotReloadService.invokeGradleHotReload`).
 *
 * Two constraints:
 *
 * 1. Never [Logger.error]. In the IntelliJ platform it raises an IDE Fatal Error with a report dialog, and a
 *    user's own compile error is not an IDE fault. Errors are logged at `warn`, everything else at `info`;
 *    both reach `idea.log` at the platform's default level.
 * 2. Logging can never break a reload. Every call is wrapped, so a `Logger` failure in a stripped or headless
 *    IDE degrades to silence.
 */
internal object HotSwanPluginLog {

  /**
   * The `#`-prefixed form is the platform convention for a non-class category, and it is what a user
   * types into *Help → Diagnostic Tools → Debug Log Settings* to raise the level for a support run.
   */
  private val LOG: Logger = Logger.getInstance("#com.skydoves.compose.hotswan")

  /**
   * Mirrors one tool-window entry. [LogEntry.color] is the severity the user sees on screen, so `idea.log`
   * and the tool window never disagree about what was an error.
   */
  fun mirror(entry: LogEntry) {
    runCatching {
      val line = "[hotswan] ${entry.message}"
      // WARN is mirrored at `warn`, not folded into `info`: `idea.log` is the only durable artifact, and the
      // amber family (`partial`, `not-rendered`, `nothing-installed`) is where "part of your edit is not
      // live" is reported.
      if (entry.color == LogColor.ERROR || entry.color == LogColor.WARN) LOG.warn(line) else LOG.info(line)
    }
  }

  /** The raw stdout block of a failed hot-reload Gradle invocation; see `buildGradleFailureLogRecord`. */
  fun gradleFailure(record: String) {
    runCatching { LOG.warn("[hotswan] $record") }
  }

  /** A failure the plugin caught and cannot show anywhere else, with its stack. */
  fun warn(message: String, cause: Throwable) {
    runCatching { LOG.warn("[hotswan] $message", cause) }
  }
}
