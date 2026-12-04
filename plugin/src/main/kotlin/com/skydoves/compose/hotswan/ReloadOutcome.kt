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

/**
 * A structured, machine-readable summary of a single terminal hot-reload outcome.
 *
 * The reload pipeline computes a rich [HotReloadService.Result] (clean, partial, nothing applied,
 * restart required, hard failure). An external caller (an MCP tool or agent) driving an
 * edit, reload, observe loop needs to tell those apart, not just read a single `success` bit, so
 * this carries the full result plus a derived [health] classification. It is recorded by
 * [HotSwanService.onFilesChanged] at each terminal branch and serialized by the bridge's
 * `/api/reload` handler.
 *
 * It captures only what the host can know. Failures Compose live-edit catches on the device are
 * not reflected here.
 */
data class ReloadOutcome(
  /** `true` when the user's edit took effect (full or partial success). */
  val ok: Boolean,
  /** How many classes the server registered, or `null` when not a class reload. */
  val reloadedCount: Int?,
  /** Human-readable detail (carries the reinstall/restart reason when applicable). */
  val message: String,
  /** `true` for the distinct "nothing applied, reinstall required" outcome (`ok == false`). */
  val nothingApplied: Boolean,
  /** `true` when an incompatible class change relaunched the app via adb (not a hot reload). */
  val restartRequired: Boolean,
  /** `true` when this was the sub-second literal fast-path (`0x0F` patch), not a full reload. */
  val fastPath: Boolean,
  /** Wall-clock millis when the outcome was recorded (for staleness checks by the caller). */
  val tsMillis: Long,
  /** Part of this edit is not live, from [HotReloadService.Result.partial]. */
  val partial: Boolean = false,
  /**
   * A requested leg did not run (module dropped, simulator not booted, desktop app not running), from
   * [HotReloadService.Result.legSkipped]. That target is stale even though the legs that ran are green.
   */
  val legSkipped: Boolean = false,
) {
  /**
   * Machine-readable health classification derived purely from the fields above. Stable string values
   * an agent can branch on:
   *
   * - `applied`: full reload, classes registered, edit visible.
   * - `applied_fast`: sub-second literal patch applied.
   * - `partial_reinstall`: applied, but something in this reload is not live: R-referencing classes
   *   needing a reinstall, a leg that failed under `--continue`, an iOS update the app declined, a
   *   requested leg that never ran (its target is stale), or an iOS render verdict that cannot vouch
   *   for the screen (nothing re-ran, reverted, ungated, or no answer).
   * - `nothing_applied`: the push reached the server but every class was skipped; the edit did not take effect.
   * - `restart_required`: incompatible class change; app relaunched, state not preserved.
   * - `failed`: hard failure (compile, socket, Gradle).
   *
   * Classified from the structured per-leg bits ([partial], [legSkipped]), never from the message text,
   * which quotes user data and leg notes.
   */
  val health: String
    get() = when {
      restartRequired -> "restart_required"
      nothingApplied -> "nothing_applied"
      // A partial reload (some leg applied, another failed) is `partial_reinstall`. Placed above `!ok` and
      // below the two stronger "edit is not live" states.
      !ok && partial -> "partial_reinstall"
      !ok -> "failed"
      fastPath -> "applied_fast"
      partial || legSkipped -> "partial_reinstall"
      else -> "applied"
    }

  companion object {
    /** Wrap a [HotReloadService.Result], tagging whether it came from the literal fast path. */
    fun fromResult(result: HotReloadService.Result, fastPath: Boolean): ReloadOutcome =
      ReloadOutcome(
        ok = result.ok,
        reloadedCount = result.reloadedCount,
        message = result.message,
        nothingApplied = result.nothingApplied,
        restartRequired = result.restartRequired,
        fastPath = fastPath,
        tsMillis = System.currentTimeMillis(),
        partial = result.partial,
        legSkipped = result.legSkipped,
      )

    /** A hard-failure outcome for terminal error paths that never produced a [HotReloadService.Result]. */
    fun failed(message: String): ReloadOutcome =
      ReloadOutcome(
        ok = false,
        reloadedCount = null,
        message = message,
        nothingApplied = false,
        restartRequired = false,
        fastPath = false,
        tsMillis = System.currentTimeMillis(),
      )
  }
}

