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
package com.skydoves.compose.hotswan.bridge

import com.skydoves.compose.hotswan.IOS_DEVICE_LOG_PREDICATE
import com.skydoves.compose.hotswan.IOS_DEVICE_LOG_TOKEN
import com.skydoves.compose.hotswan.SIMCTL_TIMEOUT_MS
import com.skydoves.compose.hotswan.device.BoundedCommandResult
import com.skydoves.compose.hotswan.device.COMMAND_NOT_SPAWNED
import com.skydoves.compose.hotswan.device.runCommandBounded
import com.skydoves.compose.hotswan.isIosDeviceLogNoise
import java.net.URLDecoder

/**
 * `GET /api/device-logs`: the device's own output.
 *
 * `/api/logs` (and the MCP `hotswan_get_logs` behind it) serves [HttpBridgeServer]'s `logBuffer`, which holds
 * only strings the plugin composed (reload verdicts, Gradle failure reasons, leg routing). When an app
 * misbehaves or crashes after an edit, the stack trace that says why is in the device log, which this endpoint
 * reads. The iOS tail ([com.skydoves.compose.hotswan.IosDeviceLogTailer]) is a session tail of HotSwan's own
 * lines, not a log read.
 *
 * Each leg answers for itself and is labelled, so a caller never has to guess which target a stack trace came
 * from:
 *  - Android: `adb logcat -d`, scoped to the app's pid via `adb shell pidof`.
 *  - iOS simulator: `xcrun simctl spawn <udid> log show`, scoped by predicate to installed app bundles;
 *    [buildIosLogShowCommand] states what that scope covers.
 *  - Desktop (JVM): [DESKTOP_NO_STDOUT_REFUSAL]. The app's stdout is unreachable, and the refusal names the
 *    mechanism rather than returning `[]`, which would read as "your app printed nothing".
 * A leg that cannot answer carries `available:false` and a reason beside its empty `lines`, so "we did not
 * look" never reads as "we looked and it was clean".
 *
 * Bounds: every external process goes through [runCommandBounded], so time is bounded everywhere (`pidof` at
 * [DEVICE_LOG_PIDOF_TIMEOUT_MS], `logcat` at [DEVICE_LOG_READ_TIMEOUT_MS], `log show` at [SIMCTL_TIMEOUT_MS]),
 * which keeps a wedged device off the bridge's shared 4-thread HTTP executor. `?target=all` against several
 * unresponsive targets can still hold one thread for tens of seconds.
 *
 * Volume is bounded differently per leg. Android's `logcat -t <lines>` makes the device do the tail. `log show`
 * has no `-t`: its device-side bounds are the [IOS_DEVICE_LOG_SHOW_WINDOW] time window and
 * [IOS_APP_BUNDLE_PREDICATE], which keeps the iOS system daemons out. [DeviceLogQuery.count] caps the reply on
 * both legs, but on iOS only after the output is resident. [DEVICE_LOG_MAX_SCAN] bounds Android's device window
 * only.
 */

/** Default lines per leg when the caller passes no `count`. */
internal const val DEVICE_LOG_DEFAULT_COUNT: Int = 200

/** Hard cap on `count`. A caller asking for more gets this many; the reply states what it got. */
internal const val DEVICE_LOG_MAX_COUNT: Int = 1_000

/**
 * How much wider the device-side window gets when a `filter` is present, so `?count=50&filter=Exception`
 * answers "the last 50 lines mentioning Exception" instead of filtering the last 50 lines. The reply reports
 * both numbers (`scanned` vs `lineCount`).
 */
internal const val DEVICE_LOG_FILTER_SCAN_FACTOR: Int = 10

/** Ceiling on that widened window. Bounds the Android device window only; see the file KDoc. */
internal const val DEVICE_LOG_MAX_SCAN: Int = 5_000

/** `adb shell pidof` deadline; bounds a wedged adb server. */
internal const val DEVICE_LOG_PIDOF_TIMEOUT_MS: Long = 5_000L

/** `adb logcat -d` deadline: the bound on a device that has stopped answering. */
internal const val DEVICE_LOG_READ_TIMEOUT_MS: Long = 15_000L

/**
 * The `log show --last` window for the iOS leg.
 *
 * `log show` has no `-t <lines>`, so a time window is its only device-side bound. It is reported in the leg's
 * `window` field because it limits the answer: a crash older than this is not in the reply, which must not be
 * mistaken for a clean log.
 */
internal const val IOS_DEVICE_LOG_SHOW_WINDOW: String = "2m"

/** Which leg(s) `/api/device-logs` should read. `?target=` selects one; the default is [ALL]. */
internal enum class DeviceLogTarget(val param: String) {
  ALL("all"),
  ANDROID("android"),
  IOS("ios"),
  DESKTOP("desktop"),
  ;

  companion object {
    fun fromParamOrNull(raw: String): DeviceLogTarget? =
      entries.firstOrNull { it.param.equals(raw.trim(), ignoreCase = true) }
  }
}

/**
 * The parsed `?count=&target=&filter=` triple. [rejection] is a ready-to-send JSON error, non-null only when
 * `target=` named something this endpoint does not have; carried on the value rather than thrown, so the parse
 * stays pure and unit-testable.
 */
