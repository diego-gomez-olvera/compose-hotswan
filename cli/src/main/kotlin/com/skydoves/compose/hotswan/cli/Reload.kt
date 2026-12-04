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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** The verdict of one reload. [exit] is the process exit code; see [ExitCode]. */
internal enum class ReloadOutcome(val exit: Int, val ok: Boolean, val headline: String) {
  APPLIED(ExitCode.OK, true, "Reloaded"),
  PARTIAL(ExitCode.OK, true, "Reloaded (partially)"),
  NO_CODE_CHANGE(ExitCode.OK, true, "Nothing to push"),
  NO_CHANGES(ExitCode.OK, true, "No changes"),
  COMPILE_ERROR(ExitCode.FAILED, false, "Compile error"),
  FAILED(ExitCode.FAILED, false, "Reload failed"),
  APP_CRASHED(ExitCode.FAILED, false, "The app crashed"),
  RESTART_REQUIRED(ExitCode.RESTART_REQUIRED, false, "Restart required"),
  NOT_RELOADABLE(ExitCode.RESTART_REQUIRED, false, "Not hot reloadable"),
  NOTHING_APPLIED(ExitCode.STALE, false, "Not applied"),
  NOT_RENDERED(ExitCode.STALE, false, "Not on screen"),
  RESTARTED(ExitCode.OK, true, "Applied by restarting"),
}

/** What [ReloadCommand] concluded, before it is printed. */
internal class ReloadResult(
  val outcome: ReloadOutcome,
  val message: String,
  val remedy: String?,
  val legs: List<ReceiptLeg>,
  val errors: List<CompileError>,
)

/** Classifies the receipt and the Gradle run into one [ReloadResult]. Pure; unit-tested. */
internal object ReloadVerdict {

  fun of(receipt: Receipt?, gradle: GradleRun): ReloadResult {
    val legs = receipt?.legs.orEmpty()
    val errors = gradle.compileErrors
    if (errors.isNotEmpty()) {
      return ReloadResult(
        ReloadOutcome.COMPILE_ERROR,
        "${errors.size} compile error${if (errors.size == 1) "" else "s"}",
        "Fix the code and run `hotswan reload` again.",
        legs,
        errors,
      )
    }
    if (legs.isNotEmpty()) {
      // A failed build whose receipt names no failed leg failed somewhere the legs do not describe.
      if (!gradle.ok && legs.none { it.outcome == "FAILED" || it.outcome == "RESTART_REQUIRED" }) {
        val why = gradle.whatWentWrong ?: if (gradle.timedOut) "Gradle timed out" else "Gradle exited ${gradle.exitCode}"
        return ReloadResult(ReloadOutcome.FAILED, why, remedyFor(why), legs, errors)
      }
      return fromLegs(legs, gradle)
    }
    // No legs: an upstream task failed before any reload task could run, or an old plugin wrote no receipt.
    if (!gradle.ok) {
      val why = gradle.whatWentWrong ?: if (gradle.timedOut) "Gradle timed out" else "Gradle exited ${gradle.exitCode}"
      return ReloadResult(ReloadOutcome.FAILED, why, remedyFor(why), legs, errors)
    }
    return fromProse(gradle)
  }

  /**
   * The same leg rules the IDE's receipt reader applies (`ReloadReceipt`): a leg is green when it did what it
   * was asked; stale when it ran and the edit did not reach the app (nothing applied, unconsumed, an iOS
   * INSTANT that installed nothing, or a device that says the screen was not reached); caveated when it was
   * partial or declined classes; unconfirmed when the device could not vouch for the screen.
   */
  private fun fromLegs(legs: List<ReceiptLeg>, gradle: GradleRun): ReloadResult {
    fun msg(leg: ReceiptLeg) = leg.failure ?: leg.message.ifBlank { leg.outcome }
    legs.firstOrNull { it.outcome == "RESTART_REQUIRED" }?.let {
      return ReloadResult(ReloadOutcome.RESTART_REQUIRED, msg(it), restartRemedy(it), legs, emptyList())
    }
    legs.firstOrNull { it.outcome == "FAILED" }?.let {
      val why = msg(it).ifBlank { gradle.whatWentWrong ?: "the reload task failed" }
      return ReloadResult(ReloadOutcome.FAILED, why, remedyFor(why), legs, emptyList())
    }
    legs.firstOrNull { it.outcome == "UNRECOGNIZED" || it.outcome == "UNKNOWN" }?.let {
      return ReloadResult(
        ReloadOutcome.NOTHING_APPLIED,
        msg(it),
        "The app and the plugin disagree about the reload (different HotSwan versions?); rebuild and reinstall the app.",
        legs,
        emptyList(),
      )
    }
    // The edit changed code HotSwan leaves out of a reload (a generic function, say): the rest may have applied, but the
    // app still runs the installed version of these, so the edit as a whole needs a rebuild.
    val notReloadable = legs.flatMap { it.notReloadable }.distinctBy { it.first }
    if (notReloadable.isNotEmpty()) {
      return ReloadResult(
        ReloadOutcome.NOT_RELOADABLE,
        "this edit changed code HotSwan does not hot reload: " + notReloadable.joinToString("; ") { (name, why) -> "$name ($why)" },
        "The app still runs the installed version of ${if (notReloadable.size == 1) "it" else "them"}; " +
          "`hotswan run` rebuilds and reinstalls to run the edit.",
        legs,
        emptyList(),
      )
    }
    val stale = legs.filter { isStale(it) }
    val applied = legs.filter { it.outcome in APPLIED_OUTCOMES && !isStale(it) }
    if (applied.isEmpty()) {
      if (stale.isNotEmpty()) {
        val notRendered = stale.firstOrNull { it.reachedScreen == false }
        return ReloadResult(
          if (notRendered != null) ReloadOutcome.NOT_RENDERED else ReloadOutcome.NOTHING_APPLIED,
          stale.joinToString("; ") { describeStale(it) },
          if (notRendered != null) {
            "Check `hotswan logs`; if it persists, restart the app (`hotswan run`)."
          } else {
            "Nothing reached the app. Restart it (`hotswan run`) if this repeats."
          },
          legs,
          emptyList(),
        )
      }
      legs.firstOrNull { it.outcome == "FAST_MISS" }?.let {
        return ReloadResult(
          ReloadOutcome.NOTHING_APPLIED,
          msg(it),
          "The in-place iOS path declined this edit and no full simulator reload could run; relaunch the app from Xcode.",
          legs,
          emptyList(),
        )
      }
      if (legs.all { it.outcome == "NO_CLASSES" }) {
        // The task says why: no class changed, or the app already holds them (the IDE pushed this edit on save).
        val why = gradle.hotswanLines.firstOrNull { it.startsWith("hotReload: no-classes") }?.removePrefix("hotReload: no-classes — ")
          ?: legs.first().message.ifBlank { "no compiled class changed" }
        return ReloadResult(ReloadOutcome.NO_CODE_CHANGE, why, null, legs, emptyList())
      }
      return ReloadResult(ReloadOutcome.FAILED, "unrecognized reload outcome: ${legs.joinToString { it.outcome }}", null, legs, emptyList())
    }
    val notes = buildList {
      stale.forEach { add(describeStale(it)) }
      legs.filter { it.outcome == "PARTIAL" || it.declinedClasses > 0 }.forEach {
        add("${it.module}: ${it.message.ifBlank { "${it.declinedClasses} class(es) declined; a reinstall picks them up" }}")
      }
      legs.filter { it.renderCaveat != null && !isStale(it) }.forEach { add("${it.module}: ${it.renderCaveat}") }
    }
    val partial = stale.isNotEmpty() || legs.any { it.outcome == "PARTIAL" || it.declinedClasses > 0 }
    return ReloadResult(
      if (partial) ReloadOutcome.PARTIAL else ReloadOutcome.APPLIED,
      notes.joinToString("; "),
      if (partial) "Part of the edit did not apply; `hotswan run` reinstalls to pick it up." else null,
      legs,
      emptyList(),
    )
  }

