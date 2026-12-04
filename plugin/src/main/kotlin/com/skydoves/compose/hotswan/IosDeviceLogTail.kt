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
 * The iOS device-log tail.
 *
 * The iOS runtime reports outcomes the Gradle task's `hotswan-ios:` stdout cannot know, because they
 * happen after the push was accepted: `HotSwanBlocks.revertToBaseline` logs
 * `HOTSWAN reload REVERTED ...` when a pushed update is not on screen, `containInterpretedFailure` logs
 * per-key crash containment, and the container logs `ABANDONED` / `RELOAD ENTRY THREW`. This tail
 * brings those lines into the tool window (Android gets the same through `/api/reload-health` and the
 * in-band `hotReload:` markers).
 *
 * One long-lived `xcrun simctl spawn <udid> log stream` per session, filtered to lines carrying the
 * literal token `HOTSWAN`, which nothing else on a simulator prints:
 *  - the tracer emits `HOTSWAN DIAG <event> image=<token> ...` ([HotSwanReloadDiag.emit]);
 *  - the two always-on lines are `HOTSWAN reload REVERTED ...` and `HOTSWAN interpreted body for
 *    funKey=... threw at runtime ...` ([HotSwanReloadDiag.logUnconditional]);
 *  - every other runtime line is `NSLog("$TAG ...")` with `private const val TAG = "HOTSWAN"`.
 * [IOS_DEVICE_LOG_PREDICATE] is a message-content filter, not a subsystem filter: `NSLog` carries no
 * custom `os_log` subsystem, so a `subsystem == ...` predicate would match nothing.
 *
 * `log stream` follows the simulator, not a process, so a warm restart (which relaunches the app or
 * `dlopen`s a fresh image into it) does not interrupt the tail, and lines from the new image arrive
 * stamped with their own `image=` token.
 *
 * `hotswan-ios:` is a parsing contract between the Gradle task's stdout and
 * [resolveIosGradleFailureReason] / [parseIosLegOutcome]. Device-log lines never enter that stdout; they
 * reach the tool window through [HotSwanService.addLogEntry] with the [IOS_DEVICE_LOG_PREFIX] tag, and
 * nothing here emits the `hotswan-ios:` prefix.
 */

/** The token every hotswan device-log line carries; see the file KDoc. */
internal const val IOS_DEVICE_LOG_TOKEN: String = "HOTSWAN"

/**
 * The `log stream` filter, on `eventMessage` (which the tool echoes back as `composedMessage`) rather than
 * `subsystem`: `NSLog` carries no custom subsystem.
 */
internal const val IOS_DEVICE_LOG_PREDICATE: String =
  "eventMessage CONTAINS \"$IOS_DEVICE_LOG_TOKEN\""

/**
 * The source tag every tailed line is rendered with. Not `hotswan-ios:`, which is the Gradle-stdout parsing
 * contract ([HotReloadOutcomeMarkers] / [resolveIosGradleFailureReason]): a device line wearing it would be
 * indistinguishable from task output to a human and to a parser.
 */
internal const val IOS_DEVICE_LOG_PREFIX: String = "[sim] "

/** At most this many tailed lines per [IOS_DEVICE_LOG_WINDOW_MS]; the rest collapse into one note. */
internal const val IOS_DEVICE_LOG_MAX_PER_WINDOW: Int = 40

/** The throttle window; see [IosDeviceLogThrottle]. */
internal const val IOS_DEVICE_LOG_WINDOW_MS: Long = 1_000L

/** The env var the iOS runtime reads to arm its tracer (`HotSwanReloadDiag.enabled`). */
internal const val IOS_DIAG_ENV_NAME: String = "HOTSWAN_DIAG"

/**
 * `xcrun simctl launch` forwards every `SIMCTL_CHILD_*` variable to the launched app with the prefix
 * stripped. Setting [IOS_DIAG_ENV_NAME] on the IDE's own process would do nothing: the flag has to reach the app.
 */
internal const val IOS_DIAG_SIMCTL_CHILD_ENV: String = "SIMCTL_CHILD_$IOS_DIAG_ENV_NAME"

