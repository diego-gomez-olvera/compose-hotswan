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
package com.skydoves.compose.hotswan.ios

/**
 * Per-tick decisions of `HotSwanReloadableRoot`'s periodic state save, the only writer of
 * `hotswan_state.bin`. Each is a latch: write only changed bytes, log key counts and drop kinds
 * only when they change, report oversize once, and report each drift pair once.
 *
 * The write latch advances only in [commitWrite], after a successful write, so a failed write is
 * retried instead of silently stopping saves. Pure: the caller supplies facts and performs the IO.
 */
internal class PeriodicSaveDecider {

  /** Bytes last committed to disk, not merely attempted. See [commitWrite]. */
  private var lastWritten: ByteArray? = null

  /** Last key count that produced a log line. `-1` so the first tick always logs, including 0 keys. */
  private var lastLoggedKeyCount: Int = -1

  /** Drift pairs already reported, as `"scope|orphan|replacement"`. */
  private val reportedDrift: MutableSet<String> = HashSet()

  /** How many distinct drop reasons have been reported. A count, never the rendered string. */
  private var reportedDropKinds: Int = 0

  /** The oversize tripwire fires once, never per tick. */
  private var reportedOversized: Boolean = false

  /** What this tick should do. `bytesToWrite == null` means no write. */
  data class Plan(
    val bytesToWrite: ByteArray? = null,
    val logKeyCountLine: Boolean = false,
    val oversizedNote: String? = null,
    val freshDrift: List<HotSwanStateDiagnostics.DriftPair> = emptyList(),
    val dropSummaryLine: Boolean = false,
  ) {
    // `ByteArray` has reference equality, so compare contents explicitly.
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      val o = other as? Plan ?: return false
      return (bytesToWrite?.contentEquals(o.bytesToWrite) ?: (o.bytesToWrite == null)) &&
        logKeyCountLine == o.logKeyCountLine &&
        oversizedNote == o.oversizedNote &&
        freshDrift == o.freshDrift &&
        dropSummaryLine == o.dropSummaryLine
    }

    override fun hashCode(): Int {
      var h = bytesToWrite?.contentHashCode() ?: 0
      h = 31 * h + logKeyCountLine.hashCode()
      h = 31 * h + (oversizedNote?.hashCode() ?: 0)
      h = 31 * h + freshDrift.hashCode()
      h = 31 * h + dropSummaryLine.hashCode()
      return h
    }
  }

  /**
   * Decides this tick.
   *
   * @param keyCount how many keys `performSave()` returned.
   * @param encoded the codec's output, or null when nothing is saved; encoding every tick is the
   *   change detector.
   * @param oversizedNote `describeOversizedStateFile(...)`'s result for this encoding, or null.
   * @param drift `HotSwanStateDiagnostics.detectDrift(...)`'s result for this tick.
   * @param dropKindCount `HotSwanStateCodec.dropKindCount()`.
   */
  fun onTick(
    keyCount: Int,
    encoded: ByteArray?,
    oversizedNote: String?,
    drift: List<HotSwanStateDiagnostics.DriftPair>,
    dropKindCount: Int,
  ): Plan {
    // Write only when something is saved and the encoding changed since the last committed write.
    val bytesToWrite = when {
      encoded == null -> null
      lastWritten == null -> encoded
      encoded.contentEquals(lastWritten) -> null
      else -> encoded
    }

    // Only alongside a real encoding: with nothing saved there is no file size to report.
    val oversized = if (encoded != null && !reportedOversized && oversizedNote != null) {
      reportedOversized = true
      oversizedNote
    } else {
      null
    }

    val logKeys = keyCount != lastLoggedKeyCount
    if (logKeys) lastLoggedKeyCount = keyCount

    // Incremental: only pairs never reported before. `add` returning false means already seen.
    val fresh = drift.filter { reportedDrift.add("${it.scope}|${it.orphanKey}|${it.replacementKey}") }

    val dropLine = dropKindCount > reportedDropKinds
    if (dropLine) reportedDropKinds = dropKindCount

    return Plan(
      bytesToWrite = bytesToWrite,
      logKeyCountLine = logKeys,
      oversizedNote = oversized,
      freshDrift = fresh,
      dropSummaryLine = dropLine,
    )
  }

  /** Records that [bytes] reached disk. Call only after a successful write. */
  fun commitWrite(bytes: ByteArray) {
    lastWritten = bytes
  }
}