  private val APPLIED_OUTCOMES = setOf("APPLIED", "PARTIAL", "DELIVERED", "INSTANT")

  fun isStale(leg: ReceiptLeg): Boolean =
    leg.outcome == "NOTHING_APPLIED" || leg.outcome == "UNCONSUMED" ||
      (leg.outcome == "INSTANT" && leg.acceptedClasses == 0) ||
      (leg.reachedScreen == false && leg.outcome != "NO_CLASSES")

  private fun describeStale(leg: ReceiptLeg): String = "${leg.module} (${leg.leg}): " + when {
    leg.reachedScreen == false -> leg.renderCaveat ?: "the classes were applied but the edit did not reach the screen"
    leg.outcome == "INSTANT" -> "the in-place push installed nothing"
    leg.outcome == "UNCONSUMED" -> "the framework was delivered but nothing hosted it"
    else -> leg.message.ifBlank { "nothing was applied" }
  }

  private fun restartRemedy(leg: ReceiptLeg): String = when (leg.leg) {
    "ios" -> "This change needs a fresh process: relaunch the app on the simulator (from Xcode)."
    "desktop" -> "This change needs a fresh process: restart the desktop app (`./gradlew :<module>:run`)."
    else -> "This change needs a fresh process: run `hotswan run` (rebuild, reinstall, relaunch), or `hotswan reload --restart`."
  }

  /** For a plugin that wrote no receipt: the stable `hotReload:` prose markers. */
  private fun fromProse(gradle: GradleRun): ReloadResult {
    val lines = gradle.hotswanLines
    fun has(prefix: String) = lines.any { it.startsWith(prefix) }
    return when {
      has("hotReload: server replied RESTART_REQUIRED") -> ReloadResult(
        ReloadOutcome.RESTART_REQUIRED,
        lines.first { it.startsWith("hotReload: server replied RESTART_REQUIRED") },
        "Run `hotswan run`.",
        emptyList(),
        emptyList(),
      )
      has("hotReload: not-rendered") -> ReloadResult(ReloadOutcome.NOT_RENDERED, lines.first { it.startsWith("hotReload: not-rendered") }, null, emptyList(), emptyList())
      has("hotReload: applied") -> ReloadResult(ReloadOutcome.APPLIED, "", null, emptyList(), emptyList())
      has("hotReload: partial") -> ReloadResult(ReloadOutcome.PARTIAL, lines.first { it.startsWith("hotReload: partial") }, null, emptyList(), emptyList())
      has("hotReload: nothing-applied") -> ReloadResult(ReloadOutcome.NOTHING_APPLIED, lines.first { it.startsWith("hotReload: nothing-applied") }, null, emptyList(), emptyList())
      has("hotReload: no-classes") -> ReloadResult(ReloadOutcome.NO_CODE_CHANGE, "no compiled class changed", null, emptyList(), emptyList())
      else -> ReloadResult(
        ReloadOutcome.FAILED,
        "Gradle succeeded but no reload task reported an outcome",
        "Is the HotSwan plugin applied to this module? `hotswan doctor` checks.",
        emptyList(),
        emptyList(),
      )
    }
  }

  /** A remedy keyed on the failure text the reload task prints. */
  fun remedyFor(why: String): String? = when {
    why.contains("hotReload: refused") || why.contains("REFUSED") && why.contains("session") ->
      "This Gradle plugin predates 2.3.0 and accepts reloads only from the IDE. Update it to 2.3.0+ and run `hotswan run`."
    why.contains("version-mismatch") ->
      "The app was built with another HotSwan version. Rebuild and reinstall it: `hotswan run`."
    why.contains("wrong-app") -> "Another app answered on the HotSwan port. Open your app on the device, or pass --app <applicationId>."
    why.contains("failed to talk to HotSwanV2Server") || why.contains("closed the connection") ->
      "Is the app running and in the foreground? `hotswan run` starts it; `hotswan doctor` shows what is missing."
    why.contains("ambiguous") -> "Pick a variant with --variant <name>; it is remembered."
    why.contains("Task '") && why.contains("not found") ->
      "The module has no such reload task. Is the HotSwan plugin applied? Run `hotswan doctor`."
    else -> null
  }
}

/** `hotswan reload [files…]`. */
internal class ReloadCommand(private val s: Session) {
  private val out = s.out
  private val args = s.args