/**
 * The reload-delta tier's arming variable: `hotswan-ios`'s `HOTSWAN_NATIVE_BLOCKS_ENV`, mirrored here because
 * the plugin and the runtime are separate builds.
 *
 * `HotSwanNativeBlocks.enabled` is read once per process from the C environment and defaults off, so without
 * this the device would refuse every delta (`delta-off`) unless the developer launched the app with the
 * variable exported.
 */
internal const val IOS_NATIVE_BLOCKS_ENV_NAME: String = "HOTSWAN_NATIVE_BLOCKS"

/** `SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS`; see [IOS_DIAG_SIMCTL_CHILD_ENV] for the forwarding mechanism. */
internal const val IOS_NATIVE_BLOCKS_SIMCTL_CHILD_ENV: String = "SIMCTL_CHILD_$IOS_NATIVE_BLOCKS_ENV_NAME"

/** `xcrun simctl spawn <udid> log stream --style compact --predicate '<hotswan lines only>'`. */
internal fun buildIosLogStreamCommand(udid: String): List<String> = listOf(
  "xcrun", "simctl", "spawn", udid.trim(), "log", "stream",
  "--style", "compact",
  "--predicate", IOS_DEVICE_LOG_PREDICATE,
)

/**
 * One parsed device-log line.
 *
 * @property message the payload from the [IOS_DEVICE_LOG_TOKEN] onward. The preamble is dropped because the
 *   tool window stamps its own timestamp and the simulator's PID/TID is noise.
 * @property level the compact-style two-letter type code: `Df` default, `Er` error, `Fa` fault,
 *   `I`/`Db` info/debug. `""` when unknown.
 *
 * The emitting process is not captured: the interesting identity is the image, which the runtime stamps into
 * the message as `image=<token>`, and the `[pid:tid]` anchor is the part of the preamble an optional
 * `[subsystem:category]` field would break.
 */
internal data class IosDeviceLogLine(
  val message: String,
  val level: String,
)

/**
 * Lines `log stream` prints that are not device output. The tool echoes its own (rewritten) predicate as
 * `Filtering the log data using "composedMessage CONTAINS "HOTSWAN""`, which contains the token, so a
 * token-only filter would render the filter itself as a reload event on every session start.
 *
 * The others are the compact-style column header (`Timestamp               Ty Process[PID:TID]`),
 * `simctl spawn`'s `getpwuid_r did not find a match for uid <n>` chatter, and the errors of a dead or
 * booting simulator.
 */
internal fun isIosDeviceLogNoise(line: String): Boolean {
  val t = line.trim()
  return t.startsWith("Filtering the log data using") ||
    t.startsWith("Timestamp") ||
    t.startsWith("getpwuid_r ") ||
    t.startsWith("Log Notice:") ||
    // A dead/booting simulator answers on stderr; surfaced once by the tailer, never as a device line.
    t.startsWith("An error was encountered processing the command") ||
    t.startsWith("Invalid device:") ||
    t.startsWith("Unable to boot device")
}

/**
 * Parses one raw `log stream --style compact` line into the hotswan payload, or `null` to drop it.
 *
 * Shape (host and simulator are identical, since the same `log` binary formats both):
 * ```
 * yyyy-mm-dd 09:51:43.264 Df logger[13006:5f91781] HOTSWAN reload REVERTED image=0x7f funKey=123 ...
 * ```
 *
 * Anchored on the token's index rather than on a preamble regex, so the payload survives a `--style` change,
 * a locale-formatted timestamp or an extra `[subsystem:category]` field; an unrecognised preamble only loses
 * [IosDeviceLogLine.level]. Noise is rejected first, because one noise line contains the token.
 */
internal fun parseIosDeviceLogLine(raw: String): IosDeviceLogLine? {
  val line = raw.trim()
  if (line.isEmpty()) return null
  if (isIosDeviceLogNoise(line)) return null
  val at = line.indexOf(IOS_DEVICE_LOG_TOKEN)
  if (at < 0) return null
  val message = line.substring(at).trim()
  if (message.isEmpty()) return null
  return IosDeviceLogLine(
    message = message,
    level = iosLogTypeCode(line.substring(0, at)),
  )
}