internal data class DeviceLogQuery(
  val target: DeviceLogTarget,
  val count: Int,
  val filter: String,
  val rejection: String? = null,
)

/**
 * Parses the raw query string, following `HttpBridgeServer.handleLogs`'s `split("&")` idiom, with two
 * differences forced by `filter`:
 *  - the value is URL-decoded, because a useful substring (`java.lang.NullPointerException`, `at com.foo`)
 *    contains spaces and `+`;
 *  - each pair is split on its first `=` only, since the value may itself contain `=`.
 *
 * An out-of-range or unparseable `count` is clamped rather than rejected: a caller asking for 100 000 lines
 * means "as much as I can have", and the reply states what it got.
 */
internal fun parseDeviceLogQuery(rawQuery: String): DeviceLogQuery {
  fun param(key: String): String? = rawQuery.split("&")
    .firstOrNull { it.startsWith("$key=") }
    ?.let { it.substring(key.length + 1) }
    ?.let { raw -> runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw) }

  val count = (param("count")?.toIntOrNull() ?: DEVICE_LOG_DEFAULT_COUNT)
    .coerceIn(1, DEVICE_LOG_MAX_COUNT)
  val filter = param("filter").orEmpty()
  val rawTarget = param("target")?.trim().orEmpty()
  if (rawTarget.isEmpty()) return DeviceLogQuery(DeviceLogTarget.ALL, count, filter)
  val target = DeviceLogTarget.fromParamOrNull(rawTarget)
    ?: return DeviceLogQuery(
      DeviceLogTarget.ALL,
      count,
      filter,
      rejection = "{\"error\":" + deviceLogJsonString(unknownDeviceLogTargetReason(rawTarget)) + "}",
    )
  return DeviceLogQuery(target, count, filter)
}

/** The `?target=` refusal. Names the accepted values, so the caller can fix the call. */
internal fun unknownDeviceLogTargetReason(rawTarget: String): String =
  "unknown target \"$rawTarget\" — use one of: " +
    DeviceLogTarget.entries.joinToString(", ") { it.param } + "."

/** How many lines to ask the device for, given the caller's [count] and whether a filter narrows them. */
internal fun deviceLogScanWindow(count: Int, filter: String): Int =
  if (filter.isEmpty()) count else (count * DEVICE_LOG_FILTER_SCAN_FACTOR).coerceAtMost(DEVICE_LOG_MAX_SCAN)

/**
 * [shapeDeviceLogLines]'s three counts.
 *
 * - [scanned]: what the tool handed over, after blank lines and a leg's known non-device chatter are dropped.
 * - [matched]: how many of those matched the substring filter (equal to [scanned] when there is none).
 * - [lines]: what survived the cap.
 *
 * `matched > lines.size` is the truncation case: without [matched], `lineCount == count` would look like
 * "that was everything", and a caller reading the last 200 of 500 matches would not learn that the first
 * exception, usually the root cause, was dropped.
 */
internal data class DeviceLogLines(val scanned: Int, val matched: Int, val lines: List<String>) {
  /** More lines matched than the cap allowed through, so the reply is a tail of a larger answer. */
  val truncated: Boolean get() = matched > lines.size
}

/**
 * Raw tool output to the lines this leg reports. Blank lines are dropped, [isNoise] drops a leg's known
 * non-device chatter, the substring [filter] is applied case-insensitively, and only then is the result capped,
 * with `takeLast`, because the end of a log is where the crash is.
 */
internal fun shapeDeviceLogLines(
  raw: String,
  filter: String,
  count: Int,
  isNoise: (String) -> Boolean = { false },
): DeviceLogLines {
  val scanned = raw.lineSequence()
    .map { it.trimEnd() }
    .filter { it.isNotBlank() && !isNoise(it) }
    .toList()
  val matched = if (filter.isEmpty()) scanned else scanned.filter { it.contains(filter, ignoreCase = true) }
  return DeviceLogLines(scanned = scanned.size, matched = matched.size, lines = matched.takeLast(count))
}

/**
 * One leg's answer. `false` [available] requires a [reason], so an empty [lines] beside `available:false`
 * cannot read as "the app printed nothing".
 *
 * [note] is set while a leg is available but its coverage is narrower than a caller would assume (a device-wide
 * fallback because no pid resolved, a predicate that does not isolate one app, an empty read), so every
 * narrowing states itself.
 */
internal data class DeviceLogLeg(
  val leg: String,
  val label: String,
  val available: Boolean,
  val lines: List<String> = emptyList(),
  val scanned: Int = 0,
  val matched: Int = 0,
  val truncated: Boolean = false,
  val scope: String = "",
  val scopedTo: String? = null,
  val source: String = "",
  val pid: Int? = null,
  val window: String? = null,
  val reason: String? = null,
  val note: String? = null,
)

/**
 * [DeviceLogLeg.scope]: the narrowing as a value a consumer can branch on. The notes are prose for humans; an
 * MCP tool deciding whether it may attribute a stack trace to the app it just edited needs a value.
 * [SCOPE_DEVICE_WIDE] is the one that must gate that attribution.
 */
