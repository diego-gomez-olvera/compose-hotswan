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

import com.skydoves.compose.hotswan.protocol.Version
import java.io.File
import java.net.URLEncoder

/** The device log around one reload: the full filtered capture on disk, and the crash lines. */
internal class LogCapture(val file: File, val hotswan: List<String>, val crash: List<String>) {
  companion object {
    /**
     * Device log since [sinceEpochSeconds] (device clock), kept to the app's processes, HotSwan's tags and
     * the crash buffer, so the file stays readable and never carries another app's lines into a report.
     */
    fun android(adb: Adb, serial: String, sinceEpochSeconds: Long?, pids: List<Int>, run: File): LogCapture {
      val since = sinceEpochSeconds?.let { "${it - 1}.000" }
      val main = adb.shell(
        serial,
        "logcat -d -v threadtime" + (since?.let { " -T $it" } ?: " -t 2000"),
        timeoutMs = 15_000,
      ).text
      val crashBuffer = adb.shell(serial, "logcat -d -b crash -v threadtime" + (since?.let { " -T $it" } ?: " -t 200")).text
      val pidSet = pids.map { it.toString() }.toSet()
      // Only this app's processes: a report goes into a public issue, and another app's lines are not ours to share.
      val kept = main.lines().filter { line -> pidOf(line) in pidSet && keep(line) }
      val crash = crashBuffer.lines().filter { line -> line.isNotBlank() && pidOf(line) in pidSet }
      val file = File(run, "logcat.txt")
      runCatching {
        file.writeText(
          buildString {
            appendLine("# logcat for the app's pids ${pids.joinToString().ifEmpty { "(none known)" }} since ${since ?: "(last 2000 lines)"}: HotSwan lines, warnings, errors")
            kept.forEach { appendLine(it) }
            if (crash.isNotEmpty()) {
              appendLine("# crash buffer")
              crash.forEach { appendLine(it) }
            }
          },
        )
      }
      return LogCapture(file, kept.filter { tagOf(it)?.startsWith("HotSwan") == true }, crash)
    }

    private fun keep(line: String): Boolean {
      val tag = tagOf(line) ?: return false
      if (tag.startsWith("HotSwan") || tag == "AndroidRuntime") return true
      val level = levelOf(line)
      return level == 'E' || level == 'F' || level == 'W'
    }

    // threadtime: `MM-DD HH:MM:SS.mmm  PID  TID L TAG: message`
    private val THREADTIME = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+\\s+(\\d+)\\s+\\d+\\s+([VDIWEF])\\s+([^:]*?)\\s*:")

    internal fun pidOf(line: String): String? = THREADTIME.find(line)?.groupValues?.get(1)
    internal fun levelOf(line: String): Char? = THREADTIME.find(line)?.groupValues?.get(2)?.firstOrNull()
    internal fun tagOf(line: String): String? = THREADTIME.find(line)?.groupValues?.get(3)?.trim()
  }
}

/** Versions and device facts for a report. Everything optional: a report must never fail to write. */
internal class EnvInfo(val rows: List<Pair<String, String>>) {
  companion object {
    fun basic(model: ProjectModel?, target: Target): EnvInfo = EnvInfo(commonRows(model) + ("Target" to target.name.lowercase()))

    fun android(adb: Adb, device: AdbDevice, app: AndroidApp, model: ProjectModel?): EnvInfo {
      val sdk = runCatching { adb.getprop(device.serial, "ro.build.version.sdk") }.getOrDefault("")
      val release = runCatching { adb.getprop(device.serial, "ro.build.version.release") }.getOrDefault("")
      val abi = runCatching { adb.getprop(device.serial, "ro.product.cpu.abi") }.getOrDefault("")
      val model0 = device.model.ifEmpty { runCatching { adb.getprop(device.serial, "ro.product.model") }.getOrDefault("") }
      return EnvInfo(
        commonRows(model) + listOf(
          "Target" to "android",
          "Device" to "$model0${if (device.isEmulator) " (emulator)" else ""}, Android $release (API $sdk), $abi",
          "App" to app.packageName,
          "App HotSwan runtime" to app.heartbeat.hotswanVersion.ifEmpty { "unknown" },
        ),
      )
    }

    private fun commonRows(model: ProjectModel?): List<Pair<String, String>> = listOfNotNull(
      "HotSwan CLI" to Version.LIBRARY_VERSION,
      model?.hotswanVersion?.let { "HotSwan Gradle plugin" to it },
      model?.gradleVersion?.let { "Gradle" to it },
      model?.agpVersion?.let { "Android Gradle Plugin" to it },
      model?.kotlinVersion?.let { "Kotlin" to it },
      "JDK" to (System.getProperty("java.runtime.version") ?: System.getProperty("java.version").orEmpty()),
      "OS" to "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
    )
  }
}