/**
 * `"yyyy-mm-dd 09:51:43.264 Df ComposeApp[...] "` -> `"Df"`; `""` when the preamble is not that shape.
 *
 * Positional on the third whitespace-separated field, which survives the optional `[subsystem:category]`
 * field after the pid bracket.
 */
internal fun iosLogTypeCode(preamble: String): String {
  val parts = preamble.trim().split(Regex("\\s+"))
  if (parts.size < 4) return ""
  val code = parts[2]
  return if (code.length <= 2 && code.all { it.isLetter() }) code else ""
}

/**
 * The always-on device lines that report something the user asked for did not happen. Matched on the text
 * of [HotSwanBlocks.revertToBaseline] / [containInterpretedFailure], `HotSwanReloadContainer` and
 * `HotSwanEntryThrowContainment`.
 */
private val IOS_DEVICE_LOG_ALERTS: List<String> = listOf(
  "reload REVERTED",
  // A kept reload that had to reset its group is the one case where a save lands and also resets state, and
  // the host cannot see it (`keepShapeMovedBody` writes nothing to the health ledger), so this line is the only
  // disclosure and must not render as routine info.
  "reload KEPT",
  // Failing that reset is worse than either verdict, because then neither body owns the run.
  "could not discard",
  "threw at runtime",
  "RELOAD ENTRY THREW",
  "ABANDONED",
  "hosted placeholder",
  "could not record",
  "could not set",
  "declined",
)

/** True for a device line that reports a reload not reaching the screen; rendered amber. */
internal fun isIosDeviceLogAlert(message: String): Boolean =
  IOS_DEVICE_LOG_ALERTS.any { message.contains(it, ignoreCase = false) }

/**
 * Renders a parsed line as a tool-window entry, through the same [LogEntry] path Gradle output uses.
 *
 * No device line sets `isError`: a tailed device line is not this IDE's verdict on the reload and must not be
 * painted as one. Alerts are amber (`isWarning`), everything else the neutral info blue.
 */
internal fun iosDeviceLogEntry(parsed: IosDeviceLogLine): LogEntry {
  val text = IOS_DEVICE_LOG_PREFIX + parsed.message
  val alert = isIosDeviceLogAlert(parsed.message) || parsed.level == "Er" || parsed.level == "Fa"
  return if (alert) {
    LogEntry(message = text, isWarning = true)
  } else {
    LogEntry(message = text, isInfo = true)
  }
}

/** One throttle decision; see [IosDeviceLogThrottle]. */
internal data class IosLogThrottleVerdict(
  val admit: Boolean,
  /** Emitted once per window when the previous window dropped lines; `null` otherwise. */
  val suppressedNote: String?,
)

/**
 * Rate limiter for the tail. A `HOTSWAN_DIAG=1` session traces install/consult/gate per key, and a
 * recomposition storm could otherwise push hundreds of lines a second into a Swing `JList` that trims at 500
 * entries, burying the reload result the user is reading.
 *
 * Caps at [IOS_DEVICE_LOG_MAX_PER_WINDOW] per [IOS_DEVICE_LOG_WINDOW_MS] and collapses the remainder into one
 * note, never a silent drop. Pure apart from the caller-supplied clock, so it is unit-tested without sleeping.
 */
internal class IosDeviceLogThrottle(
  private val maxPerWindow: Int = IOS_DEVICE_LOG_MAX_PER_WINDOW,
  private val windowMs: Long = IOS_DEVICE_LOG_WINDOW_MS,
) {
  private var windowStart = Long.MIN_VALUE
  private var admitted = 0
  private var suppressed = 0

  fun admit(nowMs: Long): IosLogThrottleVerdict {
    var note: String? = null
    if (windowStart == Long.MIN_VALUE || nowMs - windowStart >= windowMs) {
      if (suppressed > 0) {
        note = IOS_DEVICE_LOG_PREFIX +
          "… $suppressed more device log line(s) suppressed (rate limit ${maxPerWindow}/s)"
      }
      windowStart = nowMs
      admitted = 0
      suppressed = 0
    }
    return if (admitted < maxPerWindow) {
      admitted++
      IosLogThrottleVerdict(admit = true, suppressedNote = note)
    } else {
      suppressed++
      IosLogThrottleVerdict(admit = false, suppressedNote = note)
    }
  }
}

