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
package com.skydoves.compose.hotswan.receipt

import com.skydoves.compose.hotswan.HotReloadService
import java.io.File

/**
 * IDE-side reader of the machine-readable reload receipt.
 *
 * Without it, the only channel from the Gradle reload task to the IDE is the task's prose stdout, parsed
 * with regexes and pinned by contract tests on both sides. The receipt replaces the sites that decide the
 * outcome with typed fields.
 *
 * The writer is `ReloadReceiptWriter.kt` in `:interpreter-compiler-gradle`; `ReloadReceiptParityTest`
 * pins that both channels decide a given reload identically. The writer is pinned per project while this
 * reader updates independently, so the path is absence-tolerant:
 *  - it is behind `HotSwanSettings.reloadReceiptEnabled`, default off;
 *  - an absent, stale, corrupt, unknown-schema or leg-less receipt yields `null` from [readReloadReceipt]
 *    and the caller runs the prose parsers unchanged; that fallback is the contract;
 *  - nothing is added to the Gradle command line, so the configuration cache is unaffected.
 */
internal object ReloadReceiptContract {
  /**
   * Schema generation this reader understands. A schema of 0 or below is rejected; a higher generation
   * is read leniently (unknown fields ignored, missing fields defaulted), so a newer Gradle plugin never
   * turns an older IDE red.
   */
  const val SCHEMA: Int = 1

  /** Path of the receipt relative to the project's root directory. */
  const val RELATIVE_PATH: String = "build/hotswan/reload-receipt.json"

  /**
   * How far before the Gradle launch a receipt's mtime may sit and still count as this run's; absorbs
   * filesystem timestamp granularity only.
   *
   * Freshness is the file's mtime against the IDE's Gradle launch time, not an invocation id passed as
   * `-P`: Gradle fingerprints project properties into the configuration-cache key, so a unique `-P` per
   * reload would miss the configuration cache on every save. Reader and writer share one machine clock.
   */
  const val FRESHNESS_TOLERANCE_MS: Long = 2_000L
}

/** Which leg produced a [ReloadReceiptLeg]. `UNKNOWN` for a leg name this reader does not know yet. */
internal enum class ReloadLegKind { ANDROID, DESKTOP, IOS, UNKNOWN }

/** The terminal outcome of one leg. Every value maps 1:1 onto a marker head of the prose channel. */
internal enum class ReloadLegOutcome {
  /** Classes were pushed and the runtime installed them. Prose twin: `hotReload: applied`. */
  APPLIED,

  /** The push landed but every class was skipped, so the edit did not take effect. */
  NOTHING_APPLIED,

  /** Installed, but some classes were skipped and need a reinstall. Still a success. */
  PARTIAL,

  /** Benign: this leg had nothing to push (a comment-only edit, an unrelated module). */
  NO_CLASSES,

  /** iOS full leg: the framework was delivered and a reload container consumed it. */
  DELIVERED,

  /** iOS full leg: delivered, but nothing hosted it, so the edit is stale. Never a success. */
  UNCONSUMED,

  /**
   * iOS fast leg: the in-place path applied (the socket push was accepted, or a reload delta was
   * installed). See [ReloadReceiptLeg.acceptedClasses] for which side attests the count.
   */
  INSTANT,

  /** iOS fast leg: refused the in-place path and fell back; the IDE must run the full leg. */
  FAST_MISS,

  /** An incompatible class change: this leg needs a real process restart. */
  RESTART_REQUIRED,

  /** The leg's task failed. `failure` carries the reason. */
  FAILED,

  /** The runtime answered something the task does not understand (version skew). */
  UNRECOGNIZED,

  /** A value this reader does not know, treated as "reported nothing useful". */
  UNKNOWN,
  ;

  companion object {
    fun from(raw: String): ReloadLegOutcome =
      entries.firstOrNull { it.name.equals(raw.replace('-', '_'), ignoreCase = true) } ?: UNKNOWN
  }
}

