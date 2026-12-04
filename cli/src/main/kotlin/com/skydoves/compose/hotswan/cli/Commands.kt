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

import com.skydoves.compose.hotswan.protocol.Protocol
import com.skydoves.compose.hotswan.protocol.Version
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ── screenshot ─────────────────────────────────────────────────────────────────

internal class ScreenshotCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("screenshot", setOf("out", "max-width", "target", "udid", "full"))
    val file = args.value("out")?.let { File(it).absoluteFile } ?: defaultFile(s)
    val maxWidth = if (args.has("full")) 0 else args.int("max-width") ?: 720
    val shot = when (s.target()) {
      Target.ANDROID -> {
        val device = s.device()
        Capture.android(s.requireAdb(), device.serial)
      }
      Target.IOS -> {
        val udid = args.value("udid") ?: Simctl.bootedSimulators().singleOrNull()?.udid
          ?: throw CliFailure(ExitCode.USAGE, "Pick a simulator with --udid (none or several are booted).")
        Capture.ios(udid, File(file.parentFile, ".capture-${System.nanoTime()}.png"))
      }
      Target.DESKTOP -> throw CliFailure(
        ExitCode.NOT_READY,
        "Screenshots of a desktop window are not supported yet.",
        "Use your OS screenshot tool; Android and the iOS simulator are supported.",
      )
    }
    val image = shot.image ?: throw CliFailure(ExitCode.FAILED, "Screenshot failed: ${shot.error}")
    val scaled = ImageDiff.scaled(image.toBufferedImage(), maxWidth)
    ImageDiff.writePng(scaled, file)
    val shown = s.root?.let { relativize(file.path, it) } ?: file.path
    if (s.out.json) {
      s.out.emit("screenshot", true, ExitCode.OK) {
        put("path", file.absolutePath)
        put("width", scaled.width)
        put("height", scaled.height)
        put("deviceWidth", image.width)
        put("deviceHeight", image.height)
        put("captureMs", shot.finishedAtMs - shot.startedAtMs)
      }
    } else {
      s.out.line(shown)
    }
    return ExitCode.OK
  }

  companion object {
    fun defaultFile(s: Session): File {
      val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
      val dir = s.workspace?.let {
        File(it.dir, "shots").also { d ->
          it.ensure()
          d.mkdirs()
        }
      } ?: File(".").absoluteFile
      return File(dir, "screen-$stamp.png")
    }
  }
}

// ── logs ───────────────────────────────────────────────────────────────────────

internal class LogsCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("logs", setOf("crash", "since", "lines", "follow", "all", "app"))
    val adb = s.requireAdb()
    val device = s.device()
    val app = runCatching { s.androidApp(device.serial) }.getOrNull()
    val pkg = app?.packageName ?: args.value("app") ?: s.workspace?.config("app")
      ?: throw CliFailure(ExitCode.NOT_READY, "No app to read logs for.", "Start it with `hotswan run`, or pass --app <applicationId>.")
    val pid = adb.pidOf(device.serial, pkg)
    if (args.has("crash")) {
      // Crash blocks name their process (`Process: <pkg>, PID: n`), which also finds a crash of a process that is gone.
      val text = adb.shell(device.serial, "logcat -d -b crash -v threadtime -t ${args.int("lines") ?: 300}").text
      val all = text.lines().filter { it.isNotBlank() && !it.startsWith("---------") }
      val pids = (all.filter { it.contains("Process: $pkg,") }.mapNotNull { LogCapture.pidOf(it) } + listOfNotNull(pid?.toString())).toSet()
      emitLines(all.filter { LogCapture.pidOf(it) in pids }, pkg, pid)
      return ExitCode.OK
    }
    if (args.has("follow")) {
      if (s.out.json) throw UsageException("--follow streams raw logcat and cannot be combined with --json")
      val cmd = listOf(adb.path, "-s", device.serial, "logcat", "-v", "color") + (pid?.let { listOf("--pid=$it") } ?: emptyList())
      s.out.progress("Following $pkg${pid?.let { " (pid $it)" } ?: ""}; Ctrl-C to stop.")
      val p = ProcessBuilder(cmd).inheritIO().start()
      return p.waitFor()
    }
    val since = args.durationMs("since")
    val lines = args.int("lines") ?: 400
    val window = if (since != null) {
      val epoch = adb.deviceEpochSeconds(device.serial)
      if (epoch != null) " -T ${epoch - since / 1000}.000" else " -t $lines"
    } else {
      " -t $lines"
    }
    // Never the whole device's log under this app's name: without a process there is nothing of its own to show.
    if (pid == null) {
      throw CliFailure(ExitCode.NOT_READY, "$pkg is not running, so it has no log to show.", "`hotswan logs --crash` shows its last crash; `hotswan run` starts it.")
    }
    val raw = adb.shell(device.serial, "logcat -d -v threadtime --pid=$pid$window", 20_000).text.lines()
    val filtered = if (args.has("all")) {
      raw.filter { it.isNotBlank() && !it.startsWith("---------") }
    } else {
      raw.filter { line ->
        val tag = LogCapture.tagOf(line) ?: return@filter false
        tag.startsWith("HotSwan") || LogCapture.levelOf(line) in setOf('W', 'E', 'F')
      }
    }
    emitLines(filtered, pkg, pid)
    return ExitCode.OK
  }

  private fun emitLines(lines: List<String>, pkg: String, pid: Int?) {
    if (s.out.json) {
      s.out.emit("logs", true, ExitCode.OK) {
        put("app", pkg)
        pid?.let { put("pid", it) }
        put("lines", JsonArray(lines.map { JsonPrimitive(it) }))
      }
    } else if (lines.isEmpty()) {
      s.out.line(s.out.dim("(no matching log lines for $pkg; --all shows everything from the app)"))
    } else {
      lines.forEach { s.out.line(it) }
    }
  }
}