/**
 * The commands that relaunch a simulator app with the diagnostics and delta-tier flags on or off, so the user
 * never has to export `SIMCTL_CHILD_HOTSWAN_DIAG` by hand.
 *
 * @property terminate `xcrun simctl terminate`: the flag is read once from the C environment at the tracer's
 *   first touch, so a running app can never pick it up and a relaunch is required.
 * @property env variables to set on the `launch` process.
 * @property clearEnv variables to remove from the inherited IDE environment, so turning a setting off does not
 *   keep it on just because the IDE itself was started with the variable exported.
 */
internal data class IosDiagRelaunchPlan(
  val terminate: List<String>,
  val launch: List<String>,
  val env: Map<String, String>,
  val clearEnv: Set<String>,
)

/**
 * Builds the relaunch for [udid]/[bundleId], or `null` when either is unknown (the caller says so instead of
 * guessing a target).
 */
internal fun buildIosDiagRelaunchPlan(
  udid: String,
  bundleId: String,
  diagEnabled: Boolean,
  nativeBlocksEnabled: Boolean = false,
): IosDiagRelaunchPlan? {
  val u = udid.trim().removePrefix(IOS_SERIAL_PREFIX)
  val b = bundleId.trim()
  if (u.isEmpty() || b.isEmpty()) return null
  // Both switches are decided together, from the stored settings, never from the transition that triggered
  // the relaunch: there is one launch, so a plan built from one flag would silently clear the other. Each is
  // independently set or actively cleared ([IosDiagRelaunchPlan.clearEnv]).
  val wanted = mapOf(
    IOS_DIAG_SIMCTL_CHILD_ENV to diagEnabled,
    IOS_NATIVE_BLOCKS_SIMCTL_CHILD_ENV to nativeBlocksEnabled,
  )
  return IosDiagRelaunchPlan(
    terminate = listOf("xcrun", "simctl", "terminate", u, b),
    launch = listOf("xcrun", "simctl", "launch", u, b),
    env = wanted.filterValues { it }.mapValues { "1" },
    clearEnv = wanted.filterValues { !it }.keys,
  )
}

/**
 * The stored [HotSwanSettings.iosDiagnosticsLogging] arms the tracer at session start, not only when the
 * settings dialog changes it ([HotSwanService.applyIosSimulatorEnvSettings]); otherwise the setting would not
 * survive an IDE restart.
 *
 * Session start is the hook because HotSwan owns no app launch: there is no IDE Run hook, the Gradle reload
 * task never launches the app (the warm restart `dlopen`s a framework into the running process), and the user
 * launches the app from Xcode. `start()` is a deliberate user action, where every other session-scoped iOS
 * arming happens (the pre-warm, the device-log tailer, the connection poll), and reload seams cannot occur
 * before it.
 *
 * [includeIos] keeps an Android-only session from printing "no booted simulator to relaunch" on every Start.
 *
 * The flag lives in the app process, so an Xcode re-run mid-session drops it until the next Stop/Start; a
 * process-env flag owned by another launcher can only be re-armed at a boundary HotSwan owns.
 */
internal fun shouldArmIosDiagnosticsAtSessionStart(enabled: Boolean, includeIos: Boolean): Boolean =
  enabled && includeIos

/**
 * The same session-start arming, for either simulator-env switch.
 *
 * [HotSwanSettings.iosNativeBlocks] has the same shape as [HotSwanSettings.iosDiagnosticsLogging] (a
 * per-process C environment variable read once, owned by a launcher HotSwan does not control), so it arms at
 * the same boundary and is cleared by the same plan when it is off. [buildIosDiagRelaunchPlan] always decides
 * both variables, so a session that arms either one leaves the other as its own setting asks.
 * [includeIos] gates everything, as on [shouldArmIosDiagnosticsAtSessionStart].
 */
internal fun shouldArmIosSimulatorEnvAtSessionStart(
  diagEnabled: Boolean,
  nativeBlocksEnabled: Boolean,
  includeIos: Boolean,
): Boolean = shouldArmIosDiagnosticsAtSessionStart(diagEnabled || nativeBlocksEnabled, includeIos)