/**
 * The terminal verdict of one reload.
 *
 * Three states, not two: a reload where one leg applied and another failed
 * ([HotReloadService.Result.partial]) must not be announced as a failure, or the line would contradict
 * its own message.
 */
enum class ReloadVerdict {
  /** Every requested leg applied (`ok == true`). */
  APPLIED,

  /** At least one leg applied and at least one failed. The edit is live somewhere. */
  PARTIAL,

  /** Nothing applied anywhere (or the outcome is one of the stronger not-live states). */
  FAILED,
}

/**
 * The head of the PARTIAL announcement: a stable, HotSwan-owned prefix rather than prose.
 *
 * [classifyLogColor] classifies by keyword, and a partial's message quotes the failing leg's own reason
 * (`...but a leg FAILED: hotReload: failed to talk to HotSwanV2Server...`), which would match `\bfailed\b`
 * and paint the amber line red. The head is recognised before the keyword pass, like the `rendered` and
 * `not-rendered` heads, because the severity is known at construction time and the rest of the text is
 * data nobody controls.
 */
const val RELOAD_PARTIAL_HEAD: String = "hot reload partially applied"

/**
 * The pure verdict rule. `ok` means APPLIED. Otherwise the two "edit is not live" states
 * ([HotReloadService.Result.restartRequired], [HotReloadService.Result.nothingApplied]) stay FAILED even
 * if a `partial` bit rode along, since each is a stronger statement about the screen than "some leg
 * applied"; only then does [HotReloadService.Result.partial] answer PARTIAL.
 *
 * Every producer of `partial = true` with `ok = false` sets it for exactly one situation: a leg applied
 * classes (or the iOS framework) while another leg failed (`parseReloadOutcome`, `parseReloadResult`,
 * `composeMixedLegReloadResult`, `mergeIosFallback`). `legSkipped` is not read: a skipped leg means a
 * target is stale, the opposite of "part of this applied", and must stay red.
 */
fun reloadVerdictOf(result: HotReloadService.Result): ReloadVerdict = when {
  result.ok -> ReloadVerdict.APPLIED
  result.restartRequired || result.nothingApplied -> ReloadVerdict.FAILED
  result.partial -> ReloadVerdict.PARTIAL
  else -> ReloadVerdict.FAILED
}

/**
 * The prefix three of the four partial composers put in front of their own message
 * (`parseReloadResult`, `composeMixedLegReloadResult`, `parseReloadOutcome`). Stripped when the verdict
 * head is prepended so the line does not repeat "partial"; `removePrefix` is a no-op without it.
 */
private const val PARTIAL_MESSAGE_PREFIX: String = "partial reload — "

/**
 * The single tool-window line that announces a terminal reload outcome. Tests pin the exact
 * `hot reload: ...` and `hot reload failed: ...` text.
 */
fun reloadAnnouncement(result: HotReloadService.Result): String = when {
  // The user's own Stop or Cancel did what it was asked, so it is announced as cancelled, not failed. What follows the
  // head says whether a build was stopped or never started, and keeps the leg notes appended to it.
  reloadWasCancelled(result.message) -> "hot reload cancelled: ${result.message.removePrefix(RELOAD_CANCELLED_HEAD)}"
  else -> when (reloadVerdictOf(result)) {
    ReloadVerdict.APPLIED -> "hot reload: ${result.message}"
    ReloadVerdict.PARTIAL -> "$RELOAD_PARTIAL_HEAD — ${result.message.removePrefix(PARTIAL_MESSAGE_PREFIX)}"
    ReloadVerdict.FAILED -> "hot reload failed: ${result.message}"
  }
}

