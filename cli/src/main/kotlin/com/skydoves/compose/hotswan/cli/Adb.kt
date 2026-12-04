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
package com.skydoves.compose.hotswan.cli

import java.io.File

internal data class AdbDevice(
  val serial: String,
  val state: String,
  val model: String,
  val isEmulator: Boolean,
) {
  val online: Boolean get() = state == "device"
}

/** Thin, never-throwing wrapper over one `adb` binary. Every device call names its serial. */
internal class Adb(val path: String) {

  fun run(vararg args: String, timeoutMs: Long = 15_000): ProcResult =
    Proc.run(listOf(path) + args, timeoutMs, env = mapOf("ANDROID_SERIAL" to null))

  fun devices(): List<AdbDevice> = parseDevices(run("devices", "-l").text)

  /** `adb -s <serial> shell <command>`; [command] is one string the device shell parses. */
  fun shell(serial: String, command: String, timeoutMs: Long = 15_000): ProcResult =
    Proc.run(listOf(path, "-s", serial, "shell", command), timeoutMs, env = mapOf("ANDROID_SERIAL" to null))

  /** `adb exec-out`, binary-safe (no tty, no CRLF translation). */
  fun execOut(serial: String, command: String, timeoutMs: Long = 20_000): ProcResult =
    Proc.run(listOf(path, "-s", serial, "exec-out", command), timeoutMs, env = mapOf("ANDROID_SERIAL" to null))

  fun forward(serial: String, localPort: Int, devicePort: Int): ProcResult =
    Proc.run(
      listOf(path, "-s", serial, "forward", "tcp:$localPort", "tcp:$devicePort"),
      10_000,
      env = mapOf("ANDROID_SERIAL" to null),
    )

  fun getprop(serial: String, name: String): String =
    shell(serial, "getprop ${Proc.shellQuote(name)}").text.trim()

  /** The foreground app's package, from the activity manager then the window manager. */
  fun foregroundPackage(serial: String): String? {
    // Filtered on the device: the full activity dump is tens of kilobytes and this runs before every UI action.
    val resumed = shell(serial, "dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity=|ResumedActivity:' | head -n 3").text
    parseForegroundPackage(resumed)?.let { return it }
    return parseForegroundPackage(shell(serial, "dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' | head -n 3").text)
  }

  /** The port the app's HotSwan server bound (`files/hotswan_v2_port`), or `null` when unreadable. */
  fun hotswanPort(serial: String, packageName: String): Int? {
    val result = shell(serial, "run-as ${Proc.shellQuote(packageName)} cat files/hotswan_v2_port", 8_000)
    return parseHotswanPort(result.text)
  }

  fun pidOf(serial: String, packageName: String): Int? = pid(serial, packageName).pid

  /**
   * The app's process id, and whether that answer is real: `pidof` exits 1 with no output when nothing runs,
   * which is a known "no process", while adb's own failure (device gone, timeout) is "unknown".
   */
  fun pid(serial: String, packageName: String): PidRead {
    val r = shell(serial, "pidof ${Proc.shellQuote(packageName)}")
    val pid = r.text.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
    val adbFailed = r.startError != null || r.timedOut || r.stderr.contains("error:") || r.stderr.contains("device")
    return PidRead(pid, known = pid != null || !adbFailed)
  }

  fun isInstalled(serial: String, packageName: String): Boolean =
    shell(serial, "pm path ${Proc.shellQuote(packageName)}").text.contains("package:")

  /** Awake and not locked, read the way the device-measurement guards read it. `null` = unreadable. */
  fun screenState(serial: String): ScreenState {
    val window = shell(serial, "dumpsys window | grep -E 'isKeyguardShowing=|mDreamingLockscreen=' | head -n 2").text
    val keyguard = Regex("isKeyguardShowing=(true|false)").find(window)?.groupValues?.get(1)?.toBoolean()
      ?: Regex("mDreamingLockscreen=(true|false)").find(window)?.groupValues?.get(1)?.toBoolean()
    val power = shell(serial, "dumpsys power | grep -m 1 mWakefulness=").text
    val awake = Regex("mWakefulness=(\\w+)").find(power)?.groupValues?.get(1)?.let { it == "Awake" }
    return ScreenState(awake = awake, locked = keyguard)
  }

  /**
   * When [packageName]'s APK was installed, on the host clock: the APK's mtime on the device, shifted by the
   * device-to-host clock offset (a phone's clock can be seconds off). `null` when unreadable.
   */
  fun installedAtHostMs(serial: String, packageName: String): Long? {
    val apk = shell(serial, "pm path ${Proc.shellQuote(packageName)}").text.lines()
      .firstOrNull { it.startsWith("package:") }?.removePrefix("package:")?.trim() ?: return null
    val out = shell(serial, "stat -c %Y ${Proc.shellQuote(apk)}; date +%s").text.trim().lines()
    val mtime = out.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
    val deviceNow = out.getOrNull(1)?.trim()?.toLongOrNull() ?: return null
    val offsetSeconds = System.currentTimeMillis() / 1000 - deviceNow
    return (mtime + offsetSeconds) * 1000
  }

  /** Seconds since the epoch on the device clock (logcat filters on the device's own clock). */
  fun deviceEpochSeconds(serial: String): Long? = shell(serial, "date +%s").text.trim().toLongOrNull()