/**
 * The `launchctl` commands that arm (or clear) the simulator's environment for every app launched afterwards,
 * with no terminate and no relaunch.
 *
 * [buildIosDiagRelaunchPlan] arms the variables by relaunching the app, which costs the developer their running
 * app. A simulator's `launchd` has a settable environment that every later launch inherits, including one
 * started from Xcode, so session start uses this instead. The app already running keeps the environment it
 * launched with; the tier's own `delta-off` refusal names that case, and the next Xcode run picks it up.
 *
 * The dialog transition keeps the relaunch, because a user flipping the checkbox expects the running app to
 * change.
 */
internal fun buildIosSimulatorEnvArmPlan(
  udid: String,
  diagEnabled: Boolean,
  nativeBlocksEnabled: Boolean,
): List<List<String>>? {
  val u = udid.trim().removePrefix(IOS_SERIAL_PREFIX)
  if (u.isEmpty()) return null
  // Each variable is set or actively cleared, never left alone: `launchd`'s environment outlives the IDE
  // session that wrote it, so an "off" that skipped the unsetenv would keep a previous session's arming.
  return listOf(
    IOS_DIAG_ENV_NAME to diagEnabled,
    IOS_NATIVE_BLOCKS_ENV_NAME to nativeBlocksEnabled,
  ).map { (name, on) ->
    if (on) {
      listOf("xcrun", "simctl", "spawn", u, "launchctl", "setenv", name, "1")
    } else {
      listOf("xcrun", "simctl", "spawn", u, "launchctl", "unsetenv", name)
    }
  }
}

/**
 * The channel that turns the build half on, named here rather than `-PhotswanIosDynamicCache`, which this IDE
 * cannot pass on any invocation: the plugin's `-P` vocabulary for an iOS reload is BaseName / Udid / BundleId /
 * DevicePort. `gradle.properties` is read by every build of the project, including Xcode's `Compile Kotlin`
 * build phase, which is the other invocation that has to agree.
 *
 * The Gradle plugin says the same in its own words (`IOS_DYNAMIC_CACHE_SETUP_SENTENCE`); the two modules cannot
 * see each other, so `IosDiagnosticsToggleTest` pins the property name and the file name on this side.
 */
internal const val IOS_DYNAMIC_CACHE_SETUP_CLAUSE: String =
  "the dynamic-cache topology, which is ON unless your project's gradle.properties sets " +
    "`hotswanIosDynamicCache=false` — every build of the project reads that, including Xcode's Compile " +
    "Kotlin phase, and this IDE cannot pass it as a -P."

/**
 * What the tool window says about the reload-delta switch, and nothing when it is off.
 *
 * Appended to [iosDiagToggleNote]: one relaunch happened, so the user reads one line about it. Off is the
 * default and stays silent; the tier's own `delta-off` refusal names the switch when it is actionable.
 */
internal fun iosNativeBlocksNoteClause(enabled: Boolean, relaunched: Boolean, bundleId: String): String = when {
  !enabled -> ""
  relaunched ->
    " iOS reload delta ON — relaunched $bundleId with $IOS_NATIVE_BLOCKS_ENV_NAME=1, so an eligible save " +
      "can be applied by a delta instead of a full relink. It also needs $IOS_DYNAMIC_CACHE_SETUP_CLAUSE"
  else ->
    " iOS reload delta ON — takes effect on the app's NEXT launch (nothing to relaunch right now). It " +
      "also needs $IOS_DYNAMIC_CACHE_SETUP_CLAUSE"
}

/**
 * What the Boot action reports.
 *
 * [booted] is the state after the attempt, read back from `simctl list devices booted` rather than inferred
 * from the boot command's exit code: `simctl boot` on an already-booted device exits non-zero
 * (`Unable to boot device in current state: Booted`).
 */
internal fun iosBootActionNote(udid: String?, wasBooted: Boolean, booted: Boolean): String = when {
  udid.isNullOrBlank() ->
    "Boot iOS simulator: nothing to boot — no iOS simulator is selected as a reload target. Pick one in " +
      "the HotSwan tool window's device list first."
  wasBooted -> "iOS simulator $udid is already booted — nothing to do."
  booted -> "Booted iOS simulator $udid. A save now has somewhere to land; install and run the app on it."
  else ->
    "Boot iOS simulator: `simctl boot` did not leave $udid booted. Try it from Xcode's Devices and " +
      "Simulators window, which reports CoreSimulator's own reason."
}