/**
 * One leg's typed outcome.
 *
 * @property pushedClasses what the task sent (the diff size).
 * @property acceptedClasses how many updates the edit became. The JVM legs and the iOS socket push report
 *   the runtime's installed count. The iOS reload-delta arm has no count on its wire, so it reports the
 *   host-side set its routing proved the image carries; do not describe this field as a device count.
 * @property declinedClasses updates the runtime refused; a coverage hole, not a failure.
 * @property revertedPrevious a previous push was applied and then reverted on device, and this run is
 *   recovering. Informational.
 * @property reachedScreen whether anything from this edit became visible on this leg, or `null` when the
 *   leg cannot tell. `false` with `acceptedClasses == 0` is the stale case the prose parser reconstructs
 *   from `(0 update(s))` and from the unconsumed-delivery report.
 * @property renderedClasses how many accepted updates the composition provably re-ran, or `null` when
 *   nothing measured it (every leg but the iOS socket arm, and older receipts). [acceptedClasses] says the
 *   runtime took the code; this says the composition executed it. Neither is a pixel.
 * @property renderCaveat the device's render verdict when it must not read as a clean green, or `null`
 *   (the prose channel's `hotswan-ios: render check` line). `null` in older receipts.
 */
internal data class ReloadReceiptLeg(
  val leg: ReloadLegKind,
  val outcome: ReloadLegOutcome,
  val module: String,
  val task: String,
  val pushedClasses: Int,
  val acceptedClasses: Int,
  val declinedClasses: Int,
  val revertedPrevious: Boolean,
  val reachedScreen: Boolean?,
  val renderedClasses: Int?,
  val message: String,
  val failure: String?,
  val renderCaveat: String? = null,
) {
  /** This leg did what it was asked to do. [NO_CLASSES] counts: having nothing to push is benign. */
  val green: Boolean
    get() = outcome == ReloadLegOutcome.APPLIED || outcome == ReloadLegOutcome.PARTIAL ||
      outcome == ReloadLegOutcome.DELIVERED || outcome == ReloadLegOutcome.INSTANT ||
      outcome == ReloadLegOutcome.NO_CLASSES

  /**
   * This leg ran and the user's edit did not reach it.
   *
   * `INSTANT` with zero accepted updates is stale: an accepted push that installed nothing must read as
   * stale here exactly as the prose parser (`HotReloadService.parseIosLegSignals`) reads it. Whether the
   * Gradle side can still emit that shape is decided in another module, so this reader does not assume it.
   */
  val stale: Boolean
    get() = outcome == ReloadLegOutcome.NOTHING_APPLIED || outcome == ReloadLegOutcome.UNCONSUMED ||
      (outcome == ReloadLegOutcome.INSTANT && acceptedClasses == 0) ||
      (reachedScreen == false && outcome != ReloadLegOutcome.NO_CLASSES)

  /** Applied, but with a caveat the user must be told about. */
  val caveated: Boolean
    get() = outcome == ReloadLegOutcome.PARTIAL || declinedClasses > 0

  /** Applied, but the device cannot vouch for the screen; a stale leg says so through [stale] instead. */
  val unconfirmed: Boolean
    get() = renderCaveat != null && !stale

  /** How a leg is named in a composed outcome line, e.g. `":app (android)"`. */
  fun label(): String {
    val name = module.ifBlank { task.ifBlank { leg.name.lowercase() } }
    return "$name (${leg.name.lowercase()})"
  }
}

/**
 * One reload invocation's complete outcome.
 *
 * @property schema the receipt format generation. Its presence replaces the `markers=N` handshakes: a
 *   task that wrote a receipt provably reported its outcome, so "exit 0 and silence ⇒ not green" applies.
 * @property invocationId opaque id for tooling correlation. Not the IDE's freshness gate; see
 *   [ReloadReceiptContract.FRESHNESS_TOLERANCE_MS].
 */
internal data class ReloadReceipt(
  val schema: Int,
  val invocationId: String,
  val exitCode: Int,
  val startedAtMs: Long,
  val finishedAtMs: Long,
  val legs: List<ReloadReceiptLeg>,
)

/**
 * Parses a receipt document. `null` when the text is not valid JSON, is not an object, or declares a
 * schema this reader rejects (see [ReloadReceiptContract.SCHEMA]). Pure.
 */