/** A result a user's cancel produced; `startsWith`, because a leg note may be appended to it. */
internal fun reloadWasCancelled(message: String): Boolean =
  message.startsWith(GRADLE_CANCELLED_MESSAGE) || message.startsWith(GRADLE_NOT_STARTED_MESSAGE)

/**
 * The announcement line's colour, from the structured verdict rather than from English keywords.
 *
 * Keyword matching over the finished sentence fails both ways: `\b(failed|error)\b` matches user data
 * quoted in a successful line (a declined file named `Error.kt`), and a stale-leg note that happens to
 * contain no keyword would render a stale target green.
 *
 * The colour is the same classification the MCP surface reports ([ReloadOutcome.health]), so the tool
 * window and `/api/reload` cannot disagree about the same reload. `else` is [LogColor.ERROR]: an
 * unrecognised health must never be painted as a success.
 */
fun reloadAnnouncementSeverity(outcome: ReloadOutcome): LogColor = when {
  // Neutral, and therefore parked armed and not red: nothing failed. The agent surface keeps `failed`, whose value set
  // is a stable contract.
  reloadWasCancelled(outcome.message) -> LogColor.NEUTRAL
  outcome.health == "applied" || outcome.health == "applied_fast" -> LogColor.SUCCESS
  outcome.health == "partial_reinstall" -> LogColor.WARN
  else -> LogColor.ERROR
}

/**
 * Which state the machine parks in after a terminal reload.
 *
 * Derived from [reloadAnnouncementSeverity], so the badge is red if and only if the announcement line is
 * red. Amber (a partial, a stale leg) parks in [ReloadState.WATCHING]: the edit is live somewhere, and the
 * badge has no amber terminal state (its amber means "READY, Please run your app").
 *
 * ERROR is an armed state, not a dead end (see [isArmedForReload]). The watcher, the resource path and the
 * build-config path treat it exactly like WATCHING; the user sees only the colour, and the next save
 * clears it.
 */
internal fun terminalReloadState(outcome: ReloadOutcome): ReloadState =
  when (reloadAnnouncementSeverity(outcome)) {
    LogColor.ERROR -> ReloadState.ERROR
    else -> ReloadState.WATCHING
  }

/**
 * The watcher is armed in [ReloadState.WATCHING] and in [ReloadState.ERROR].
 *
 * A failed reload parks in ERROR ([terminalReloadState]), so a gate testing `== WATCHING` would push the
 * next save onto the deferred queue that only a completing reload drains, leaving every later reload
 * unreachable after the first failure. ERROR means "armed, and the last reload failed".
 */
internal fun isArmedForReload(state: ReloadState): Boolean =
  state == ReloadState.WATCHING || state == ReloadState.ERROR

/**
 * Claims the right to start a reload: the arm check and the `RELOADING` publish as one indivisible step.
 *
 * Returns `true` for the caller that won the transition (the state is now [ReloadState.RELOADING] and it
 * may launch), `false` for everyone else (the state is unchanged and the caller must take the deferred
 * queue). At most one caller is told `true` per busy window, whatever the interleaving.
 *
 * A check-then-act gate (`if (!isArmedForReload(state)) { queue; return }` followed by a launch that
 * publishes `RELOADING` later) would not do: the reload coroutine reaches `updateState` only after a
 * screenshot and a literal-diff analysis, so every save landing in that window would read
 * `WATCHING` and start a second reload. Two `gradlew` processes running overlapping `compile<V>Kotlin`
 * tasks against one Kotlin incremental-compilation state can truncate `dirty-sources.txt` and
 * `source-to-output.tab_i` under a live compiler. A `synchronized` check alone would not help either, as
 * long as the publish happens later on another thread; the publish has to be part of the transition,
 * which is why this takes the [AtomicReference].
 *
 * This closes the save-versus-save race only. Cancel (`Reload cancelled by user`) and stop
 * (`Stopping HotSwan…`) re-arm the gate while the previous Gradle process may still be alive
 * (cancellation cannot reach a body blocked in `process.waitFor`); that case is
 * handled below this CAS: every Gradle build takes one permit from just before its child starts until the
 * child is gone ([GradleBuildPermit]), a cancel that lands before the spawn refuses the spawn
 * ([ReloadJobOfThread]), and a cancelled or stopped reload's late park finds no owner ([ReloadOwnership]).
 * `DuplicateReloadAdmissionTest` pins both the claim and its boundary.
 *
 * The admitted set is [isArmedForReload]'s: `WATCHING` and `ERROR` start a reload, `IDLE`, `PREPARING`,
 * `COMPILING` and `RELOADING` do not. The retry loop handles the `ERROR` to `WATCHING` case: a losing CAS
 * means another thread moved the state, so it is re-read. It cannot spin unboundedly, since every
 * iteration either returns or observes a fresh value.
 */