/**
 * What the Relaunch action reports.
 *
 * A relaunch resets the crash-containment budget (`iosContainmentPressureSuffix` asks for one when it runs
 * low) and re-arms the delta tier after a full leg has latched `delta-superseded` for the process's life.
 * The failure arms name the reason, because the two ways it fails (nothing selected, or the launch itself
 * failing) send the user to different places.
 */
internal fun iosRelaunchActionNote(udid: String?, bundleId: String, relaunched: Boolean): String = when {
  udid.isNullOrBlank() ->
    "Relaunch iOS app: nothing to relaunch — no iOS simulator is selected as a reload target. Pick one " +
      "in the HotSwan tool window's device list first."
  bundleId.isBlank() ->
    "Relaunch iOS app: the app's bundle id could not be resolved on $udid — it is not installed, or it " +
      "has never run with HotSwan (the auto-detection reads the port file HotSwan's own server writes). " +
      "Set it explicitly in Settings › HotSwan if auto-detection cannot see it."
  relaunched ->
    "Relaunched $bundleId. This re-arms the DELTA tier — a full reload warm-restarts the app onto a " +
      "delivered framework, which latches `delta-superseded` for the rest of that process's life — and " +
      "it resets the crash-containment budget the honesty lines count against."
  else ->
    "Relaunch iOS app: `simctl launch` did not succeed for $bundleId on $udid. The simulator may have " +
      "shut down, or the app may no longer be installed on it."
}

/**
 * The one-line note the tool window shows after a diagnostics-setting change, naming the cost and the
 * relaunch. Pure so the wording is pinned by a test.
 *
 * Also used for the session-start arming ([shouldArmIosDiagnosticsAtSessionStart]): the `relaunched` branch
 * explains the app restart the user just saw, and the other states that the setting applies at the app's
 * next launch.
 */
internal fun iosDiagToggleNote(enabled: Boolean, relaunched: Boolean, bundleId: String): String = when {
  enabled && relaunched ->
    "iOS diagnostics ON — relaunched $bundleId with $IOS_DIAG_ENV_NAME=1. The simulator now traces every " +
      "install/consult/gate/revert into this log; it is verbose and slightly slows recomposition, so " +
      "turn it off when you are done."
  enabled ->
    "iOS diagnostics ON — takes effect on the app's NEXT launch (no booted simulator with a known bundle " +
      "id to relaunch right now). HotSwan launches it with $IOS_DIAG_ENV_NAME=1 when it can."
  relaunched ->
    "iOS diagnostics OFF — relaunched $bundleId without $IOS_DIAG_ENV_NAME. Only the always-on honesty " +
      "lines (reverts, contained throws) still reach this log."
  else ->
    "iOS diagnostics OFF — takes effect on the app's NEXT launch. Only the always-on honesty lines " +
      "(reverts, contained throws) still reach this log."
}

/**
 * The one gate both session-scoped iOS side jobs (the device-log tail and the compiler pre-warm) consult
 * before spending anything: which selected simulator is live right now, or `null` when none is.
 *
 * Deciding from the selection alone would warm a Kotlin/Native compiler and spawn a `log stream` for a
 * selected simulator that is shut down, competing with the user's first reload for the Gradle daemon. The
 * tool window lists only booted simulators while `reconcileDeviceSelection` keeps the selection, so the user
 * may not even be able to un-tick it (see [iosLiteralAllSimulatorsSkippedNote]).
 *
 * A UDID rather than a Boolean: the tail needs the target it will attach to and the pre-warm needs only
 * whether there is one, and one enumeration answers both. It calls [firstBootedIosUdid], the same function
 * [decideIosLeg] and the tool window's connection indicator use, so the three cannot disagree.
 *
 * @param bootedUdids UDIDs from `xcrun simctl list devices booted`, prefix-stripped. An empty list (no Xcode, a
 *   non-mac host, a failed `simctl`) reads as "none booted", which defers work rather than spending it.
 */
