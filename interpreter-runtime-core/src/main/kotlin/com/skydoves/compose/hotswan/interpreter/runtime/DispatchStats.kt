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
package com.skydoves.compose.hotswan.interpreter.runtime

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Dispatch counters. Every instrumented method body that reaches [Interpreter.dispatch] calls
 * [increment] once: an atomic increment of the total plus a per-class counter.
 *
 * The cost is a few nanoseconds, small next to the dispatch itself. The per-class map is capped at
 * [MAX_TRACKED_CLASSES] so a flood of generated classes cannot grow it without bound.
 *
 * [HotSwanV2Server] returns [snapshot] in its `STATS_RESPONSE` (`0x14`) to a `STATS_REQUEST`
 * (`0x13`); the IDE polls while connected.
 *
 * Thread-safe through atomic and concurrent primitives. [snapshot] is a point-in-time view in which
 * each field is consistent. [reset] is not atomic across the total and the map, which is acceptable
 * for a user-triggered diagnostics reset.
 */
internal object DispatchStats {

  /** Total [Interpreter.dispatch] calls since process start or the last [reset]. */
  val totalDispatches: AtomicLong = AtomicLong(0L)

  /** Per-class dispatch counts, keyed by JVM internal name (for example `com/example/HomeContent`). */
  val perClass: ConcurrentHashMap<String, AtomicLong> = ConcurrentHashMap()

  /**
   * Maximum distinct class names tracked in [perClass]; dispatches into untracked classes still count
   * toward [totalDispatches]. Far above a typical screen's class count, low enough that a runaway
   * class explosion cannot exhaust memory.
   */
  private const val MAX_TRACKED_CLASSES: Int = 1024

  /** Number of entries in [snapshot]'s `topN` array (the IDE's hottest-classes view). */
  private const val SNAPSHOT_TOP_N: Int = 10

  /** Counts one dispatch. Runs on every interpreted method invocation. */
  fun increment(internalName: String) {
    totalDispatches.incrementAndGet()
    // Existing entry: one atomic increment.
    perClass[internalName]?.let {
      it.incrementAndGet()
      return
    }
    // New class: add a counter only below the cap; the total still counts every dispatch.
    if (perClass.size < MAX_TRACKED_CLASSES) {
      perClass.computeIfAbsent(internalName) { AtomicLong(0L) }.incrementAndGet()
    }
  }

  /**
   * Resets every counter (the IDE's "Reset" action, or tests). Not atomic across the total and the
   * map, so a racing dispatch can be counted once too often.
   */
  fun reset() {
    totalDispatches.set(0L)
    perClass.clear()
  }

  /**
   * The counters as JSON:
   *
   * ```json
   * {
   *   "total": 1234567,
   *   "tracked": 87,
   *   "topN": [
   *     {"class": "com/example/HomeContent", "count": 412345},
   *     {"class": "com/example/Details",    "count": 220110},
   *     …
   *   ]
   * }
   * ```
   *
   * `tracked` is the number of distinct class names in [perClass]; `topN` is sorted by count,
   * descending, capped at [SNAPSHOT_TOP_N]. Hand-rolled, with no escaping needed: a valid internal
   * name cannot contain `"` or a backslash.
   */
  fun snapshot(): String {
    val total = totalDispatches.get()
    val entries = perClass.entries
      .map { it.key to it.value.get() }
      .sortedByDescending { it.second }
      .take(SNAPSHOT_TOP_N)
    val sb = StringBuilder(64 + entries.size * 80)
    sb.append("{\"total\":").append(total)
      .append(",\"tracked\":").append(perClass.size)
      .append(",\"topN\":[")
    for ((i, e) in entries.withIndex()) {
      if (i > 0) sb.append(',')
      sb.append("{\"class\":\"").append(e.first).append("\",\"count\":").append(e.second).append('}')
    }
    sb.append("]}")
    return sb.toString()
  }
}