  fun run(): Int {
    args.requireKnown(
      "reload",
      setOf("module", "variant", "target", "no-verify", "timeout", "app", "refresh", "max-width", "udid", "bundle-id", "report", "restart", "ios-entry"),
    )
    val root = s.requireRoot()
    val ws = s.requireWorkspace()
    ws.ensure()
    val model = s.model()
    if (model.hotswanModules.isEmpty()) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "No module in this build applies the HotSwan Gradle plugin ($HOTSWAN_PLUGIN_ID).",
        "Run `hotswan setup --apply` (or apply it to your app module by hand), then `hotswan run`. If you just added it, pass --refresh.",
      )
    }
    requireSupportedPlugin(model.hotswanVersion)
    // Taken before the scan: a file saved between the scan and the next baseline must stay pending.
    val scanStartedAt = System.currentTimeMillis()
    val target = s.target()
    if (args.has("restart") && target != Target.ANDROID) {
      throw UsageException("--restart rebuilds and relaunches an Android app; for ${target.name.lowercase()}, restart the app yourself")
    }
    val android = if (target == Target.ANDROID) {
      val device = s.device()
      AndroidTarget(s.requireAdb(), device, s.androidApp(device.serial, model))
    } else {
      null
    }
    val baseline = baselineFor(ws, target, android)
    val explicit = args.positionals.map { path ->
      val f = File(path)
      when {
        f.isAbsolute -> f
        File(cwd(), path).exists() -> File(cwd(), path)
        else -> File(root, path)
      }.canonicalFile
    }
    val fallback = when (target) {
      Target.ANDROID -> model.appModules.filter { it.hasHotswan }
      Target.DESKTOP -> model.modules.filter { TaskPicker.desktop(it) is TaskPick.Picked }
      Target.IOS -> model.modules.filter { TaskPicker.ios(it).first != null }
    }
    val tree = Changes.signatures(model)
    val previousTree = if (baseline.sinceMs != null && baseline.sameProcess) Changes.decodeSignatures(ws.state("tree:${baseline.key}")) else null
    val changes = Changes.detect(
      model, root, explicit, args.value("module"), baseline.sinceMs, { Changes.gitDirty(root) },
      fallback = fallback, previousTree = previousTree, currentTree = tree,
    )
    // Only a reload that covered everything pending may move the baseline. One that named files or a module, or
    // that left edits a live reload cannot carry (resources, the manifest, build files), keeps them pending, so
    // they are named again until a restart applies them.
    // Held back only for Android, which `hotswan run` and `--restart` can reset; desktop and iOS have no such
    // command here, and a resource edit is not theirs to carry anyway.
    val holdBack = target == Target.ANDROID && changes.warnings.isNotEmpty()
    val advance = if (explicit.isEmpty() && args.value("module") == null && !holdBack) {
      baseline.copy(sinceMs = scanStartedAt, tree = Changes.encodeSignatures(tree))
    } else {
      null
    }
    changes.warnings.forEach { out.progress("! $it") }
    changes.skipped.forEach { out.progress("! skipped $it") }

    if (changes.modules.isEmpty()) {
      val nothing = changes.files.isEmpty() && changes.skipped.isEmpty() && changes.warnings.isEmpty()
      val outcome = if (nothing) ReloadOutcome.NO_CHANGES else ReloadOutcome.NOT_RELOADABLE
      val message = if (nothing) {
        "No source file changed since the last reload."
      } else {
        "None of the changed files can be hot reloaded."
      }
      val remedy = when {
        nothing -> "Name the file (`hotswan reload <file>`) or a module (`--module :app`) to push anyway."
        // A restart would only rebuild the same uninstrumented module; applying HotSwan there is the fix.
        changes.withoutHotswan.isNotEmpty() -> "Apply HotSwan to ${changes.withoutHotswan.joinToString()} " +
          "(`hotswan setup --apply --module ${changes.withoutHotswan.joinToString(",")}`), then `hotswan run`."
        else -> "Run `hotswan run` to rebuild and reinstall, or `hotswan reload --restart`."
      }
      if (!nothing && android != null && args.has("restart")) {
        return selfHeal(root, ws, model, changes, android, beforeShots = emptyList(), treeBefore = null, why = "resource, manifest or build edits")
      }
      return print(
        outcome, message, remedy, null, emptyList(), changes, emptyList(), 0, null, null, null, null, target, null,
      )
    }
    // Code and resource edits together: a restart applies both at once, so it is the one to do.
    if (android != null && args.has("restart") && changes.warnings.isNotEmpty()) {
      return selfHeal(root, ws, model, changes, android, beforeShots = emptyList(), treeBefore = null, why = "the edits include resources, the manifest or build files")
    }
    return when (target) {
      Target.ANDROID -> reloadAndroid(root, ws, model, changes, android!!, advance)
      Target.DESKTOP -> reloadDesktop(root, ws, model, changes, advance)
      Target.IOS -> reloadIos(root, ws, model, changes, advance)
    }
  }

  private fun cwd(): File = File(System.getProperty("user.dir"))

  /**
   * Plugins before 2.3.0 refuse a reload that does not carry the IDE's session argument. The CLI does not
   * forge that argument; it asks for the free plugin instead.
   */
  private fun requireSupportedPlugin(version: String?) {
    s.pluginProblem(version)?.let { throw it }
  }

  // ── Change baseline ────────────────────────────────────────────────────────

  /** Where change detection starts, kept per target, device and app, with the app process it describes. */
  internal data class Baseline(
    val key: String,
    val sinceMs: Long?,
    val session: String?,
    val tree: String? = null,
    /** True when the stored record describes this same app process; only then is its file list comparable. */
    val sameProcess: Boolean = true,
  )

  private fun baselineFor(ws: Workspace, target: Target, t: AndroidTarget?): Baseline = when (target) {
    Target.ANDROID -> androidBaseline(ws, t!!)
    Target.DESKTOP -> stored(ws, "baseline:desktop").let { Baseline("baseline:desktop", it.first, null) }
    Target.IOS -> {
      val key = "baseline:ios:${iosUdid()}"
      Baseline(key, stored(ws, key).first, null)
    }
  }

  private fun iosUdid(): String {
    val sims = Simctl.bootedSimulators()
    return args.value("udid") ?: sims.singleOrNull()?.udid ?: throw CliFailure(
      if (sims.isEmpty()) ExitCode.NOT_READY else ExitCode.USAGE,
      if (sims.isEmpty()) "No iOS simulator is booted." else "Several simulators are booted: ${sims.joinToString { "${it.name} ${it.udid}" }}.",
      if (sims.isEmpty()) "Boot one and launch your app from Xcode first." else "Pick one with --udid <UDID>.",
    )
  }

  private fun stored(ws: Workspace, key: String): Pair<Long?, String?> {
    val raw = ws.state(key) ?: return null to null
    return raw.substringBefore('|').toLongOrNull() to raw.substringAfter('|', "").ifEmpty { null }
  }

  private fun save(ws: Workspace, b: Baseline?) {
    b?.sinceMs ?: return
    ws.setState(mapOf(b.key to "${b.sinceMs}|${b.session.orEmpty()}", "tree:${b.key}" to b.tree.orEmpty()))
  }

  /**
   * Within one app process the baseline is the last full reload's scan. A different process (a crash, a
   * relaunch, an install from the IDE) runs its installed code and holds none of the earlier pushes, so the
   * baseline becomes the install time; the app module's reload task then pushes whatever differs from it.
   */
  private fun androidBaseline(ws: Workspace, t: AndroidTarget): Baseline {
    val key = Session.androidBaselineKey(t.device.serial, t.app.packageName)
    val session = t.app.heartbeat.sessionId
    val (since, recorded) = stored(ws, key)
    if (session.isNotEmpty() && recorded == session && since != null) return Baseline(key, since, session, sameProcess = true)
    val installed = t.adb.installedAtHostMs(t.device.serial, t.app.packageName)
    if (recorded != null && installed != null) {
      out.progress("The app restarted since the last reload, so it runs its installed code; pushing every change since the install.")
    }
    // A margin for the device clock offset, which is whole seconds.
    return Baseline(key, installed?.minus(INSTALL_MARGIN_MS), session, sameProcess = false)
  }

  // ── Android ────────────────────────────────────────────────────────────────

  private class AndroidTarget(val adb: Adb, val device: AdbDevice, val app: AndroidApp)

  /**
   * The application module whose `hotReload<Variant>` carries this reload. Only the app's task aggregates the
   * other modules' changes, so every Android edit routes through it, as in the IDE.
   */
  private fun appModuleFor(model: ProjectModel, runningPackage: String): ModuleInfo {
    val apps = model.appModules.filter { it.androidReloadTasks.isNotEmpty() }
    args.value("module")?.let { m -> model.module(m)?.takeIf { it in apps }?.let { return it } }
    if (apps.size == 1) return apps.single()
    apps.filter { a -> a.applicationId != null && (runningPackage == a.applicationId || runningPackage.startsWith(a.applicationId + ".")) }
      .singleOrNull()?.let { return it }
    throw CliFailure(
      if (apps.isEmpty()) ExitCode.NOT_READY else ExitCode.USAGE,
      if (apps.isEmpty()) {
        "No Android application module in this build has a HotSwan reload task."
      } else {
        "Several application modules could own $runningPackage: ${apps.joinToString { it.path }}."
      },
      if (apps.isEmpty()) "Run `hotswan setup --apply`, or apply $HOTSWAN_PLUGIN_ID to the app module by hand (pass --refresh after a build change)." else "Pick one with --module <path>.",
    )
  }

  private fun reloadAndroid(root: File, ws: Workspace, model: ProjectModel, changes: ChangeSet, t: AndroidTarget, advance: Baseline?): Int {
    val adb = t.adb
    val device = t.device
    val app = t.app
    ws.setConfig("app", app.packageName)
    ws.setState(mapOf("device" to device.serial))
    checkVersion(model, app.heartbeat.hotswanVersion)

    val appModule = appModuleFor(model, app.packageName)
    val task = when (val pick = TaskPicker.android(appModule, variantFor(ws, appModule, app.packageName))) {
      is TaskPick.Picked -> appModule.taskPath(pick.task)
      is TaskPick.Ambiguous -> throw CliFailure(
        ExitCode.USAGE,
        "${appModule.path} has several variants: ${pick.candidates.joinToString { TaskPicker.variantOf(it) }}.",
        "Pick one with --variant ${TaskPicker.variantOf(pick.candidates.first())} (remembered for next time).",
      )
      TaskPick.None -> throw CliFailure(ExitCode.NOT_READY, "${appModule.path} has no Android reload task.", "Apply the HotSwan plugin to it and sync.")
    }
    val tasks = listOf(task)
    args.value("variant")?.let { ws.setConfig("variant${appModule.path}", it) }

    val run = ws.newRun("reload")
    val verify = !args.has("no-verify")
    val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "hotswan-capture").apply { isDaemon = true } }
    try {
      val t0 = System.currentTimeMillis()
      val deviceEpoch = adb.deviceEpochSeconds(device.serial)
      val pidBefore = adb.pid(device.serial, app.packageName)
      // Captured while Gradle configures and compiles, so verifying costs the loop nothing up front. Each shot
      // carries its finish time and the verifier only uses shots that provably predate the push; their
      // differences are the screen's own motion (see [ScreenVerifier.verify]). No new shot starts once the
      // reload task is running or [BEFORE_WINDOW_MS] has passed.
      val reloadTaskStarted = java.util.concurrent.atomic.AtomicBoolean(false)
      val beforeShots: Future<List<Shot>>? = if (verify) {
        pool.submit(
          Callable {
            val shots = ArrayList<Shot>()
            for (i in 0 until ScreenVerifier.BEFORE_SHOTS) {
              if (i > 0 && (reloadTaskStarted.get() || System.currentTimeMillis() - t0 > BEFORE_WINDOW_MS)) break
              shots += Capture.android(adb, device.serial)
              if (shots.last().image == null) break
              if (i < ScreenVerifier.BEFORE_SHOTS - 1) Thread.sleep(ScreenVerifier.BEFORE_SHOT_GAP_MS)
            }
            shots
          },
        )
      } else {
        null
      }
      val beforeTree: Future<TreeShot>? = if (verify) pool.submit(Callable { Capture.semantics(app.socket) }) else null
      val statusBar: Future<Int?>? = if (verify) pool.submit(Callable { adb.statusBarHeight(device.serial) }) else null
      val screenState: Future<ScreenState>? = if (verify) pool.submit(Callable { adb.screenState(device.serial) }) else null

      // Hand the task the port this app bound, as the IDE does: a module's own discovery can land on another
      // HotSwan app holding 8601.
      val portArgs = if (app.devicePort != Protocol.DEFAULT_INTERPRETER_PORT) listOf("-PhotswanDevicePort=${app.devicePort}") else emptyList()
      val gradle = runGradle(
        root,
        run,
        tasks,
        s.gradleEnv(mapOf("ANDROID_SERIAL" to device.serial)),
        changes,
        extraArgs = portArgs,
        onReloadTaskStart = { reloadTaskStarted.set(true) },
      )
      val receipt = Receipt.readFresh(root, t0, tasks)
      receipt?.let { copyReceipt(root, run) }
      var verdict = ReloadVerdict.of(receipt, gradle)

      val pidAfter = adb.pid(device.serial, app.packageName)
      // Only a pid both reads could see counts: a failed adb call is "unknown", never a crash.
      val crashed = pidBefore.known && pidAfter.known && pidBefore.pid != null && pidAfter.pid != pidBefore.pid
      if (crashed) {
        val was = verdict.message.takeIf { it.isNotBlank() }?.let { " (the reload itself reported: ${it.lines().first()})" }.orEmpty()
        verdict = ReloadResult(
          ReloadOutcome.APP_CRASHED,
          (if (pidAfter.pid == null) "the app process died during the reload" else "the app restarted during the reload (pid ${pidBefore.pid} to ${pidAfter.pid})") + was,
          "See the crash below and `hotswan logs --crash`; `hotswan run` relaunches it.",
          verdict.legs,
          verdict.errors,
        )
      }

      if (args.has("restart") && verdict.outcome in setOf(ReloadOutcome.RESTART_REQUIRED, ReloadOutcome.APP_CRASHED, ReloadOutcome.NOT_RELOADABLE)) {
        val shots = runCatching { beforeShots?.get(60, TimeUnit.SECONDS) }.getOrNull().orEmpty()
        val treeBefore = runCatching { beforeTree?.get(30, TimeUnit.SECONDS) }.getOrNull()
        return selfHeal(root, ws, model, changes, t, shots, treeBefore, why = verdict.message.lines().first().take(160))
      }
      var screen: ScreenCheck? = null
      var screenProblem: String? = null
      if (verify && verdict.outcome in setOf(ReloadOutcome.APPLIED, ReloadOutcome.PARTIAL, ReloadOutcome.NOT_RENDERED)) {
        // Read again after the build: a phone with a short screen timeout can sleep while Gradle compiles, and
        // a lock screen in the after-shot would read as a change.
        val before = runCatching { screenState!!.get(10, TimeUnit.SECONDS) }.getOrNull()
        val after = adb.screenState(device.serial)
        val state = listOfNotNull(before, after).firstOrNull { it.locked == true || it.awake == false }
        if (state != null) {
          screenProblem = "the device screen was ${if (state.locked == true) "locked" else "asleep"}, so it was not compared; unlock it and run `hotswan screenshot`"
        } else {
          val shots = runCatching { beforeShots!!.get(60, TimeUnit.SECONDS) }.getOrElse { emptyList() }
          val treeBefore = runCatching { beforeTree!!.get(30, TimeUnit.SECONDS) }.getOrElse { TreeShot(null, 0, "the before semantics read timed out") }
          val pushStart = pushStartedAt(receipt, gradle, tasks)
          screen = ScreenVerifier(out).verify(
            run = run,
            beforeShots = shots,
            treeBefore = treeBefore,
            statusBarPx = runCatching { statusBar!!.get(10, TimeUnit.SECONDS) }.getOrNull() ?: 0,
            pushStartedAtMs = pushStart,
            maxWidth = args.int("max-width") ?: 720,
            captureAfter = { Capture.android(adb, device.serial) },
            treeAfter = { Capture.semantics(app.socket) },
          )
        }
      }
      val log = LogCapture.android(adb, device.serial, deviceEpoch, listOfNotNull(pidBefore.pid, pidAfter.pid).distinct(), run)
      if (verdict.outcome.ok && !crashed) save(ws, advance?.copy(session = app.heartbeat.sessionId))
      val env = EnvInfo.android(adb, device, app, model)
      return print(
        verdict.outcome, verdict.message, verdict.remedy, receipt, tasks, changes, verdict.errors,
        System.currentTimeMillis() - t0, gradle, screen, log, run, Target.ANDROID, env, extraWarning = screenProblem,
      )
    } finally {
      pool.shutdownNow()
    }
  }

  /**
   * `reload --restart`: an edit that cannot be applied live (or that crashed the app) is applied anyway by
   * rebuilding and relaunching, then the session's recorded trail is replayed to come back to the screen the
   * user was on, and that screen is compared with the one before the reload.
   */
  @Suppress("LongParameterList")
  private fun selfHeal(
    root: File,
    ws: Workspace,
    model: ProjectModel,
    changes: ChangeSet,
    t: AndroidTarget,
    beforeShots: List<Shot>,
    treeBefore: TreeShot?,
    why: String,
  ): Int {
    val started = System.currentTimeMillis()
    val adb = t.adb
    val serial = t.device.serial
    val trail = Journeys(ws).trail(t.app.heartbeat.sessionId)
    val verify = !args.has("no-verify")
    // The screen as it was, so the relaunched app can be checked against it. Only a shot from before the push
    // can be: after a crash the screen is the launcher or a crash dialog, and comparing against it says nothing.
    val shot = beforeShots.lastOrNull { it.image != null }
    // Without a shot from before the push, the screen now is only usable when the app is still alive on it.
    val gone = adb.pid(serial, t.app.packageName).let { it.known && it.pid == null }
    val before = if (!verify) null else shot ?: if (gone || beforeShots.isNotEmpty()) null else Capture.android(adb, serial)
    val beforeTree = if (before == null) null else treeBefore ?: Capture.semantics(t.app.socket)
    val relaunchStarted = System.currentTimeMillis()
    out.progress("Restarting to apply this change ($why)…")
    val appModule = runCatching { appModuleFor(model, t.app.packageName) }.getOrNull()
    // The relaunch builds the app module the reload used; the replayed `ui` steps take only the device and app.
    val builder = InProcess(
      cwd(),
      JourneyCommand.commonArgs(s, root, module = appModule?.path, variant = appModule?.let { variantFor(ws, it, t.app.packageName) }),
    )
    val cli = InProcess(cwd(), JourneyCommand.commonArgs(s, root))
    val run = ws.newRun("restart")
    val relaunch = builder.run(listOf("run"))
    if (relaunch.code != ExitCode.OK) {
      return print(
        ReloadOutcome.FAILED,
        "The change needed a restart, and the rebuild or relaunch failed: ${relaunch.message}",
        relaunch.doc?.str("remedy"),
        null, emptyList(), changes, emptyList(), System.currentTimeMillis() - started, null, null, null, run, Target.ANDROID, null,
      )
    }
    val app = s.androidApp(serial, model)
    val replay = if (trail.isNotEmpty()) {
      out.progress("Returning to the screen (${trail.size} step${if (trail.size == 1) "" else "s"})…")
      Replayer(cli, out).replay(trail)
    } else {
      null
    }
    Journeys(ws).replaceTrail(app.heartbeat.sessionId, app.packageName, trail.take(replay?.done ?: 0))
    // The last step starts a transition (and the screen may still be loading its data): compare only once the
    // screen looks like the one before and has stopped moving.
    // With no recorded path the app should come back on its start screen, which is the screen before when the
    // edit was there; a short look decides.
    val returned = when {
      replay == null -> beforeTree?.tree != null && awaitScreenLike(app, beforeTree.tree, timeoutMs = 4_000)
      else -> replay.ok && awaitScreenLike(app, beforeTree?.tree ?: Capture.semantics(app.socket).tree)
    }
    // Two different screens compared say nothing about the edit, so there is no comparison unless the walk back
    // reached the screen the before-shot shows.
    val screen = if (before != null && beforeTree != null && returned) {
      ScreenVerifier(out).verify(
        run = run,
        beforeShots = listOf(before),
        treeBefore = beforeTree,
        statusBarPx = adb.statusBarHeight(serial) ?: 0,
        pushStartedAtMs = relaunchStarted,
        maxWidth = args.int("max-width") ?: 720,
        captureAfter = { Capture.android(adb, serial) },
        treeAfter = { Capture.semantics(app.socket) },
      )
    } else {
      null
    }
    val elapsed = System.currentTimeMillis() - started
    val back = when {
      replay == null && returned -> "back on the start screen it was on"
      replay == null -> "no recorded path to a screen, so the app is on its start screen"
      returned -> "back on the screen in ${replay.total} step${if (replay.total == 1) "" else "s"}"
      replay.ok -> "walked the ${replay.total} recorded step${if (replay.total == 1) "" else "s"}, but the screen does not match the one before"
      else -> "could not return to the screen: step ${replay.done + 1} (`hotswan ${replay.failedStep}`) failed: ${replay.message}"
    }
    // The edits the restart applied are no longer warnings about what a live reload cannot do.
    val applied = ChangeSet(changes.files, changes.modules, changes.skipped, emptyList(), changes.note)
    val restart = buildJsonObject {
      put("returned", returned)
      put("steps", trail.size)
      replay?.let { put("done", it.done) }
      replay?.failedStep?.let { put("failedStep", "hotswan $it") }
      put("compared", screen != null)
    }
    return print(
      ReloadOutcome.RESTARTED,
      "rebuilt and relaunched in ${formatMs(elapsed)}; $back",
      if (replay != null && !returned) "Navigate there with `hotswan ui …`, then save the path with `hotswan journey save <name>`." else null,
      null, listOfNotNull(relaunch.doc?.str("task")), applied, emptyList(), elapsed, null, screen, null, run, Target.ANDROID, null,
      extra = restart,
    )
  }

  /**
   * Waits until the screen shares most of [before]'s text and two reads in a row agree on every node's
   * position. `false` after [timeoutMs]: the comparison still runs, and the result says the screens differ.
   */
  private fun awaitScreenLike(app: AndroidApp, before: UiTree?, timeoutMs: Long = 10_000): Boolean {
    val wanted = before?.texts()?.toSet().orEmpty()
    val deadline = System.currentTimeMillis() + timeoutMs
    var last: List<String>? = null
    while (System.currentTimeMillis() < deadline) {
      val tree = Capture.semantics(app.socket).tree?.takeIf { it.available }
      if (tree != null) {
        val texts = tree.texts().toSet()
        val overlap = if (wanted.isEmpty()) 1.0 else wanted.count { it in texts }.toDouble() / wanted.size
        val signature = tree.motionSignature()
        if (overlap >= SAME_SCREEN_OVERLAP && signature == last) return true
        last = signature
      }
      Thread.sleep(300)
    }
    return false
  }

  /**
   * The module's remembered or given variant. With several debug variants and none remembered, the one
   * whose flavor words all appear in the running app's package is chosen, the way the IDE recovers.
   */
  private fun variantFor(ws: Workspace, module: ModuleInfo, runningPackage: String?): String? {
    args.value("variant")?.let { return it }
    val candidates = (TaskPicker.android(module, null) as? TaskPick.Ambiguous)?.candidates
    // What is running outranks what was remembered: after switching flavors in the IDE, the memo would push
    // the other flavor's classes into this app.
    if (candidates != null && runningPackage != null) {
      val segments = runningPackage.lowercase().split('.').toSet()
      val matches = candidates.filter { task ->
        val words = TaskPicker.variantOf(task).removeSuffix("Debug").split(Regex("(?=[A-Z])")).map { it.lowercase() }.filter { it.isNotEmpty() }
        words.isNotEmpty() && words.all { it in segments }
      }
      matches.singleOrNull()?.let { TaskPicker.variantOf(it) }?.let {
        if (ws.config("variant${module.path}") != it) {
          out.progress("Using variant $it (matches the running app $runningPackage).")
          ws.setConfig("variant${module.path}", it)
        }
        return it
      }
    }
    val remembered = ws.config("variant${module.path}") ?: return null
    // A memo naming a variant the build no longer has would turn every reload into a usage error.
    if (TaskPicker.android(module, remembered) !is TaskPick.Picked) {
      ws.setConfig("variant${module.path}", null)
      return null
    }
    return remembered
  }

  private fun checkVersion(model: ProjectModel, appVersion: String) {
    val plugin = model.hotswanVersion ?: return
    if (appVersion.isNotEmpty() && appVersion != plugin) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "The running app was built with HotSwan $appVersion, but the project now uses $plugin.",
        "Rebuild and reinstall the app once: `hotswan run`.",
      )
    }
  }

  // ── Desktop ────────────────────────────────────────────────────────────────

  private fun reloadDesktop(root: File, ws: Workspace, model: ProjectModel, changes: ChangeSet, advance: Baseline?): Int {
    val socket = AppSocket(Protocol.DEFAULT_DESKTOP_PORT)
    val heartbeat = socket.heartbeat() ?: throw CliFailure(
      ExitCode.NOT_READY,
      "No desktop app is answering on 127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT}.",
      "Start it with `./gradlew :<module>:run` (a development run; packaged builds carry no reload server).",
    )
    checkVersion(model, heartbeat.hotswanVersion)
    val tasks = changes.modules.mapNotNull { module ->
      when (val pick = TaskPicker.desktop(module)) {
        is TaskPick.Picked -> module.taskPath(pick.task)
        is TaskPick.Ambiguous -> throw CliFailure(ExitCode.USAGE, "Module ${module.path} has several desktop reload tasks: ${pick.candidates.joinToString()}.")
        TaskPick.None -> null.also { out.progress("! ${module.path} has no desktop (jvm) reload task; skipped") }
      }
    }
    if (tasks.isEmpty()) {
      throw CliFailure(ExitCode.NOT_READY, "None of the changed modules has a desktop reload task.", "Desktop reload needs a jvm() target with HotSwan applied.")
    }
    val run = ws.newRun("reload")
    val t0 = System.currentTimeMillis()
    val gradle = runGradle(root, run, tasks, s.gradleEnv(), changes)
    val receipt = Receipt.readFresh(root, t0, tasks)
    receipt?.let { copyReceipt(root, run) }
    val verdict = ReloadVerdict.of(receipt, gradle)
    // Modules without a desktop target hold nothing this target can reload, so they do not keep the baseline back.
    if (verdict.outcome.ok) save(ws, advance)
    return print(verdict.outcome, verdict.message, verdict.remedy, receipt, tasks, changes, verdict.errors, System.currentTimeMillis() - t0, gradle, null, null, run, Target.DESKTOP, null)
  }

  // ── iOS simulator ──────────────────────────────────────────────────────────

  private fun reloadIos(root: File, ws: Workspace, model: ProjectModel, changes: ChangeSet, advance: Baseline?): Int {
    val udid = iosUdid()
    val props = buildList {
      add("-PhotswanIosUdid=$udid")
      args.value("bundle-id")?.let { add("-PhotswanIosBundleId=$it") }
    }
    val run = ws.newRun("reload")
    val t0 = System.currentTimeMillis()
    val fastTasks = ArrayList<String>()
    for (module in changes.modules) {
      val (fast, full) = TaskPicker.ios(module)
      if (fast == null && full == null) {
        out.progress("! ${module.path} has no iOS simulator reload task; skipped")
        continue
      }
      fastTasks += module.taskPath(fast ?: full!!)
    }
    // The full leg links a framework the simulator can host, so it runs on the module that owns the iOS entry
    // (`ComposeUIViewController`), as in the IDE; the edit rides along through the dependency graph. Worked out
    // only when the full leg is needed: the fast leg does not depend on it.
    val fullTasks by lazy { iosFullLegModules(model, changes).mapNotNull { m -> TaskPicker.ios(m).second?.let { m.taskPath(it) } } }
    if (fastTasks.isEmpty() && fullTasks.isEmpty()) {
      throw CliFailure(ExitCode.NOT_READY, "None of the changed modules has an iOS simulator reload task.", "iOS reload needs an iosSimulatorArm64() target with HotSwan applied.")
    }
    val first = fastTasks.ifEmpty { fullTasks }
    var ran = first
    var gradle = runGradle(root, run, first, s.gradleEnv(), changes, extraArgs = props + if (fastTasks.isEmpty()) baseNameArg(first, first) else emptyList())
    var receipt = Receipt.readFresh(root, t0, first)
    // The fast leg refuses shapes it cannot express in place and leaves them to the full (relink) leg, which is
    // only registered when a base name is passed.
    if (fastTasks.isNotEmpty() && receipt?.legs?.any { it.outcome == "FAST_MISS" } == true && fullTasks.isNotEmpty()) {
      out.progress("The in-place path declined this edit; running the full simulator reload…")
      val t1 = System.currentTimeMillis()
      ran = fullTasks
      gradle = runGradle(
        root,
        run,
        fullTasks,
        s.gradleEnv(),
        changes,
        extraArgs = props + baseNameArg(fullTasks, fullTasks) + "-PhotswanIosReuseFastCompile=true",
        logName = "gradle-full.log",
      )
      receipt = Receipt.readFresh(root, t1, fullTasks)
    }
    receipt?.let { copyReceipt(root, run) }
    val verdict = ReloadVerdict.of(receipt, gradle)
    // Modules without an iOS target hold nothing this target can reload, so they do not keep the baseline back.
    if (verdict.outcome.ok) save(ws, advance)
    return print(verdict.outcome, verdict.message, verdict.remedy, receipt, ran, changes, verdict.errors, System.currentTimeMillis() - t0, gradle, null, null, run, Target.IOS, null)
  }

  /**
   * The modules whose full iOS leg can host the edit: the one module that declares an iOS entry; among
   * several, the edited ones; with none found, the edited modules themselves (single-module projects, or an
   * entry written in Swift). The IDE's `decideIosFullLegRouting` rule.
   */
  private fun iosFullLegModules(model: ProjectModel, changes: ChangeSet): List<ModuleInfo> {
    args.value("ios-entry")?.let { m ->
      return listOf(model.module(m) ?: throw CliFailure(ExitCode.USAGE, "No module $m in this build."))
    }
    val withIos = model.modules.filter { TaskPicker.ios(it).second != null }
    val entries = withIos.filter { IosEntry.declares(it.dir) }
    val edited = changes.modules.filter { TaskPicker.ios(it).second != null }
    return when {
      entries.isEmpty() -> edited
      entries.size == 1 -> entries
      else -> edited.filter { it in entries }.ifEmpty {
        throw CliFailure(
          ExitCode.USAGE,
          "Several modules declare an iOS entry (${entries.joinToString { it.path }}) and the edit is in none of them.",
          "Name the module that hosts the app with --ios-entry <path>.",
        )
      }
    }
  }

  /** A fresh framework base name for a full simulator leg (each relink needs a name never used before). */
  private fun baseNameArg(tasks: List<String>, fullTasks: List<String>): List<String> =
    if (tasks.any { it in fullTasks }) listOf("-PhotswanIosBaseName=hotswanreloadcli${System.currentTimeMillis()}") else emptyList()

  // ── Shared ─────────────────────────────────────────────────────────────────

  private fun runGradle(
    root: File,
    run: File,
    tasks: List<String>,
    env: Map<String, String?>,
    changes: ChangeSet,
    extraArgs: List<String> = emptyList(),
    logName: String = "gradle.log",
    onReloadTaskStart: () -> Unit = {},
  ): GradleRun {
    val started = System.currentTimeMillis()
    var current = "starting Gradle"
    val label = changes.files.takeIf { it.isNotEmpty() }?.let { files ->
      files.first().name + if (files.size > 1) " +${files.size - 1}" else ""
    } ?: tasks.joinToString(" ")
    out.progress("→ ${tasks.joinToString(" ")}  ($label)")
    val ticker = Ticker(out) { "$current  ${formatMs(System.currentTimeMillis() - started)}" }
    try {
      val gradleArgs = buildList {
        addAll(tasks)
        if (tasks.size > 1) add("--continue")
        add("--no-configure-on-demand")
        addAll(extraArgs)
      }
      return Gradle.run(
        root,
        gradleArgs,
        File(run, logName),
        env,
        timeoutMs = args.durationMs("timeout") ?: (15 * 60_000L),
      ) { line ->
        if (line.startsWith("> Task ")) {
          val path = line.removePrefix("> Task ").substringBefore(' ')
          current = GradleOutput.progressLabel(path)
          if (path in tasks) onReloadTaskStart()
        }
        if (line.startsWith("hotReload: ") && (line.startsWith("hotReload: rendered") || line.startsWith("hotReload: applied"))) {
          current = "confirming on device"
        }
      }
    } finally {
      ticker.stop()
    }
  }

  /**
   * When the push could have started at the earliest: the reload task's own start (receipt `stages.start`),
   * else the moment Gradle printed the task line.
   */
  private fun pushStartedAt(receipt: Receipt?, gradle: GradleRun, tasks: List<String>): Long? {
    receipt?.legs?.mapNotNull { it.stages["start"] }?.minOrNull()?.let { return it }
    return tasks.mapNotNull { gradle.taskStarts[it] }.minOrNull()
  }

  private fun copyReceipt(root: File, run: File) {
    runCatching { File(root, Receipt.RELATIVE_PATH).copyTo(File(run, "receipt.json"), overwrite = true) }
  }

  @Suppress("LongParameterList")
  private fun print(
    outcome: ReloadOutcome,
    message: String,
    remedy: String?,
    receipt: Receipt?,
    tasks: List<String>,
    changes: ChangeSet,
    errors: List<CompileError>,
    elapsedMs: Long,
    gradle: GradleRun?,
    screen: ScreenCheck?,
    log: LogCapture?,
    run: File?,
    target: Target,
    env: EnvInfo?,
    extraWarning: String? = null,
    extra: JsonObject? = null,
  ): Int {
    val root = s.root
    val rel = { f: File -> root?.let { relativize(f.path, it) } ?: f.path }
    val legs = receipt?.legs.orEmpty()
    val stages = legs.firstOrNull()?.stages.orEmpty()
    val timing = Timing.of(elapsedMs, gradle, stages, tasks, screen?.elapsedMs)
    // An earlier edit to code HotSwan does not hot reload is still not in the app: said on every reload until a rebuild.
    val pending = legs.flatMap { it.pendingRebuild }.distinct().takeIf { it.isNotEmpty() }?.let {
      "still running the installed code of ${it.joinToString()} (edited earlier, not hot reloadable); `hotswan run` rebuilds"
    }
    val warnings = changes.warnings + changes.skipped.map { "skipped $it" } + listOfNotNull(screen?.warning, extraWarning, pending)

    // A compile error is the user's own code: no issue report unless asked for.
    val wantsReport = args.has("report") || (!outcome.ok && outcome != ReloadOutcome.COMPILE_ERROR)
    val report: File? = if (run != null && wantsReport) {
      ReportWriter.write(
        run = run,
        root = root,
        outcome = outcome,
        message = message,
        remedy = remedy,
        tasks = tasks,
        changedFiles = changes.files.map(rel),
        errors = errors,
        gradle = gradle,
        legs = legs,
        log = log,
        env = env ?: EnvInfo.basic(s.workspace?.cachedModel()?.first, target),
      )
    } else {
      null
    }

    // Files an agent opens (images, the run, the report, the log) are absolute; source paths are relative to
    // `projectRoot`, which is always included.
    val abs = { f: File -> f.absolutePath }
    val body: JsonObjectBuilder.() -> Unit = {
      put("outcome", outcome.name)
      put("target", target.name.lowercase())
      root?.let { put("projectRoot", it.absolutePath) }
      if (message.isNotEmpty()) put("message", message)
      remedy?.let { put("remedy", it) }
      put("elapsedMs", elapsedMs)
      put("timing", timing.toJson())
      put("tasks", JsonArray(tasks.map { JsonPrimitive(it) }))
      put("changedFiles", JsonArray(changes.files.map { JsonPrimitive(rel(it)) }))
      changes.note?.let { put("note", it) }
      if (warnings.isNotEmpty()) put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
      legs.flatMap { it.notReloadable }.distinctBy { it.first }.takeIf { it.isNotEmpty() }?.let { edited ->
        put(
          "notReloadable",
          JsonArray(
            edited.map { (name, why) ->
              buildJsonObject {
                put("declaration", name)
                put("reason", why)
              }
            },
          ),
        )
      }
      if (legs.isNotEmpty()) {
        put(
          "legs",
          JsonArray(
            legs.map { leg ->
              buildJsonObject {
                put("leg", leg.leg)
                put("outcome", leg.outcome)
                put("module", leg.module)
                put("pushedClasses", leg.pushedClasses)
                put("acceptedClasses", leg.acceptedClasses)
                if (leg.declinedClasses > 0) put("declinedClasses", leg.declinedClasses)
                leg.reachedScreen?.let { put("reachedScreen", it) }
                leg.renderCaveat?.let { put("renderCaveat", it) }
                leg.failure?.let { put("failure", it) }
              }
            },
          ),
        )
      }
      if (errors.isNotEmpty()) {
        put(
          "errors",
          JsonArray(
            errors.take(20).map { e ->
              buildJsonObject {
                put("file", root?.let { relativize(e.file, it) } ?: e.file)
                e.line?.let { put("line", it) }
                e.column?.let { put("column", it) }
                put("message", e.message)
              }
            },
          ),
        )
      }
      screen?.let { put("screen", it.toJson(abs)) }
      log?.let { l ->
        if (l.crash.isNotEmpty()) put("crash", JsonArray(l.crash.take(40).map { JsonPrimitive(it) }))
        put("logcat", abs(l.file))
      }
      run?.let { put("run", abs(it)) }
      report?.let { put("report", abs(it)) }
      extra?.let { put("restart", it) }
    }
    run?.let {
      val doc = buildJsonObject {
        put("schema", 1)
        put("command", "reload")
        put("ok", outcome.ok)
        put("exitCode", outcome.exit)
        body()
      }
      runCatching { File(it, "result.json").writeText(doc.toString()) }
    }
    if (out.json) {
      out.emit("reload", outcome.ok, outcome.exit, body)
      return outcome.exit
    }

    // Human output.
    val mark = when {
      outcome.ok && outcome != ReloadOutcome.NO_CHANGES && outcome != ReloadOutcome.NO_CODE_CHANGE -> out.okMark
      outcome.ok -> out.dim("·")
      outcome.exit == ExitCode.STALE || outcome.exit == ExitCode.RESTART_REQUIRED -> out.warnMark
      else -> out.failMark
    }
    val head = StringBuilder().append(mark).append(' ').append(out.bold(outcome.headline))
    if (outcome == ReloadOutcome.APPLIED || outcome == ReloadOutcome.PARTIAL) {
      head.append(" in ").append(formatMs(elapsedMs))
      val classes = legs.sumOf { it.acceptedClasses }
      val modules = legs.map { it.module }.distinct().ifEmpty { tasks.map { it.substringBeforeLast(':') } }
      head.append(out.dim("  ·  ${modules.joinToString(" ")}"))
      if (classes > 0) head.append(out.dim("  ·  $classes class${if (classes == 1) "" else "es"}"))
    }
    out.line(head.toString())
    if (outcome == ReloadOutcome.APPLIED || outcome == ReloadOutcome.PARTIAL) out.line("  " + out.dim(timing.human()))
    if (message.isNotEmpty()) out.line("  $message")
    for (e in errors.take(8)) out.line("  " + out.red(e.display(root)))
    if (errors.size > 8) out.line(out.dim("  … ${errors.size - 8} more in ${run?.let { rel(File(it, "gradle.log")) }}"))
    screen?.let { sc -> sc.humanLines(out).forEach { out.line("  $it") } }
    log?.crash?.takeIf { it.isNotEmpty() }?.let { crash ->
      out.line("  " + out.red("crash:"))
      crash.take(12).forEach { out.line("    $it") }
    }
    warnings.forEach { out.line("  ${out.warnMark} $it") }
    remedy?.let { out.line("  → $it") }
    if (!outcome.ok && run != null) {
      out.line(out.dim("  log: ${rel(File(run, "gradle.log"))}" + (report?.let { "   report: ${rel(it)}  (hotswan report)" } ?: "")))
    }
    changes.note?.let { out.line(out.dim("  ($it)")) }
    return outcome.exit
  }
}

