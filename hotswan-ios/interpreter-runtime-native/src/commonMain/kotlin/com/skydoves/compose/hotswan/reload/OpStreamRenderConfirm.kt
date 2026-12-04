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

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * What the composition did with one op-stream push; the `0x1F` confirm's `opstream` channel reports it.
 *  - [installedKeys]: streams the installer accepted.
 *  - [gateArmedKeys]: of those, keys that armed a post-settle state-safety gate (only keys with a compiled
 *    baseline; only these can be measured).
 *  - [gateConsumedKeys]: armed gates since consumed by the recomposition that ran the new body. This proves
 *    the composable re-ran, not that the edit is on screen.
 *  - [gateRevertedKeys]: consumed gates that reverted to the compiled body (the screen shows old code).
 *  - [ungatedComposedKeys]: installed keys with a composition but no gate.
 *
 * `installedKeys - gateArmedKeys` is its own outcome (usually a composable not yet on screen), neither
 * success nor failure.
 */
class OpStreamRenderRecord(
  val generation: Long,
  val installedKeys: Int,
  val gateArmedKeys: Int,
  val gateConsumedKeys: Int,
  val gateRevertedKeys: Int,
  val ungatedComposedKeys: Int = 0,
  /** Consumed gates that accepted without checking slot faithfulness (the `inconclusive-root-count` exit). */
  val gateUnadjudicatedKeys: Int = 0,
) {
  /** Every armed gate has a verdict. False when nothing armed, which must not read as "observed". */
  val allGatesSettled: Boolean get() = gateArmedKeys > 0 && gateConsumedKeys >= gateArmedKeys

  /**
   * The poll's stop condition: nothing further can change. Unlike [allGatesSettled] it is true for a push
   * that armed nothing, since such a record never changes. `internal`: consumers must read
   * [allGatesSettled].
   */
  internal val nothingFurtherToAwait: Boolean get() = allGatesSettled || gateArmedKeys == 0
}

/**
 * Device-side ledger of what the composition did with each op-stream push (the op-stream counterpart of
 * `Interpreter.literalPatchLiveness`). [OpStreamReloadHandler] replies `Ok` before any gate verdict exists;
 * this records the verdicts for the confirm. Written by `HotSwanBlocks` (compose), bracketed by the handler
 * and read by [OpStreamRenderConfirmHandler]; it lives in this module because the dependency points
 * compose -> native.
 *
 * Installs are collected in a window around the handler's compose-thread hop. The accept loop is serial and
 * all writers run on the main thread, so one window at a time is sound; installs outside a window (the
 * reload-delta tier) are not recorded. Only the newest push is kept.
 */
object OpStreamRenderRecorder {

  /**
   * The first op-stream generation. The `0x1F` frame is shared with the literal channel (generations
   * `1, 2, 3, …`), so disjoint ranges let a host tell an older runtime's literal answer apart.
   */
  const val GENERATION_BASE: Long = 1_000_000_000L

  /** Answered when this runtime has no op-stream record at all. Same sentinel the literal channel uses. */
  const val NO_RECORD_GENERATION: Long = LiteralPatchConfirmHandler.NO_SETTLE_RECORD_GENERATION

  /** One key's outcome inside the newest push. Immutable: replaced, never mutated (no torn reads). */
  private class KeyOutcome(
    val armed: Boolean,
    val composed: Boolean,
    val settled: Boolean,
    val kept: Boolean,
    /** Whether the gate that ran actually compared shapes, rather than accepting on inconclusive data. */
    val adjudicated: Boolean = true,
  )

  private val generation = AtomicLong(GENERATION_BASE - 1L)

  /** The newest push's per-key outcomes, or null before the first push has been bracketed. */
  private val newestKeys = AtomicReference<Map<Int, KeyOutcome>?>(null)

  /** The generation [newestKeys] describes; [NO_RECORD_GENERATION] until the first push closes. */
  private val newestGeneration = AtomicLong(NO_RECORD_GENERATION)