internal const val SCOPE_PID: String = "pid"

/** [DeviceLogLeg.scope]: the whole device's buffer, other apps' lines included. */
internal const val SCOPE_DEVICE_WIDE: String = "device-wide"

/** [DeviceLogLeg.scope]: every process running out of an installed app bundle on one simulator. */
internal const val SCOPE_APP_BUNDLES: String = "app-bundles"

// Refusals and notes

/**
 * The Desktop leg's permanent refusal.
 *
 * The plugin starts no desktop JVM, so the app's stdout belongs to whoever launched it. Its only contact with
 * the desktop app is a liveness probe (`HotReloadService.isDesktopServerReachable`) and a one-shot
 * request/response protocol whose opcodes are reload ops, inspector, semantics, stats and health: there is no
 * log frame and no socket held open for one. Serving this leg would need a new runtime frame plus a persistent
 * socket, or launching the app, which the plugin deliberately does not do.
 */
internal const val DESKTOP_NO_STDOUT_REFUSAL: String =
  "desktop: no stdout capture exists — HotSwan does not launch the Compose Desktop app (you do, from " +
    "Gradle or a run configuration), so the IDE never owns its stdout/stderr. The desktop connection " +
    "is a one-shot request/response protocol on 127.0.0.1:8621 carrying reload ops, inspector, " +
    "semantics, stats and health; it has no log frame and no socket held open to stream one over. Read " +
    "the app's console where you launched it. /api/logs is HotSwan's own IDE log, not the app's output."

/**
 * The Android leg's refusal when the selection contains no adb device. Mirrors the wording of
 * `HttpBridgeServer`'s `NO_ADB_DEVICE_ERROR`.
 */
internal const val ANDROID_NO_DEVICE_REFUSAL: String =
  "android: no adb device in this session — the selected target is the Desktop (JVM) app and/or an iOS " +
    "simulator, neither of which has a logcat. Select an Android device to read device logs."

/** The Android leg's refusal when no `adb` binary could be found on this host. */
internal const val ANDROID_NO_ADB_REFUSAL: String =
  "android: adb was not found — set ANDROID_HOME or ANDROID_SDK_ROOT, or put platform-tools on PATH. " +
    "Without adb there is no way to read a device log."

/** The iOS leg's refusal when `?target=ios` was asked of a session with no simulator selected. */
internal const val IOS_NO_SIMULATOR_REFUSAL: String =
  "ios: no iOS simulator is selected — select an iossim:<UDID> target in the HotSwan tool window " +
    "(/api/devices lists the booted ones) to read the simulator log."

/**
 * The note every available iOS leg carries, because its scope is weaker than Android's.
 *
 * `log show` on a simulator has no per-pid filter: a bundle id is not a predicate field, and NSLog carries no
 * custom subsystem. So the scope is "processes running out of an installed app bundle", which excludes every
 * iOS system daemon but does not isolate the app from a second user app on the same simulator.
 *
 * HotSwan's own `HOTSWAN_DIAG` trace writes to stdout, and `simctl spawn`'s stdout is not os_log, so `log show`
 * cannot see it.
 */
internal const val IOS_SCOPE_NOTE: String =
  "scoped to processes running out of an installed app bundle on this simulator, which excludes iOS " +
    "system daemons but does NOT isolate your app if a second user app is running — log show has no " +
    "per-pid filter to match Android's --pid. HOTSWAN_DIAG trace output goes to stdout rather than " +
    "os_log, so it never appears here."

/**
 * The note every pid-scoped Android leg carries: `--pid` is the strongest scoping here, and it still misses
 * what a caller most often looks for.
 *
 *  1. Most of a crash is not logged by the crashing process. A native crash is dumped by `DEBUG` /
 *     `tombstoned`, an ANR is `ActivityManager: ANR in <pkg>`, a kill is `lowmemorykiller` or
 *     `Process <pkg> has died` from `system_server`; all are other pids. An empty pid-scoped read means the
 *     app's own process printed nothing, not that the app is fine.
 *  2. The pid is resolved at read time. If the app died and was restarted, this is the new process, and the
 *     death of the old one is outside the window.
 *
 * Both have the same remedy, which the note names.
 */
internal const val ANDROID_PID_SCOPE_NOTE: String =
  "scoped to this pid only. Two things that will NOT be here: lines other processes logged ABOUT your " +
    "app (a native crash from DEBUG/tombstoned, `ActivityManager: ANR in`, `Process <pkg> has died`, " +
    "lowmemorykiller), and — because the pid is resolved at read time — anything from a PREVIOUS " +
    "process if the app has already died and restarted. Re-run with ?target=android and no app " +
    "package configured, or read the device-wide buffer, to see either."

/** The Android leg's note when it had to fall back from a pid-scoped read to the device-wide buffer. */
internal fun androidDeviceWideNote(packageName: String, cause: String): String =
  "$cause Fell back to the DEVICE-WIDE logcat buffer: these lines come from every process on the " +
    "device, not just ${packageName.ifEmpty { "your app" }}."