internal fun liveIosSimulatorTarget(plan: ReloadPlan, bootedUdids: Collection<String>): String? =
  if (!plan.includeIos) null else firstBootedIosUdid(plan.iosUdids, bootedUdids)

/**
 * The pre-warm's firing decision: [shouldPrewarmIos] and a live simulator ([liveIosSimulatorTarget]), asked on
 * every connection-poll tick so a simulator booted mid-session still gets its warm path. The one-shot guard
 * ([HotSwanService.maybePrewarmIosCompiler]) keeps that from becoming a repeated compile.
 *
 * `liveSimulatorUdid != null` already implies the plan targets iOS, so `includeIos = true` restates that fact.
 * [shouldPrewarmIos] asks [isArmedForReload], so a session parked in [ReloadState.ERROR] still pre-warms.
 */
internal fun shouldPrewarmIosOnSimulator(
  liveSimulatorUdid: String?,
  alreadyFired: Boolean,
  state: ReloadState,
): Boolean =
  liveSimulatorUdid != null &&
    shouldPrewarmIos(includeIos = true, alreadyFired = alreadyFired, state = state)

/**
 * Tails one booted simulator's hotswan log lines into the tool window for the life of a HotSwan session.
 * Owned by [HotSwanService]; see the file KDoc for what is tailed and why.
 *
 * Lifecycle:
 *  - [retarget] is idempotent: the same UDID never re-spawns, so the 2.5s connection poll can call it every
 *    tick. A different UDID stops the old stream first; `null` stops and stays stopped.
 *  - [stop] destroys the process, so a Stop/Start cycle or an IDE close cannot leak a `log stream` child,
 *    including when it races a spawn that is still starting ([adoptOrDiscard]). It does not wait for the
 *    reader: that would block the EDT's Stop button on a thread that needs this object's monitor. The reader
 *    is a daemon, ends at the destroyed stream's EOF, and its generation check stops it emitting meanwhile.
 *  - A stream that dies while still targeted is re-spawned with backoff up to [MAX_CONSECUTIVE_FAILURES],
 *    then gives up with one line.
 *
 * The poll targets it through [liveIosSimulatorTarget], so a shut-down simulator gets no spawn. The backoff
 * covers a simulator that shuts down between the poll's verdict and the spawn; while it is down the poll
 * retargets to `null`, which clears the give-up and lets the tail re-attach on the next boot.
 */