internal fun parseReloadReceipt(json: String): ReloadReceipt? {
  val root = parseJson(json).obj() ?: return null
  val schema = root.int("schema", default = 0)
  if (schema < 1) return null
  return ReloadReceipt(
    schema = schema,
    invocationId = root.string("invocationId"),
    exitCode = root.int("exitCode", default = 0),
    startedAtMs = root.long("startedAtMs"),
    finishedAtMs = root.long("finishedAtMs"),
    legs = root.array("legs").map { leg ->
      ReloadReceiptLeg(
        leg = when (leg.string("leg").lowercase()) {
          "android" -> ReloadLegKind.ANDROID
          "desktop" -> ReloadLegKind.DESKTOP
          "ios" -> ReloadLegKind.IOS
          else -> ReloadLegKind.UNKNOWN
        },
        outcome = ReloadLegOutcome.from(leg.string("outcome")),
        module = leg.string("module"),
        task = leg.string("task"),
        pushedClasses = leg.int("pushedClasses"),
        acceptedClasses = leg.int("acceptedClasses"),
        declinedClasses = leg.int("declinedClasses"),
        revertedPrevious = leg.bool("revertedPrevious"),
        reachedScreen = leg.boolOrNull("reachedScreen"),
        renderedClasses = leg.intOrNull("renderedClasses"),
        message = leg.string("message"),
        failure = (leg.field("failure") as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() },
        renderCaveat = (leg.field("renderCaveat") as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() },
      )
    },
  )
}

/**
 * Reads this invocation's receipt from [baseDir], or `null` when there is nothing trustworthy to read.
 *
 * Returns `null` (fall back to prose parsing) when the flag is off, the file is missing or unreadable,
 * it is not valid JSON, its schema is rejected, it declares no legs, or it predates [gradleLaunchedAtMs].
 * The last case matters most: a receipt from an earlier reload would report the previous run's green for
 * a run that died before writing.
 *
 * @param gradleLaunchedAtMs when the IDE started the Gradle process, on the same clock as the file's mtime.
 */
internal fun readReloadReceipt(
  baseDir: File,
  enabled: Boolean,
  gradleLaunchedAtMs: Long,
): ReloadReceipt? {
  if (!enabled) return null
  val file = File(baseDir, ReloadReceiptContract.RELATIVE_PATH)
  val modifiedAt = runCatching { file.takeIf { it.isFile }?.lastModified() }.getOrNull() ?: return null
  if (modifiedAt < gradleLaunchedAtMs - ReloadReceiptContract.FRESHNESS_TOLERANCE_MS) return null
  val text = runCatching { file.readText() }.getOrNull() ?: return null
  val receipt = parseReloadReceipt(text) ?: return null
  return receipt.takeIf { it.legs.isNotEmpty() }
}

/**
 * Turns a receipt into the [HotReloadService.Result] the rest of the IDE speaks, or `null` to fall back
 * to prose parsing.
 *
 * Returns `null` for a `RESTART_REQUIRED` leg on purpose: deciding which leg demanded the restart drives
 * a destructive side effect (an adb force-stop of the user's app) that `routeRestartRequired` performs
 * from the prose before the outcome parse. The receipt carries the bit; routing from it is not done yet.
 *
 * Invariants:
 *  - the applied count for a multi-leg reload is the max, never the sum: each leg applies the same edit
 *    to its own runtime;
 *  - `iosFastMissed` is always carried, because the phase-2 full-reload fallback keys on it;
 *  - `reloadedCount` is never `null` here. `null` means "no leg ran at all", which the ambiguous-variant
 *    recovery keys on, and a receipt with legs proves tasks executed.
 */