internal fun admitReload(state: java.util.concurrent.atomic.AtomicReference<ReloadState>): Boolean {
  while (true) {
    val current = state.get()
    if (!isArmedForReload(current)) return false
    if (state.compareAndSet(current, ReloadState.RELOADING)) return true
  }
}

/**
 * The outcome that belongs to this `/api/reload` call, or `null` when nothing was measured.
 *
 * `handleReload` polls and then reads `service.lastReloadResult`. On a timeout, or when the reload never
 * started (the watcher deferred it), that field still holds the previous reload's outcome, which must not
 * be reported as this call's `success` / `health` / `reloadedCount`. `null` becomes `health:"unknown"` and
 * `success:false`.
 *
 * It rejects every outcome recorded before the request, from [ReloadOutcome.tsMillis] against a
 * `startTime` captured before `triggerReload`. It cannot distinguish this request's reload from a
 * different reload that finished during it (a watcher save already in flight when the call arrived);
 * that would need a per-reload generation on the service and on [ReloadOutcome].
 */
internal fun outcomeForRequest(outcome: ReloadOutcome?, requestStartMs: Long): ReloadOutcome? =
  outcome?.takeIf { it.tsMillis >= requestStartMs }

/**
 * Whether this request's reload has provably begun.
 *
 * `HotSwanService.triggerReload` only dispatches: `onFilesChanged` ends at `scope.launch`, and the
 * coroutine still has to pass the settings lookups and the literal-diff analysis before
 * it reaches `updateState(RELOADING)`. The HTTP handler meanwhile does two field reads, so a wait loop that
 * accepted a terminal state on its first tick would see the still-armed WATCHING from before the call and
 * exit having measured nothing. Since [outcomeForRequest] rejects stale outcomes, that would make every
 * agent-driven reload answer `success:false, health:"unknown"`.
 *
 * A busy state proves the coroutine reached `updateState`; a fresh outcome proves it finished (a sub-200 ms
 * literal patch that records an outcome without going busy). ERROR and WATCHING are
 * both armed ([isArmedForReload]) and prove nothing: ERROR is where the previous reload parked.
 */
internal fun reloadHasStarted(state: ReloadState, outcomeIsFresh: Boolean): Boolean =
  outcomeIsFresh || (state != ReloadState.IDLE && !isArmedForReload(state))

/**
 * The wait is over: either this request's reload recorded an outcome, or it was seen to start
 * ([startObserved]) and has since left the busy states (finished, or the session was stopped).
 *
 * Both exits matter. The outcome test alone would hang for the full timeout on a reload cancelled by a
 * newer save, which never records one; the "started then parked" test alone would miss a reload that began
 * and finished between two 200 ms polls.
 */
internal fun reloadWaitIsOver(startObserved: Boolean, state: ReloadState, outcomeIsFresh: Boolean): Boolean =
  outcomeIsFresh || (startObserved && (state == ReloadState.IDLE || isArmedForReload(state)))