/**
 * The note when [readAndroidDeviceLog]'s applicationIdSuffix recovery scoped the read to a different package
 * than the one configured.
 *
 * `DeviceBridge.findRunningPackage` is a prefix match over `ps -A -o NAME`, so `com.x` finds `com.x.debug`, but
 * can equally find `com.x:pushservice` (a background subprocess) or `com.xyz` (a different app sharing the
 * prefix). The note lets a caller tell which it got.
 */
internal fun androidSubstitutedPackageNote(configured: String, scopedTo: String): String =
  "the configured package `$configured` had no process, so this read is scoped to `$scopedTo`, found " +
    "by prefix match over the device's process list. That is normally an applicationIdSuffix build, " +
    "but a prefix match can also land on a subprocess (`$configured:worker`) or an unrelated app whose " +
    "id starts the same way — check `scopedTo` before attributing these lines."

/**
 * The [androidDeviceWideNote] cause when `pidof` found nothing for a configured package.
 *
 * Falls back to the device-wide buffer rather than refusing: an app that just crashed has no pid, which is the
 * moment this endpoint exists for. The lines are labelled device-wide so another app's crash is not attributed
 * to the edit, and the cause says where to look.
 */
internal fun androidNoPidCause(packageName: String): String =
  "could not resolve a pid for $packageName — adb shell pidof returned nothing, so either the app has " +
    "died (a crashed process has no pid, and its death is in these lines), it was never started, or " +
    "its installed id carries an applicationIdSuffix (.debug, a flavour) the configured package does " +
    "not — `adb shell pm list packages | grep $packageName` settles which."

/** The [androidDeviceWideNote] cause when HotSwan has no app package configured to scope to. */
internal const val ANDROID_NO_PACKAGE_CAUSE: String =
  "no app package is configured in HotSwan settings, so there is no process to scope to."

// Commands

/**
 * `adb [-s <serial>] shell pidof <pkg>`. A blank [serial] is adb's own single-device default, the same
 * fall-through `adbForward` and `runningAndroidSerialOrNull` use.
 */
internal fun buildAndroidPidofCommand(adbPath: String, serial: String, packageName: String): List<String> =
  com.skydoves.compose.hotswan.device.AdbShell.quoted(
    buildList {
      add(adbPath)
      if (serial.isNotBlank()) { add("-s"); add(serial) }
      add("shell"); add("pidof"); add(packageName)
    },
  )

/**
 * `adb [-s <serial>] logcat -d -v threadtime [--pid=<pid>] -t <lines>`.
 *
 *  - `-d` dumps and exits; without it logcat follows forever.
 *  - `-t <lines>` makes the device do the tail, so a widened filter window never crosses adb whole.
 *  - `-v threadtime` pins the format (`MM-DD HH:MM:SS.mmm PID TID LEVEL TAG: message`) instead of the
 *    device's default.
 *  - `--pid` is a logger-list argument rather than a post-filter, so it composes with `-t`: the result is the
 *    last N lines of that process. It needs API 24+, which is why [readAndroidDeviceLog] treats a non-zero
 *    exit as a reportable failure rather than as proof the app was silent.
 */
internal fun buildAndroidLogcatCommand(adbPath: String, serial: String, pid: Int?, lines: Int): List<String> =
  buildList {
    add(adbPath)
    if (serial.isNotBlank()) { add("-s"); add(serial) }
    add("logcat"); add("-d"); add("-v"); add("threadtime")
    if (pid != null) add("--pid=$pid")
    add("-t"); add(lines.toString())
  }

/**
 * `xcrun simctl spawn <udid> log show --last <window> --style compact --predicate <scope>`.
 *
 * Unlike [com.skydoves.compose.hotswan.buildIosLogStreamCommand] (`log stream`, a never-exiting tail that
 * `BoundedSpawnWiringTest` exempts from the bounded runner by file name, `IosDeviceLogTail.kt`), this is a
 * query that exits, so it lives in this file and goes through [runCommandBounded] like every other `xcrun` in
 * the plugin.
 *
 * `--style compact` yields the same line shape the tail parses, so [isIosDeviceLogNoise] applies unchanged.
 * [com.skydoves.compose.hotswan.parseIosDeviceLogLine] is not reused: it drops every line without
 * [IOS_DEVICE_LOG_TOKEN], which would discard the app's own crash.
 *
 * A wrong predicate field makes `log` fail with `log: invalid predicate: no such field` and exit 64 rather
 * than return an empty result, which is why a non-zero exit is reported as a refusal carrying the tool's own
 * words.
 */
internal fun buildIosLogShowCommand(udid: String, window: String, predicate: String): List<String> = listOf(
  "xcrun", "simctl", "spawn", udid.trim(), "log", "show",
  "--last", window,
  "--style", "compact",
  "--predicate", predicate,
)

/**
 * The iOS scope: every process whose image lives under a simulator's installed-app bundle root.
 *
 * An installed app's binary is
 * `.../CoreSimulator/Devices/<UDID>/data/Containers/Bundle/Application/<UUID>/Foo.app/Foo`, and no iOS system
 * daemon sits under that path, so this static predicate separates installed apps from the services that would
 * otherwise drown a `log show`. It needs no bundle-id resolution, so it costs no extra `simctl` round trip.
 */