  fun statusBarHeight(serial: String): Int? =
    parseStatusBarHeight(shell(serial, "dumpsys window | grep -E 'ITYPE_STATUS_BAR|type=statusBars' | head -n 4").text)

  fun density(serial: String): Int? =
    Regex("(\\d+)\\s*$").find(shell(serial, "wm density").text.trim().lines().last())?.groupValues?.get(1)?.toIntOrNull()

  fun launchActivity(serial: String, packageName: String): String? {
    val out = shell(
      serial,
      "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER ${Proc.shellQuote(packageName)}",
    ).text
    return out.lines().map { it.trim() }.lastOrNull { it.contains('/') && !it.startsWith("No activity") }
  }

  fun tap(serial: String, x: Int, y: Int) = shell(serial, "input tap $x $y")

  fun longPress(serial: String, x: Int, y: Int) = shell(serial, "input swipe $x $y $x $y 700")

  fun swipe(serial: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300) =
    shell(serial, "input swipe $x1 $y1 $x2 $y2 $durationMs")

  fun keyEvent(serial: String, key: String) = shell(serial, "input keyevent ${Proc.shellQuote(key)}")

  /**
   * `input text` reads `%s` as a space, so a space is sent as `%s`, and a literal `%s` in the text is sent as
   * `%` and `s` in two calls (nothing else escapes it).
   */
  fun inputText(serial: String, text: String): ProcResult {
    var last: ProcResult? = null
    text.split("%s").forEachIndexed { i, part ->
      if (i > 0) {
        last = shell(serial, "input text %")
        if (last?.ok != true) return last!!
        last = shell(serial, "input text s")
        if (last?.ok != true) return last!!
      }
      if (part.isNotEmpty()) {
        last = shell(serial, "input text ${Proc.shellQuote(part.replace(" ", "%s"))}")
        if (last?.ok != true) return last!!
      }
    }
    return last ?: shell(serial, "true")
  }

  companion object {

    /**
     * Finds `adb`: `ANDROID_HOME` / `ANDROID_SDK_ROOT`, the project's `local.properties` `sdk.dir`, the
     * platform's default SDK location, then `PATH`. The same order the Gradle task resolves it in, plus
     * the project file, so a terminal without the SDK on `PATH` still works.
     */
    fun locate(projectRoot: File?, env: (String) -> String? = System::getenv): String? {
      val exe = if (Platform.isWindows) "adb.exe" else "adb"
      val roots = buildList {
        env("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { add(it) }
        env("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { add(it) }
        projectRoot?.let { sdkDirFromLocalProperties(File(it, "local.properties")) }?.let { add(it) }
        val home = Platform.userHome
        add("$home/Library/Android/sdk")
        add("$home/Android/Sdk")
        add("$home/AppData/Local/Android/Sdk")
      }
      for (root in roots) {
        val f = File(root, "platform-tools/$exe")
        if (f.isFile && f.canExecute()) return f.absolutePath
      }
      return Proc.which("adb")
    }

    internal fun sdkDirFromLocalProperties(file: File): String? {
      if (!file.isFile) return null
      val line = file.readLines().firstOrNull { it.trim().startsWith("sdk.dir") } ?: return null
      return line.substringAfter('=').trim().replace("\\:", ":").replace("\\\\", "\\").takeIf { it.isNotEmpty() }
    }

    internal fun parseDevices(output: String): List<AdbDevice> = output.lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("*") && !it.startsWith("List of devices") && !it.startsWith("adb ") }
      .mapNotNull { line ->
        val parts = line.split(Regex("\\s+"))
        if (parts.size < 2) return@mapNotNull null
        val serial = parts[0]
        val model = parts.firstOrNull { it.startsWith("model:") }?.removePrefix("model:")?.replace('_', ' ').orEmpty()
        AdbDevice(serial, parts[1], model, isEmulator = serial.startsWith("emulator-"))
      }

    /**
     * The package of the resumed activity in a `dumpsys activity activities` or `dumpsys window` dump.
     * Same anchors as the IDE's detection, in the same order.
     */
    internal fun parseForegroundPackage(dump: String?): String? {
      if (dump.isNullOrBlank()) return null
      val anchors = listOf("topResumedActivity=", "mResumedActivity=", "ResumedActivity:", "mCurrentFocus=", "mFocusedApp=")
      for (anchor in anchors) {
        for (line in dump.lineSequence()) {
          val at = line.indexOf(anchor)
          if (at < 0) continue
          val tail = line.substring(at + anchor.length)
          val component = Regex("([A-Za-z][\\w.]*)/([\\w.$]+)").find(tail) ?: continue
          return component.groupValues[1]
        }
      }
      return null
    }

    internal fun parseHotswanPort(raw: String): Int? =
      raw.trim().toIntOrNull()?.takeIf { it in 1024..65535 }

    /** The status bar's height in pixels from the window dump's insets source. */
    internal fun parseStatusBarHeight(dump: String): Int? {
      val match = Regex("(?:ITYPE_STATUS_BAR|type=statusBars)[^\\n]*?frame=\\[0,0]\\[\\d+,(\\d+)]").find(dump)
      return match?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..400 }
    }
  }
}

internal data class ScreenState(val awake: Boolean?, val locked: Boolean?)

internal data class PidRead(val pid: Int?, val known: Boolean)