private const val INSTALL_MARGIN_MS: Long = 3_000

/** The share of the earlier screen's text the relaunched screen must show to count as the same screen. */
private const val SAME_SCREEN_OVERLAP = 0.6

/** Before-shots start only in this window after Gradle starts; a later one could postdate a fast push. */
private const val BEFORE_WINDOW_MS: Long = 700

/** Where a reload's time went, from the wall clock, Gradle's task lines and the receipt's stages. */
internal class Timing(
  val totalMs: Long,
  val gradleMs: Long?,
  val buildMs: Long?,
  val pushMs: Long?,
  val settleMs: Long?,
  val verifyMs: Long?,
) {
  fun human(): String = listOfNotNull(
    buildMs?.let { "build ${formatMs(it)}" },
    pushMs?.let { "push ${formatMs(it)}" },
    settleMs?.let { "settle ${formatMs(it)}" },
    verifyMs?.takeIf { it > 0 }?.let { "verify ${formatMs(it)}" },
  ).joinToString(" · ").ifEmpty { "total ${formatMs(totalMs)}" }

  fun toJson(): JsonObject = buildJsonObject {
    put("totalMs", totalMs)
    gradleMs?.let { put("gradleMs", it) }
    buildMs?.let { put("buildMs", it) }
    pushMs?.let { put("pushMs", it) }
    settleMs?.let { put("settleMs", it) }
    verifyMs?.let { put("verifyMs", it) }
  }

  companion object {
    /**
     * `build` is Gradle's start to the reload task's start (configuration plus compile); `push` and `settle`
     * are the task's own stages. Anything unmeasured stays null rather than guessed.
     */
    fun of(totalMs: Long, gradle: GradleRun?, stages: Map<String, Long>, tasks: List<String>, verifyMs: Long?): Timing {
      val taskStart = stages["start"] ?: tasks.mapNotNull { gradle?.taskStarts?.get(it) }.minOrNull()
      val build = if (gradle != null && taskStart != null) (taskStart - gradle.startedAtMs).takeIf { it >= 0 } else null
      return Timing(totalMs, gradle?.elapsedMs, build, stages["push"], stages["settle"], verifyMs)
    }
  }
}