internal const val IOS_APP_BUNDLE_PREDICATE: String =
  "processImagePath CONTAINS \"/Containers/Bundle/Application/\""

// Readers

/**
 * How this file forks. Injected so every leg below is testable with no device, adb or simulator.
 * [BoundedDeviceLogRunner] is the only production implementation.
 */
internal fun interface DeviceLogCommandRunner {
  fun run(argv: List<String>, timeoutMs: Long): BoundedCommandResult
}

/**
 * The production runner. `redirectErrorStream(true)` because `adb`, `simctl spawn` and `log` report their
 * real failures on stderr (`device offline`, `Invalid device:`, `invalid predicate`), and a refusal needs that
 * sentence, not just an exit code.
 */
internal object BoundedDeviceLogRunner : DeviceLogCommandRunner {
  override fun run(argv: List<String>, timeoutMs: Long): BoundedCommandResult =
    runCommandBounded(ProcessBuilder(argv).redirectErrorStream(true), timeoutMs)
}

/**
 * The first pid `pidof` printed, or `null`. `pidof` prints every matching pid when an app runs multi-process;
 * the first is the main process, the one holding the UI thread.
 */
internal fun parsePidofOutput(output: String): Int? =
  output.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()?.takeIf { it > 0 }

/**
 * The label an Android leg reports under. A blank [serial] is adb's implicit single device, and the label
 * says so.
 */
internal fun androidLegLabel(serial: String): String =
  if (serial.isBlank()) "android(default device)" else "android($serial)"

/**
 * The Android leg.
 *
 * [serial] is `null` when [com.skydoves.compose.hotswan.pickAdbSerialOrNull] found no adb target (a
 * Desktop/iOS-only selection), `""` when adb's single-device default applies, else the serial.
 * [resolveInstalledPackage] is the applicationIdSuffix recovery (`DeviceBridge.findRunningPackage`), injected
 * because it is one more adb fork.
 *
 * The pid chain is at most three bounded calls and degrades in named steps: `pidof <configured>`, then
 * `pidof <installed variant>`, then device-wide with [androidDeviceWideNote]. A device-wide fallback still
 * returns real lines, labelled as such.
 */
internal fun readAndroidDeviceLog(
  adbPath: String?,
  serial: String?,
  packageName: String,
  query: DeviceLogQuery,
  runner: DeviceLogCommandRunner = BoundedDeviceLogRunner,
  resolveInstalledPackage: (String) -> String? = { null },
): DeviceLogLeg {
  if (serial == null) {
    return DeviceLogLeg("android", "android", available = false, reason = ANDROID_NO_DEVICE_REFUSAL)
  }
  val label = androidLegLabel(serial)
  if (adbPath.isNullOrBlank()) {
    return DeviceLogLeg("android", label, available = false, reason = ANDROID_NO_ADB_REFUSAL)
  }

  val pkg = packageName.trim()
  var probe = AndroidPidProbe.notAsked()
  var scopedPkg = pkg
  if (pkg.isNotEmpty()) {
    probe = androidPidProbe(runner, adbPath, serial, pkg)
    if (probe.pid == null) {
      val installed = resolveInstalledPackage(pkg)?.trim().orEmpty()
      if (installed.isNotEmpty() && installed != pkg) {
        val second = androidPidProbe(runner, adbPath, serial, installed)
        if (second.pid != null) {
          probe = second
          scopedPkg = installed
        }
      }
    }
  }
  val pid = probe.pid

  val window = deviceLogScanWindow(query.count, query.filter)
  var argv = buildAndroidLogcatCommand(adbPath, serial, pid, window)
  var result = runner.run(argv, DEVICE_LOG_READ_TIMEOUT_MS)

  // `--pid` needs API 24+, while Compose supports API 21, so a device may reject the flag outright
  // (`Unrecognized argument`). One retry without the flag still returns a log; an offline device fails the
  // retry too and reports the original failure, so the recovery cannot turn a real error into a device-wide
  // dump.
  var pidRejectedDetail: String? = null
  if (!result.succeeded && pid != null && !result.timedOut) {
    val wide = buildAndroidLogcatCommand(adbPath, serial, pid = null, lines = window)
    val retry = runner.run(wide, DEVICE_LOG_READ_TIMEOUT_MS)
    if (retry.succeeded) {
      pidRejectedDetail = result.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
      argv = wide
      result = retry
    }
  }
  if (!result.succeeded) {
    return DeviceLogLeg(
      leg = "android",
      label = label,
      available = false,
      source = argv.joinToString(" "),
      pid = pid,
      reason = androidReadFailureReason(result, argv),
    )
  }

  // `pid` and `scopedTo` are reported only when they actually scoped the read; beside a device-wide dump they
  // would imply coverage that was lost. The note names the cause instead.
  val scoped = pid != null && pidRejectedDetail == null
  val shaped = shapeDeviceLogLines(result.output, query.filter, query.count)
  val scopeNote = when {
    pidRejectedDetail != null -> androidDeviceWideNote(scopedPkg, androidPidFlagRejectedCause(pid, pidRejectedDetail))
    pkg.isEmpty() -> androidDeviceWideNote(pkg, ANDROID_NO_PACKAGE_CAUSE)
    probe.failure != null -> androidDeviceWideNote(pkg, androidPidProbeFailedCause(pkg, probe.failure))
    pid == null -> androidDeviceWideNote(pkg, androidNoPidCause(pkg))
    else -> ANDROID_PID_SCOPE_NOTE
  }
  val substitutionNote = androidSubstitutedPackageNote(pkg, scopedPkg).takeIf { scoped && scopedPkg != pkg }
  return DeviceLogLeg(
    leg = "android",
    label = label,
    available = true,
    lines = shaped.lines,
    scanned = shaped.scanned,
    matched = shaped.matched,
    truncated = shaped.truncated,
    scope = if (scoped) SCOPE_PID else SCOPE_DEVICE_WIDE,
    scopedTo = scopedPkg.takeIf { scoped && it.isNotEmpty() },
    source = argv.joinToString(" "),
    pid = pid.takeIf { scoped },
    note = listOfNotNull(
      scopeNote,
      substitutionNote,
      truncationNote(shaped, query),
      emptyReadNote(shaped, query, "logcat buffer", scopedPkg.takeIf { scoped }),
    ).joinToString(" ").ifEmpty { null },
  )
}