  /** The open window's accumulator, or null when no push is being bracketed. */
  private val window = AtomicReference<MutableMap<Int, KeyOutcome>?>(null)

  /**
   * Opens the collection window for one push, on the install thread. An unclosed window is replaced, not
   * merged, so a dead hop's keys never leak into this push.
   */
  fun beginWindow() {
    window.store(LinkedHashMap())
  }

  /**
   * Records one install: [gateArmed] says whether `commitBlock` armed a gate, [composed] whether the
   * composable has a composition handle. No-op without an open window.
   */
  fun recordInstall(key: Int, gateArmed: Boolean, composed: Boolean = gateArmed) {
    window.load()?.put(
      key,
      KeyOutcome(armed = gateArmed, composed = composed || gateArmed, settled = false, kept = true),
    )
  }

  /**
   * Closes the window and publishes it as the newest record; returns its generation, or
   * [NO_RECORD_GENERATION] when no window was open. An empty push still publishes.
   */
  fun endWindow(): Long {
    val collected = window.exchange(null) ?: return NO_RECORD_GENERATION
    val gen = generation.incrementAndFetch()
    // Publish the keys before the generation, so a reader that sees the generation also sees its keys.
    newestKeys.store(collected.toMap())
    newestGeneration.store(gen)
    return gen
  }

  /**
   * Records the post-settle verdict for [key]. Counted only if the newest record armed this key; the write
   * replaces the outcome, so it is idempotent.
   */
  fun recordGateSettled(key: Int, kept: Boolean, adjudicated: Boolean = true) {
    while (true) {
      val cur = newestKeys.load() ?: return
      val outcome = cur[key] ?: return
      if (!outcome.armed) return
      val next = cur + (
        key to KeyOutcome(
          armed = true,
          composed = true,
          settled = true,
          kept = kept,
          adjudicated = adjudicated,
        )
        )
      if (newestKeys.compareAndSet(cur, next)) return
    }
  }

  /**
   * The keys to revert once a push has failed, so one edit spanning several composables is reverted
   * all-or-nothing (as on the delta leg). Non-null only when every armed gate has settled and at least one
   * was not kept; the set is every other key of the push, including ungated ones. Null, never empty, when
   * there is nothing to do.
   */
  fun siblingsToRevertOnCompletedPush(): Set<Int>? {
    val keys = newestKeys.load() ?: return null
    val armed = keys.values.filter { it.armed }
    if (armed.isEmpty() || armed.any { !it.settled }) return null // still being judged
    if (armed.all { it.kept }) return null // clean push, nothing to revert
    // Everything installed except what the gate already reverted.
    val reverted = keys.entries.filter { it.value.armed && it.value.settled && !it.value.kept }.map { it.key }
    return (keys.keys - reverted.toSet()).ifEmpty { null }
  }

  /** The newest push's record, or null while none has been published. */
  fun newest(): OpStreamRenderRecord? {
    // Generation first (the reverse of the publish order).
    val gen = newestGeneration.load()
    if (gen == NO_RECORD_GENERATION) return null
    val keys = newestKeys.load() ?: return null
    var armed = 0
    var consumed = 0
    var reverted = 0
    var ungatedComposed = 0
    var unadjudicated = 0
    for (outcome in keys.values) {
      if (!outcome.armed) {
        // Composed but ungated: the body runs and nothing judges it.
        if (outcome.composed) ungatedComposed++
        continue
      }
      armed++
      if (!outcome.settled) continue
      consumed++
      if (!outcome.kept) reverted++
      if (outcome.kept && !outcome.adjudicated) unadjudicated++
    }
    return OpStreamRenderRecord(
      generation = gen,
      installedKeys = keys.size,
      gateArmedKeys = armed,
      gateConsumedKeys = consumed,
      gateRevertedKeys = reverted,
      ungatedComposedKeys = ungatedComposed,
      gateUnadjudicatedKeys = unadjudicated,
    )
  }