// ── devices ────────────────────────────────────────────────────────────────────

internal class DevicesCommand(private val s: Session) {
  fun run(): Int {
    s.args.requireKnown("devices", emptySet())
    val adb = s.adbOrNull()
    val android = adb?.devices().orEmpty()
    val sims = Simctl.bootedSimulators()
    val desktop = AppSocket(Protocol.DEFAULT_DESKTOP_PORT).heartbeat()
    if (s.out.json) {
      s.out.emit("devices", true, ExitCode.OK) {
        put(
          "android",
          JsonArray(
            android.map {
              buildJsonObject {
                put("serial", it.serial)
                put("state", it.state)
                put("model", it.model)
                put("emulator", it.isEmulator)
              }
            },
          ),
        )
        put(
          "iosSimulators",
          JsonArray(
            sims.map {
              buildJsonObject {
                put("udid", it.udid)
                put("name", it.name)
                put("runtime", it.runtime)
              }
            },
          ),
        )
        put("desktopApp", desktop != null)
      }
      return ExitCode.OK
    }
    if (adb == null) s.out.line("${s.out.warnMark} adb not found")
    android.forEach { d ->
      val mark = if (d.online) s.out.okMark else s.out.warnMark
      s.out.line("$mark ${d.serial}  ${d.model.ifEmpty { "-" }}  ${s.out.dim(d.state)}")
    }
    sims.forEach { s.out.line("${s.out.okMark} ${it.udid}  ${it.name}  ${s.out.dim("iOS simulator, ${it.runtime}")}") }
    if (desktop != null) s.out.line("${s.out.okMark} desktop  ${desktop.packageName.ifEmpty { "desktop app" }}  ${s.out.dim("127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT}")}")
    if (android.isEmpty() && sims.isEmpty() && desktop == null) s.out.line(s.out.dim("(nothing connected)"))
    return ExitCode.OK
  }
}

// ── status ─────────────────────────────────────────────────────────────────────