internal class IosDeviceLogTailer(
  private val emit: (LogEntry) -> Unit,
  private val spawn: (List<String>) -> Process = { cmd ->
    ProcessBuilder(cmd).redirectErrorStream(true).start()
  },
  private val nowMs: () -> Long = System::currentTimeMillis,
  private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {

  @Volatile private var targetUdid: String? = null
  @Volatile private var process: Process? = null
  @Volatile private var reader: Thread? = null
  @Volatile private var generation: Long = 0

  /**
   * Whether [retarget] may spawn. [stop] clears it and [arm] restores it: the connection poll driving
   * [retarget] is a coroutine, and `cancel()` only takes effect at its next suspension point, so a tick
   * already inside the loop body could otherwise spawn a fresh stream after [stop] and orphan a `log stream`
   * child for the rest of the IDE session.
   */
  @Volatile private var accepting = true

  /** Allows spawning again; called when a session starts. [stop] is the counterpart. */
  @Synchronized
  fun arm() {
    accepting = true
  }

  /** Points the tail at [udid] (`iossim:` prefix tolerated), or `null` to stop. Idempotent. */
  @Synchronized
  fun retarget(udid: String?) {
    if (!accepting) return
    val next = udid?.trim()?.removePrefix(IOS_SERIAL_PREFIX)?.takeIf { it.isNotEmpty() }
    if (next == targetUdid) return
    stopInternal()
    targetUdid = next
    if (next != null) startInternal(next)
  }

  @Synchronized
  fun stop() {
    accepting = false
    targetUdid = null
    stopInternal()
  }

  /** Visible for tests: is a stream currently attached (and to what). */
  internal fun currentTargetOrNull(): String? = targetUdid

  private fun startInternal(udid: String) {
    generation++
    val myGeneration = generation
    val thread = Thread({ runTail(udid, myGeneration) }, "HotSwanIosLogTail")
    thread.isDaemon = true
    reader = thread
    thread.start()
  }

  private fun runTail(udid: String, myGeneration: Long) {
    val throttle = IosDeviceLogThrottle()
    var failures = 0
    var lastMessage: String? = null
    var announced = false
    while (generation == myGeneration) {
      val started = nowMs()
      val proc = try {
        spawn(buildIosLogStreamCommand(udid))
      } catch (_: Exception) {
        // No `xcrun` (non-mac host, no Xcode): never retried, and never a user-facing error, so an
        // Android-only user on Linux sees no iOS complaint.
        return
      }
      // `stop()` may have landed while the spawn was starting, in which case it saw no process to destroy.
      // Adopting under the same monitor makes "did we stop?" and "who owns this process?" one decision.
      if (!adoptOrDiscard(proc, myGeneration)) return
      if (!announced) {
        announced = true
        emit(
          LogEntry(
            message = IOS_DEVICE_LOG_PREFIX +
              "tailing hotswan device log on ${udid.take(8)} (reverts and contained throws appear here)",
            isInfo = true,
          ),
        )
      }
      try {
        proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { raw ->
          if (generation != myGeneration) return@forEachLine
          val parsed = parseIosDeviceLogLine(raw) ?: return@forEachLine
          // NSLog can repeat an identical line across recompositions; collapse only immediate repeats so
          // a genuine second revert of the same key still shows.
          if (parsed.message == lastMessage) return@forEachLine
          lastMessage = parsed.message
          val verdict = throttle.admit(nowMs())
          verdict.suppressedNote?.let { emit(LogEntry(message = it, isWarning = true)) }
          if (verdict.admit) emit(iosDeviceLogEntry(parsed))
        }
      } catch (_: Exception) {
        // Stream closed by our own stop(); not worth a line.
      }
      if (generation != myGeneration) return
      // A stream that lived a while and then ended (simulator shut down, `log` restarted) is worth one
      // more attempt; one that died instantly must not spin.
      failures = if (nowMs() - started >= RESET_FAILURES_AFTER_MS) 0 else failures + 1
      if (failures >= MAX_CONSECUTIVE_FAILURES) {
        emit(
          LogEntry(
            // A shut-down simulator has no row in the device popup to re-tick, so the line states what is
            // true of both cases: the poll re-attaches the tail once the simulator boots again, and a
            // booted but unresponsive one is cleared by Stop and Start.
            message = IOS_DEVICE_LOG_PREFIX +
              "device log tail stopped — ${udid.take(8)} stopped answering `simctl spawn … log stream`. " +
              "Reverts and contained throws will not appear here until it re-attaches, which happens on " +
              "its own once the simulator is booted again (or on Stop → Start).",
            isWarning = true,
          ),
        )
        return
      }
      sleep(RETRY_BACKOFF_MS * failures)
    }
  }

  /**
   * Takes ownership of a freshly spawned [proc], or kills it because this tail was stopped or retargeted
   * while it was starting. Synchronized on the same monitor as [stop]/[retarget], so the two can never both
   * conclude that the other owns it.
   */
  @Synchronized
  private fun adoptOrDiscard(proc: Process, myGeneration: Long): Boolean {
    if (generation != myGeneration) {
      runCatching { proc.destroyForcibly() }
      return false
    }
    process = proc
    return true
  }

  /** Called only under this object's monitor. */
  private fun stopInternal() {
    generation++
    // `destroyForcibly` rather than SIGTERM-then-wait: waiting would have to happen under the monitor (see
    // the class KDoc), and `log stream` has no shutdown work worth the stall.
    process?.let { runCatching { it.destroyForcibly() } }
    process = null
    reader = null
  }

  private companion object {
    const val MAX_CONSECUTIVE_FAILURES = 3
    const val RETRY_BACKOFF_MS = 1_500L

    /** A stream that survived this long counts as healthy, so the failure budget resets. */
    const val RESET_FAILURES_AFTER_MS = 10_000L
  }
}