internal fun reloadResultFromReceipt(receipt: ReloadReceipt): HotReloadService.Result? {
  val legs = receipt.legs
  if (legs.isEmpty()) return null
  if (legs.any { it.outcome == ReloadLegOutcome.RESTART_REQUIRED }) return null

  val accepted = legs.maxOf { it.acceptedClasses }
  val fastMissed = legs.any { it.outcome == ReloadLegOutcome.FAST_MISS }
  val failedLegs = legs.filter {
    it.outcome == ReloadLegOutcome.FAILED || it.outcome == ReloadLegOutcome.UNRECOGNIZED
  }
  val staleLegs = legs.filter { it.stale }

  if (receipt.exitCode != 0 || failedLegs.isNotEmpty()) {
    val why = failedLegs.firstNotNullOfOrNull { it.failure ?: it.message.takeIf { m -> m.isNotBlank() } }
      ?: legs.firstNotNullOfOrNull { it.failure }
      ?: "the reload failed (exit ${receipt.exitCode})"
    return if (accepted > 0) {
      HotReloadService.Result(
        ok = false,
        reloadedCount = accepted,
        message = "partial reload — ${describeApplied(legs, accepted)} applied, but a leg FAILED: $why",
        iosFastMissed = fastMissed,
        partial = true,
      )
    } else {
      HotReloadService.Result(false, 0, why, iosFastMissed = fastMissed)
    }
  }

  if (staleLegs.isNotEmpty() && accepted == 0) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "nothing applied — " + staleLegs.joinToString(" | ") { describeStale(it) },
      nothingApplied = true,
      iosFastMissed = fastMissed,
    )
  }

  // A leg that ran, is not stale and is not green reported nothing this reader recognizes. The receipt's
  // existence is the capability handshake, so silence here is a red.
  //
  // [ReloadLegOutcome.FAST_MISS] is not silence: the iOS fast leg refused by name and handed the edit to
  // the phase-2 full reload, which `HotReloadService.run` launches off [iosFastMissed]. Treating it as
  // silence would report a red (and `nothingApplied`) for a save whose edit then lands.
  val handedOff = legs.filter { it.outcome == ReloadLegOutcome.FAST_MISS }
  val silent = legs.filter { !it.green && !it.stale && it.outcome != ReloadLegOutcome.FAST_MISS }
  if (silent.isNotEmpty() && accepted == 0) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      // Include the leg's own message when it has one, like [describeStale].
      message = "nothing reached the app — " + silent.joinToString(" | ") { leg ->
        "${leg.label()} reported ${leg.outcome.name.lowercase()}" +
          leg.message.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
      },
      nothingApplied = true,
      iosFastMissed = fastMissed,
    )
  }

  // The fast leg refused and nothing else applied. Not a failure, and not a claim about the screen: the
  // phase-2 full reload is what puts the edit on the device. `ok` and the count match the prose channel
  // (so [mergeIosFallback] composes the same verdict); the message names why the delta did not apply.
  if (handedOff.isNotEmpty() && accepted == 0) {
    return HotReloadService.Result(
      ok = true,
      reloadedCount = 0,
      message = "the iOS instant reload did not apply — " + handedOff.joinToString(" | ") { leg ->
        "${leg.label()}: " + leg.message.ifBlank { "the leg reported no reason" }
      },
      iosFastMissed = true,
    )
  }

  val caveats = buildList {
    for (leg in legs.filter { it.caveated }) {
      add("${leg.label()}: " + leg.message.ifBlank { "${leg.declinedClasses} update(s) declined" })
    }
    // A stale leg alongside an applied one is a partial, not a green: half the edit is on screen.
    for (leg in staleLegs) add(describeStale(leg))
    for (leg in legs.filter { it.unconfirmed }) add("${leg.label()}: ${leg.renderCaveat}")
    for (leg in legs.filter { it.revertedPrevious }) {
      add("${leg.label()}: a previous reload was reverted on device and was redone here")
    }
  }
  val describe = describeApplied(legs, accepted)
  return if (caveats.isEmpty()) {
    HotReloadService.Result(true, accepted, "reloaded ($describe)", iosFastMissed = fastMissed)
  } else {
    HotReloadService.Result(
      ok = true,
      reloadedCount = accepted,
      message = "reloaded ($describe) — partial: ${caveats.joinToString(" | ")}",
      iosFastMissed = fastMissed,
      partial = true,
    )
  }
}

/** What actually landed, per leg family, e.g. `"3 class(es) + iOS instant reload (2 update(s))"`. */
private fun describeApplied(legs: List<ReloadReceiptLeg>, accepted: Int): String {
  val jvm = legs.filter { it.leg != ReloadLegKind.IOS }.maxOfOrNull { it.acceptedClasses } ?: 0
  val ios = legs.firstOrNull {
    it.leg == ReloadLegKind.IOS &&
      (it.outcome == ReloadLegOutcome.INSTANT || it.outcome == ReloadLegOutcome.DELIVERED)
  }
  val iosPart = when {
    ios == null -> null
    ios.outcome == ReloadLegOutcome.INSTANT -> "iOS instant reload (${ios.acceptedClasses} update(s))"
    else -> "iOS framework"
  }
  return when {
    jvm > 0 && iosPart != null -> "$jvm class(es) + $iosPart"
    iosPart != null -> iosPart
    else -> "$accepted class(es)"
  }
}

private fun describeStale(leg: ReloadReceiptLeg): String =
  "${leg.label()} did NOT reach the screen" +
    (leg.renderCaveat ?: leg.message).takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