/**
 * What one `adb shell pidof` established, and whether it was able to establish anything.
 *
 * A probe that timed out or never spawned must not read like one that ran and found no process, or the note
 * would claim "the app is not running" about a device that stopped answering. [failure] carries the probe's own
 * words when it could not be asked; `pid == null` with a null [failure] means "asked, and no such process".
 */
internal class AndroidPidProbe(val pid: Int?, val failure: String?) {
  companion object {
    /** No package was configured, so no probe was made: neither a pid nor a failure to report. */
    fun notAsked(): AndroidPidProbe = AndroidPidProbe(null, null)
  }
}

/** Runs one bounded `pidof`, keeping why it produced no pid. */
internal fun androidPidProbe(
  runner: DeviceLogCommandRunner,
  adbPath: String,
  serial: String,
  packageName: String,
): AndroidPidProbe {
  val result = runner.run(buildAndroidPidofCommand(adbPath, serial, packageName), DEVICE_LOG_PIDOF_TIMEOUT_MS)
  if (result.timedOut) {
    return AndroidPidProbe(null, "it timed out after ${DEVICE_LOG_PIDOF_TIMEOUT_MS / 1000}s")
  }
  if (result.exitCode == COMMAND_NOT_SPAWNED) {
    return AndroidPidProbe(null, "adb could not be run (${result.output.ifBlank { "no detail" }})")
  }
  val pid = parsePidofOutput(result.output)
  // `pidof` exits 1 when it finds nothing, which is a clean answer. Any other non-zero exit is the device
  // refusing the question (no `pidof` binary, a permission error), not "your app is not running".
  if (pid == null && result.exitCode > 1) {
    val said = result.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    return AndroidPidProbe(null, "it failed (exit ${result.exitCode}${if (said.isEmpty()) "" else ": $said"})")
  }
  return AndroidPidProbe(pid, null)
}

/** The [androidDeviceWideNote] cause when the pid probe could not be asked, as opposed to answering no. */
internal fun androidPidProbeFailedCause(packageName: String, failure: String?): String =
  "the pid probe for $packageName did not answer — $failure. Whether the app is running is therefore " +
    "UNKNOWN here; this is not evidence that it is not."

/**
 * The [androidDeviceWideNote] cause when the pid-scoped read failed and the device-wide one succeeded.
 *
 * States the observation first and the explanation as a labelled hypothesis: a pre-API-24 logcat is the usual
 * cause, but the same pattern appears on a modern device that raced an adb reconnect. The device's own
 * sentence makes it checkable.
 */
internal fun androidPidFlagRejectedCause(pid: Int?, deviceSaid: String?): String =
  "the pid-scoped read failed" +
    (deviceSaid?.takeIf { it.isNotEmpty() }?.let { " (the device said: $it)" } ?: "") +
    " while the unscoped one succeeded, so this read is NOT limited to pid $pid. The usual cause is a " +
    "pre-API-24 logcat with no --pid flag, but that is a hypothesis, not something observed here."

/** The note when the cap cut a larger set of matches. */
internal fun truncationNote(shaped: DeviceLogLines, query: DeviceLogQuery): String? =
  if (!shaped.truncated) {
    null
  } else {
    "${shaped.matched} lines matched but only the last ${shaped.lines.size} are here (count=" +
      "${query.count}). The EARLIEST matches — usually the root-cause exception, the later ones being " +
      "its fallout — were cut. Raise count to see them."
  }

/**
 * Why a logcat dump did not come back, in the device's own words where there are any.
 *
 * The timeout branch names "no device attached" first: with nothing attached and no `-s`, `adb logcat` does not
 * exit 1 but blocks waiting for a device, so that is the commonest way to reach this branch.
 */