internal class StatusCommand(private val s: Session) {
  fun run(): Int {
    s.args.requireKnown("status", setOf("app"))
    val out = s.out
    val adb = s.adbOrNull()
    val device = runCatching { s.device() }.getOrNull()
    val app = device?.let { d -> runCatching { s.androidApp(d.serial) }.getOrNull() }
    val last = s.workspace?.findRun(null)?.let { File(it, "result.json") }?.takeIf { it.isFile }?.let {
      runCatching { Json.parseToJsonElement(it.readText()).jsonObject }.getOrNull()
    }
    val stats = app?.socket?.stats()?.let { (it as? FrameReply.Data)?.text }
    if (out.json) {
      out.emit("status", app != null, if (app != null) ExitCode.OK else ExitCode.NOT_READY) {
        if (app == null) {
          put("message", if (device == null) "No Android device is online." else "No running HotSwan app on ${device.serial}.")
          put("remedy", if (device == null) "Start an emulator or connect a device." else "Start it with `hotswan run`.")
        }
        device?.let { put("device", it.serial) }
        app?.let {
          put("app", it.packageName)
          put("appHotswanVersion", it.heartbeat.hotswanVersion)
          put("devicePort", it.devicePort)
        }
        stats?.let { put("stats", runCatching { Json.parseToJsonElement(it) }.getOrDefault(JsonPrimitive(it))) }
        last?.let { put("lastReload", it) }
      }
    } else {
      out.line("device  ${device?.let { "${it.serial} ${it.model}" } ?: out.dim(if (adb == null) "adb not found" else "none online")}")
      out.line("app     ${app?.let { "${it.packageName}  HotSwan ${it.heartbeat.hotswanVersion}  port ${it.devicePort}" } ?: out.dim("no running HotSwan app")}")
      last?.let { o ->
        val outcome = o["outcome"]?.jsonPrimitive?.contentOrNull
        val run = o["run"]?.jsonPrimitive?.contentOrNull
        val elapsed = o["elapsedMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        out.line("last    $outcome${elapsed?.let { " in ${formatMs(it)}" } ?: ""}  ${out.dim(run.orEmpty())}")
      }
    }
    return if (app != null) ExitCode.OK else ExitCode.NOT_READY
  }
}

// ── run (build, install, launch) ───────────────────────────────────────────────

internal class RunCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("run", setOf("module", "variant", "no-build", "app", "timeout", "refresh", "journey"))
    val out = s.out
    val root = s.requireRoot()
    val ws = s.requireWorkspace()
    val adb = s.requireAdb()
    val device = s.device()
    val started = System.currentTimeMillis()
    val model = s.model()
    val module = args.value("module")?.let { model.module(it) ?: throw CliFailure(ExitCode.USAGE, "No module $it.") }
      ?: model.appModules.filter { it.hasHotswan }.singleOrNull()
      ?: model.appModules.singleOrNull()
      ?: throw CliFailure(
        ExitCode.USAGE,
        if (model.appModules.isEmpty()) "No Android application module in this build." else "Several app modules: ${model.appModules.joinToString { it.path }}.",
        "Pick one with --module <path>.",
      )
    s.pluginProblem(model.hotswanVersion)?.let { throw it }
    // A misspelt journey fails now, not after a build and an install.
    val journeySteps = args.value("journey")?.let { name ->
      val journeys = Journeys(ws)
      journeys.load(name) ?: throw CliFailure(
        ExitCode.NOT_FOUND,
        "No journey named $name.",
        journeys.names().takeIf { it.isNotEmpty() }?.let { "Saved: ${it.joinToString()}." } ?: "Save one with `hotswan journey save <name>`.",
      )
    }
    val variant = args.value("variant") ?: ws.config("variant${module.path}")
    var installTask: String? = null
    if (!args.has("no-build")) {
      installTask = when (val pick = TaskPicker.install(module, variant)) {
        is TaskPick.Picked -> module.taskPath(pick.task)
        is TaskPick.Ambiguous -> throw CliFailure(
          ExitCode.USAGE,
          "Module ${module.path} has several variants: ${pick.candidates.joinToString { TaskPicker.variantOf(it) }}.",
          "Pick one with --variant ${TaskPicker.variantOf(pick.candidates.first())} (remembered).",
        )
        TaskPick.None -> throw CliFailure(ExitCode.NOT_READY, "Module ${module.path} has no install task.")
      }
      args.value("variant")?.let { ws.setConfig("variant${module.path}", it) }
      val runDir = ws.newRun("run")
      out.progress("→ $installTask")
      val t = System.currentTimeMillis()
      var current = "starting Gradle"
      val ticker = Ticker(out) { "$current  ${formatMs(System.currentTimeMillis() - t)}" }
      val gradle = try {
        Gradle.run(root, listOf(installTask), File(runDir, "gradle.log"), s.gradleEnv(mapOf("ANDROID_SERIAL" to device.serial)), args.durationMs("timeout") ?: 30 * 60_000L) { line ->
          if (line.startsWith("> Task ")) current = GradleOutput.progressLabel(line.removePrefix("> Task ").substringBefore(' '))
        }
      } finally {
        ticker.stop()
      }
      if (!gradle.ok) {
        val errors = gradle.compileErrors
        errors.take(8).forEach { out.error("  ${it.display(root)}") }
        val log = File(runDir, "gradle.log")
        if (errors.isNotEmpty()) {
          // The user's own code: say where, and no issue report.
          throw CliFailure(
            ExitCode.FAILED,
            "Build failed: ${errors.size} compile error(s).",
            "Fix them and run `hotswan run` again. Full log: ${log.absolutePath}",
            json = buildJsonObject { put("errors", errorsJson(errors, root)) },
          )
        }
        val message = "Build failed: ${gradle.whatWentWrong ?: "Gradle exited ${gradle.exitCode}"}"
        val report = ReportWriter.write(
          run = runDir,
          root = root,
          outcome = ReloadOutcome.FAILED,
          message = message,
          remedy = null,
          tasks = listOf(installTask),
          changedFiles = emptyList(),
          errors = errors,
          gradle = gradle,
          legs = emptyList(),
          log = null,
          env = EnvInfo.basic(model, Target.ANDROID),
          title = "hotswan run: build failed",
        )
        throw CliFailure(
          ExitCode.FAILED,
          message,
          "Full log: ${log.absolutePath}. If HotSwan's own task failed, the issue-ready report is ${report.absolutePath} (`hotswan report`).",
          json = buildJsonObject { put("report", report.absolutePath) },
        )
      }
    }
    val pkg = args.value("app") ?: installedPackage(module, installTask?.substringAfterLast(':')?.let { TaskPicker.variantOf(it) } ?: variant)
      ?: ws.config("app")
      ?: module.applicationId
      ?: throw CliFailure(ExitCode.NOT_READY, "Could not tell which application id ${module.path} installs.", "Pass --app <applicationId>.")
    if (!adb.isInstalled(device.serial, pkg)) {
      throw CliFailure(ExitCode.NOT_READY, "$pkg is not installed on ${device.serial}.", "Run `hotswan run` without --no-build to install it.")
    }
    adb.shell(device.serial, "am force-stop ${Proc.shellQuote(pkg)}")
    // Read before launching: a crash in Application.onCreate happens while `am start -W` is still waiting.
    val launchedAt = adb.deviceEpochSeconds(device.serial)
    launch(adb, device.serial, pkg)
    ws.setConfig("app", pkg)
    ws.setState(mapOf("device" to device.serial))
    // Wait for the app's HotSwan server, the thing a reload needs, not just the activity. A process that is
    // gone is a crash at launch, not a plugin problem, and is reported with its stack.
    val deadline = System.currentTimeMillis() + 30_000
    var app: AndroidApp? = null
    var everRan = false
    while (System.currentTimeMillis() < deadline) {
      val pid = adb.pid(device.serial, pkg)
      if (pid.pid != null) everRan = true
      if (pid.known && pid.pid == null && everRan) break
      val port = adb.hotswanPort(device.serial, pkg)
      if (port != null) {
        app = s.connect(adb, device.serial, port, expected = pkg)
        if (app != null) break
      }
      Thread.sleep(250)
    }
    if (app == null) {
      val crash = adb.shell(device.serial, "logcat -d -b crash -v threadtime" + (launchedAt?.let { " -T ${it - 1}.000" } ?: " -t 200")).text
        .lines().filter { it.isNotBlank() && !it.startsWith("---------") }
      val ours = crashBlockFor(crash, pkg)
      if (ours.isNotEmpty() || (everRan && adb.pid(device.serial, pkg).let { it.known && it.pid == null })) {
        ours.take(12).forEach { out.error("  $it") }
        throw CliFailure(
          ExitCode.FAILED,
          "$pkg crashed at launch.",
          "See `hotswan logs --crash`. Fix the crash, then `hotswan run` again.",
          json = buildJsonObject { put("crash", kotlinx.serialization.json.JsonArray(ours.take(40).map { JsonPrimitive(it) })) },
        )
      }
      throw CliFailure(
        ExitCode.NOT_READY,
        "$pkg launched, but its HotSwan server did not answer within 30s.",
        "Is the HotSwan Gradle plugin applied to ${module.path}, and is this a debug build? `hotswan doctor` checks the whole chain.",
      )
    }
    // A fresh build is the new baseline for this process. Without a build the relaunched process runs the
    // installed code, and the next reload derives its baseline from the install time (an unrecorded session).
    if (installTask != null) s.saveAndroidBaseline(device.serial, pkg, started, app.heartbeat.sessionId, model)
    // `--journey <name>`: walk to a saved screen, so a restart lands where the work is.
    val journey = journeySteps?.let { steps ->
      val name = args.value("journey")!!
      val journeys = Journeys(ws)
      out.progress("Walking journey $name (${steps.size} step${if (steps.size == 1) "" else "s"})…")
      val replay = Replayer(InProcess(File(System.getProperty("user.dir")), JourneyCommand.commonArgs(s, root)), out).replay(steps)
      journeys.replaceTrail(app.heartbeat.sessionId, app.packageName, steps.take(replay.done))
      Triple(name, replay, steps.size)
    }
    val elapsed = System.currentTimeMillis() - started
    val journeyOk = journey?.second?.ok ?: true
    out.emit("run", journeyOk, if (journeyOk) ExitCode.OK else ExitCode.NOT_FOUND) {
      put("app", pkg)
      put("device", device.serial)
      installTask?.let { put("task", it) }
      put("elapsedMs", elapsed)
      put("hotswanVersion", app.heartbeat.hotswanVersion)
      journey?.let { (name, replay, total) ->
        put(
          "journey",
          buildJsonObject {
            put("name", name)
            put("ok", replay.ok)
            put("steps", total)
            put("done", replay.done)
            replay.message?.let { put("message", it) }
          },
        )
        if (!replay.ok) put("message", "Launched, but journey $name stopped at step ${replay.done + 1}: ${replay.message}")
      }
    }
    out.line("${out.okMark} ${out.bold("Ready")} in ${formatMs(elapsed)}  ${out.dim("·  $pkg on ${device.serial}  ·  HotSwan ${app.heartbeat.hotswanVersion}")}")
    journey?.let { (name, replay, total) ->
      out.line(
        if (replay.ok) "  ${out.okMark} journey $name: $total step${if (total == 1) "" else "s"}" else "  ${out.failMark} journey $name stopped at step ${replay.done + 1} (`hotswan ${replay.failedStep}`): ${replay.message}",
      )
      if (!replay.ok) return ExitCode.NOT_FOUND
    }
    out.line(out.dim("  edit code, then `hotswan reload`"))
    return ExitCode.OK
  }

  /**
   * Starts [pkg]'s launcher activity. When the package resolves to no single launcher (two launcher entries,
   * as a debug tool adds, make `resolve-activity` answer with the chooser), `monkey` starts the app's default
   * one, as the IDE does.
   */
  private fun launch(adb: Adb, serial: String, pkg: String) {
    val component = adb.launchActivity(serial, pkg)?.takeUnless { it.startsWith("android/") }
    if (component != null) {
      val r = adb.shell(serial, "am start -W -n ${Proc.shellQuote(component)}", 30_000)
      if (r.ok && !r.text.contains("Error")) return
    }
    val monkey = adb.shell(serial, "monkey -p ${Proc.shellQuote(pkg)} -c android.intent.category.LAUNCHER 1", 30_000)
    if (!monkey.ok || monkey.text.contains("No activities found")) {
      throw CliFailure(ExitCode.FAILED, "Could not launch $pkg: ${monkey.text.trim().lines().lastOrNull().orEmpty()}", "Is it an app with a launcher activity?")
    }
  }

  /** The `AndroidRuntime` crash block(s) of [pkg] in a crash-buffer dump. */
  private fun crashBlockFor(lines: List<String>, pkg: String): List<String> {
    val pids = lines.filter { it.contains("Process: $pkg,") }.mapNotNull { LogCapture.pidOf(it) }.toSet()
    return lines.filter { LogCapture.pidOf(it) in pids }
  }

  /** The application id the build just produced, from AGP's `output-metadata.json`. */
  private fun installedPackage(module: ModuleInfo, variant: String?): String? {
    val apkDir = File(module.dir, "build/outputs/apk")
    if (!apkDir.isDirectory) return null
    val candidates = apkDir.walkTopDown().filter { it.name == "output-metadata.json" }.toList()
    val parsed = candidates.mapNotNull { f ->
      val o = runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: return@mapNotNull null
      Triple(f, o["applicationId"]?.jsonPrimitive?.contentOrNull, o["variantName"]?.jsonPrimitive?.contentOrNull)
    }
    val wanted = variant?.lowercase()
    return (parsed.filter { wanted == null || it.third?.lowercase() == wanted }.ifEmpty { parsed.filter { it.third?.endsWith("ebug") == true } })
      .maxByOrNull { it.first.lastModified() }?.second
  }
}