  /** Test-only reset (process singleton would otherwise leak state across unit tests). */
  fun resetForTest() {
    generation.store(GENERATION_BASE - 1L)
    newestKeys.store(null)
    newestGeneration.store(NO_RECORD_GENERATION)
    window.store(null)
  }
}

/**
 * The `opstream` arm of the `0x1F` RELOAD_CONFIRM_REQUEST. [LiteralPatchConfirmHandler] owns the frame; the
 * two channels use different ledgers and field names but share the poll loop.
 */
object OpStreamRenderConfirmHandler {

  /** The generation a host sends when it has no id: "whatever the newest push was". */
  const val NEWEST_GENERATION: Long = LiteralPatchConfirmHandler.NO_SETTLE_RECORD_GENERATION

  /**
   * Polls [probe] until the push named by [generation] has every armed verdict, or [waitMs] runs out. A
   * record for another generation is returned immediately for the host to classify.
   */
  fun awaitConfirm(
    generation: Long,
    waitMs: Long,
    probe: () -> OpStreamRenderRecord? = OpStreamRenderRecorder::newest,
    sleepMs: (Long) -> Unit,
  ): OpStreamRenderRecord? = awaitReloadConfirmRecord(
    read = probe,
    stillOurs = { generation == NEWEST_GENERATION || it.generation == generation },
    // Not [OpStreamRenderRecord.allGatesSettled]; see [OpStreamRenderRecord.nothingFurtherToAwait].
    settled = { it.nothingFurtherToAwait },
    waitMs = waitMs,
    sleepMs = sleepMs,
  )

  /**
   * The `0x20` payload. Shares no field name with the literal arm, and `settled` means only that a record
   * was read, never that the edit is live.
   */
  fun buildConfirmJson(record: OpStreamRenderRecord?): String = when (record) {
    // No record (a new image, an older runtime, or no push yet).
    null -> "{\"generation\":${OpStreamRenderRecorder.NO_RECORD_GENERATION},\"settled\":false}"
    else ->
      "{\"generation\":${record.generation},\"settled\":true," +
        "\"installedKeys\":${record.installedKeys}," +
        "\"gateArmedKeys\":${record.gateArmedKeys}," +
        "\"gateConsumedKeys\":${record.gateConsumedKeys}," +
        "\"gateRevertedKeys\":${record.gateRevertedKeys}," +
        "\"ungatedComposedKeys\":${record.ungatedComposedKeys}" +
        (if (record.gateUnadjudicatedKeys > 0) ",\"gateUnadjudicatedKeys\":${record.gateUnadjudicatedKeys}" else "") +
        "}"
  }
}

/**
 * The `0x1F` poll loop shared by both channels. Returns as soon as the record is not ours or has nothing
 * more to give, otherwise polls until [waitMs] (clamped to [LiteralPatchConfirmHandler.MAX_CONFIRM_WAIT_MS])
 * is spent. A throwing [read] counts as "no record", never a failed confirm.
 */
internal fun <T : Any> awaitReloadConfirmRecord(
  read: () -> T?,
  stillOurs: (T) -> Boolean,
  settled: (T) -> Boolean,
  waitMs: Long,
  sleepMs: (Long) -> Unit,
): T? {
  fun readOrNull(): T? = try {
    read()
  } catch (_: Throwable) {
    null
  }
  var record = readOrNull() ?: return null
  if (!stillOurs(record) || settled(record)) return record
  val budget = waitMs.coerceIn(0L, LiteralPatchConfirmHandler.MAX_CONFIRM_WAIT_MS)
  if (budget == 0L) return record
  val deadline = TimeSource.Monotonic.markNow() + budget.milliseconds
  while (deadline.hasNotPassedNow()) {
    sleepMs(LiteralPatchConfirmHandler.CONFIRM_POLL_MS)
    val next = readOrNull() ?: return record
    record = next
    // A newer push arrived mid-wait: answer about it.
    if (!stillOurs(record) || settled(record)) return record
  }
  return record
}