internal fun androidReadFailureReason(result: BoundedCommandResult, argv: List<String>): String = when {
  result.timedOut ->
    "android: logcat did not answer within ${DEVICE_LOG_READ_TIMEOUT_MS / 1000}s — most likely no " +
      "device is attached (adb blocks waiting for one when no serial is selected); otherwise the " +
      "device is unresponsive or the adb server is wedged. Check `adb devices`, then `adb kill-server`."
  result.exitCode == COMMAND_NOT_SPAWNED ->
    "android: could not run adb (${result.output.ifBlank { "no detail" }}) — check that the path in " +
      "ANDROID_HOME/platform-tools is executable. Command: " + argv.joinToString(" ")
  else ->
    "android: logcat failed (exit ${result.exitCode}): " +
      result.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        .ifEmpty { "the device printed nothing" } +
      ". Confirm the target is listed by `adb devices` and still says `device`."
}

/**
 * The iOS simulator leg. [udid] is bare (`planReloadTargets` strips the `iossim:` prefix) and [label] is the
 * `ios(<8>)` form the other multi-leg endpoints report under, so a log line can be joined to the same leg in
 * `/api/reload-health` and `/api/stats`.
 */
internal fun readIosDeviceLog(
  udid: String,
  label: String,
  query: DeviceLogQuery,
  runner: DeviceLogCommandRunner = BoundedDeviceLogRunner,
  window: String = IOS_DEVICE_LOG_SHOW_WINDOW,
): DeviceLogLeg {
  val argv = buildIosLogShowCommand(udid, window, IOS_APP_BUNDLE_PREDICATE)
  val result = runner.run(argv, SIMCTL_TIMEOUT_MS)
  if (!result.succeeded) {
    return DeviceLogLeg(
      leg = "ios",
      label = label,
      available = false,
      source = argv.joinToString(" "),
      window = window,
      reason = iosReadFailureReason(label, result),
    )
  }
  val shaped = shapeDeviceLogLines(result.output, query.filter, query.count, ::isIosDeviceLogNoise)
  return DeviceLogLeg(
    leg = "ios",
    label = label,
    available = true,
    lines = shaped.lines,
    scanned = shaped.scanned,
    matched = shaped.matched,
    truncated = shaped.truncated,
    scope = SCOPE_APP_BUNDLES,
    source = argv.joinToString(" "),
    window = window,
    note = listOfNotNull(
      IOS_SCOPE_NOTE,
      truncationNote(shaped, query),
      emptyReadNote(shaped, query, "last $window", null),
    ).joinToString(" "),
  )
}

/**
 * Why `log show` did not come back.
 *
 * [isIosDeviceLogNoise] must not be used here: it matches exactly the strings `simctl` emits on failure
 * (`Invalid device:`, `Unable to boot device`, `An error was encountered processing the command`), which are
 * noise in a tail but the whole diagnosis here, for example for a stale `iossim:<UDID>` selection. Only the
 * predicate echo and the column header are dropped, by their own prefixes.
 *
 * Exit 64 is `log`'s own "invalid predicate", a HotSwan defect the reader cannot fix, so it says so rather than
 * sending them to check their simulator.
 */
internal fun iosReadFailureReason(label: String, result: BoundedCommandResult): String = when {
  result.timedOut ->
    "$label: log show did not answer within ${SIMCTL_TIMEOUT_MS / 1000}s — CoreSimulator is not " +
      "responding. Check `xcrun simctl list devices booted`, and reboot the simulator if it is wedged."
  result.exitCode == COMMAND_NOT_SPAWNED ->
    "$label: could not run xcrun (${result.output.ifBlank { "no detail" }}). iOS device logs need the " +
      "Xcode command line tools on a macOS host — install them with `xcode-select --install`."
  else -> {
    val said = result.output.lineSequence()
      .filterNot { it.trimStart().startsWith("Filtering the log data using") }
      .filterNot { it.trimStart().startsWith("Timestamp") }
      .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val tail = if (result.exitCode == IOS_LOG_INVALID_PREDICATE_EXIT) {
      " — that is `log`'s invalid-predicate exit, i.e. a HotSwan defect in the scope predicate, not " +
        "something you can fix from here. Please report it."
    } else {
      " Check that `iossim:<UDID>` still names a real simulator (`xcrun simctl list devices`)."
    }
    "$label: log show failed (exit ${result.exitCode}): " +
      said.ifEmpty { "the tool printed nothing" } + tail
  }
}

/** `log`'s exit code for a predicate it cannot parse (`log: invalid predicate: no such field: ...`). */
internal const val IOS_LOG_INVALID_PREDICATE_EXIT: Int = 64

/**
 * The note that keeps a legitimately empty leg from reading as "your app is clean".
 *
 * Distinguishes the device returning nothing at all from the filter matching nothing within what was scanned.
 * `null` when there is nothing to disclaim.
 */