// ── report ─────────────────────────────────────────────────────────────────────

internal class ReportCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("report", setOf("open", "url", "path"))
    val ws = s.requireWorkspace()
    val wanted = args.positional(0)
    val run = if (wanted != null) {
      ws.findRun(wanted) ?: throw CliFailure(ExitCode.NOT_FOUND, "No run $wanted in ${ws.runsDir.path}.")
    } else {
      ws.listRuns().lastOrNull { File(it, "report.md").isFile }
        ?: throw CliFailure(ExitCode.NOT_FOUND, "No failed reload or build has written a report yet.", "`hotswan reload --report` writes one for any reload.")
    }
    val report = File(run, "report.md")
    if (!report.isFile) {
      throw CliFailure(
        ExitCode.NOT_FOUND,
        "Run ${run.name} has no report (it did not fail).",
        "`hotswan reload --report` writes one for any reload.",
      )
    }
    val body = report.readText()
    val title = body.lineSequence().firstOrNull()?.removePrefix("## ")?.substringBefore(" (`")?.ifBlank { null } ?: "Hot reload failure"
    val url = ReportWriter.issueUrl(title, body)
    var opened: Boolean? = null
    if (args.has("open")) {
      val opener = if (Platform.isMac) "open" else if (Platform.isWindows) "explorer" else "xdg-open"
      opened = Proc.run(listOf(opener, url), 10_000).ok
    }
    s.out.emit("report", true, ExitCode.OK) {
      put("path", report.absolutePath)
      put("issueUrl", url)
      opened?.let { put("opened", it) }
    }
    if (s.out.json) return ExitCode.OK
    when {
      args.has("path") -> s.out.line(report.path)
      args.has("url") -> s.out.line(url)
      opened == true -> s.out.line("${s.out.okMark} opened a prefilled GitHub issue; attach ${report.path} if the body was cut.")
      opened == false -> s.out.line("${s.out.warnMark} could not open a browser; the issue link is:\n$url")
      else -> {
        s.out.line(body)
        s.out.line(s.out.dim("── ${report.path}   (--open files it as a GitHub issue, --url prints the link)"))
      }
    }
    return ExitCode.OK
  }
}

// ── version ────────────────────────────────────────────────────────────────────

internal class VersionCommand(private val s: Session) {
  fun run(): Int {
    if (s.out.json) {
      s.out.emit("version", true, ExitCode.OK) {
        put("version", Version.LIBRARY_VERSION)
        put("java", System.getProperty("java.version").orEmpty())
        put("javaHome", System.getProperty("java.home").orEmpty())
      }
    } else {
      s.out.line("hotswan ${Version.LIBRARY_VERSION}  ${s.out.dim("(Java ${System.getProperty("java.version")})")}")
    }
    return ExitCode.OK
  }
}

internal fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

internal fun errorsJson(errors: List<CompileError>, root: File?): kotlinx.serialization.json.JsonArray = kotlinx.serialization.json.JsonArray(
  errors.take(20).map { e ->
    buildJsonObject {
      put("file", root?.let { relativize(e.file, it) } ?: e.file)
      e.line?.let { put("line", it) }
      e.column?.let { put("column", it) }
      put("message", e.message)
    }
  },
)