/**
 * `report.md`: one Markdown file a user can paste into a GitHub issue as is. Paths are rewritten
 * (`<project>`, `~`) so a report never leaks the reporter's directory layout or user name.
 */
internal object ReportWriter {
  const val ISSUES_URL: String = "https://github.com/skydoves/compose-hotswan/issues/new"

  @Suppress("LongParameterList")
  fun write(
    run: File,
    root: File?,
    outcome: ReloadOutcome,
    message: String,
    remedy: String?,
    tasks: List<String>,
    changedFiles: List<String>,
    errors: List<CompileError>,
    gradle: GradleRun?,
    legs: List<ReceiptLeg>,
    log: LogCapture?,
    env: EnvInfo,
    title: String = "Hot reload: ${outcome.headline}",
  ): File {
    val md = buildString {
      appendLine("## $title (`${outcome.name}`)")
      appendLine()
      if (message.isNotEmpty()) appendLine("> ${message.lines().joinToString("\n> ")}").also { appendLine() }
      appendLine("| | |")
      appendLine("|---|---|")
      env.rows.forEach { (k, v) -> appendLine("| $k | ${v.replace("|", "\\|")} |") }
      appendLine("| Tasks | ${tasks.joinToString(" ").ifEmpty { "none" }} |")
      appendLine()
      if (changedFiles.isNotEmpty()) {
        appendLine("### Changed files")
        changedFiles.forEach { appendLine("- `$it`") }
        appendLine()
      }
      if (legs.isNotEmpty()) {
        appendLine("### Reload legs (receipt)")
        legs.forEach { l ->
          appendLine(
            "- `${l.leg}` ${l.module}: **${l.outcome}**, pushed ${l.pushedClasses}, accepted ${l.acceptedClasses}" +
              (if (l.declinedClasses > 0) ", declined ${l.declinedClasses}" else "") +
              (l.reachedScreen?.let { ", reachedScreen=$it" } ?: "") +
              (l.failure?.let { "\n  - failure: ${it.lines().first()}" } ?: ""),
          )
        }
        appendLine()
      }
      if (errors.isNotEmpty()) {
        appendLine("### Compile errors")
        appendLine("```")
        errors.take(30).forEach { appendLine(it.display(root)) }
        appendLine("```")
        appendLine()
      }
      gradle?.let { g ->
        val relevant = relevantGradleLines(g)
        if (relevant.isNotEmpty()) {
          appendLine("### Gradle output (relevant lines)")
          appendLine("```")
          relevant.forEach { appendLine(it) }
          appendLine("```")
          appendLine()
        }
      }
      log?.let { l ->
        if (l.crash.isNotEmpty()) {
          appendLine("### Crash")
          appendLine("```")
          l.crash.take(60).forEach { appendLine(it) }
          appendLine("```")
          appendLine()
        }
        if (l.hotswan.isNotEmpty()) {
          appendLine("### Device log (HotSwan)")
          appendLine("```")
          l.hotswan.takeLast(60).forEach { appendLine(it) }
          appendLine("```")
          appendLine()
        }
      }
      remedy?.let { appendLine("**Suggested remedy:** $it").also { appendLine() } }
      appendLine("<sub>Written by `hotswan reload`; full logs are in `${run.name}` (gradle.log, logcat.txt, receipt.json).</sub>")
    }
    val file = File(run, "report.md")
    file.writeText(sanitize(md, root))
    return file
  }

  /** The lines worth reading in an issue: HotSwan's own, failures, errors and the failure block. */
  internal fun relevantGradleLines(g: GradleRun): List<String> {
    val picked = g.lines.filter { line ->
      line.startsWith("hotReload:") || line.startsWith("hotswan-") || line.startsWith("e: ") || line.startsWith("w: ") && line.contains("hotswan", true) ||
        line.contains(" FAILED") || line.startsWith("BUILD ") || line.startsWith("> ") && !line.startsWith("> Task") || line.startsWith("* What went wrong")
    }
    return picked.take(120)
  }

  fun sanitize(text: String, root: File?): String {
    var s = text
    root?.let {
      s = s.replace(it.canonicalPath, "<project>")
      s = s.replace(it.absolutePath, "<project>")
    }
    val home = Platform.userHome
    if (home.length > 1) s = s.replace(home, "~")
    val user = System.getProperty("user.name").orEmpty()
    if (user.length >= 3) s = s.replace(Regex("(?<=/Users/|/home/)${Regex.escape(user)}(?=/)"), "<user>")
    return s
  }

  /** A prefilled "new issue" link; the body is cut to stay under browsers' URL limits. */
  fun issueUrl(title: String, body: String): String {
    val maxBody = 6_000
    val cut = if (body.length > maxBody) body.take(maxBody) + "\n\n…(truncated; attach report.md)" else body
    fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8).replace("+", "%20")
    return "$ISSUES_URL?title=${enc(title)}&body=${enc(cut)}"
  }
}