internal fun emptyReadNote(
  shaped: DeviceLogLines,
  query: DeviceLogQuery,
  windowDescription: String,
  scopedTo: String?,
): String? = when {
  shaped.lines.isNotEmpty() -> null
  shaped.scanned == 0 ->
    "the $windowDescription returned no lines" +
      (scopedTo?.takeIf { it.isNotEmpty() }?.let { " for $it" } ?: "") +
      " — that is an empty read, not a clean one. If you are looking for a crash, it may predate " +
      "this window: raise count, or drop the app package so the read is device-wide."
  query.filter.isNotEmpty() ->
    "no line among the ${shaped.scanned} scanned matched \"${query.filter}\" — widen count or drop " +
      "filter before concluding there is nothing there."
  else -> null
}

/** The Desktop leg: always a named refusal; see [DESKTOP_NO_STDOUT_REFUSAL]. */
internal fun desktopDeviceLogLeg(): DeviceLogLeg =
  DeviceLogLeg("desktop", "desktop", available = false, reason = DESKTOP_NO_STDOUT_REFUSAL)

// Rendering

/**
 * The `/api/device-logs` body.
 *
 * Lines are grouped under their leg rather than merged into one array: Android's `threadtime` stamp and the
 * simulator's `log show` stamp are different clocks in different formats, so any merged ordering would be
 * invented. Grouping makes every line's origin structural.
 *
 * Top-level `available` is `true` when at least one leg answered, so a caller can branch before walking the
 * legs. It is never a claim about content.
 */
internal fun renderDeviceLogsJson(
  query: DeviceLogQuery,
  legs: List<DeviceLogLeg>,
  skipped: List<String> = emptyList(),
): String = buildString {
  append("{\"target\":").append(deviceLogJsonString(query.target.param))
  append(",\"count\":").append(query.count)
  append(",\"filter\":").append(deviceLogJsonString(query.filter))
  append(",\"available\":").append(legs.any { it.available })
  append(",\"skipped\":[")
  skipped.forEachIndexed { i, name -> if (i > 0) append(','); append(deviceLogJsonString(name)) }
  append(']')
  if (legs.isEmpty()) append(",\"reason\":").append(deviceLogJsonString(NO_LEGS_REASON))
  append(",\"legs\":[")
  legs.forEachIndexed { index, leg ->
    if (index > 0) append(',')
    append("{\"leg\":").append(deviceLogJsonString(leg.leg))
    append(",\"label\":").append(deviceLogJsonString(leg.label))
    append(",\"available\":").append(leg.available)
    append(",\"lineCount\":").append(leg.lines.size)
    append(",\"matched\":").append(leg.matched)
    append(",\"scanned\":").append(leg.scanned)
    append(",\"truncated\":").append(leg.truncated)
    if (leg.scope.isNotEmpty()) append(",\"scope\":").append(deviceLogJsonString(leg.scope))
    if (!leg.scopedTo.isNullOrEmpty()) append(",\"scopedTo\":").append(deviceLogJsonString(leg.scopedTo))
    if (leg.source.isNotEmpty()) append(",\"source\":").append(deviceLogJsonString(leg.source))
    if (leg.pid != null) append(",\"pid\":").append(leg.pid)
    if (leg.window != null) append(",\"window\":").append(deviceLogJsonString(leg.window))
    if (!leg.reason.isNullOrEmpty()) append(",\"reason\":").append(deviceLogJsonString(leg.reason))
    if (!leg.note.isNullOrEmpty()) append(",\"note\":").append(deviceLogJsonString(leg.note))
    append(",\"lines\":[")
    leg.lines.forEachIndexed { i, line ->
      if (i > 0) append(',')
      append(deviceLogJsonString(line))
    }
    append("]}")
  }
  append("]}")
}

/**
 * Why `skipped` and the empty-`legs` [NO_LEGS_REASON] exist: an absent leg must not read as a clean one.
 *
 * On `?target=all` a leg is emitted only when the current device selection contains it, so a crashing Android
 * emulator left out of the selection would otherwise look the same as a leg that was checked and clean.
 * `skipped` names the difference and is
 * always present (empty when nothing was skipped), so a consumer can read it unconditionally.
 */
internal const val NO_LEGS_REASON: String =
  "no leg was read at all. `skipped` names what this session's device selection left out; select a " +
    "target in the HotSwan tool window, or ask for one explicitly with ?target=android|ios|desktop, " +
    "which refuses by name instead of returning nothing."

/**
 * JSON string escaping for this file.
 *
 * `HttpBridgeServer` has escapers of its own, but they are private members of classes that need an IntelliJ
 * `Project`, and this file's rendering is unit-testable without one.
 *
 * Control characters matter here: raw device output is the one input to this bridge that HotSwan did not
 * compose, so an ANSI escape or a stray DEL in a log line is a real case.
 */
internal fun deviceLogJsonString(s: String): String = buildString(s.length + 2) {
  append('"')
  for (ch in s) {
    when {
      ch == '"' -> append("\\\"")
      ch == '\\' -> append("\\\\")
      ch == '\n' -> append("\\n")
      ch == '\r' -> append("\\r")
      ch == '\t' -> append("\\t")
      ch.code < 0x20 || ch.code == 0x7f -> append("\\u%04x".format(ch.code))
      else -> append(ch)
    }
  }
  append('"')
}
