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

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.skydoves.compose.hotswan.bridge.IosReloadHealthClient
import com.skydoves.compose.hotswan.device.DeviceBridge
import com.skydoves.compose.hotswan.device.ProcessWaitOutcome
import com.skydoves.compose.hotswan.device.awaitProcessOrCancel
import com.skydoves.compose.hotswan.device.runCommandBounded
import com.skydoves.compose.hotswan.device.startGradleBuild
import com.skydoves.compose.hotswan.receipt.readReloadReceipt
import com.skydoves.compose.hotswan.receipt.reloadResultFromReceipt
import com.skydoves.compose.hotswan.analyzer.SkipManifestReader
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * IDE-side hot-reload driver.
 *
 * Shared by [HotReloadAction] (manual trigger) and [HotSwanService] (reload on save). It resolves the
 * Gradle module(s) that own the changed files (the ones applying the `interpreter-compiler` plugin) and
 * runs `./gradlew :<module>:hotReload<Variant>` for each. That task recompiles, re-extracts
 * `build/hotswan-v2/interp{,-coroutine}/<variant>/`, and sends the bytecode plus `@FunctionKeyMeta`
 * group keys to the device's `HotSwanV2Server` on [HotSwanSettings.v2HotReloadPort], after an
 * `adb forward tcp:<port> tcp:<port>`. No JVMTI redefinition, no `Activity.recreate()`, no DEX merge.
 */
@Service(Service.Level.PROJECT)
class HotReloadService(private val project: Project) {

  /**
   * Per-module cache of the variant recovered from Gradle's "ambiguous task" candidates, keyed by Gradle
   * module path (`:app`) with the full `hotReload<Variant>` suffix as value (`DemoDebug`).
   *
   * Product flavors declared in a convention plugin are invisible to the IDE's text scan, so the first
   * reload runs the ambiguous `:app:hotReloadDebug` and recovers from Gradle's candidate list. Remembering
   * the answer lets later reloads skip that failed round trip.
   *
   * Persisted in [VariantMemoStore], because re-detecting costs a full Gradle configuration phase after
   * every IDE restart. A remembered task that Gradle can no longer find is dropped
   * ([hotReloadTaskMissingInOutput]) and re-learned, and a remembered variant is announced once per
   * session ([rememberedVariantNotice]). An explicit `Settings → Build Variant` override bypasses it.
   */
  private val resolvedSuffixCache: MutableMap<String, String>
    get() = VariantMemoStore.getInstance(project).learnedVariants

  /**
   * Modules whose remembered variant has already been announced this session: [rememberedVariantNotice]
   * is worth one line when a reload starts using a memo, not one line per save.
   */
  private val announcedVariantMemos: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /**
   * Per-session counter for the iOS simulator reload leg. Each warm-restart reload gets a unique,
   * all-lowercase `hotswanreload<tag><N>` base name (passed as `-PhotswanIosBaseName`), so every
   * Kotlin/Native dynamic framework can be `dlopen`ed without colliding with one already loaded. Only the
   * phase-2 full link-and-copy fallback consumes a name; the phase-1 link-free leg links no framework.
   *
   * The counter alone is not unique: the app process outlives this service, and its reload container
   * remembers every base name it has loaded and silently drops a repeat. [newIosReloadSessionTag]
   * supplies a per-session salt and [iosReloadBaseName] combines the two.
   */
  private val iosReloadCounter: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(0)

  /** This service instance's salt, see [newIosReloadSessionTag]. */
  private val iosReloadSessionTag: String = newIosReloadSessionTag()

  /** The next never-before-used `-PhotswanIosBaseName` value. */
  private fun nextIosReloadBaseName(): String =
    iosReloadBaseName(iosReloadSessionTag, iosReloadCounter.incrementAndGet())

  /**
   * In-memory `UDID → auto-detected app bundle id` cache backing [resolveIosBundleId], used by the literal
   * fast path when the Settings bundle id field is left empty (as the Gradle side,
   * `HotReloadIosTask.autodetectBundleIdOrNull`, also allows).
   *
   * Discovery spawns `xcrun simctl listapps` (hundreds of ms) and the fast path runs on every save, so each
   * UDID is enumerated at most once per IDE session while the answer keeps working. Negative results are not
   * cached: the app may be launched a moment later. [shouldInvalidateIosBundleIdCache] drops an entry when a
   * push to a discovered id fails, so a reinstall under a different id recovers on the next save.
   * Session-scoped, never persisted.
   */
  private val iosBundleIdCache: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

  /**
   * Per-module session memo for the optimistic iOS arm64 task probe, keyed by Gradle module path
   * (`:shared`): `true` = `hotswanReloadIosSimulatorArm64` exists (a Gradle invocation containing it built
   * its task graph), `false` = Gradle reported exactly that task path as not found
   * ([iosArm64TaskNotFoundInOutput]), absent = not probed yet.
   *
   * [declaresIosX64SimulatorOnly] is a text scan, and a user-defined helper such as
   * `fun KotlinMultiplatformExtension.ios() { iosSimulatorArm64() }` (a common shape since Kotlin 2.0
   * removed the `ios()` preset) matches its `ios(` pattern while declaring the arm64 target out of sight.
   * So when the scan says x64-only but the module plausibly applies KMP, the leg attempts the arm64 task
   * and lets Gradle decide ([iosX64OnlyLegAction]). This memo caches that answer, so a genuinely x64-only
   * module fails at most once per IDE session. A project reopen probes again, which also picks up an
   * edited build script.
   */
  private val iosArm64ProbeCache: MutableMap<String, Boolean> = java.util.concurrent.ConcurrentHashMap()

  /**
   * Outcome of one reload request.
   *
   * @property ok `true` when at least one class was applied (fully or partially), or for any non-reload
   *   success.
   * @property nothingApplied `true` when the push reached the server but every class was skipped as an
   *   R class (`reloadedCount == 0` with `skippedRClasses` non-empty), so the edit did not take effect.
   *   `ok` is `false` and the message asks for a reinstall instead of reporting a generic failure.
   * @property restartRequired `true` when an incompatible class change latched `RESTART_REQUIRED` and the
   *   app was relaunched via adb. This is not a hot reload and state is not preserved; `ok` is `false`
   *   and the message carries the reason.
   */
  data class Result(
    val ok: Boolean,
    val reloadedCount: Int?,
    val message: String,
    val nothingApplied: Boolean = false,
    val restartRequired: Boolean = false,
    val iosFastMissed: Boolean = false,
    val partial: Boolean = false,
    val legSkipped: Boolean = false,
    /** The literal path's decline reason when it deliberately pushed nothing, else null. */
    val literalDecline: String? = null,
  )

  /** Resolve changed files → distinct enabled Gradle module paths, then run the hot-reload task(s). */
  fun runForFiles(changedFiles: List<String>, log: (String) -> Unit): Result {
    val settings = HotSwanSettings.getInstance(project)
    val explicit = settings.v2GradleModulePath.trim()
    // A Desktop-only reload resolves the module from the changed file: `hotswanReloadJvmMain` lives on the
    // KMP module declaring `jvm()` (e.g. `:app:shared`), while the `v2GradleModulePath` override and the
    // app-module aggregation are Android concepts that would point at a module without that task.
    val plan = planReloadTargets(liveSelectedSerials(settings))
    val desktopOnly = plan.includeDesktop && !plan.includeAndroid
    val modules = when {
      explicit.isNotEmpty() && !desktopOnly -> setOf(explicit)
      // Neither Android nor a Desktop-only reload: nothing reads these modules, so nothing may ask Gradle for them.
      !plan.includeAndroid && !desktopOnly -> emptySet()
      else -> routeChangedFiles(changedFiles, preferOwningModule = desktopOnly, log)
    }
    // The Desktop leg always resolves the changed file's own `jvm()` module. With Android and Desktop both
    // selected, `modules` above is the Android app module (`:app:androidApp`), which has no
    // `hotswanReloadJvmMain` task.
    val desktopModules = if (!plan.includeDesktop) {
      emptySet()
    } else {
      routeChangedFiles(changedFiles, preferOwningModule = true, log)
    }
    // Same for the iOS leg: `hotswanReloadIosSimulatorArm64` lives on the changed file's own KMP module (the
    // one declaring `iosSimulatorArm64()`, e.g. `:shared`), not on the Android app module.
    val iosModules = if (!plan.includeIos) {
      emptySet()
    } else {
      routeChangedFiles(changedFiles, preferOwningModule = true, log)
    }
    if (modules.isEmpty() && desktopModules.isEmpty() && iosModules.isEmpty()) {
      return Result(false, null, noReloadModuleMessage(desktopOnly))
    }
    lastRefusedEdits = null
    val result = run(modules, desktopModules, iosModules, changedFiles, log)
    // Not gated on `result.ok`: a reload that applied nothing because the edited file held only a refused
    // class is also `ok = false`, and that is exactly when the explanation is needed.
    reportRefusedClasses(changedFiles, log)
    return result
  }

  /**
   * The refused declarations the last reload's build said the edit changed ([SkipManifestReader.refusedEditsIn]), or
   * `null` when it said nothing (an older Gradle plugin, or no Gradle build ran).
   */
  @Volatile private var lastRefusedEdits: Set<String>? = null

  /**
   * Logs which classes in [changedFiles] the compiler plugin left non-reloadable. `ClassSplitter` keeps a
   * class native for several reasons, most often `VIEW_RECEIVER_SUBTYPE` (a class extending a framework type
   * such as `Activity`, `ViewModel`, `Fragment` or `View`), and reports it as a compiler line that the
   * `-q` this service always passes ([invokeGradleHotReload]) drops. Without this notice an edit to such a
   * class would silently not apply behind a successful `reloaded (N)`.
   *
   * Runs after the build: [SkipManifestReader] answers only when the manifest's `sourceHash` matches the
   * text on disk now, so UP-TO-DATE and FROM-CACHE compiles are reported correctly and anything stale
   * yields `null`. A save landing between compile start and manifest write can produce one stale line,
   * which the build it triggers corrects. Only files the user changed are considered, read from disk
   * because that is what kotlinc hashed.
   */
  private fun reportRefusedClasses(changedFiles: List<String>, log: (String) -> Unit) {
    runCatching {
      // Named only when the build said the edit changed them; the rest of a changed file's refusals were not edited.
      val notice = SkipManifestReader.refusalNoticeFor(changedFiles, only = lastRefusedEdits) { path ->
        val f = File(path)
        if (f.isFile) f.readText() else null
      }
      if (notice != null) log(notice)
    }.onFailure { t ->
      // A diagnostic must never break a reload, but its own failure must not vanish silently either.
      // This reports a throw, not `refusalNoticeFor`'s `null` ("nothing can be proven").
      log("hotswan: could not check for refused declarations (${t::class.simpleName}: ${t.message})")
    }
  }

  /**
   * Runs `:<module>:hotReload<Variant>` (Android) and/or `:<module>:hotswanReloadJvmMain` (Desktop) for
   * each module in a single Gradle invocation. [desktopModuleGradlePaths] is the Desktop leg's module set
   * (the changed file's own `jvm()` module), which differs from [moduleGradlePaths] (the Android app
   * module) when both targets are selected; it defaults to [moduleGradlePaths] for Android-only callers.
   */
  fun run(
    moduleGradlePaths: Collection<String>,
    desktopModuleGradlePaths: Collection<String> = moduleGradlePaths,
    iosModuleGradlePaths: Collection<String> = emptyList(),
    // The changed files this reload is for. Read only by the iOS phase-1 pre-gate
    // ([evaluateIosPhase1PreGate]) to skip a link-free fast leg that cannot succeed; empty keeps the
    // two-phase flow unchanged.
    changedFiles: Collection<String> = emptyList(),
    log: (String) -> Unit,
  ): Result {
    // The iOS structural reload's clock. `prep` runs from here to the first Gradle launch.
    val tReloadStart = System.nanoTime()
    val basePath = project.basePath ?: return Result(false, null, "project has no base path")
    val settings = HotSwanSettings.getInstance(project)
    // Build-type fallback when no explicit `buildVariant` is configured. The
    // configured value (which may include a flavor, e.g. `prodDebug`) is passed
    // through `resolveHotReloadTaskSuffix` so it stays the authoritative override.
    val buildTypeCap = "debug".replaceFirstChar { it.uppercase() }
    val port = settings.v2HotReloadPort

    // Reload targets come from the tool-window device selection, which lists a "desktop" pseudo-device next
    // to the adb devices. Android runs unless the selection is Desktop-only; Desktop
    // (`:<module>:hotswanReloadJvmMain`, no adb) runs whenever selected, and both run in one Gradle
    // invocation. An empty selection means Android only.
    val liveSerials = liveSelectedSerials(settings)
    val plan = planReloadTargets(liveSerials)
    val allTasks = mutableListOf<String>()
    // Android modules whose task name came from the persisted variant memo or the pre-Gradle probe rather
    // than the build script, so [forgetUnbuildableRememberedVariants] can drop exactly those entries if
    // Gradle says the task does not exist.
    val memoisedModules = mutableListOf<String>()

    // Android leg: flavor-aware `hotReload<Variant>` plus adb forward.
    //
    // AGP modules (and KMP with `androidTarget()`) name compilations after AGP variants, so the plugin
    // registers `hotReload<Variant>`: `hotReloadDebug` without product flavors, but only
    // `hotReloadDevDebug` / `hotReloadProdDebug` when flavors `dev` and `prod` exist (a bare
    // `hotReloadDebug` is then ambiguous). AGP-KMP's `androidLibrary { }` names its only Android
    // compilation `main` (`hotReloadMain`). [resolveHotReloadTaskSuffix] decides all cases, including the
    // explicit `buildVariant` override, and turns an undecidable multi-flavor module into an actionable
    // error instead of an ambiguous Gradle failure.
    if (plan.includeAndroid) {
      // Pre-Gradle variant probe ([probeVariantSuffix] / [resolveVariantFromDeviceAndDisk]): intersects AGP's
      // `output-metadata.json` files (`applicationId` ↔ `variantName`) with HotSwan's own
      // `build/hotswan-v2/interp/<variant>/` and runs one bounded `pidof` per surviving candidate. It costs
      // milliseconds, against a full Gradle configuration phase for a wrong task name.
      //
      // Skipped when `Settings → Build Variant` is set: that field is authoritative.
      //
      // Probed per module, never once per batch: a batch can hold two Android application modules (for
      // example a flavored `:app` and an unflavored catalog app), and one shared suffix would name a task
      // that does not exist on the other.
      val androidSerials = if (settings.buildVariant.isBlank()) androidSerialsIn(liveSerials) else emptyList()
      val resolved = moduleGradlePaths.map { modulePath ->
        // A variant learned earlier (persisted memo) skips the failed ambiguous round trip; for the common
        // unflavored module this is a single map miss. An explicit `Settings → buildVariant` bypasses it.
        val cached = if (settings.buildVariant.isBlank()) resolvedSuffixCache[modulePath] else null
        val probedSuffix: String? =
          if (settings.buildVariant.isBlank()) probeVariantSuffix(modulePath, androidSerials) else null
        // The build script's own answer, computed lazily: with no probe result in hand, a memo hit reads no
        // build script. One read per module; [scriptIsAgpKmpLibrary] reuses the text already read.
        val scanned: HotReloadTaskSuffix by lazy(LazyThreadSafetyMode.NONE) {
          val buildScriptText = readModuleBuildScript(modulePath).orEmpty()
          resolveHotReloadTaskSuffix(
            buildScriptText = buildScriptText,
            isAgpKmpLibrary = scriptIsAgpKmpLibrary(buildScriptText),
            explicitVariant = settings.buildVariant,
            buildTypeCap = buildTypeCap,
            modulePath = modulePath,
          )
        }
        when {
          // Precedence: `settings.buildVariant` > probe > memo > text scan. The probe must outrank the memo,
          // because the memo records history and the probe what is running now. After the developer
          // switches the flavor they run, the memo still names a task that exists, so its self-heal never
          // fires, and the runtime's `expectedApplicationIds` (the union over all variants) cannot reject
          // the push either: an edit that only the running variant compiles would silently never land.
          //
          // Applied only where the build script yields a bare build type (the `flavors.isEmpty()` branch of
          // [resolveHotReloadTaskSuffix], i.e. flavors hidden in a convention plugin). An AGP-KMP library's
          // `Main` and a correct flavored scan never equal `Resolved(buildTypeCap)`.
          probedSuffix != null && scanned == HotReloadTaskSuffix.Resolved(buildTypeCap) -> {
            // The probe overwrites the memo entry, and the module is recorded in `memoisedModules` so a
            // "task not found" forgets what the probe just wrote.
            resolvedSuffixCache[modulePath] = probedSuffix
            memoisedModules += modulePath
            if (announcedVariantMemos.add(modulePath)) log(probedVariantNotice(modulePath, probedSuffix))
            modulePath to HotReloadTaskSuffix.Resolved(probedSuffix)
          }
          cached != null -> {
            // The memo outlives the IDE session, so it must be visible and droppable: record the module so a
            // "task not found" can forget it, and announce the remembered name once per session.
            memoisedModules += modulePath
            if (announcedVariantMemos.add(modulePath)) log(rememberedVariantNotice(modulePath, cached))
            modulePath to HotReloadTaskSuffix.Resolved(cached)
          }
          else -> modulePath to scanned
        }
      }
      (resolved.firstOrNull { it.second is HotReloadTaskSuffix.Ambiguous }?.second
        as? HotReloadTaskSuffix.Ambiguous)?.let {
        return Result(false, null, it.message)
      }
      allTasks += resolved.map { (modulePath, suffix) ->
        "$modulePath:hotReload${(suffix as HotReloadTaskSuffix.Resolved).suffix}"
      }
      adbForward(port, settings, log)
    }

    // Desktop leg: namespaced push, no adb (the server runs in-process on 127.0.0.1). The task is resolved
    // per module from its `jvm("<name>")` target (`jvm()` ⇒ `hotswanReloadJvmMain`, `jvm("desktop")` ⇒
    // `hotswanReloadDesktopMain`, matching the plugin's `hotswanReload<TargetNameCap>Main`). A module with
    // no `jvm()` target (such as the Android app module) has no such task and is skipped.
    val droppedDesktopModules = mutableListOf<String>()
    // Dropped modules that are provably Android-only (an AGP plugin, no jvm target): the desktop app holds
    // none of their code, so their skip is informational rather than a stale warning. See
    // [isAndroidOnlyModuleScript].
    val androidOnlyDroppedModules = mutableListOf<String>()
    val desktopTasks: List<String> = if (plan.includeDesktop) {
      desktopModuleGradlePaths.mapNotNull { modulePath ->
        val buildScript = readModuleBuildScript(modulePath).orEmpty()
        // When the module's own script names no `jvm(…)` target, ask the build's convention sources, where
        // multi-module KMP projects usually declare it. See [conventionSourcesDesktopReloadTaskSuffix].
        val suffix = resolveDesktopReloadTaskSuffix(buildScript)
          ?: conventionSourcesDesktopReloadTaskSuffix().takeIf { moduleHasCommonMainSourceSet(modulePath) }
        if (suffix == null) {
          droppedDesktopModules += modulePath
          if (isAndroidOnlyModuleScript(buildScript)) androidOnlyDroppedModules += modulePath
          null
        } else {
          "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$suffix"
        }
      }
    } else {
      emptyList()
    }
    // Desktop-leg preflight, decided by [decideDesktopLeg]. Dropped desktop modules, or an empty
    // `desktopModuleGradlePaths` (as [HotReloadAction] passes with no active editor file), must not leave a
    // running desktop app stale behind a green reload. If nothing answers the in-process desktop server
    // there is no app to go stale, so the leg is skipped informationally; otherwise a user who closed the
    // desktop app would see a red on every save. The probe runs only when Desktop is selected, and
    // `affectsOk` applies only to a Desktop-only plan: a desktop note never turns an Android reload red.
    val desktopServerUp = plan.includeDesktop && isDesktopServerReachable(DESKTOP_INTERPRETER_PORT)
    val desktopDecision = decideDesktopLeg(
      plan, desktopTasks.size, droppedDesktopModules, desktopServerUp, androidOnlyDroppedModules,
    )
    if (desktopDecision.logLine.isNotEmpty()) log(desktopDecision.logLine)
    if (plan.includeDesktop && !plan.includeAndroid && !desktopDecision.emitTasks) {
      // Desktop-only reload with nothing to run. A running desktop app we could not route to is stale, so
      // that is an error; a desktop app that is not running is benign and reported green with a note.
      return if (desktopDecision.affectsOk) {
        Result(
          false, null,
          "Desktop is selected and a desktop app IS running, but no changed file belongs to a Kotlin " +
            "module with a detectable `jvm()` (KMP) or `kotlin(\"jvm\")` (plain Compose Desktop) target" +
            (if (droppedDesktopModules.isNotEmpty()) {
              " (checked ${droppedDesktopModules.joinToString(", ")} — a target contributed by a " +
                "convention/precompiled-script plugin isn't visible in the module's own build script; declare " +
                "`jvm()` / `kotlin(\"jvm\")` there or set the Gradle module path)"
            } else {
              ""
            }) +
            " — edit a file in your shared/desktop module, or also select an Android device.",
        )
      } else {
        Result(true, 0, desktopDecision.note)
      }
    }
    if (desktopDecision.emitTasks) allTasks += desktopTasks

    // iOS simulator leg: Kotlin/Native warm restart, no adb (Gradle recompiles the K/N dynamic framework,
    // copies it into the booted simulator and swaps it in with `dlopen`). Like the Desktop leg, the task is
    // resolved per module from the file's own module, so `iosSimulatorArm64()` ⇒
    // `hotswanReloadIosSimulatorArm64`, and a module without a supported simulator target is skipped. A
    // module declaring only the Intel simulator (`iosX64()` / `ios { }`) is skipped with its own log line,
    // because the Gradle plugin registers reload tasks for `iosSimulatorArm64` only. The selected UDIDs, a
    // unique per-reload base name and the optional bundle id are passed as `-P` properties; a blank bundle
    // id is omitted so the task falls back to its own configured value.
    val droppedIosModules = mutableListOf<String>()
    val x64OnlyIosModules = mutableListOf<String>()
    // Modules whose arm64 task is optimistically probed this reload: the x64-only text verdict was
    // overridden because the module plausibly applies KMP. Gradle's answer is recorded into
    // [iosArm64ProbeCache] after the invocation (see [iosX64OnlyLegAction]).
    val probedIosModules = mutableListOf<String>()
    val iosTasks: List<String> = if (plan.includeIos) {
      iosModuleGradlePaths.mapNotNull { modulePath ->
        val buildScript = readModuleBuildScript(modulePath).orEmpty()
        val suffix = resolveIosReloadTaskSuffix(buildScript)
        when {
          suffix != null -> "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$suffix"
          declaresIosX64SimulatorOnly(buildScript) ->
            when (iosX64OnlyLegAction(plausiblyDeclaresKotlinMultiplatform(buildScript), iosArm64ProbeCache[modulePath])) {
              IosX64OnlyLegAction.EMIT ->
                // An earlier reload this session confirmed the arm64 task exists.
                "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX"
              IosX64OnlyLegAction.PROBE -> {
                probedIosModules += modulePath
                log(iosArm64ProbeAttemptLine(modulePath))
                "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX"
              }
              IosX64OnlyLegAction.SKIP -> {
                x64OnlyIosModules += modulePath
                null
              }
            }
          // The scan only read this module's script, but convention plugins declare targets elsewhere.
          // Rather than drop the module (leaving the simulator silently stale), ask Gradle on the same terms
          // as the `ios()` helper probe above.
          iosTargetMayBeHiddenInConventionPlugins(
            moduleHasCommonMainSourceSet = moduleHasCommonMainSourceSet(modulePath),
            conventionSourcesDeclareIosSimulatorTarget = conventionSourcesDeclareIosSimulatorTarget(),
          ) ->
            when (iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = iosArm64ProbeCache[modulePath])) {
              IosX64OnlyLegAction.EMIT ->
                "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX"
              IosX64OnlyLegAction.PROBE -> {
                probedIosModules += modulePath
                log(iosConventionPluginProbeAttemptLine(modulePath))
                "$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX"
              }
              // Gradle already answered "no such task" for this module this session.
              IosX64OnlyLegAction.SKIP -> {
                droppedIosModules += modulePath
                null
              }
            }
          else -> {
            droppedIosModules += modulePath
            null
          }
        }
      }
    } else {
      emptyList()
    }
    // An x64-only module (by text scan) that the probe cannot, or may no longer, rescue gets a one-line skip
    // instead of a task name Gradle would reject: the Gradle plugin registers
    // `hotswanReloadIosSimulatorArm64` only (`InterpreterCompilerGradlePlugin.IOS_SIMULATOR_TARGET_NAMES`).
    // The wording admits the verdict is textual, or a negative Gradle answer cached this session.
    if (plan.includeIos && x64OnlyIosModules.isNotEmpty()) {
      log(iosX64OnlySkipLine(x64OnlyIosModules))
    }
    // iOS reachability preflight, mirroring the Desktop one: a selected but shut-down simulator would fail
    // the reload task and, under `--continue`, turn an otherwise green Android reload partial. The booted
    // list comes from the short-TTL memo the connection poll already fills, so no extra `simctl` spawns.
    val iosBooted = if (plan.includeIos) {
      iosBootedOrAssumeSelected(bootedIosUdidsCachedOrNull(), plan.iosUdids, log)
    } else {
      emptyList()
    }
    // Asked before any Gradle run, only when an iOS leg would run, and only of booted simulators.
    val iosAppNotRunning = if (plan.includeIos && iosTasks.isNotEmpty() && iosAppLivenessEnabled()) {
      plan.iosUdids.filter { it in iosBooted && iosAppNotRunning(it, iosBundleIdFor(it, settings.iosBundleId)) }
    } else {
      emptyList()
    }
    val iosLegDecision = decideIosLeg(plan, iosTasks.size, iosBooted, iosAppNotRunning)
    if (iosLegDecision.logLine.isNotEmpty()) log(iosLegDecision.logLine)
    val iosTasksAfterPreflight = if (iosLegDecision.emitTasks) iosTasks else emptyList()
    // An iOS-only selection with no resolvable simulator module is an actionable error (like the
    // Desktop-only branch); with Android or Desktop co-selected their legs still run. A simulator that is
    // not booted is benign (nothing is stale) and stays the informational skip note below.
    if (plan.includeIos && iosTasks.isEmpty() && !plan.includeAndroid && !plan.includeDesktop) {
      return Result(
        false, null,
        if (x64OnlyIosModules.isNotEmpty()) {
          "iOS simulator is selected, but the build script scan suggests " +
            "${x64OnlyIosModules.joinToString(", ")} declares only " +
            "`iosX64()` / `ios { }` — instant/full reload supports the arm64 simulator: declare " +
            "`iosSimulatorArm64()` in the module's build script to enable the iOS leg."
        } else {
          "iOS simulator is selected, but no changed file belongs to a Kotlin module with a detectable " +
            "iOS-simulator target (`iosSimulatorArm64()`)" +
            (if (droppedIosModules.isNotEmpty()) {
              " (checked ${droppedIosModules.joinToString(", ")})"
            } else {
              ""
            }) +
            " — edit a file in your shared iOS module (commonMain/iosMain), or also select an Android device."
        },
      )
    }
    // With other targets selected, a dropped iOS module gets a warning and a tagged result so a stale
    // simulator is never reported as plain green. An x64-only module gets the arm64-support wording, since
    // it does declare a simulator target, just not one the reload leg can serve.
    val iosSkipNote = if (plan.includeIos && (droppedIosModules.isNotEmpty() || x64OnlyIosModules.isNotEmpty())) {
      if (droppedIosModules.isNotEmpty()) {
        log(
          "WARNING — iOS leg SKIPPED for ${droppedIosModules.joinToString(", ")}: no iOS-simulator target " +
            "(`iosSimulatorArm64()`) detected in the module's build script, so the " +
            "simulator app was NOT reloaded (any Android/Desktop reload still applies).",
        )
      }
      val reasons = buildList {
        if (droppedIosModules.isNotEmpty()) {
          add("${droppedIosModules.joinToString(", ")} — no iOS simulator target detected")
        }
        if (x64OnlyIosModules.isNotEmpty()) {
          add(
            "${x64OnlyIosModules.joinToString(", ")} — build script scan suggests only iosX64; " +
              "instant/full reload supports the arm64 simulator",
          )
        }
      }
      " (⚠ iOS leg skipped: ${reasons.joinToString("; ")})"
    } else {
      ""
    }

    // The full leg links on the module that owns the iOS entry. The fast leg keeps per-module routing (the
    // socket push is per module by design), but the full leg links a dynamic framework the device container
    // must host, and only the entry module's framework carries an entry. See [decideIosFullLegRouting] /
    // [resolveIosEntryModulesIn].
    val iosEntryModulePaths: List<String> = if (iosTasksAfterPreflight.isEmpty()) {
      emptyList()
    } else {
      iosEntryModulesCached(basePath).map { it.gradlePath }
    }
    val iosFullRouting = if (iosTasksAfterPreflight.isEmpty()) {
      IosFullLegRouting(emptyList(), refusal = null, note = null)
    } else {
      decideIosFullLegRouting(
        changedFileModules = iosModuleGradlePaths.toList(),
        entryModules = iosEntryModulePaths,
        explicitEntryModule = settings.iosEntryGradleModulePath,
      )
    }
    iosFullRouting.note?.let(log)
    iosFullRouting.refusal?.let { log("WARNING — $it") }
    // The full task per routed module, in [iosFullLegTask]'s order of authority. A detected entry module
    // whose script names no target is probed the way the fast leg probes a convention-plugin module.
    val iosEntryExplicit = settings.iosEntryGradleModulePath.trim().isNotEmpty()
    val iosFullLegTasks: List<IosFullLegTask> = iosFullRouting.modules.mapNotNull { modulePath ->
      iosFullLegTask(
        modulePath,
        fastTasks = iosTasksAfterPreflight,
        buildScript = readModuleBuildScript(modulePath).orEmpty(),
        explicitEntry = iosEntryExplicit,
        detectedEntry = modulePath in iosEntryModulePaths,
        sessionProbeResult = iosArm64ProbeCache[modulePath],
      )
    }
    val iosFullTasks: List<String> = iosFullLegTasks.map { it.task }
    val iosFullProbedModules: List<String> = iosFullLegTasks.filter { it.probed }.map { it.task.substringBeforeLast(':') }
    // Every way the iOS leg can fail to reload the simulator, as one appended note. Like [desktopDecision]'s
    // note it is append-only and never inverts `ok`; the reload may still be a valid Android/Desktop green.
    val iosLegNote = iosSkipNote +
      (if (iosLegDecision.note.isEmpty()) "" else " (${iosLegDecision.note})") +
      (if (iosFullRouting.refusal == null) "" else " (⚠ iOS full reload NOT run: ${iosFullRouting.refusal})")
    // Which of those components mean a simulator is now stale; only these may set [Result.legSkipped]
    // (amber `partial_reinstall`). A dropped module or a refused full reload does; [IosLegDecision]'s
    // "not booted" does not.
    val iosLegNoteStale = iosSkipNote.isNotEmpty() ||
      iosLegDecision.targetStale ||
      iosFullRouting.refusal != null
    // The first phase runs the link-free `…${suffix}Fast` task (depends only on the iOS simulator main compile, not
    // the K/N link). It pushes an op stream over the socket into the live composition, preserving state. On
    // a socket miss or a stale-gate refusal it logs `hotswan-ios: instant reload unavailable …` and exits 0,
    // and [run] then starts the phase-2 full link-and-copy warm restart. Full task names always end with the
    // target suffix, so appending "Fast" yields the fast task name.
    //
    // Phase-1 pre-gate ([evaluateIosPhase1PreGate]): when the module's sidecar files and the changed files
    // prove the fast leg's gate must refuse this edit (no covered and eligible declaration, no seeded
    // baseline, or no reloadable composable in the changed files), phase 1 runs the full warm-restart task
    // directly with the same tasks and properties, saving one Gradle invocation. A conservative KEEP leaves
    // the two-phase flow unchanged.
    val iosPreGate = if (iosTasksAfterPreflight.isEmpty()) {
      IOS_PRE_GATE_KEEP
    } else {
      // Pass the UDID only when exactly one simulator is selected: the baseline's trust record is per
      // simulator, so with several selected there is no single answer and the stale condition is not
      // evaluated.
      // The install time is resolved lazily and at most once. The pre-gate asks for it only when a baseline
      // seed is in question (a session's first save), so a steady-state reload never spawns `simctl` here.
      // Without it the gate cannot tell a usable seed from one the reload task will refuse.
      val preGateUdid = plan.iosUdids.singleOrNull()
      val preGateBundle = settings.iosBundleId.trim().takeIf { it.isNotEmpty() }
      var installedAtMemo: Long? = null
      var installedAtAsked = false
      // Kill switch: `-Dhotswan.ios.deltaAwarePreGate=false` restores the instant-only rule.
      val deltaAware = java.lang.Boolean.parseBoolean(System.getProperty("hotswan.ios.deltaAwarePreGate", "true"))
      evaluateIosPhase1PreGate(
        File(basePath),
        changedFiles,
        liveImage = if (preGateUdid == null || !deltaAware) {
          null
        } else {
          { resolveIosServerImage(preGateUdid, iosBundleIdFor(preGateUdid, settings.iosBundleId)) }
        },
        udid = preGateUdid,
        installedAtMillis = if (preGateUdid == null || preGateBundle == null) {
          null
        } else {
          {
            if (!installedAtAsked) {
              installedAtAsked = true
              installedAtMemo = runCatching {
                simctlIosInstalledImageMillis(preGateUdid, preGateBundle)
              }.getOrNull()
            }
            installedAtMemo
          }
        },
      )
    }
    val iosTasksFast: List<String> = iosTasksAfterPreflight.map { it + IOS_FAST_RELOAD_TASK_NAME_SUFFIX }
    // When the pre-gate ruled out the fast leg, phase 1 is the full leg, which runs on the entry module. If
    // routing refused it there is nothing to run for iOS: emit no iOS task rather than a fast leg known to
    // refuse, and let [iosLegNote] carry the reason.
    if (iosPreGate.skipPhase1) {
      if (iosFullTasks.isEmpty()) {
        log("hotswan-ios: the full reload is not runnable for this edit — the iOS leg is SKIPPED this reload")
      } else {
        log("hotswan-ios: instant reload not possible for this edit (${iosPreGate.reason}) — running the full reload directly")
        iosFullProbedModules.forEach { log(iosEntryProbeAttemptLine(it)) }
        allTasks += iosFullTasks
      }
    } else {
      if (iosPreGate.viaDeltaTier) log("hotswan-ios: keeping the fast leg for the reload delta (${iosPreGate.reason})")
      allTasks += iosTasksFast
    }

    // `-P` properties for the phase-1 iOS leg. The fast path passes no `-PhotswanIosBaseName`: the fast task
    // links no per-reload framework, so omitting it keeps the task configuration-cache reusable and
    // guarantees the full warm-restart leg cannot trigger in phase 1. The base name is added in the phase-2
    // fallback below, or here when the pre-gate made phase 1 the full warm restart (phase 2 then never
    // fires). All selected `iossim:<UDID>` serials are passed comma-separated so one push reloads every
    // booted simulator; the bundle id is passed only when configured.
    val iosGradleProps: List<String> = if (iosTasksAfterPreflight.isNotEmpty()) {
      buildList {
        if (iosPreGate.skipPhase1 && iosFullTasks.isNotEmpty()) {
          add("-PhotswanIosBaseName=${nextIosReloadBaseName()}")
        }
        if (plan.iosUdids.isNotEmpty()) add(IOS_UDID_GRADLE_PROPERTY_PREFIX + plan.iosUdids.joinToString(","))
        settings.iosBundleId.trim().takeIf { it.isNotEmpty() }?.let { add("-PhotswanIosBundleId=$it") }
      }
    } else {
      emptyList()
    }

    if (allTasks.isEmpty()) {
      // The iOS leg was withheld and nothing else runs: answer with the reason instead of the generic "no
      // reload target selected". As with the Desktop leg, a simulator that is not booted is benign (green
      // with a note, so reload on save stays quiet), while an entry-routing refusal needs action (red).
      // An app that is not running is not benign: nothing reached it, and its next launch runs the
      // installed build without this edit.
      if (plan.includeIos && iosAppNotRunning.isNotEmpty() && !iosLegDecision.emitTasks) {
        return Result(
          false, 0, iosAppNotRunningReason(iosAppNotRunning.joinToString(", ")),
          nothingApplied = true, legSkipped = true,
        )
      }
      if (plan.includeIos && iosLegNote.isNotEmpty()) {
        return iosFullRouting.refusal?.let { Result(false, null, it, legSkipped = true) }
          ?: Result(true, 0, "nothing to reload —$iosLegNote", legSkipped = true)
      }
      // The pre-gate ruled out the instant reload and no full task can be named: say why, with the remedy.
      if (iosPreGate.skipPhase1 && iosFullTasks.isEmpty() && iosTasksAfterPreflight.isNotEmpty()) {
        return Result(
          false, 0, iosFullLegCannotRunReason(iosFullRouting, instantTried = false),
          nothingApplied = true, legSkipped = true,
        )
      }
      return Result(false, null, "no reload target selected")
    }
    log("hot reload → ${allTasks.joinToString(" ")}")

    // Legs are independent across Android, Desktop and iOS. A leg that resolved no tasks does not count:
    // `moduleGradlePaths` can be empty even with `plan.includeAndroid` (a shared-module edit that resolves
    // only to a desktop or iOS module), and the preflight may have skipped the desktop leg. More than one
    // real leg means `--continue`, so one leg's failure neither aborts the others nor hides what applied
    // (the outcome parser reconciles the mixed result); an iOS leg gets the longer K/N link timeout.
    val androidLegHasTasks = plan.includeAndroid && moduleGradlePaths.isNotEmpty()
    val desktopLegHasTasks = desktopDecision.emitTasks && desktopTasks.isNotEmpty()
    // Whether iOS is part of this invocation, after the reachability preflight and, on the pre-gate's
    // full-leg path, after an entry-module routing refusal. A withheld leg must not drive `--continue`,
    // the iOS timeout or the iOS outcome parser.
    val iosInvolved = if (iosPreGate.skipPhase1) iosFullTasks.isNotEmpty() else iosTasksFast.isNotEmpty()
    val multiLeg = isMultiLegInvocation(androidLegHasTasks, desktopLegHasTasks, iosInvolved)

    // End of `prep`: everything above is IDE work (leg routing, booted-simulator enumeration, build-script
    // scans, entry-module routing, the phase-1 pre-gate); the next statement spawns Gradle.
    val tPrep = System.nanoTime()
    // The first invocation's observation, written once by the sink below and read after the call.
    var firstStages: IosStageTiming? = null
    var firstLaunchedAtUnixMs = 0L
    // The phase-1 output [iosInterpretedFiles] learns the route from; recorded below, never inside the observer.
    var firstIosOutput: String? = null
    // A resident save first, on an iOS-only reload the user opted into. Its result stands when it applied,
    // when its own instant leg missed (the full reload below then runs, as for the Fast leg) or when the
    // user cancelled it; anything else hands the save to phase 1 unchanged, so the resident path can cost
    // a save one Gradle invocation but never the save itself.
    var residentResult: Result? = null
    if (iosResidentFirst(
        optedIn = settings.iosResidentSaves,
        unsupported = iosResidentUnsupported,
        preGateSkipsPhase1 = iosPreGate.skipPhase1,
        iosFastTasks = iosTasksFast,
        otherLegs = androidLegHasTasks || desktopLegHasTasks,
        deltaTierLatched = settings.iosResidentSaves &&
          iosResidentLatch.latched { iosOldestLaunchStamp(plan.iosUdids, settings.iosBundleId.trim()) },
      )
    ) {
      var residentOutput: String? = null
      val attempt = invokeGradleHotReload(
        iosTasksAfterPreflight.map { it + IOS_RESIDENT_RELOAD_TASK_NAME_SUFFIX }, basePath, settings, log,
        iosGradleProps + IOS_RESIDENT_GRADLE_PROPERTY,
        multiLeg = false,
        iosInvolved = true,
        androidInvolved = false,
        desktopInvolved = false,
        observeIosRun = { launchedAtUnixMs, output ->
          residentOutput = output
          firstLaunchedAtUnixMs = launchedAtUnixMs
          firstStages = parseIosStageTiming(output)
          firstIosOutput = output
        },
      )
      when (val decision = iosResidentDecision(attempt.ok, attempt.iosFastMissed, residentOutput, attempt.message)) {
        IosResidentDecision.Took -> residentResult = attempt
        is IosResidentDecision.Fallback ->
          log("hotswan-ios: resident save not taken (${decision.reason}); running the instant reload instead")
        IosResidentDecision.Unsupported -> {
          iosResidentUnsupported = true
          log("hotswan-ios: this project's HotSwan Gradle plugin has no resident reload task; resident saves are off until the IDE restarts")
        }
      }
      // A save handed to phase 1 is observed there; an attempt that did not stand must not speak for it if
      // phase 1 cannot (the save is then marked unobserved, the direction that never goes stale).
      if (residentResult == null) {
        firstLaunchedAtUnixMs = 0L
        firstStages = null
        firstIosOutput = null
      }
    }
    // First phase: the Android/Desktop legs plus the iOS link-free `…Fast` leg in one Gradle invocation (same
    // `--continue` multi-leg path and timeout), without `-PhotswanIosBaseName`.
    val firstResult = residentResult ?: invokeGradleHotReload(
      allTasks, basePath, settings, log, iosGradleProps,
      multiLeg = multiLeg,
      iosInvolved = iosInvolved,
      androidInvolved = androidLegHasTasks,
      desktopInvolved = desktopLegHasTasks,
      // Guarded here as well as in `logIosReloadTiming`, so an Android-only or Desktop-only save does not
      // scan the Gradle output for a marker no iOS leg could have written.
      observeIosRun = { launchedAtUnixMs, output ->
        if (iosInvolved) {
          firstLaunchedAtUnixMs = launchedAtUnixMs
          firstStages = parseIosStageTiming(output)
          firstIosOutput = output
        }
      },
    )
    // Ambiguous-variant recovery. Product flavors declared only in a precompiled convention plugin are
    // invisible to [parseProductFlavors], so the IDE asks for `:app:hotReloadDebug` and Gradle answers
    // `task 'hotReloadDebug' is ambiguous … Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'`.
    // Gradle cannot run on every keystroke to enumerate those flavors, but its failure hands over the
    // authoritative candidate list, which is matched against the variant running on the device. Android
    // only; the unambiguous Desktop and iOS tasks are re-run with it so a simultaneous reload does not
    // leave those apps stale behind a recovered Android success.
    //
    // Leg notes are applied at the return points only, so the recovery gate sees the raw Gradle result
    // (`!ok && reloadedCount == null`). A desktop note may turn a Desktop-only result non-green
    // ([DesktopLegDecision.affectsOk]): a running desktop app that was not touched is stale. A reload that
    // ran an Android or iOS leg is never inverted by a desktop note, and the iOS skip note is append-only
    // too. Notes that report a stale target also set the structured [Result.legSkipped] bit, so the MCP
    // surface never reports `health:"applied"` for a stale target. The rule lives in [applyLegNotes].
    fun Result.withLegNotes(): Result =
      applyLegNotes(this, plan, desktopDecision, iosLegNote, iosLegNoteStale)
    // The effective phase-1 result: `firstResult`, or the recovered re-invocation when the Android task
    // name was ambiguous (graph-build failure, so `reloadedCount == null`). The Desktop and iOS legs ride
    // along with their phase-1 properties (the fast task on the default path, the full task when the
    // pre-gate skipped it).
    val iosPhase1Tasks = if (iosPreGate.skipPhase1) iosFullTasks else iosTasksFast
    // If this invocation's Android task came from the persisted memo and Gradle cannot locate it, the
    // remembered variant is stale (a flavor was renamed or removed). Forget it so the next save re-derives
    // it instead of failing the same way forever. This never fires together with recovery: recovery needs
    // ambiguous candidates, and task-not-found output is not ambiguous output (see
    // [hotReloadTaskMissingInOutput]). A forget therefore costs exactly one more save, as
    // [forgottenVariantNotice] tells the user.
    if (plan.includeAndroid && !firstResult.ok && firstResult.reloadedCount == null) {
      forgetUnbuildableRememberedVariants(memoisedModules, firstResult.message, log)
    }
    val phase1: Result = if (plan.includeAndroid && !firstResult.ok && firstResult.reloadedCount == null) {
      recoverFromAmbiguousVariant(
        firstResult,
        if (desktopDecision.emitTasks) desktopTasks else emptyList(),
        iosPhase1Tasks, iosGradleProps, basePath, settings, log,
      ) ?: firstResult
    } else {
      firstResult
    }
    // What this invocation installed as interpreted bodies. The recovery re-invocation is not observed, so
    // when it ran every changed file is marked: that costs a slower literal edit, never a stale screen.
    if (iosInvolved) {
      val observed = firstIosOutput.takeIf { phase1 === firstResult }
      if (observed != null) {
        iosInterpretedFiles.record(changedFiles, observed, System.currentTimeMillis(), com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer::overlaidFiles)
        recordCompiledSources(observed)
        iosResidentLatch.record(observed, System.currentTimeMillis())
        if (iosReloadLandedIn(observed)) noteIosReloadLanded(plan.iosUdids, settings.iosBundleId.trim())
      } else {
        iosInterpretedFiles.markUnobserved(changedFiles, System.currentTimeMillis())
      }
    }
    // End of the first Gradle phase, measured after the ambiguous-variant recovery so `gradle=` covers all of
    // this reload's Gradle time. The recovery's stage marker is not observed, so on that route the stages
    // are absent (under-observed, never misattributed).
    val firstGradleMs = (System.nanoTime() - tPrep) / 1_000_000L
    // The single timing emission point, used by every iOS exit below. `fullLeg` is the phase-2 observation,
    // or null when the fallback did not run (absent, never a zero segment). Logged on success and failure
    // alike, because the slow reloads are the ones that fall back; skipped when there is no iOS leg.
    fun logIosReloadTiming(fullLeg: IosLegTiming?) {
      if (!iosInvolved) return
      log(
        iosReloadTimingLine(
          IosReloadTiming(
            prepMs = (tPrep - tReloadStart) / 1_000_000L,
            first = iosLegTiming(firstGradleMs, firstLaunchedAtUnixMs, firstStages),
            full = fullLeg,
            totalMs = (System.nanoTime() - tReloadStart) / 1_000_000L,
          ),
        ),
      )
    }
    // Record the optimistic probe's outcome so Gradle stays the authority: "task … not found" for a probed
    // module's exact arm64 task path caches the negative, a built task graph caches the positive, and an
    // unrelated failure leaves the memo unset so the next reload probes again. Recorded only when the iOS
    // leg was really in this invocation: a preflight or entry refusal may have withheld the probed task,
    // and Gradle cannot answer for a task it never saw.
    if (iosInvolved) {
      // When the pre-gate made phase 1 the full leg, its entry probes were answered by this invocation too.
      recordIosArm64ProbeOutcomes(probedIosModules + if (iosPreGate.skipPhase1) iosFullProbedModules else emptyList(), phase1, log)
    }
    // A cancelled reload must not start a second Gradle build. The phase-2 fallback is gated on
    // `iosFastMissed`, which a phase 1 that printed "instant reload unavailable" before being stopped can
    // carry; without this check the cancel would kill one build and start the longer one.
    if (reloadWasCancelled(phase1.message)) {
      logIosReloadTiming(null)
      return phase1.withLegNotes()
    }
    // The pre-gate withheld the instant reload and no full task could be named, while another leg ran:
    // that leg's result stands, and the simulator's miss is reported with its remedy. A routing refusal
    // already reaches the result through the leg note.
    if (iosPreGate.skipPhase1 && iosFullTasks.isEmpty() && iosTasksAfterPreflight.isNotEmpty() && iosFullRouting.refusal == null) {
      logIosReloadTiming(null)
      return iosOutcomeWithoutFullLeg(phase1, iosFullLegCannotRunReason(iosFullRouting, instantTried = false)).withLegNotes()
    }
    // Second phase, the full fallback: only when the phase-1 iOS fast leg reported the socket path unavailable
    // (`hotswan-ios: instant reload unavailable …`, exit 0). Runs the full K/N link plus framework copy
    // warm restart as a second, iOS-only invocation (the Android/Desktop legs already applied in phase 1).
    // The per-reload base name is bumped here so each warm restart's framework can be `dlopen`ed. The
    // result is merged with phase 1 via [mergeIosFallback]; every other path returns the phase-1 result.
    //
    // The fallback runs the full task on the entry module, the one whose framework the simulator must
    // host. If the entry could not be resolved unambiguously nothing is safe to run, and the phase-1 result
    // is returned with the refusal appended by [iosLegNote]: an entry-less framework would be delivered
    // and then silently refused on the device.
    if (phase1.iosFastMissed && iosFullTasks.isNotEmpty()) {
      val iosFullProps = buildList {
        add("-PhotswanIosBaseName=${nextIosReloadBaseName()}")
        // Second phase only (guaranteed by `phase1.iosFastMissed`): tells the Gradle side that the fast leg
        // already compiled this module in this save, so leg 2 may reuse leg 1's compiler arguments. Without
        // it the legs differ in `deltaInstallDecls`/`deltaAbsentDecls`, Gradle treats them as different
        // work, and the module is compiled twice per save. A phase-1-direct full leg must not get it (there
        // is no leg-1 klib to reuse, and it would ship a dead install entry), and neither does a full leg
        // after a resident phase 1, which compiled a unit rather than the module.
        if (residentResult == null) add("-PhotswanIosReuseFastCompile=true")
        if (plan.iosUdids.isNotEmpty()) add(IOS_UDID_GRADLE_PROPERTY_PREFIX + plan.iosUdids.joinToString(","))
        settings.iosBundleId.trim().takeIf { it.isNotEmpty() }?.let { add("-PhotswanIosBundleId=$it") }
      }
      log("hotswan-ios: instant reload unavailable — falling back to the full reload (rebuild + refresh)")
      iosFullProbedModules.forEach { log(iosEntryProbeAttemptLine(it)) }
      var fullStages: IosStageTiming? = null
      var fullLaunchedAtUnixMs = 0L
      var fullIosOutput: String? = null
      val tFullStart = System.nanoTime()
      val iosFull = invokeGradleHotReload(
        iosFullTasks, basePath, settings, log, iosFullProps,
        multiLeg = false, iosInvolved = true, androidInvolved = false, desktopInvolved = false,
        observeIosRun = { launchedAtUnixMs, output ->
          fullLaunchedAtUnixMs = launchedAtUnixMs
          fullStages = parseIosStageTiming(output)
          fullIosOutput = output
        },
      )
      fullIosOutput?.let {
        iosInterpretedFiles.record(changedFiles, it, System.currentTimeMillis(), com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer::overlaidFiles)
        recordCompiledSources(it)
        iosResidentLatch.record(it, System.currentTimeMillis())
        if (iosReloadLandedIn(it)) noteIosReloadLanded(plan.iosUdids, settings.iosBundleId.trim())
      }
      recordIosArm64ProbeOutcomes(iosFullProbedModules, iosFull, log)
      logIosReloadTiming(
        iosLegTiming((System.nanoTime() - tFullStart) / 1_000_000L, fullLaunchedAtUnixMs, fullStages),
      )
      return mergeIosFallback(phase1, iosFull).withLegNotes()
    }
    if (phase1.iosFastMissed && iosFullTasks.isEmpty()) {
      log(
        "hotswan-ios: the instant reload missed and the full reload cannot run this reload — the " +
          "simulator was NOT updated (see the reason above).",
      )
      logIosReloadTiming(null)
      return iosOutcomeWithoutFullLeg(phase1, iosFullLegCannotRunReason(iosFullRouting, instantTried = true)).withLegNotes()
    }
    logIosReloadTiming(null)
    return phase1.withLegNotes()
  }

  /**
   * Self-heal for the persisted variant memo: drops the remembered suffix of every module whose remembered
   * task Gradle just reported as missing, and says so ([forgottenVariantNotice]). Matched per module and
   * per task name by [hotReloadTaskMissingInOutput], so another module's missing task, a compile error or
   * an ambiguous name (recovery's own input) forgets nothing. The user recovers by saving again, without
   * having to know the memo exists.
   */
  private fun forgetUnbuildableRememberedVariants(
    memoisedModules: List<String>,
    output: String,
    log: (String) -> Unit,
  ) {
    for (modulePath in memoisedModules.distinct()) {
      val suffix = resolvedSuffixCache[modulePath] ?: continue
      if (!hotReloadTaskMissingInOutput(output, modulePath, suffix)) continue
      resolvedSuffixCache.remove(modulePath)
      announcedVariantMemos.remove(modulePath)
      // Also stop the pre-Gradle probe from producing the same dead name on the next save; the suffix may
      // have come from the probe rather than the memo (see [rejectedProbeSuffixes]).
      rejectedProbeSuffixes += rejectedProbeKey(modulePath, suffix)
      log(forgottenVariantNotice(modulePath, suffix))
    }
  }

  /**
   * Ambiguous-variant recovery (see [run]). Parses Gradle's candidate list, detects the foreground app's
   * `applicationId` on the device, picks the matching variant via [pickCandidateForRunningApp], caches it,
   * and re-invokes Gradle with the recovered task plus the Desktop and iOS tasks.
   *
   * Returns the recovered [Result], or `null` when this is not a recoverable ambiguous failure (the caller
   * keeps the original error). When candidates were found but detection failed, returns an actionable
   * error naming the candidates and the Settings override instead of raw Gradle text. The offending module
   * is taken from the failure text (`ambiguous in project ':app'`), falling back to `:app` only when Gradle
   * names no project.
   */
  private fun recoverFromAmbiguousVariant(
    firstResult: Result,
    desktopTasks: List<String>,
    iosTasks: List<String>,
    iosGradleProps: List<String>,
    basePath: String,
    settings: HotSwanSettings,
    log: (String) -> Unit,
  ): Result? {
    val output = firstResult.message
    val candidates = parseAmbiguousHotReloadCandidates(output)
    if (candidates.isEmpty()) return null // not an ambiguous-hotReload failure

    // The module Gradle flagged. If Gradle's phrasing ever drops the project clause, fall back to the
    // common single-module case below.
    val offendingModule = Regex("ambiguous in project '(:[^']*)'")
      .find(output)?.groupValues?.get(1)
    val buildTypeCap = settings.buildVariant.trim()
      .ifEmpty { "debug" }
      .let { bt ->
        // Honor an explicit build type in the setting if present; otherwise
        // hot reload is the Debug workflow.
        when {
          bt.endsWith("release", ignoreCase = true) -> "Release"
          else -> "Debug"
        }
      }

    val appId = detectForegroundPackage(settings, log)
    if (appId == null) {
      log("running-app variant auto-detection: no foreground app detected on the target device")
      return Result(
        false, null,
        "hot-reload variant is ambiguous — Gradle reports candidates: " +
          candidates.joinToString(", ") + ". Couldn't auto-detect the running " +
          "variant (no app foreground on the target device, or no device " +
          "selected). Launch the app on the device and reload, or set " +
          "Settings → Tools → Compose HotSwan → 'Build variant' to one of: " +
          candidates.joinToString(", ") { it.removePrefix("hotReload") } + ".",
      )
    }

    val picked = pickCandidateForRunningApp(candidates, appId, buildTypeCap)
    if (picked == null) {
      log("running-app variant auto-detection: no unique candidate matched running app $appId")
      return Result(
        false, null,
        "hot-reload variant is ambiguous — Gradle candidates: " +
          candidates.joinToString(", ") + ". The running app '$appId' did not " +
          "uniquely match one variant (ambiguous or no overlap). Set Settings " +
          "→ Tools → Compose HotSwan → 'Build variant' to one of: " +
          candidates.joinToString(", ") { it.removePrefix("hotReload") } + ".",
      )
    }

    val pickedSuffix = picked.removePrefix("hotReload")
    log("auto-detected variant '$picked' from running app $appId")

    val originalTasks = Regex("running: ([^\\n]*)")
    // The original task list is not available here, so only the recovered task for the offending module is
    // re-invoked (plus the Desktop and iOS legs). That covers a single flavored module and a multi-module
    // reload where only one module is flavored.
    val moduleToCache = offendingModule ?: run {
      // No project clause: assume the common single-module `:app`.
      ":app"
    }
    resolvedSuffixCache[moduleToCache] = pickedSuffix
    val recoveredTask = "$moduleToCache:hotReload$pickedSuffix"
    // Re-append the unambiguous Desktop and iOS legs so a simultaneous reload recovers all of them (the iOS
    // `-P` properties ride along on the same invocation).
    val recoveredTasks = listOf(recoveredTask) + desktopTasks + iosTasks
    log("running (recovered): ${recoveredTasks.joinToString(" ")}")
    // Same multi-leg flags as [run]: the re-invocation runs the same legs, so it needs the same
    // `--continue`, partial reconciliation and iOS timeout. Recovery always involves Android.
    val recDesktopLeg = desktopTasks.isNotEmpty()
    val recIosInvolved = iosTasks.isNotEmpty()
    val result = invokeGradleHotReload(
      recoveredTasks, basePath, settings, log, iosGradleProps,
      multiLeg = isMultiLegInvocation(androidLegHasTasks = true, desktopLegHasTasks = recDesktopLeg, iosLegHasTasks = recIosInvolved),
      iosInvolved = recIosInvolved,
      androidInvolved = true,
      desktopInvolved = recDesktopLeg,
    )
    if (!result.ok && result.reloadedCount == null &&
      parseAmbiguousHotReloadCandidates(result.message).isNotEmpty()
    ) {
      // Still ambiguous despite a fully qualified candidate: drop the bad cache entry and surface the error
      // rather than loop.
      resolvedSuffixCache.remove(moduleToCache)
      return result
    }
    return result
  }

  /**
   * Records the optimistic arm64 probe's outcome into [iosArm64ProbeCache] for each module whose x64-only
   * text verdict was overridden this reload ([IosX64OnlyLegAction.PROBE]):
   *
   *  - Gradle reported "task … not found" for exactly that module's arm64 task path
   *    ([iosArm64TaskNotFoundInOutput] over the result message, which carries Gradle's
   *    `* What went wrong:` body): cache the negative and log it; later reloads skip the module via
   *    [iosX64OnlySkipLine].
   *  - The task graph was built (`ok`, or any non-null `reloadedCount`, since a graph-build failure always
   *    leaves the count null): cache the positive.
   *  - Anything else (an earlier compile error, a timeout, a synthetic recovery error) says nothing about
   *    the task: leave the memo unset so the next reload probes again.
   */
  private fun recordIosArm64ProbeOutcomes(probedModules: List<String>, result: Result, log: (String) -> Unit) {
    for (modulePath in probedModules) {
      when {
        iosArm64TaskNotFoundInOutput(result.message, modulePath) -> {
          iosArm64ProbeCache[modulePath] = false
          log(iosArm64ProbeNegativeLine(modulePath))
        }
        result.ok || result.reloadedCount != null -> iosArm64ProbeCache[modulePath] = true
      }
    }
  }

  // Cancellation. The reload body is blocking code with no suspension point, so `Job.cancel()` alone cannot
  // stop it: the Gradle or Kotlin/Native build would keep running behind a UI that says WATCHING, and the
  // next save would be admitted onto the same incremental-compile caches. The child process is therefore
  // tracked so a cancel can reach it, and the wait is polled so the reload thread notices the cancel; see
  // [awaitProcessOrCancel] for the SIGTERM-then-SIGKILL escalation.

  /** Tracks the running Gradle child so a cancel can reach it, even one issued before the spawn; see [GradleChildRegistry]. */
  private val gradleChildren = GradleChildRegistry()

  /** One Gradle build at a time, across every path that starts one; see [GradleBuildPermit]. */
  private val gradleBuildPermit = GradleBuildPermit()

  /**
   * Whether the reload on this thread was cancelled: a session reload's job, or the manual action's
   * progress indicator.
   */
  private fun invocationCancelled(): Boolean =
    ReloadJobOfThread.isCancelled() ||
      runCatching {
        com.intellij.openapi.progress.ProgressManager.getGlobalProgressIndicator()?.isCanceled == true
      }.getOrDefault(false)

  /**
   * Stops the Gradle build this reload is waiting on. Called from `HotSwanService.cancelCurrentReload` and
   * `stop()` on the EDT, so it only signals: `destroy()` sends SIGTERM, which a `gradlew` client treats as
   * "cancel the build" (its shutdown hook tells the daemon, as Ctrl-C does), leaving the daemon idle and
   * reusable. Escalation to SIGKILL after a grace period is the reload thread's job
   * ([awaitProcessOrCancel]), so nothing blocks here.
   *
   * @return true when a live child was signalled, the only case in which the log may claim the cancel
   *   stopped something.
   */
  internal fun cancelActiveGradleInvocation(): Boolean = gradleChildren.cancel()

  /** Register [process] as the child a cancel should reach; see [GradleChildRegistry.register]. */
  private fun registerGradleProcess(process: Process, sessionOwned: Boolean) =
    gradleChildren.register(process, sessionOwned)

  /** Whether a cancel has been requested for exactly [process]. */
  private fun isGradleCancelRequested(process: Process): Boolean = gradleChildren.isCancelRequested(process)


  /**
   * Runs one Gradle hot-reload invocation and turns its output into a [Result]. Shared by [run] and the
   * ambiguous-variant recovery so both use the same flags and output parsing. Decisions live in pure
   * helpers ([routeRestartRequired], [buildRestartResult], [composeReloadResult]); this function is the
   * side-effecting shell (spawn, drain, adb restart, tool-window logging).
   */
  private fun invokeGradleHotReload(
    tasks: List<String>,
    basePath: String,
    settings: HotSwanSettings,
    log: (String) -> Unit,
    extraArgs: List<String> = emptyList(),
    // Set when this invocation spans more than one independent leg (Android/Desktop/iOS): adds
    // `--continue` and enables partial-success reconciliation.
    multiLeg: Boolean = false,
    // Set when an iOS simulator leg is present: its Kotlin/Native link needs a longer timeout, and the
    // outcome and failure reason go through the iOS-aware [parseReloadResult] and
    // [resolveReloadFailureReason]. Deliberately has no default, so a call site that drops this argument
    // fails to compile instead of silently routing iOS reloads through the non-iOS resolver.
    iosInvolved: Boolean,
    // An Android leg runs a task here. Gates the `RESTART_REQUIRED` adb app restart, which is Android-only:
    // a Desktop or iOS-only reload must never force-stop the configured Android package.
    androidInvolved: Boolean = false,
    // A Desktop leg runs here; a `RESTART_REQUIRED` from it needs a manual restart message (a JVM desktop
    // app has no adb to relaunch it with).
    desktopInvolved: Boolean = false,
    // Diagnostic stage-observation sink: receives this process's launch time (the reference for the
    // `hotswan-ios: stages … start=` marker) and the drained stdout. A no-op by default.
    observeIosRun: (launchedAtUnixMs: Long, output: String) -> Unit = { _, _ -> },
  ): Result {
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val gradlew = File(basePath, if (isWindows) "gradlew.bat" else "gradlew")
    if (!gradlew.exists()) return Result(false, null, "Gradle wrapper not found at ${gradlew.path}")
    val command = buildGradleHotReloadCommand(
      gradlewPath = gradlew.absolutePath,
      tasks = tasks,
      multiLeg = multiLeg,
      sessionProjectId = project.basePath,
      extraArgs = extraArgs,
      devicePortArgs = androidDevicePortGradleArgs(androidInvolved, lastAndroidDevicePort),
    )
    // A reload cancelled before its build started does not start one. Checked again at the permit below.
    if (invocationCancelled()) return Result(false, null, GRADLE_NOT_STARTED_MESSAGE)
    log("running: ${tasks.joinToString(" ")}")
    var buildPermit: GradleBuildPermit.Held? = null
    return try {
      val pb = ProcessBuilder(command).directory(File(basePath)).redirectErrorStream(true)
      // Tell Gradle which device this is via ANDROID_SERIAL; see [gradleAndroidSerialOrNull] for why an env
      // var rather than a `-P` (configuration-cache entry), and why it stays unset rather than guessing.
      // Applied before the user's custom env map so an explicit `ANDROID_SERIAL` there still wins.
      if (androidInvolved) {
        runCatching {
          // Through [connectedAndroidSerialsCached], like every pre-Gradle ask: the plan that authorised
          // this leg came from that memo moments ago, and a fresh `adb devices` could export a serial that
          // disagrees with it.
          gradleAndroidSerialOrNull(settings.getSelectedSerials(), connectedAndroidSerialsCached())
        }.getOrNull()?.let { pb.environment()["ANDROID_SERIAL"] = it }
      }
      settings.getCustomEnvMap().forEach { (k, v) -> pb.environment()[k] = v }
      // Pin the Gradle task to the device the IDE targets. With several adb devices the task's `adb` runs
      // without `-s`, so its device-port discovery (`run-as <pkg> cat files/hotswan_v2_port`) falls back to
      // 8601, and since the host forward port is derived from the device port, the task's push would miss
      // the app. A user-set value is respected.
      if (androidInvolved && !settings.getCustomEnvMap().containsKey("ANDROID_SERIAL")) {
        primaryAndroidSerial()?.let { pb.environment()["ANDROID_SERIAL"] = it }
      }
      // Acquired after the adb calls above (which can block without bound), so the permit only ever waits
      // on a child. It also refuses a reload cancelled meanwhile: the last check before the spawn.
      buildPermit = gradleBuildPermit.acquire(::invocationCancelled) {
        log("Waiting for the previous Gradle build to finish before this one starts...")
      } ?: return Result(false, null, GRADLE_NOT_STARTED_MESSAGE)
      val process = startGradleBuild(pb, settings.gradleToolingApi, log)
      // From here on a cancel has a child to stop; see [cancelActiveGradleInvocation].
      registerGradleProcess(process, sessionOwned = ReloadJobOfThread.onReloadThread())
      // Freshness gate for the receipt (see [readReloadReceipt]): one written before this moment belongs to
      // an earlier reload. Sampled from the same clock as the file's mtime, right after the launch.
      val gradleLaunchedAtMs = System.currentTimeMillis()
      // Stream stdout line by line on a background thread so a fast leg's result surfaces as soon as it
      // finishes: with `org.gradle.parallel=true` an Android push can apply in a second or two while the
      // iOS Kotlin/Native link runs much longer. Each progress line is echoed as it arrives, and a note is
      // logged when a fast leg applies while another is still running. The full stdout is still collected
      // into `output` for the final outcome parse.
      //
      // Decoded as UTF-8, never the platform default, because the outcome markers contain a non-ASCII dash.
      // Machine-only lines such as the capability handshake are not echoed ([shouldEchoGradleLine]). The leg
      // named in a progress note comes from the task list and simulator count, and only when that
      // attribution is certain, since `hotReload:` is the marker family of both the Android and the Desktop
      // leg (see `ReloadLegPlan.kt`).
      val outputBuf = StringBuilder()
      val legPlan = reloadLegPlan(tasks, iosSimulatorCountFromGradleArgs(extraArgs))
      val legProgress = ReloadLegProgressReader(legPlan) { verdict, stillPending ->
        legProgressLine(verdict, stillPending)?.let(log)
      }
      val reader = Thread {
        readGradleStdout(
          input = process.inputStream,
          accumulate = { line -> synchronized(outputBuf) { outputBuf.append(line).append('\n') } },
          echo = log,
          legProgress = legProgress,
        )
      }.apply { isDaemon = true; start() }
      // An iOS leg links a Kotlin/Native framework (a cold link takes far longer than a warm one, and the
      // per-reload base name defeats the configuration cache), so it gets a longer ceiling; Android and
      // Desktop keep [GRADLE_HOT_RELOAD_TIMEOUT_SECONDS]. The streaming reader never blocks this wait.
      val timeoutSec = if (iosInvolved) 300L else GRADLE_HOT_RELOAD_TIMEOUT_SECONDS
      // Polled rather than one blocking `waitFor(timeoutSec)`, which `Job.cancel()` cannot interrupt;
      // polling makes the cancel observable and the kill makes it effective.
      val waitOutcome = awaitProcessOrCancel(
        process,
        TimeUnit.SECONDS.toMillis(timeoutSec),
        isCancelRequested = { isGradleCancelRequested(process) || invocationCancelled() },
      )
      if (waitOutcome != ProcessWaitOutcome.EXITED) {
        // A cancelled child has already been SIGTERM-ed (and SIGKILL-ed if it ignored that); a timed-out
        // one has not been touched. Either way it must be gone before this returns.
        if (process.isAlive) com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = true)
        // Reap it before releasing the permit, so the next build cannot start alongside it.
        runCatching { process.waitFor(GRADLE_REAP_MS, TimeUnit.MILLISECONDS) }
        buildPermit.release()
        reader.join(2000)
        if (waitOutcome == ProcessWaitOutcome.CANCELLED) return Result(false, null, GRADLE_CANCELLED_MESSAGE)
        // Surface whatever the wedged build printed; a bare "timed out" tells the user nothing.
        val partialTail = gradleProcessTail(synchronized(outputBuf) { outputBuf.toString() })
        return Result(
          false, null,
          "Gradle task timed out after ${timeoutSec}s — the build was killed" +
            (if (partialTail.isNullOrBlank()) "" else "; last output:\n$partialTail"),
        )
      }
      // The child has exited, so the next build may start. What follows (output parsing, an adb restart)
      // is not a build, and the adb part can block without bound.
      buildPermit.release()
      // The join catches output the process printed just before exiting.
      reader.join(3000)
      val output = synchronized(outputBuf) { outputBuf.toString() }
      // Android only: the check runs on the Android leg, so its `0` says nothing about code only a desktop or iOS
      // leg compiled.
      lastRefusedEdits = if (androidInvolved && !desktopInvolved && !iosInvolved) SkipManifestReader.refusedEditsIn(output) else null
      val exit = process.exitValue()
      // Diagnostic only: `output` is drained and `gradleLaunchedAtMs` is the reference the task's `start=`
      // is measured against. A throwing observer must never fail a reload that worked.
      runCatching { observeIosRun(gradleLaunchedAtMs, output) }
      // [selectGradleLinesForToolWindow] decides what reaches the tool window: machine-only lines never do,
      // and the user's own `e:` compile diagnostics do on a failed build. `liveEchoed = true` because the
      // reader thread already echoed every line [shouldEchoGradleLine] accepts; the process has exited,
      // so its stdout is at EOF and the reader drains any remainder. On failure the full stdout also goes
      // to `idea.log` via [buildGradleFailureLogRecord].
      selectGradleLinesForToolWindow(output, buildFailed = exit != 0, basePath = basePath, liveEchoed = true)
        .forEach { log(it) }
      // A durable record for support: idea.log survives the session, the tool window does not. Failures
      // only.
      if (exit != 0) HotSwanPluginLog.gradleFailure(buildGradleFailureLogRecord(tasks, exit, output))
      // iOS-aware failure reason, through the pure [resolveReloadFailureReason] so this call site is tested.
      val why = if (exit != 0) resolveReloadFailureReason(output, exit, basePath, iosInvolved) else ""
      // An incompatible class change (an instrumented class's superclass or interfaces changed, so an
      // in-process swap would corrupt the vtable or field layout) latches `RESTART_REQUIRED` and needs a
      // real process restart. Checked before the outcome parse so a restart is never reported as a reload.
      //
      // [routeRestartRequired] decides which restart, per failure block. The adb restart (force-stop and
      // relaunch of the configured Android package) runs only for a signal attributed to the Android leg:
      // a Desktop-demanded restart in a mixed reload never discards what the Android leg applied, and an
      // Android-demanded one is not lost behind an earlier Desktop failure under `--continue`. iOS failure
      // blocks are unattributed by design, so with iOS involved an unattributed signal never force-stops
      // the Android app. An iOS warm restart absorbs schema changes on its next reload.
      val restartRouting =
        routeRestartRequired(if (exit != 0) why else null, output, androidInvolved, desktopInvolved, iosInvolved)
      val restartAction = restartRouting.action
      if (restartAction != RestartAction.NONE) {
        val reason = restartRouting.reason
        if (restartAction == RestartAction.RESTART_ANDROID_APP) {
          // A real process restart via adb, not `Activity.recreate()`, so the app comes back with fresh,
          // correct state. The reason is shown in the tool-window log.
          log("RESTART_REQUIRED — incompatible class change; restarting the app. reason: $reason")
          performAppRestart(settings, log)
        } else if (restartAction == RestartAction.ASK_USER_TO_RESTART_UNATTRIBUTED) {
          log(
            "RESTART_REQUIRED — incompatible class change, but the Gradle output does not say which leg " +
              "demanded it and this reload included the iOS simulator. NOTHING was force-stopped: " +
              "restart the app you are iterating on to pick the change up. reason: $reason",
          )
        } else {
          log(
            "RESTART_REQUIRED — incompatible class change on the Desktop leg. There is no adb for a JVM " +
              "desktop app: restart it yourself to pick the change up. reason: $reason",
          )
        }
        return buildRestartResult(reason, restartAction, restartRouting.desktopNeedsManualRestart)
      }
      // Reconcile the (possibly multi-leg) stdout into one result via [composeReloadResult]:
      // Android/Desktop-only uses the marker-strict [parseReloadOutcome]; pure iOS uses [parseReloadResult]
      // (iOS tasks print no `hotReload:` markers, so marker strictness would always fail); a mixed
      // invocation computes both verdicts and merges them ([composeMixedLegReloadResult]) so an iOS leg
      // cannot mask an Android marker-silence failure.
      //
      // A machine-readable receipt takes precedence when present. Opt-in
      // ([HotSwanSettings.reloadReceiptEnabled], default off) and absence-tolerant: a missing, stale,
      // corrupt, unknown-schema, leg-less or restart-demanding receipt yields null and the text parsers
      // run. The Gradle command line is unchanged either way. See
      // `com.skydoves.compose.hotswan.receipt.ReloadReceipt`.
      val receipt = readReloadReceipt(File(basePath), settings.reloadReceiptEnabled, gradleLaunchedAtMs)
      val fromReceipt = receipt?.let { reloadResultFromReceipt(it) }
      if (fromReceipt != null) {
        log("reload receipt: schema=${receipt.schema} legs=${receipt.legs.size} — outcome read from the receipt")
        fromReceipt
      } else {
        composeReloadResult(output, exit, why, multiLeg, iosInvolved, androidInvolved, desktopInvolved)
      }
    } catch (ex: Exception) {
      Result(false, null, "failed to run Gradle: ${ex.message}")
    } finally {
      buildPermit?.release()
    }
  }

  /**
   * Best-effort `adb forward tcp:<hostPort> tcp:<devicePort>` for the selected device(s). Returns the
   * primary device's host-local forward port, derived from its device port by [androidLocalForwardPort].
   *
   * - The device port is discovered per app via [discoverDevicePort] (`run-as <pkg> cat
   *   files/hotswan_v2_port`), since several apps on one device bind different ports (8601, 8602, …);
   *   it falls back to the base port. Discovery is a device round trip, so the answer is remembered per
   *   (serial, package) in [devicePortMemo], and each save re-verifies it by asking the app on the other
   *   end who it is ([probePeerPackageName]).
   * - The forward itself is spawned on every save, memo or not: it is a write, not a lookup (see
   *   [spawnAdbForward]).
   * - Serial selection: [HotSwanSettings.getSelectedSerials], else [gradleAndroidSerialOrNull], the same
   *   decision used for the `ANDROID_SERIAL` exported to Gradle, so the IDE's forward and the build agree
   *   on the device. With two or more devices and none selected, adb refuses the bare forward; the failure
   *   then carries the remedy ([adbAmbiguousDeviceRemedyOrEmpty]).
   */
  private fun adbForward(deviceBasePort: Int, settings: HotSwanSettings, log: (String) -> Unit): Int {
    val adb = resolveAdbPath()
    if (adb == null) {
      log(
        "WARNING — couldn't find `adb` (not on PATH, ANDROID_HOME unset, no local.properties sdk.dir). " +
          "Set ANDROID_HOME (or add adb to PATH). The hotReload push will fail until then.",
      )
      return lastAndroidLocalForwardPort
    }
    val pkg = settings.appPackageName.trim()
    // The returned host port is the slot-0 device's forward port, so the caller connects to the port this
    // forward established (never the fixed 8601 an iOS simulator or desktop app may hold). It must come
    // from the discovered ports via [primaryAndroidEndpoint], not from `deviceBasePort`.
    val discoveredDevicePorts = mutableListOf<Int>()
    var primarySession: String? = null
    try {
      // The memo, not a fresh `adb devices`: every caller built its reload plan from the same memo on the
      // previous statement, and a newer list could disagree with the plan and leave the leg without a
      // forward.
      val online = connectedAndroidSerialsCached()
      val selected = settings.getSelectedSerials().filter { it in online }
      val targets: List<String?> = when {
        selected.isNotEmpty() -> selected
        else -> listOf(gradleAndroidSerialOrNull(selected, online))
      }
      // Host and device ports differ on purpose: the host side comes from the reserved range of
      // [androidLocalForwardPort] (8640+), so an Android forward never collides with an iOS simulator
      // bound to 8601.
      for (serial in targets) {
        val memoKey = devicePortMemoKey(serial, pkg)
        // Try the port this (serial, package) answered on before, else the authoritative `run-as cat`. A
        // remembered port is never pushed to until the app behind it confirms it is ours (below).
        val remembered = if (pkg.isEmpty() || memoKey in namelessPeers) null else devicePortMemo[memoKey]
        var devicePort = when {
          remembered != null -> remembered
          pkg.isEmpty() -> deviceBasePort
          else -> discoverAndRememberDevicePort(adb, pkg, serial, memoKey, settings, log)
        }
        var localFwd = androidLocalForwardPort(devicePort)
        spawnAdbForward(adb, serial, localFwd, devicePort, deviceBasePort, log)
        // Admission test: a remembered port proves nothing on its own, so ask the app now behind the host
        // port (which the forward above just pointed at this serial) who it is.
        val heartbeat = if (remembered == null) null else probePeerHeartbeat(localFwd)
        val peer = heartbeat?.let(::heartbeatPackageName)
        // The same reply names the app process, which the literal path's relaunch rule reads.
        if (serial == targets.first() && peerIsExpectedApp(peer, pkg)) primarySession = heartbeat?.let(::heartbeatSessionId)
        if (remembered != null && !peerIsExpectedApp(peer, pkg)) {
          log("remembered device port $remembered is not $pkg's — ${peerRefusalReason(peer, localFwd)}; re-discovering")
          devicePortMemo.remove(memoKey)
          // A runtime that answers but names no app can never admit a memo, so stop using the memo for
          // that pair: later saves take the plain discovery path with no probe and no notice.
          if (peer != null && peer.isEmpty()) namelessPeers += memoKey
          devicePort = discoverAndRememberDevicePort(adb, pkg, serial, memoKey, settings, log)
          localFwd = androidLocalForwardPort(devicePort)
          spawnAdbForward(adb, serial, localFwd, devicePort, deviceBasePort, log)
        }
        // Recorded last and always: the device just reported this port, or the app on it confirmed it is
        // ours. Published regardless of adb's exit code (a refused forward does not move the server, and
        // the Gradle task re-forwards on its own via `forwardPortIfNeeded`), whereas falling back to the
        // base port guarantees a dead host port. [spawnAdbForward] never throws, so nothing in this loop
        // can skip this line, and an unverified memo port is never published.
        discoveredDevicePorts += devicePort
      }
    } catch (e: Exception) {
      log(
        "adb forward failed ($adb — ${e.message}) — the hotReload push will surface a connect error if " +
          "127.0.0.1:${primaryAndroidEndpoint(discoveredDevicePorts, deviceBasePort).hostPort} is unreachable",
      )
    }
    val endpoint = primaryAndroidEndpoint(discoveredDevicePorts, deviceBasePort)
    lastAndroidLocalForwardPort = endpoint.hostPort
    // Publish the discovered device port so [androidDevicePortGradleArgs] can pass it to the Gradle task
    // as `-PhotswanDevicePort`.
    lastAndroidDevicePort = endpoint.devicePort
    lastAndroidSession = primarySession
    return endpoint.hostPort
  }

  /**
   * `adb [-s <serial>] forward tcp:<localFwd> tcp:<devicePort>`, spawned on every save. Not memoised: a
   * forward is a write that makes our routing true, replacing any mapping installed since (another IDE
   * window, another HotSwan app's Gradle `forwardPortIfNeeded`, an adb restart) that would deliver the
   * reload to a different app; checking with `adb forward --list` costs about as much.
   *
   * It also gives [probePeerPackageName] meaning: the probe reads whoever holds `tcp:<localFwd>` right after
   * this call. That is a point-in-time read, not a lock (a concurrent [adbForward], or a later target whose
   * app also bound 8601, can rebind it), but a port answering as another app is never used.
   *
   * Never throws: a failure is logged as this target's outcome and the caller still publishes what it knows.
   */
  private fun spawnAdbForward(
    adb: String,
    serial: String?,
    localFwd: Int,
    devicePort: Int,
    deviceBasePort: Int,
    log: (String) -> Unit,
  ) {
    val cmd = buildList {
      add(adb)
      if (serial != null) { add("-s"); add(serial) }
      add("forward"); add("tcp:$localFwd"); add("tcp:$devicePort")
    }
    runCatching {
      val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(cmd)).redirectErrorStream(true).start()
      val out = p.inputStream.bufferedReader().readText().trim()
      // `exitValue()` throws on a process that outlived the wait, and `adb forward` can outlive it while
      // the adb server cold-starts, so the timeout is its own reported outcome.
      if (!p.waitFor(5, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        log("`adb forward tcp:$localFwd -> tcp:$devicePort` did not finish within 5s — killed" + adbAmbiguousDeviceRemedyOrEmpty(out))
      } else if (p.exitValue() != 0) {
        log(
          "`adb forward` exited ${p.exitValue()}${if (out.isNotEmpty()) " — $out" else ""}" +
            adbAmbiguousDeviceRemedyOrEmpty(out),
        )
      } else {
        log("adb forward tcp:$localFwd -> tcp:$devicePort${if (serial != null) " (-s $serial)" else ""}${if (devicePort != deviceBasePort) " [discovered device port]" else ""}")
      }
    }.onFailure { e ->
      log("`adb forward tcp:$localFwd -> tcp:$devicePort` failed to run ($adb — ${e.message})")
    }
  }

  /**
   * Discovers the device port and remembers it for (serial, package), but only when the device really
   * answered. A failed discovery returns the 8601 fallback so this push still has a target; storing that
   * guess would poison every later save, so the fallback is applied here and never memoised.
   */
  private fun discoverAndRememberDevicePort(
    adb: String,
    pkg: String,
    serial: String?,
    memoKey: String,
    settings: HotSwanSettings,
    log: (String) -> Unit,
  ): Int {
    val discovered = discoverDevicePortOrNull(adb, pkg, serial, settings, log)
    if (discovered != null && memoKey !in namelessPeers) devicePortMemo[memoKey] = discovered
    return discovered ?: settings.v2HotReloadPort
  }

  /**
   * Device ports from `adb shell run-as <pkg> cat files/hotswan_v2_port`, keyed by (serial, package), so
   * that device round trip does not run on every save.
   *
   * An entry is never trusted on its own: the port file outlives the process that wrote it (only
   * `HotSwanV2Server.stop()` deletes it, which a force-stop, OOM kill or crash never runs), and our own app
   * may have restarted onto another port. So on every save the forward is re-asserted ([spawnAdbForward])
   * and the app holding the port is asked who it is over a heartbeat ([probePeerPackageName]). Only
   * `packageName == the package we address` admits the remembered port; anything else (a foreign app, a
   * runtime too old to name itself, nothing listening) evicts it and pays the full discovery. A freshly
   * discovered port is not probed: its provenance is the package's own private files dir via `run-as`.
   */
  private val devicePortMemo: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap()

  /**
   * (serial, package) pairs whose runtime answered a heartbeat but named no app (an older runtime, or a
   * peer without a package concept). They can never pass [peerIsExpectedApp], so they get no memo at all.
   * Not cleared during a session: upgrading the runtime means rebuilding the app, and the plain discovery
   * path until the next IDE start is the conservative choice.
   */
  private val namelessPeers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /** Key of [devicePortMemo]: the pair the discovered port describes. `\u0000` cannot occur in either. */
  private fun devicePortMemoKey(serial: String?, pkg: String): String = "${serial.orEmpty()}\u0000$pkg"

  /**
   * Host-local forward port established by the latest [adbForward] for the primary (slot-0) Android
   * device. Read by the stats and health pollers between reloads, which must probe the same host port a
   * reload forwarded, not the fixed `8601` an iOS simulator or desktop app may hold. Defaults to the
   * slot-0 port for the default device port, so a poll before the first forward dials the right one.
   */
  @Volatile
  private var lastAndroidLocalForwardPort: Int = androidLocalForwardPort(DEFAULT_ANDROID_DEVICE_PORT)

  /**
   * Device server port the latest [adbForward] discovered for the primary Android device (8601 by
   * default, 8603 or similar when another HotSwan app holds 8601). Passed to the Gradle task as
   * `-PhotswanDevicePort=<p>` when non-default, so the task uses the same device port as the IDE instead of
   * its own discovery. This is the device port, not the host-local forward port
   * ([lastAndroidLocalForwardPort]); the task derives the host port from it via `androidLocalForwardPort`.
   */
  @Volatile
  private var lastAndroidDevicePort: Int = DEFAULT_ANDROID_DEVICE_PORT

  /** The app process the last [adbForward] heard from on its primary endpoint, or null when none said. */
  @Volatile private var lastAndroidSession: String? = null

  /**
   * Host loopback port the IDE's Android telemetry and inspector pollers should connect to: the host-local
   * forward of the latest [adbForward] (`8640+`), or the slot-0 default before the first reload. Never the
   * fixed `8601`: a running iOS simulator binds host `8601` directly.
   */
  fun androidConnectPort(): Int = lastAndroidLocalForwardPort

  /**
   * The primary selected and online Android device serial (excluding the Desktop and `iossim:`
   * pseudo-devices), or null. Exported as `ANDROID_SERIAL` to the Gradle invocation so the task's adb
   * device-port discovery targets the device the IDE forwarded to (see [invokeGradleHotReload]).
   */
  private fun primaryAndroidSerial(): String? = androidReloadTargetSerials().firstOrNull()

  /**
   * The Android devices the next reload would forward to, in push order (slot 0 first):
   * [androidReloadTargets] over the persisted selection and the shared `adb devices` memo, so a caller
   * inside a save pays nothing extra.
   *
   * That guarantee is per save: a caller outside a save (the EDT, a device-popup tick) may miss the memo
   * and spawn `adb devices` on its own thread, which is why `HotSwanService.onDeviceSelectionChanged` does
   * not call this. An unresolvable `adb` yields an empty online list and therefore no targets.
   */
  internal fun androidReloadTargetSerials(): List<String> = androidReloadTargets(
    HotSwanSettings.getInstance(project).getSelectedSerials(),
    connectedAndroidSerialsCached(),
  )

  /**
   * Restarts the app process for an incompatible class change: `adb [-s <serial>] shell am force-stop <pkg>`
   * then `monkey -p <pkg> -c android.intent.category.LAUNCHER 1` for each target serial (no `-s` with a
   * single device). A real process restart (fresh `Application` and class table), not
   * `Activity.recreate()`, because `RESTART_REQUIRED` means an in-process swap is unsafe. The argv comes
   * from the pure [restartCommandSequence].
   */
  private fun performAppRestart(settings: HotSwanSettings, log: (String) -> Unit) {
    val pkg = settings.appPackageName.trim()
    if (pkg.isEmpty()) {
      log(
        "RESTART_REQUIRED but no app package configured — set it in Settings → Tools → " +
          "Compose HotSwan, then relaunch the app manually.",
      )
      return
    }
    val adb = resolveAdbPath()
    if (adb == null) {
      log("RESTART_REQUIRED but `adb` not found — relaunch the app manually (or set ANDROID_HOME).")
      return
    }
    // Deliberately a raw `adb devices`, not [connectedAndroidSerialsCached]: this runs after the whole
    // build, so the memo is expired or a pre-build snapshot, and this call force-stops the user's app.
    // Aiming that at a device the list is stale about would be a destructive misroute.
    val online = listAdbDeviceSerials(adb)
    val selected = settings.getSelectedSerials().filter { it in online }
    // Same rule as [adbForward] and as the exported `ANDROID_SERIAL`, for the same reason: a restart
    // aimed at the wrong device force-stops an app the user is not looking at.
    val targets: List<String?> = if (selected.isNotEmpty()) selected else listOf(gradleAndroidSerialOrNull(selected, online))
    for (serial in targets) {
      for (argv in restartCommandSequence(adb, serial, pkg)) {
        try {
          val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(argv)).redirectErrorStream(true).start()
          val out = p.inputStream.bufferedReader().readText().trim()
          p.waitFor(10, TimeUnit.SECONDS)
          val tag = argv.drop(if (serial != null) 4 else 2).joinToString(" ")
          if (p.exitValue() == 0) {
            log("restart: $tag${if (serial != null) " (-s $serial)" else ""} ok")
          } else {
            log(
              "restart: $tag exited ${p.exitValue()}${if (out.isNotEmpty()) " — $out" else ""}" +
                adbAmbiguousDeviceRemedyOrEmpty(out),
            )
          }
        } catch (e: Exception) {
          log("restart command failed (${argv.joinToString(" ")}): ${e.message}")
        }
      }
    }
  }

  /**
   * `(true, serial)` when the app is running on a selected target, for the tool window's connection
   * indicator: `adb [-s <serial>] shell pidof <pkg>` for Android, a probe of the in-process server for
   * Desktop, and a still-booted selected simulator for iOS, combined by [decideAppLiveness].
   * `(false, "")` when nothing qualifies.
   */
  fun isAppRunningOnDevice(): Pair<Boolean, String> {
    val settings = HotSwanSettings.getInstance(project)
    val plan = planReloadTargets(liveSelectedSerials(settings))
    // A JVM desktop app has no `adb pidof`; its liveness is a probe of the in-process `HotSwanV2Server`,
    // dialled only when Desktop is selected. A reachable desktop server must not short-circuit the answer
    // while a co-selected Android app is dead, so [decideAppLiveness] combines all legs.
    val desktopReachable = plan.includeDesktop && isDesktopServerReachable(DESKTOP_INTERPRETER_PORT)
    // A simulator has no `adb pidof` either: its signal is whether a selected `iossim:<UDID>` is still
    // booted. Probed only when iOS is selected, and never a short-circuit, for the same reason.
    val iosBootedSerial = if (plan.includeIos) {
      // Through the shared short-TTL memo, so the reload preflight and this poll share one `simctl` spawn.
      firstBootedIosUdid(plan.iosUdids, bootedIosUdidsCached())?.let { "$IOS_SERIAL_PREFIX$it" }
    } else {
      null
    }
    val androidSerial = if (plan.includeAndroid) runningAndroidSerialOrNull(settings) else null
    val decision = decideAppLiveness(plan, desktopReachable, androidSerial, iosBootedSerial)
    return decision.running to decision.serial
  }

  /**
   * The serial of a connected device where [HotSwanSettings.appPackageName] is running
   * (`adb [-s <serial>] shell pidof <pkg>`), or `null`. The device list comes from
   * [connectedAndroidSerialsCached], which [isAppRunningOnDevice] filled moments earlier through
   * `liveSelectedSerials`, so the connection poll spawns `adb devices` at most once per tick.
   */
  private fun runningAndroidSerialOrNull(settings: HotSwanSettings): String? {
    val pkg = settings.appPackageName.trim()
    if (pkg.isEmpty()) return null
    val adb = resolveAdbPath() ?: return null
    val online = connectedAndroidSerialsCached()
    if (online.isEmpty()) return null
    val selected = settings.getSelectedSerials().filter { it in online }
    val candidates = if (selected.isNotEmpty()) selected else online
    for (serial in candidates) {
      try {
        val cmd = buildList {
          add(adb); add("-s"); add(serial); add("shell"); add("pidof"); add(pkg)
        }
        val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(cmd)).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(3, TimeUnit.SECONDS)
        if (p.exitValue() == 0 && out.isNotEmpty()) return serial
      } catch (_: Exception) {
        // try the next candidate
      }
    }
    return null
  }

  /**
   * Best-effort detection of the foreground app's package on the target device, for ambiguous-variant
   * recovery ([pickCandidateForRunningApp]). Returns `null` (never throws) when adb is missing, no device
   * is reachable or nothing can be parsed; the caller then shows the actionable candidate error.
   *
   * Serial selection: [HotSwanSettings.getSelectedSerials] filtered to online devices, else the single
   * connected device. Probes `dumpsys activity activities` (`topResumedActivity` / `mResumedActivity` /
   * `ResumedActivity`), then `dumpsys window` (`mCurrentFocus` / `mFocusedApp`).
   */
  private fun detectForegroundPackage(settings: HotSwanSettings, log: (String) -> Unit): String? {
    val adb = resolveAdbPath() ?: return null
    return try {
      // Deliberately a raw `adb devices`, as in [performAppRestart]: this recovery runs after a full build,
      // and a stale list changes the decision below (a phantom or missing serial turns a recoverable reload
      // into "multiple devices, none selected").
      val online = listAdbDeviceSerials(adb)
      val selected = settings.getSelectedSerials().filter { it in online }
      val targets: List<String?> = when {
        selected.isNotEmpty() -> selected
        online.size == 1 -> listOf(online.first())
        online.isEmpty() -> listOf<String?>(null) // last-ditch: maybe a single unlisted device
        else -> return null // multiple devices, none selected: cannot pick safely
      }
      for (serial in targets) {
        detectForegroundPackageOn(adb, serial)?.let {
          log("running app detected: $it${if (serial != null) " (-s $serial)" else ""}")
          return it
        }
      }
      null
    } catch (e: Exception) {
      log("running-app detection error (${e.message}) — falling back to the actionable candidate error")
      null
    }
  }

  /** One device's foreground package via `dumpsys activity activities`, then `dumpsys window`. `null` if undetectable. */
  private fun detectForegroundPackageOn(adb: String, serial: String?): String? {
    fun shell(vararg args: String): String? = try {
      val cmd = buildList {
        add(adb)
        if (serial != null) { add("-s"); add(serial) }
        add("shell"); addAll(args)
      }
      val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(cmd)).redirectErrorStream(true).start()
      val out = p.inputStream.bufferedReader().readText()
      if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); null } else out
    } catch (_: Exception) {
      null
    }
    parseForegroundPackage(shell("dumpsys", "activity", "activities"))?.let { return it }
    return parseForegroundPackage(shell("dumpsys", "window"))
  }

  /**
   * Serials in `adb devices` state `device` (excluding `offline` and `unauthorized`).
   *
   * The raw spawn; almost every caller should use [connectedAndroidSerialsCached]. The rule is when the
   * ask happens relative to the Gradle build:
   *  - Before Gradle (the leg plan, the `adb forward` fan-out, both `ANDROID_SERIAL` derivations): always
   *    the memo. Each runs moments after `liveSelectedSerials` filled it, so a second spawn cannot be
   *    fresher than the plan, only disagree with it.
   *  - After Gradle ([performAppRestart], [detectForegroundPackage]): always raw. A memo stamped before a
   *    multi-second build is a stale snapshot, and both callers act on it irreversibly (force-stopping an
   *    app) or decisively (the single-device or ambiguous fan-out).
   *
   * `IdleAndPerSaveCostTest` pins both halves, including the number of raw call sites in this file.
   */
  private fun listAdbDeviceSerials(adb: String): List<String> = try {
    val p = ProcessBuilder(adb, "devices").redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    p.waitFor(5, TimeUnit.SECONDS)
    out.lineSequence()
      .drop(1) // "List of devices attached"
      .mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size >= 2 && parts[1] == "device") parts[0] else null
      }
      .toList()
  } catch (_: Exception) {
    emptyList()
  }

  /** Short-TTL memo of `adb devices`, see [connectedAndroidSerialsCached]. */
  @Volatile private var connectedAndroidMemo: Pair<Long, List<String>>? = null

  /**
   * The serials currently in `adb devices`, memoised for [CONNECTED_ANDROID_MEMO_TTL_MS].
   *
   * Shared by the [planReloadTargets] calls inside one reload (milliseconds apart), every other pre-Gradle
   * ask, and the connection poll ([isAppRunningOnDevice]). The TTL is longer than the poll period so
   * alternate ticks hit; a hit does not refresh the stamp, since a memo re-armed on every read would never
   * expire under a continuous poll. A miss recomputes and re-stamps, costing exactly the spawn a raw call
   * would. [performAppRestart] and [detectForegroundPackage] deliberately bypass it; see
   * [listAdbDeviceSerials].
   */
  private fun connectedAndroidSerialsCached(): List<String> {
    val now = System.currentTimeMillis()
    connectedAndroidMemo?.let { (t, v) -> if (memoIsFresh(t, now, CONNECTED_ANDROID_MEMO_TTL_MS)) return v }
    val v = resolveAdbPath()?.let { listAdbDeviceSerials(it) } ?: emptyList()
    connectedAndroidMemo = now to v
    return v
  }

  /** Short-TTL memo of `xcrun simctl list devices booted`, see [bootedIosUdidsCached]. */
  @Volatile private var bootedIosMemo: Pair<Long, List<String>>? = null

  /**
   * The UDIDs currently booted, memoised for [BOOTED_IOS_MEMO_TTL_MS].
   *
   * `xcrun simctl` is a process spawn, and two callers ask each cycle: the connection poll
   * ([isAppRunningOnDevice]) and the reload preflight ([decideIosLeg]). Sharing one answer means a reload
   * that follows a poll pays nothing. The TTL is longer than the Android memo's because booting or
   * shutting down a simulator is a slow human action. Only consulted when iOS is a selected target.
   */
  private fun bootedIosUdidsCached(): List<String> = bootedIosUdidsCachedOrNull().orEmpty()

  /**
   * [bootedIosUdidsCached], with `null` for "`simctl` could not say". A failure is never memoised, or a
   * transient one would answer "nothing booted" for the whole TTL.
   */
  private fun bootedIosUdidsCachedOrNull(): List<String>? {
    val now = System.currentTimeMillis()
    bootedIosMemo?.let { (t, v) -> if (memoIsFresh(t, now, BOOTED_IOS_MEMO_TTL_MS)) return v }
    val v = runCatching {
      DeviceBridge.listBootedSimulatorsOrNull(project)?.map { it.serial.removePrefix(IOS_SERIAL_PREFIX) }
    }.getOrNull() ?: return null
    bootedIosMemo = now to v
    return v
  }

  /** Memo of [resolveIosEntryModulesIn], see [iosEntryModulesCached]. */
  @Volatile private var iosEntryModulesMemo: Pair<Long, List<IosEntryModule>>? = null

  /**
   * The modules that own a Compose iOS entry, memoised for [IOS_ENTRY_MEMO_TTL_MS]. The scan reads source
   * files, so it must not run on every reload; a user can add or move an entry, so it cannot be pinned for
   * the session either. Only consulted when the iOS leg has tasks to run.
   */
  private fun iosEntryModulesCached(basePath: String): List<IosEntryModule> {
    val now = System.currentTimeMillis()
    iosEntryModulesMemo?.let { (t, v) -> if (memoIsFresh(t, now, IOS_ENTRY_MEMO_TTL_MS)) return v }
    val baseDir = File(basePath).absoluteFile
    val v = runCatching { resolveIosEntryModulesIn(baseDir, gradlePathOf = modulePaths(baseDir)) }.getOrDefault(emptyList())
    iosEntryModulesMemo = now to v
    return v
  }

  /**
   * The persisted device selection minus disconnected Android serials (see [effectiveReloadSelection]),
   * so a leftover emulator never adds an Android leg that can only fail and mask a live iOS leg.
   */
  private fun liveSelectedSerials(settings: HotSwanSettings): List<String> =
    effectiveReloadSelection(settings.getSelectedSerials(), connectedAndroidSerialsCached())

  /**
   * I/O half of the pre-Gradle variant probe: two directory reads under [moduleGradlePath] and at most one
   * bounded `pidof` fan-out. All decisions live in the pure [resolveVariantFromDeviceAndDisk]. Returns
   * `null` (decline, so the caller uses the text scan) for any module that is not an assembled Android
   * application module. An AGP library's `build/outputs/` has no listing (its `output-metadata.json`
   * files live under `build/intermediates/`), so a library costs nothing.
   *
   * @param selectedSerials the Android serials this reload pushes to ([androidSerialsIn] of the live
   *   selection). Empty means one `pidof` without `-s`, like [adbForward]'s single-device case.
   */
  private fun probeVariantSuffix(moduleGradlePath: String, selectedSerials: List<String>): String? {
    val moduleDir = moduleDirOf(moduleGradlePath) ?: return null
    return probeVariantSuffixIn(moduleDir) { candidates ->
      runningApplicationIds(candidates, selectedSerials)
    }?.takeIf { suffix -> rejectedProbeKey(moduleGradlePath, suffix) !in rejectedProbeSuffixes }
  }

  /**
   * `<module>` + `<suffix>` pairs Gradle reported as nonexistent, so the probe cannot keep producing them.
   *
   * The memo's self-heal ([forgetUnbuildableRememberedVariants]) removes the entry an answer came from,
   * but the probe never reads `resolvedSuffixCache` (its inputs are the listing files, `interp/` and
   * `pidof`) and is matched before the memo, so it would produce the same suffix on the next save.
   * Recovery cannot help either: `task 'X' not found` is not ambiguous output. Without this set the
   * result would be fail, forget, identical failure, on every save.
   *
   * Only the exact pair is suppressed, so the next save falls through to the text scan, and a different
   * probe answer for the same module (the developer switched flavors again) is still taken.
   * Session-scoped: it records a task Gradle refused a moment ago, not a durable fact about the project.
   */
  private val rejectedProbeSuffixes: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /**
   * Which of [candidates] has a live process on [selectedSerials], via `adb [-s <serial>] shell pidof`.
   *
   * Runs before Gradle, so it takes the device list from its caller (from [connectedAndroidSerialsCached])
   * and never spawns `adb devices` itself; see [listAdbDeviceSerials]. Each spawn is waited on before its
   * output is read ([PIDOF_PROBE_TIMEOUT_MS]) and the whole fan-out is capped by [PIDOF_PROBE_BUDGET_MS];
   * both expire into a partial answer, which the caller treats as "not exactly one running" and declines.
   * Stops at two hits, since the caller only asks whether exactly one is running.
   */
  private fun runningApplicationIds(candidates: Set<String>, selectedSerials: List<String>): Set<String> {
    if (candidates.isEmpty()) return emptySet()
    val adb = resolveAdbPath() ?: return emptySet()
    val targets: List<String?> = if (selectedSerials.isEmpty()) listOf(null) else selectedSerials
    val deadline = System.currentTimeMillis() + PIDOF_PROBE_BUDGET_MS
    val running = LinkedHashSet<String>()
    for (applicationId in candidates) {
      for (serial in targets) {
        if (System.currentTimeMillis() >= deadline) return running
        if (androidProcessIsAliveCached(adb, serial, applicationId)) {
          running += applicationId
          break
        }
      }
      if (running.size > 1) return running
    }
    return running
  }

  /** Short-TTL memo of `pidof`, see [androidProcessIsAliveCached]. Keyed `serial + NUL + appId`. */
  private val pidofMemo: MutableMap<String, Pair<Long, Boolean>> = java.util.concurrent.ConcurrentHashMap()

  /**
   * [androidProcessIsAlive], memoised per (serial, applicationId) for [PIDOF_MEMO_TTL_MS].
   *
   * The probe outranks the persisted memo, so it runs on every save, and its cost is the `pidof` spawns.
   * Caching the spawn result (rather than ranking the memo first, which would bring back the silent
   * wrong-flavor case) collapses a burst of saves to one spawn while still catching a flavor switch,
   * which takes at least an app launch. The TTL equals [CONNECTED_ANDROID_MEMO_TTL_MS] (the same kind of
   * device fact), and a hit does not re-stamp, matching [connectedAndroidSerialsCached].
   */
  private fun androidProcessIsAliveCached(adb: String, serial: String?, applicationId: String): Boolean {
    val key = "${serial.orEmpty()}\u0000$applicationId"
    val now = System.currentTimeMillis()
    pidofMemo[key]?.let { (stamp, alive) -> if (memoIsFresh(stamp, now, PIDOF_MEMO_TTL_MS)) return alive }
    val alive = androidProcessIsAlive(adb, serial, applicationId)
    pidofMemo[key] = now to alive
    return alive
  }

  /**
   * Discover the port the app's `HotSwanV2Server` bound, by `adb [-s <serial>] shell run-as <pkg>
   * cat files/hotswan_v2_port`. Validates `1024..65535`; falls back to [HotSwanSettings.v2HotReloadPort]
   * (8601) if the file can't be read / is garbage.
   */
  fun discoverDevicePort(adb: String, packageName: String, serial: String?, settings: HotSwanSettings, log: (String) -> Unit): Int =
    discoverDevicePortOrNull(adb, packageName, serial, settings, log) ?: settings.v2HotReloadPort

  /**
   * [discoverDevicePort] without the fallback, so a caller can tell "the device said 8601" from "the
   * device said nothing". [discoverAndRememberDevicePort] needs that: a fallback is fine to push to once
   * and wrong to remember.
   */
  private fun discoverDevicePortOrNull(adb: String, packageName: String, serial: String?, settings: HotSwanSettings, log: (String) -> Unit): Int? {
    val fallback = settings.v2HotReloadPort
    if (packageName.isEmpty()) return null
    return try {
      val cmd = buildList {
        add(adb)
        if (serial != null) { add("-s"); add(serial) }
        add("shell"); add("run-as"); add(packageName); add("cat"); add("files/hotswan_v2_port")
      }
      val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(cmd)).redirectErrorStream(true).start()
      val out = p.inputStream.bufferedReader().readText().trim()
      p.waitFor(5, TimeUnit.SECONDS)
      if (p.exitValue() != 0) {
        log("device port discovery failed for $packageName (using $fallback): ${out.take(200)}")
        return null
      }
      val parsed = out.lineSequence().firstOrNull()?.trim()?.toIntOrNull()
      if (parsed == null || parsed !in 1024..65535) {
        log("invalid port file content for $packageName ('${out.take(80)}'), using $fallback")
        null
      } else {
        if (parsed != fallback) log("discovered $packageName HotSwanV2Server on device port $parsed")
        parsed
      }
    } catch (e: Exception) {
      log("device port discovery error for $packageName (${e.message}), using $fallback")
      null
    }
  }

  /**
   * Resolves a usable `adb` executable: ANDROID_HOME / ANDROID_SDK_ROOT, `local.properties` `sdk.dir`,
   * standard SDK locations, `which adb`, then bare `"adb"`.
   *
   * `internal` so the device-log endpoint in `bridge/DeviceLogs.kt` uses the same resolution as reloads
   * instead of a copy that could pick a different `adb`.
   */
  internal fun resolveAdbPath(): String? {
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val adbName = if (isWindows) "adb.exe" else "adb"
    val candidateSdkRoots = buildList {
      System.getenv("ANDROID_HOME")?.let { add(it) }
      System.getenv("ANDROID_SDK_ROOT")?.let { add(it) }
      project.basePath?.let { base ->
        runCatching {
          val lp = File(base, "local.properties")
          if (lp.isFile) {
            val props = java.util.Properties().apply { lp.inputStream().use { load(it) } }
            props.getProperty("sdk.dir")?.let { add(it) }
          }
        }
      }
      val home = System.getProperty("user.home")
      add("$home/Library/Android/sdk")
      add("$home/Android/Sdk")
      System.getenv("LOCALAPPDATA")?.let { add("$it\\Android\\Sdk") }
      add("/usr/local/lib/android/sdk")
    }
    for (root in candidateSdkRoots) {
      val adb = File(root, "platform-tools${File.separator}$adbName")
      if (adb.canExecute()) return adb.absolutePath
    }
    runCatching {
      val cmd = if (isWindows) arrayOf("where", "adb") else arrayOf("which", "adb")
      val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
      val path = p.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull().orEmpty()
      if (p.waitFor() == 0 && path.isNotEmpty() && File(path).canExecute()) return path
    }
    return "adb"
  }

  /**
   * The modules whose reloads carry [changedFiles]: the build-script scan first, and Gradle's own answer
   * ([GradleDiscovery]) where the scan has none, or, for Android, found no application module to gather a library's
   * changes (it would hand Gradle a library's own `hotReload<Variant>`, which an Android KMP library does not have).
   * Gradle is asked at most once per build-file state, on this reload thread, never on the EDT.
   */
  private fun routeChangedFiles(changedFiles: List<String>, preferOwningModule: Boolean, log: (String) -> Unit): Set<String> {
    val scanned = changedFiles.associateWith { hotReloadModuleGradlePathForFile(it, preferOwningModule) }
    val baseDir = project.basePath?.let { File(it).absoluteFile } ?: return scanned.values.filterNotNull().toSet()
    val scanFoundNoApp = !preferOwningModule && appModuleGradlePath(baseDir, modulePaths(baseDir)) == null
    if (scanned.values.none { it == null } && !scanFoundNoApp) return scanned.values.filterNotNull().toSet()
    val discovered = discoveredModules(baseDir, log) ?: return scanned.values.filterNotNull().toSet()
    return scanned.mapNotNull { (file, path) -> GradleDiscovery.route(discovered, file, preferOwningModule) ?: path }.toSet()
  }

  /** Gradle's description of the build and the build-file state it was read in, or `null` before the first read. */
  @Volatile private var discovery: Pair<String, List<DiscoveredModule>>? = null

  /** The build-file state a discovery last failed in: not retried on every save until a build file changes. */
  @Volatile private var discoveryFailedAt: String? = null

  /**
   * [filePath]'s module for a manual reload, with Gradle asked where the build scripts do not say: the action's own
   * scan runs on the EDT and cannot ([routeChangedFiles]). Call from a background thread.
   */
  internal fun routeFileForManualReload(filePath: String, preferOwningModule: Boolean, log: (String) -> Unit): String? =
    routeChangedFiles(listOf(filePath), preferOwningModule, log).firstOrNull()

  /** [hotReloadModuleGradlePathForFile], or what an earlier Gradle read says when the scan has no answer; never runs Gradle. */
  internal fun hotReloadModuleGradlePathOrKnown(filePath: String, preferOwningModule: Boolean): String? =
    hotReloadModuleGradlePathForFile(filePath, preferOwningModule)
      ?: discovery?.second?.let { GradleDiscovery.route(it, filePath, preferOwningModule) }

  /**
   * The build's modules as Gradle reports them ([GradleDiscovery]), read once per build-file state, or `null` when the
   * read failed (logged, and not retried until a build file changes). Holds the build permit and is cancelled like a
   * reload: it is a Gradle build like any other.
   */
  private fun discoveredModules(baseDir: File, log: (String) -> Unit): List<DiscoveredModule>? {
    val isolated = GradleDiscovery.usesIsolatedProjects(baseDir)
    discovery?.let { (fingerprint, modules) ->
      if (fingerprint == GradleDiscovery.fingerprint(baseDir, modules, isolated)) return modules
    }
    val stateBefore = GradleDiscovery.fingerprint(baseDir, discovery?.second.orEmpty(), isolated)
    if (discoveryFailedAt == stateBefore) return null
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val gradlew = File(baseDir, if (isWindows) "gradlew.bat" else "gradlew").takeIf { it.isFile } ?: run {
      log("Cannot ask Gradle which module reloads this file: no Gradle wrapper in ${baseDir.path}")
      return null
    }
    val work = runCatching { java.nio.file.Files.createTempDirectory("hotswan-discovery").toFile() }.getOrNull() ?: return null
    try {
      val script = File(work, "discovery.init.gradle")
      val text = GradleDiscovery::class.java.getResource(GradleDiscovery.INIT_SCRIPT_RESOURCE)?.readText() ?: return null
      script.writeText(text)
      val out = File(work, "model.json")
      val output = File(work, "gradle.log")
      log("Reading the Gradle project once to find the module that reloads this file (the build scripts do not say)...")
      val permit = gradleBuildPermit.acquire(::invocationCancelled) {
        log("Waiting for the previous Gradle build to finish before this one starts...")
      } ?: return null
      val startedAt = System.currentTimeMillis()
      var child: Process? = null
      try {
        val pb = ProcessBuilder(listOf(gradlew.absolutePath) + GradleDiscovery.gradleArgs(script, out, isolated))
          .directory(baseDir)
          .redirectOutput(ProcessBuilder.Redirect.to(output))
          .redirectErrorStream(true)
        HotSwanSettings.getInstance(project).getCustomEnvMap().forEach { (k, v) -> pb.environment()[k] = v }
        val process = startGradleBuild(pb, HotSwanSettings.getInstance(project).gradleToolingApi, log)
        child = process
        registerGradleProcess(process, sessionOwned = ReloadJobOfThread.onReloadThread())
        val outcome = awaitProcessOrCancel(
          process,
          TimeUnit.MINUTES.toMillis(DISCOVERY_TIMEOUT_MIN),
          isCancelRequested = { isGradleCancelRequested(process) || invocationCancelled() },
        )
        if (outcome != ProcessWaitOutcome.EXITED) {
          log("Reading the Gradle project stopped (${outcome.name.lowercase()})")
          return null
        }
      } finally {
        releaseAfterExit(permit, child)
      }
      if (!out.isFile) {
        val tail = runCatching { output.readLines().takeLast(6).joinToString("\n  ") }.getOrDefault("")
        log("Reading the Gradle project failed (`./gradlew help` must succeed here); not asked again until a build file changes:\n  $tail")
        discoveryFailedAt = stateBefore
        return null
      }
      val modules = GradleDiscovery.parse(out.readText())
      // A build file edited while `help` ran may not be in this answer: keep it for this save, read again on the next.
      val fingerprint = if (GradleDiscovery.newestInput(baseDir, modules) >= startedAt) "" else GradleDiscovery.fingerprint(baseDir, modules, isolated)
      discovery = fingerprint to modules
      discoveryFailedAt = null
      return modules
    } catch (failure: Exception) {
      log("Reading the Gradle project failed: ${failure.javaClass.simpleName}: ${failure.message?.take(200)}")
      return null
    } finally {
      work.deleteRecursively()
    }
  }

  /**
   * The Gradle module path (e.g. `:feature:home`) for [filePath], or `null` when the module cannot run a
   * hot-reload task (so Gradle is never asked for a `:core:model:hotReloadDebug` that does not exist).
   *
   * The file's module qualifies when any of these holds:
   *  - its own build script applies the `hotSwanCompiler` plugin;
   *  - an application module in the project applies it (the plugin's `propagateToSubprojects` applies it
   *    to every Compose library module at configuration time, so library build scripts do not mention it);
   *  - the module owning the Compose iOS entry applies it ([anyIosEntryModuleAppliesPluginIn]), the same
   *    propagation in projects without a `com.android.application` module.
   */
  fun hotReloadModuleGradlePathForFile(filePath: String, preferOwningModule: Boolean = false): String? {
    val basePath = project.basePath ?: return null
    val baseDir = File(basePath).absoluteFile
    return resolveHotReloadModuleGradlePath(baseDir, filePath, preferOwningModule, modulePaths(baseDir))
  }

  /**
   * Module directory to Gradle path, the synced model first and the settings scan second. Every routing entry
   * point uses this one resolver, so the paths they compare (a changed file's module against the iOS entry
   * modules) come from the same source.
   */
  private fun modulePaths(baseDir: File): (File) -> String? = { dir ->
    importedGradlePath(dir) ?: gradlePathForModuleDirIn(dir, baseDir)
  }

  /**
   * [moduleDir]'s Gradle path from the model the IDE imported at Gradle sync ([GradleModelPaths]), or `null` before
   * a sync or without the IDE's Gradle plugin; the settings scan then answers. The failure is logged once.
   */
  private fun importedGradlePath(moduleDir: File): String? = try {
    GradleModelPaths.gradlePathFor(project, moduleDir)
  } catch (failure: Throwable) {
    if (importedModelFailureLogged.compareAndSet(false, true)) {
      HotSwanPluginLog.warn("the IDE's Gradle model is unavailable; reading settings.gradle for module paths instead", failure)
    }
    null
  }

  private val importedModelFailureLogged = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * The `:<module>:compileKotlin<Suffix>` task used to pre-warm the iOS simulator compiler at session
   * start (see [HotSwanService.start]), or `null` to skip. With no changed file at session start, the
   * module is resolved from the project layout: the hot-reload-enabled KMP module declaring an
   * `iosSimulatorArm64()` / `iosX64()` / `ios { }` target. Never throws; a miss skips the pre-warm, which
   * is only a latency optimisation. Decided by [resolveIosPrewarmCompileTaskIn].
   */
  fun resolveIosPrewarmCompileTask(): String? {
    val basePath = project.basePath ?: return null
    val baseDir = File(basePath).absoluteFile
    return runCatching { resolveIosPrewarmCompileTaskIn(baseDir, modulePaths(baseDir)) }.getOrNull()
  }

  /**
   * The entry module's reload-framework link task for a link pre-warm, or `null` when there is none. Uses
   * the same resolution as the full leg, so the pre-warm warms the link the user will actually pay for.
   */
  fun resolveIosPrewarmLinkTask(): String? {
    val basePath = project.basePath ?: return null
    return runCatching {
      // Only modules whose own script applies HotSwan: the link task exists only where
      // `registerIosSimulatorReloadLeg` ran, and a wrong pick fails with "Task not found". Sorted so two
      // runs on the same project agree.
      val baseDir = File(basePath).absoluteFile
      resolveIosEntryModulesIn(baseDir, moduleScriptFilter = ::scriptAppliesHotSwan, gradlePathOf = modulePaths(baseDir))
        .filter { it.ownScriptAppliesHotSwan }
        .minByOrNull { it.gradlePath }
        ?.let { iosPrewarmLinkTaskFor(it) }
    }.getOrNull()
  }

  /**
   * Links the reload framework once in the background so the first real reload does not pay a cold
   * Kotlin/Native link.
   *
   * Cancelled through [isCancelled] (polled every 500 ms) or [cancelActiveGradleInvocation], always with
   * SIGTERM, never a forced kill: SIGTERM makes the `gradlew` client cancel the build and leaves the
   * daemon idle and reusable, while SIGKILL makes the daemon force-stop after its grace period and
   * destroys the warm daemon this exists to create. The caller should not start it once a save has been
   * seen; this function's job is to not make things worse once it has.
   */
  fun runGradleIosLinkPrewarm(
    taskPath: String,
    baseName: String,
    isCancelled: () -> Boolean,
    log: (String) -> Unit,
  ) {
    val basePath = project.basePath ?: return
    val settings = HotSwanSettings.getInstance(project)
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val gradlew = File(basePath, if (isWindows) "gradlew.bat" else "gradlew")
    if (!gradlew.exists()) return
    // No `-q`: it hides the task outcome lines this function reads to report what happened. Output goes
    // to a temp file, read once and deleted in `finally`.
    val command = listOf(
      gradlew.absolutePath, taskPath, "-PhotswanIosBaseName=$baseName",
      "--daemon", "--console=plain", "--no-configure-on-demand",
    )
    val outFile = runCatching { File.createTempFile("hotswan-ios-linkprewarm", ".log") }.getOrNull()
    var buildPermit: GradleBuildPermit.Held? = null
    var child: Process? = null
    try {
      // Never alongside a build and never waiting for one: a pre-warm only warms an idle daemon.
      buildPermit = gradleBuildPermit.tryAcquire() ?: run {
        log("iOS link pre-warm skipped — a Gradle build is running")
        return
      }
      val pb = ProcessBuilder(command)
        .directory(File(basePath))
        .redirectErrorStream(true)
      if (outFile != null) pb.redirectOutput(ProcessBuilder.Redirect.to(outFile))
      settings.getCustomEnvMap().forEach { (k, v) -> pb.environment()[k] = v }
      // A save may have arrived while this waited for its turn; nothing has started yet, so nothing to stop.
      if (isCancelled()) return
      val startedNanos = System.nanoTime()
      val process = startGradleBuild(pb, settings.gradleToolingApi, log)
      child = process
      // Registered so `stop()`'s `cancelActiveGradleInvocation()` can reach it; otherwise "Stop HotSwan"
      // would report the session stopped while the link kept running.
      registerGradleProcess(process, sessionOwned = true)
      val deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(IOS_LINK_PREWARM_TIMEOUT_SEC)
      while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
        // A save cancels the pre-warm, so two builds never contend for the project lock and the user's
        // first reload does not wait behind it.
        if (isCancelled() || isGradleCancelRequested(process)) {
          // `destroy()`, never `destroyForcibly()`: SIGTERM leaves the daemon idle and reusable, which is
          // the whole asset here; a forced kill makes the next reload pay a daemon start on top of the link.
          com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = false)
          log("iOS link pre-warm cancelled — your reload has the daemon")
          return
        }
        if (System.nanoTime() > deadlineNanos) {
          com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = false)
          log(
            "iOS link pre-warm exceeded ${IOS_LINK_PREWARM_TIMEOUT_SEC}s — stopping it. Your first " +
              "structural reload pays the cold link, and if the daemon was stopped it also pays a " +
              "daemon start.",
          )
          return
        }
      }
      val secs = (System.nanoTime() - startedNanos) / 1_000_000_000.0
      val output = outFile?.let { runCatching { it.readText() }.getOrDefault("") }.orEmpty()
      if (process.exitValue() == 0) {
        log(iosLinkPrewarmOutcomeNote(secs, output))
      } else {
        // The output is the only thing that can say why (a wrong task path lands here).
        val why = output.lineSequence().firstOrNull { it.startsWith("* What went wrong") || it.contains("not found") }
          ?.trim()?.take(160)
        log(
          "iOS link pre-warm exited ${process.exitValue()} (harmless — the first reload pays the cold " +
            "link)" + (if (why.isNullOrBlank()) "" else ": $why"),
        )
      }
    } catch (e: Exception) {
      log("iOS link pre-warm skipped: ${e.message}")
    } finally {
      // The permit is released once the SIGTERM-ed client has exited, or after the cancel grace period.
      releaseAfterExit(buildPermit, child)
      // Deleted on every exit: cancel, timeout and exception all return early.
      outFile?.let { runCatching { it.delete() } }
    }
  }

  /**
   * What the link pre-warm actually did, read from Gradle's task outcome lines. A zero exit code alone
   * proves nothing: a unique `baseName` keeps the link task out of the cache, but only an executed link
   * task means konanc ran in the daemon.
   */
  internal fun iosLinkPrewarmOutcomeNote(secs: Double, gradleOutput: String): String {
    val linkLines = gradleOutput.lineSequence().map { it.trim() }
      .filter { it.startsWith("> Task ") && it.contains("link", ignoreCase = true) }
      .toList()
    val executed = linkLines.count { line ->
      !line.endsWith("UP-TO-DATE") && !line.endsWith("FROM-CACHE") &&
        !line.endsWith("NO-SOURCE") && !line.endsWith("SKIPPED")
    }
    return when {
      executed > 0 ->
        "iOS link pre-warm complete in %.1fs — linked %d task(s), so the Kotlin/Native linker is loaded "
          .format(secs, executed) +
          "and your first structural reload skips the cold link"
      linkLines.isNotEmpty() ->
        "iOS link pre-warm finished in %.1fs but linked NOTHING — every link task was already satisfied, "
          .format(secs) + "so the linker was not loaded and your first reload still pays the cold link"
      else ->
        "iOS link pre-warm finished in %.1fs; Gradle reported no link task, so whether the linker was "
          .format(secs) + "warmed is unknown"
    }
  }

  /**
   * Runs a compile-only Gradle invocation ([taskPath], e.g. `:app:shared:compileKotlinIosSimulatorArm64`)
   * at session start to warm the Gradle daemon and the Kotlin/Native frontend, so the first iOS reload
   * takes the warm path. No reload, no socket push, no `-PhotswanIosBaseName`.
   *
   * Best-effort: every failure is logged, never thrown. [isCancelled] is polled every 500 ms and stops the
   * child with SIGTERM. Runs synchronously; the caller launches it on `Dispatchers.IO`.
   */
  fun runGradlePrewarm(
    taskPath: String,
    isCancelled: () -> Boolean,
    // The resident warm-up writes no module manifest, and a second snapshot after the compile pre-warm
    // would replace the pre-compile one the session's first seed needs; it also reports in its own words.
    snapshotManifests: Boolean = true,
    note: (Double, String) -> String = ::iosPrewarmOutcomeNote,
    // Appended to the Gradle command, e.g. the file the warm-up compiles first.
    extraArgs: List<String> = emptyList(),
    log: (String) -> Unit,
  ) {
    val basePath = project.basePath ?: return
    // Never alongside a build and never waiting for one: a pre-warm only warms an idle daemon. Taken
    // before the manifest snapshot too, which would otherwise copy files a running build is writing.
    val buildPermit = gradleBuildPermit.tryAcquire() ?: run {
      log("iOS compiler pre-warm skipped — a Gradle build is running")
      return
    }
    var child: Process? = null
    try {
      runGradlePrewarmHoldingPermit(basePath, taskPath, isCancelled, log, snapshotManifests, note, extraArgs) { child = it }
    } finally {
      releaseAfterExit(buildPermit, child)
    }
  }

  private fun runGradlePrewarmHoldingPermit(
    basePath: String,
    taskPath: String,
    isCancelled: () -> Boolean,
    log: (String) -> Unit,
    snapshotManifests: Boolean,
    note: (Double, String) -> String,
    extraArgs: List<String>,
    onStarted: (Process) -> Unit,
  ) {
    // Snapshot before the compile: this pre-warm rewrites `op-stream-manifest.json`, and the manifest as
    // the last completed build left it is the only thing that can seed an empty gate baseline for the
    // session's first save. One file copy per compiled module; failures are skipped.
    runCatching { if (snapshotManifests) snapshotIosManifestsBeforePrewarm(File(basePath)) else 0 }
      .getOrNull()
      ?.takeIf { it > 0 }
      ?.let { log("iOS instant-reload seed: snapshotted $it module manifest(s) before pre-warm") }
    val settings = HotSwanSettings.getInstance(project)
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val gradlew = File(basePath, if (isWindows) "gradlew.bat" else "gradlew")
    if (!gradlew.exists()) return
    // Same flags as [invokeGradleHotReload] minus the reload-only `-P` and timeout: shared daemon, plain
    // console, `--no-configure-on-demand` so the propagated compile task is registered. No `-q`: it hides
    // the `> Task … UP-TO-DATE` lines that tell a pre-warm that compiled from one that did nothing. Output
    // goes to a temp file, read once and deleted.
    val command = listOf(
      gradlew.absolutePath, taskPath,
      "--daemon", "--console=plain", "--no-configure-on-demand",
    ) + extraArgs
    try {
      // A file, not a pipe: the wait loop polls rather than drains, so a full pipe would block the child
      // until the timeout.
      val outFile = File.createTempFile("hotswan-ios-prewarm", ".log")
      val pb = ProcessBuilder(command)
        .directory(File(basePath))
        .redirectOutput(ProcessBuilder.Redirect.to(outFile))
        .redirectErrorStream(true)
      settings.getCustomEnvMap().forEach { (k, v) -> pb.environment()[k] = v }
      // A save may have arrived while this waited for its turn; nothing has started yet, so nothing to stop.
      if (isCancelled()) return
      val startedNanos = System.nanoTime()
      val process = startGradleBuild(pb, settings.gradleToolingApi, log)
      onStarted(process)
      // Deliberately not `registerGradleProcess`: that registry is a single slot, so a pre-warm starting
      // just after a reload registered its child would overwrite it, and the next cancel would kill the
      // pre-warm while the reload ran on. This child is cancelled through the job instead.
      val deadlineNanos = startedNanos + TimeUnit.SECONDS.toNanos(IOS_PREWARM_TIMEOUT_SEC)
      while (true) {
        if (process.waitFor(500, TimeUnit.MILLISECONDS)) break
        if (isCancelled()) {
          // `destroy()`, never `destroyForcibly()`: SIGTERM cancels the build and leaves the daemon idle and
          // reusable, while SIGKILL makes it force-stop and the reload we yield to pays a daemon start.
          com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = false)
          log("iOS compiler pre-warm cancelled, releasing the Gradle daemon")
          return
        }
        if (System.nanoTime() > deadlineNanos) {
          com.skydoves.compose.hotswan.device.destroyGradleClient(process, forcibly = false)
          log("iOS compiler pre-warm exceeded ${IOS_PREWARM_TIMEOUT_SEC}s, stopping it (harmless)")
          return
        }
      }
      val secs = (System.nanoTime() - startedNanos) / 1_000_000_000.0
      val output = runCatching { outFile.readText() }.getOrDefault("")
      runCatching { outFile.delete() }
      if (process.exitValue() == 0) {
        // [note] reads the task outcomes: an UP-TO-DATE compile means konanc never ran and nothing was
        // warmed, so success is not claimed from the exit code alone.
        log(note(secs, output))
      } else {
        log("iOS compiler pre-warm exited ${process.exitValue()} (harmless — first reload just pays the cold cost)")
      }
    } catch (e: Exception) {
      log("iOS compiler pre-warm skipped: ${e.message}")
    }
  }

  /**
   * The real Gradle project path for the module rooted at [moduleDir], derived
   * from `settings.gradle(.kts)` rather than from the directory path. Returns
   * `null` when settings can't be read or doesn't pin this dir (caller then
   * falls back to the directory-derived path).
   */
  private fun gradlePathForModuleDir(moduleDir: File, baseDir: File): String? {
    val settings = File(baseDir, "settings.gradle.kts").takeIf { it.isFile }
      ?: File(baseDir, "settings.gradle").takeIf { it.isFile }
      ?: return null
    val rel = runCatching { baseDir.toPath().relativize(moduleDir.toPath()).toString() }
      .getOrNull()?.replace(File.separatorChar, '/')?.trim('/') ?: return null
    return runCatching { resolveGradlePathFromSettings(settings.readText(), rel) }.getOrNull()
  }

  /**
   * `true` if any `app` or `app-*` directory at the project root applies the plugin, in which case
   * [InterpreterCompilerGradlePlugin.propagateToSubprojects] has applied it to every Compose library
   * module and their build scripts will not mention it. `app-*` covers layouts such as `app-android`
   * plus `app-shared`. Approximate (a text match), since the IDE cannot run Gradle to resolve aliases.
   *
   * Not cached: it is one [File.listFiles] of the project root plus one `readText` per matching child,
   * with no recursion. Its recursive counterpart [anyAppModuleAppliesPluginIn] is the expensive one and
   * is memoised (see [findApplicationModuleDir]).
   */
  private fun anyAppModuleAppliesPlugin(baseDir: File): Boolean {
    val appDirs = (baseDir.listFiles() ?: return false).filter { d ->
      d.isDirectory && (d.name == "app" || d.name.startsWith("app-"))
    }
    return appDirs.any { d ->
      val buildFile = File(d, "build.gradle.kts").takeIf { it.isFile }
        ?: File(d, "build.gradle").takeIf { it.isFile }
        ?: return@any false
      moduleAppliesPlugin(buildFile)
    }
  }

  /**
   * Memo for [conventionSourcesDeclareIosSimulatorTarget]: one walk per service, not per save. Null until
   * the first ask; the answer cannot change without a Gradle sync.
   */
  private var conventionIosTargetMemo: Boolean? = null

  /**
   * `true` when this build's convention-plugin sources declare an iOS simulator target, which tells
   * [iosTargetMayBeHiddenInConventionPlugins] whether a module's own silence is evidence.
   *
   * Looks only where Gradle looks for build logic: `buildSrc/` and an included build named
   * `build-logic`. `build/` output is skipped and the walk is capped, so this never makes a save slow;
   * for enormous convention sources a "no" is better than a stall.
   */
  private fun conventionSourcesDeclareIosSimulatorTarget(): Boolean {
    conventionIosTargetMemo?.let { return it }
    val basePath = project.basePath
    val answer = if (basePath == null) {
      false
    } else {
      runCatching {
        var scanned = 0
        CONVENTION_SOURCE_ROOTS
          .map { File(basePath, it) }
          .filter { it.isDirectory }
          .any { root ->
            root.walkTopDown()
              .onEnter { it.name != "build" && it.name != ".gradle" }
              .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".gradle.kts")) }
              .filter { it.length() <= MAX_CONVENTION_SOURCE_BYTES }
              .take(MAX_CONVENTION_SOURCE_FILES - scanned)
              .any { file ->
                scanned++
                resolveIosReloadTaskSuffix(file.readText()) != null
              }
          }
      }.getOrDefault(false)
    }
    conventionIosTargetMemo = answer
    return answer
  }

  /**
   * Memo for [conventionSourcesDesktopReloadTaskSuffix], one walk per service like its iOS counterpart.
   * `""` encodes "asked, found nothing" so a negative is cached too.
   */
  private var conventionDesktopSuffixMemo: String? = null

  /**
   * The desktop counterpart of [conventionSourcesDeclareIosSimulatorTarget]: [resolveDesktopReloadTaskSuffix]
   * reads only the module's own script, which declares nothing when a precompiled convention plugin supplies
   * `jvm("desktop")`, so the desktop leg would be dropped on every save. This needs the target's name (the
   * plugin registers `hotswanReload<TargetNameCap>Main`), so the convention sources are read with
   * [kmpJvmTargetReloadTaskSuffix], never the plain-JVM fallback; guessing `JvmMain` would fail the whole
   * multi-leg invocation. Bounded and cached like its iOS counterpart; the caller pairs it with
   * `src/commonMain` so a non-KMP module never gets a KMP target name.
   */
  private fun conventionSourcesDesktopReloadTaskSuffix(): String? {
    conventionDesktopSuffixMemo?.let { return it.ifEmpty { null } }
    val basePath = project.basePath
    val answer = if (basePath == null) {
      null
    } else {
      runCatching {
        var scanned = 0
        CONVENTION_SOURCE_ROOTS
          .map { File(basePath, it) }
          .filter { it.isDirectory }
          .firstNotNullOfOrNull { root ->
            root.walkTopDown()
              .onEnter { it.name != "build" && it.name != ".gradle" }
              .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".gradle.kts")) }
              .filter { it.length() <= MAX_CONVENTION_SOURCE_BYTES }
              .take(MAX_CONVENTION_SOURCE_FILES - scanned)
              .firstNotNullOfOrNull { file ->
                scanned++
                kmpJvmTargetReloadTaskSuffix(file.readText())
              }
          }
      }.getOrNull()
    }
    conventionDesktopSuffixMemo = answer.orEmpty()
    return answer
  }

  /** `src/commonMain`, the filesystem fact that makes a module Kotlin Multiplatform. */
  private fun moduleHasCommonMainSourceSet(moduleGradlePath: String): Boolean {
    val moduleDir = moduleDirOf(moduleGradlePath) ?: return false
    return File(moduleDir, "src${File.separatorChar}commonMain").isDirectory
  }

  /**
   * The directory of the module at [moduleGradlePath]: the synced model's, then Gradle's own answer when one was read
   * ([discovery]), then the path spelled as directories, which is right only for a module whose directory was not
   * set (#29 had one that was).
   */
  private fun moduleDirOf(moduleGradlePath: String): File? {
    val basePath = project.basePath ?: return null
    val synced = runCatching { GradleModelPaths.dirFor(project, moduleGradlePath) }.getOrNull()
    return synced
      ?: discovery?.second?.firstOrNull { it.path == moduleGradlePath }?.dir
      ?: File(basePath, moduleGradlePath.trimStart(':').replace(':', File.separatorChar))
  }

  /**
   * Text of the `build.gradle(.kts)` of the module at [moduleGradlePath] (e.g. `:app-android`), or `null`
   * when it cannot be located or read. [run] resolves the flavor-aware `hotReload<Variant>` task from it
   * via [resolveHotReloadTaskSuffix], and the same text answers [scriptIsAgpKmpLibrary].
   */
  private fun readModuleBuildScript(moduleGradlePath: String): String? {
    val moduleDir = moduleDirOf(moduleGradlePath) ?: return null
    val buildFile = File(moduleDir, "build.gradle.kts").takeIf { it.isFile }
      ?: File(moduleDir, "build.gradle").takeIf { it.isFile }
      ?: return null
    return runCatching { buildFile.readText() }.getOrNull()
  }

  // Accepts both the current plugin id and a legacy id; the DSL block is `hotSwanCompiler`. The predicate
  // is the pure [scriptAppliesHotSwan], which also gates the plain-JVM desktop task.
  private fun moduleAppliesPlugin(buildFile: File): Boolean = try {
    scriptAppliesHotSwan(buildFile.readText())
  } catch (_: Exception) {
    false
  }

  /**
   * `true` if the module owning [filePath] has the literal-patch fast path active on the compiler side:
   * the module or an `app`/`app-*` module applies the `hotSwanCompiler` plugin, and the file's module has
   * no `hotSwanCompiler { literalPatching.set(false) }` (or `= false`) opt-out. Its bytecode then carries
   * the `Interpreter.literalXxx(...)` wrappers, so a literal-only edit can be pushed directly.
   */
  fun moduleLiteralPatchingActive(filePath: String): Boolean {
    val basePath = project.basePath ?: return false
    val baseDir = File(basePath).absoluteFile
    val appPropagation = anyAppModuleAppliesPlugin(baseDir)
    var dir: File? = File(filePath).absoluteFile.parentFile
    while (dir != null && dir.startsWith(baseDir)) {
      val buildFile = File(dir, "build.gradle.kts").takeIf { it.isFile } ?: File(dir, "build.gradle").takeIf { it.isFile }
      if (buildFile != null) {
        return try {
          val text = buildFile.readText()
          if (!appPropagation && !moduleAppliesPlugin(buildFile)) return false
          !Regex("""literalPatching\s*(?:\.set\(\s*false\s*\)|=\s*false)""").containsMatchIn(text)
        } catch (_: Exception) {
          false
        }
      }
      dir = dir.parentFile
    }
    return false
  }

  /**
   * The last literal save's evidence as structured facts, for clients that cannot read the prose verdict
   * ([literalVerdictText], the timing line), such as an agent driving edit, reload, observe. A field on
   * the service rather than part of [Result], because [ReloadOutcome] (what the bridge reads) is owned
   * elsewhere.
   *
   * Never read it raw: it holds the last literal save's record, not necessarily the caller's.
   * [reloadEvidenceForRequest] is the freshness and fast-path filter and the only sanctioned reader.
   * `@Volatile` because it is written on the reload coroutine and read on the HTTP bridge's thread.
   */
  @Volatile
  internal var lastReloadEvidence: ReloadEvidence? = null
    private set

  /**
   * Pushes a `LITERAL_PATCH` (`0x0F`) frame (`{key → newValue}` plus `{key → typeName}`) to each selected
   * target's server, matching the compiler-emitted `Interpreter.literalXxx("file:offset", default)`
   * wrappers. The server merges the values into its literal map and triggers a state-preserving
   * recompose. No Gradle, no interpreter swap.
   */
  fun runLiteralPatch(
    patches: Map<String, String>,
    types: Map<String, String>,
    affectedGroupKeys: List<Int> = emptyList(),
    /** Push nothing when the Android app relaunched since the last reload landed. */
    declineAfterRelaunch: Boolean = false,
    /** The key the iOS leg sends a patch under when it differs from its own: an installed body's ([iosLiteralDecision]). */
    iosKeys: Map<String, String> = emptyMap(),
    log: (String) -> Unit,
  ): Result {
    if (patches.isEmpty()) return Result(false, 0, "no literal changes")
    // Segment clocks for [literalFastPathTimingLine].
    val t0 = System.nanoTime()
    val settings = HotSwanSettings.getInstance(project)
    val plan = planReloadTargets(liveSelectedSerials(settings))
    // Each selected leg has its own server: Android through `adb forward`, the in-process Desktop server
    // directly on `DESKTOP_INTERPRETER_PORT` (8621). Both selected means both are pushed; an empty
    // selection means Android.
    val targets: List<Pair<Int, String>> = buildList {
      // Android connects to the host-local forward `adbForward` just established (8640+), not the fixed
      // 8601, which a running iOS simulator may hold.
      if (plan.includeAndroid) { val lp = adbForward(settings.v2HotReloadPort, settings, log); add(lp to "Android") }
      if (plan.includeDesktop) add(DESKTOP_INTERPRETER_PORT to "Desktop")
      // Empty selection means Android, unless iOS is the target: an iOS-only literal edit must not push to
      // a nonexistent Android device. The iOS leg below pushes to the simulator's own loopback port.
      if (isEmpty() && !plan.includeIos) { val lp = adbForward(settings.v2HotReloadPort, settings, log); add(lp to "Android") }
    }

    // A relaunched app runs its installed APK without this session's reloads, and a literal patch would
    // apply one file on top of that; the structural reload re-sends them. Decided before any leg is pushed.
    val android = targets.firstOrNull { it.second == "Android" }?.first
    androidLiteralDecline(declineAfterRelaunch && android != null, androidSessionWatch) {
      lastAndroidSession ?: android?.let { probePeerHeartbeat(it) }?.let(::heartbeatSessionId)
    }?.let { return Result(false, null, it, literalDecline = it) }

    val frame = buildLiteralPatchFrame(patches, types, affectedGroupKeys)
    // End of `prep`: the plan, the device-port discovery + `adb forward`, and the frame encode. Nothing
    // has touched a simulator or a device server yet.
    val tPrep = System.nanoTime()

    // `confirm` is measured at its own call site rather than around `pushes`: [confirmLiteralPatchRender]
    // runs inside [pushTo], and the device settle it waits on would otherwise be reported as socket time.
    // Accumulated across legs; `targets` is mapped sequentially, so a plain local suffices. Measured with
    // `.also`, so the instrumentation cannot replace the confirm's own value.
    var confirmNanos = 0L

    // The iOS leg's confirm, accumulated separately because it is spent inside the `ios` segment. Each
    // segment is measured where it happens and subtracted from its bracket, so `ios=` stays "reaching the
    // simulators" and the device settle appears under `confirm=`.
    var iosConfirmNanos = 0L

    fun pushTo(targetPort: Int): LiteralLegPush {
      return try {
        java.net.Socket(java.net.InetAddress.getByName("127.0.0.1"), targetPort).use { socket ->
          socket.soTimeout = 8000
          socket.tcpNoDelay = true
          socket.getOutputStream().apply { write(frame); flush() }
          val input = java.io.DataInputStream(socket.getInputStream())
          val type = input.readByte()
          if (type != FRAME_TYPE_LITERAL_PATCH_RESPONSE) {
            // 0x1c is the iOS simulator server's response frame: this host port is held by a simulator, not
            // the Android device server. The 8640+ range should prevent that collision; name it clearly.
            val hint = if (type == 0x1c.toByte()) {
              " — 0x1c is the iOS simulator server's frame: host port $targetPort is held by an iOS sim, " +
                "not the Android device (host-port collision). Is an iOS sim bound to $targetPort?"
            } else ""
            return LiteralLegPush(
              Result(false, 0, "unexpected response frame 0x${type.toUByte().toString(16)} (expected 0x10)$hint"),
            )
          }
          val size = input.readInt()
          if (size !in 0..1_000_000) return LiteralLegPush(Result(false, 0, "response size $size out of range"))
          val respJson = String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
          val ok = Regex(""""ok"\s*:\s*(true|false)""").find(respJson)?.groupValues?.get(1) == "true"
          val patched = Regex(""""patched"\s*:\s*(\d+)""").find(respJson)?.groupValues?.get(1)?.toIntOrNull() ?: 0
          val msg = Regex(""""message"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(respJson)?.groupValues?.get(1).orEmpty()
          // `patched` counts map insertions, not what the screen did: the device replies before its
          // recompose is posted, and `patched` equals what we sent whether or not any compiler-emitted
          // wrapper reads those keys (a literal inside a memoized lambda, or an unwrapped `res:*` call
          // site). A runtime that reports a generation here answers the render-confirm frame.
          val generation = Regex(""""reloadGeneration"\s*:\s*(-?\d+)""")
            .find(respJson)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
          // The verdict travels in its own field, never inside `Result.message`:
          // [aggregateLiteralPatchResults] rebuilds the text from `reloadedCount` and would drop it.
          if (ok) {
            LiteralLegPush(
              Result(true, patched, "patched $patched literal(s) via 0x0F"),
              confirm = if (generation >= 0) {
                val confirmAt = System.nanoTime()
                confirmLiteralPatchRender(targetPort, generation)
                  .also { confirmNanos += System.nanoTime() - confirmAt }
              } else {
                LiteralPatchEvidence.notAsked()
              },
            )
          } else {
            LiteralLegPush(
              Result(false, patched, "server rejected literal patch${if (msg.isNotEmpty()) ": $msg" else ""}"),
            )
          }
        }
      } catch (e: java.net.ConnectException) {
        LiteralLegPush(
          Result(
            false, 0,
            "couldn't connect to HotSwanV2Server on 127.0.0.1:$targetPort (app not running / `adb forward` missing?)",
          ),
        )
      } catch (e: Exception) {
        LiteralLegPush(Result(false, 0, "literal patch push failed: ${e.message}"))
      }
    }

    // Push to every selected leg's server, then aggregate conservatively (each selected leg is a real app
    // that must update):
    //  - ok = every leg ok, so one failed leg (e.g. the Desktop server down while Android is co-selected)
    //    makes the caller run its full-reload fallback instead of leaving that app stale;
    //  - reloadedCount = the minimum per-leg patched count, not the sum: the caller requires
    //    `applied >= changes.size`, so a leg that patched fewer must force the full reload.
    //
    // iOS simulator leg: the simulator shares host loopback, so the IDE resolves the app's own server port
    // from `<container>/Documents/hotswan_v2_port` (via `simctl get_app_container`) and pushes a binary
    // 0x0F frame (the K/N codec has no JSON). One frame is encoded once and pushed to every selected
    // booted simulator; any failure falls back to the full reload.
    // `res:{type}:{name}` keys are Android resource values (ResourceWrapTransformer) that no iOS build can
    // consume, so they are stripped from the iOS push and counted as satisfied for the iOS term; the
    // Android leg's own count still enforces them.
    val iosPatches = patches.filterKeys { !it.startsWith("res:") }.mapKeys { (key, _) -> iosKeys[key] ?: key }
    val iosResults: List<Pair<String, LiteralLegPush>> = if (plan.includeIos && plan.iosUdids.isNotEmpty()) {
      if (iosPatches.isEmpty()) {
        log("literal patch: resource-only batch — iOS has no resource consumers by construction; iOS leg skipped")
        emptyList()
      } else {
        val iosTypes = types.filterKeys { !it.startsWith("res:") }.mapKeys { (key, _) -> iosKeys[key] ?: key }
        val resCount = patches.size - iosPatches.size
        val iosFrame = encodeIosLiteralFrame(iosPatches, iosTypes)
        // The bundle id is resolved per UDID inside the push (a blank Settings field auto-detects it), so
        // one session can drive two simulators running different apps.
        val configuredBundleId = settings.iosBundleId.trim()
        // An unreachable simulator (not booted, or gone) is skipped with a note and no leg; a booted one that
        // fails, or one `simctl` cannot report on, stays a hard error ([planIosLiteralLegs]). Simulators the
        // shared booted list ([bootedIosUdidsCached]) shows as not booted are never pushed to, but their
        // state is still read ([iosHeldBackSimulatorStates] → [iosSimulatorUnreachable]), so the gate changes
        // what is spent, not the verdict; [iosSimulatorIsLive] is the same predicate the log tail and the
        // pre-warm use. The note is said once per situation ([iosLiteralSkipSituation]) and the probe runs
        // only when it will say something new; only states a real probe called unreachable are reused
        // ([reusableIosSkipStates]).
        val bootedUdids = bootedIosUdidsCached()
        val situation = iosLiteralSkipSituation(plan.iosUdids, bootedUdids)
        val said = iosLiteralSkipMemo?.takeIf { it.situation == situation }
        val heldBackStates = iosHeldBackSimulatorStates(
          heldBack = plan.iosUdids.filterNot { udid -> iosSimulatorIsLive(udid, bootedUdids) },
          remembered = said?.states.orEmpty(),
          probe = ::simulatorStatus,
        )
        val legPlan = planIosLiteralLegs(
          outcomes = plan.iosUdids.map { udid ->
            if (iosSimulatorIsLive(udid, bootedUdids)) {
              pushIosLiteralPatch(udid, configuredBundleId, iosFrame, log) { iosConfirmNanos += it }
            } else {
              notBootedIosLiteralOutcome(udid, heldBackStates.getValue(udid))
            }
          },
          bundleId = configuredBundleId,
          notApplicableKeyCount = resCount,
          alreadySaid = said != null,
        )
        legPlan.notes.forEach(log)
        iosLiteralSkipMemo = IosLiteralSkipMemo(situation, reusableIosSkipStates(heldBackStates))
        legPlan.legs
      }
    } else {
      // No simulator is targeted, so the situation the skip note described no longer exists; forgetting it
      // makes deselecting and reselecting a shut-down simulator report it again.
      iosLiteralSkipMemo = null
      emptyList()
    }
    // End of `ios`: the booted enumeration plus every selected simulator's push or skip.
    val tIos = System.nanoTime()

    // Each leg's push keeps its verdict in [LiteralLegPush]; it is unwrapped below into `legVerdicts`.
    val pushes = targets.map { (p, label) -> label to pushTo(p) }
    // Everything this save could spend has been spent; what follows is string building. Logged above the
    // aggregation so the line appears on every outcome, including the fallbacks below, since the slow
    // saves are the ones that fall back. (It must also precede `results`: the anti-vacuity guard is
    // pinned as the first statement after that line.)
    val tEnd = System.nanoTime()
    val timing = LiteralFastPathTiming(
      prepMs = (tPrep - t0) / 1_000_000L,
      // The iOS leg's confirm happened inside the ios segment, so it is subtracted from that one.
      iosMs = (tIos - tPrep - iosConfirmNanos) / 1_000_000L,
      // `confirm` happened inside the push, so it is subtracted rather than double-counted.
      pushMs = (tEnd - tIos - confirmNanos) / 1_000_000L,
      confirmMs = (confirmNanos + iosConfirmNanos) / 1_000_000L,
      totalMs = (tEnd - t0) / 1_000_000L,
    )
    log(
      literalFastPathTimingLine(timing),
    )
    // The same save as structured facts, recorded here because every exit below passes this point, so
    // failed and incomplete saves leave a record too.
    lastReloadEvidence = ReloadEvidence(
      tsMillis = System.currentTimeMillis(),
      timing = timing,
      legs = pushes.map { (label, leg) ->
        ReloadEvidenceLeg(
          target = label,
          pushAccepted = leg.pushAccepted,
          keysAccepted = leg.result.reloadedCount,
          confirm = leg.confirm ?: LiteralPatchEvidence.notAsked(),
        )
      } + iosResults.map { (label, leg) ->
        // The K/N runtime answers the `0x1F` render-confirm, so an iOS leg carries its own measurement;
        // NOT_ASKED marks legs that were not asked (a failed push, an older runtime, no consumer site on
        // that device). Listed either way: a pushed leg missing from this array would read as "not
        // targeted".
        ReloadEvidenceLeg(
          target = label,
          pushAccepted = leg.pushAccepted,
          keysAccepted = leg.result.reloadedCount,
          confirm = leg.confirm ?: LiteralPatchEvidence.notAsked(),
        )
      },
    )
    val legVerdicts = (pushes + iosResults).mapNotNull { (label, leg) ->
      // No space after the colon: every verdict already starts with its own separator (it is a suffix).
      leg.verdict.takeIf { it.isNotBlank() }?.let { "$label:$it" }
    }
    val results = pushes.map { (label, leg) -> label to leg.result } +
      iosResults.map { (label, leg) -> label to leg.result }
    // Anti-vacuity guard: zero legs is red, so a skipped iOS simulator contributing no leg can never make
    // this green over nothing. It must stay the first statement after `results`; a test pins its position,
    // not just its text.
    //
    // An iOS-only session lands here with empty `targets`, not because selecting a simulator disables the
    // Android leg (`includeAndroid = anyAndroid || !(includeDesktop || includeIos)`, so an Android serial
    // selected alongside a simulator keeps its leg), but because the "no selection means Android" default
    // above is off when iOS is selected.
    if (results.isEmpty()) return Result(false, 0, "no reachable literal-patch target (Android/Desktop/iOS)")
    val allOk = results.all { it.second.ok }
    val minPatched = results.minOfOrNull { it.second.reloadedCount ?: 0 } ?: 0
    val summary = results.joinToString("; ") { (label, r) ->
      if (r.ok) "$label: patched ${r.reloadedCount ?: 0}" else "$label: FAILED (${r.message})"
    } + if (legVerdicts.isEmpty()) "" else " | " + legVerdicts.joinToString("; ")
    return if (allOk) {
      Result(true, minPatched, summary)
    } else {
      Result(false, minPatched, "literal patch incomplete — $summary")
    }
  }

  /**
   * Resolves the iOS simulator app's reload-server port: `simctl get_app_container <udid> <bundleId> data`,
   * then `<container>/Documents/hotswan_v2_port` (the file the op-stream fast path also reads). The
   * simulator shares host loopback, so the port is dialable at `127.0.0.1:<port>` without `adb forward`.
   * Null when the bundle id is blank, `simctl` fails, or the port file is absent or blank (app not running,
   * or its server not started); the caller then fails the leg and full-reloads.
   */
  private fun resolveIosServerPort(udid: String, bundleId: String): Int? {
    if (bundleId.isEmpty()) return null
    val key = iosContainerCacheKey(udid, bundleId)
    val now = System.currentTimeMillis()
    // A remembered container is used only while it still holds a readable port file and the entry is
    // within its TTL. The port-file read was needed anyway; the TTL bounds what that read cannot detect
    // (see [iosContainerCache]).
    iosContainerCache[key]?.let { (stamp, cached) ->
      if (memoIsFresh(stamp, now, IOS_CONTAINER_MEMO_TTL_MS)) {
        readIosServerPortFile(File(cached))?.let { return it }
      }
      iosContainerCache.remove(key)
    }
    return try {
      // Through a bounded command runner, so a wedged CoreSimulator that never closes the pipe cannot park
      // this thread (it runs on the reload coroutine and the connection poll).
      val container = simctlIosAppDataContainer(udid, bundleId).orEmpty()
      if (container.isEmpty()) return null
      iosContainerCache[key] = now to container
      readIosServerPortFile(File(container))
    } catch (_: Exception) {
      null
    }
  }

  /**
   * The answering image's token for [bundleId] on [udid], read from the same port file and through the
   * same container memo as [resolveIosServerPort], so a steady-state save spawns nothing for it.
   */
  private fun resolveIosServerImage(udid: String, bundleId: String): String? {
    if (resolveIosServerPort(udid, bundleId) == null) return null
    val container = iosContainerCache[iosContainerCacheKey(udid, bundleId)]?.second ?: return null
    return readIosServerImageFile(File(container))
  }

  /**
   * Data-container paths from `xcrun simctl get_app_container`, remembered per (udid, bundle id), since
   * that spawn dominates the iOS leg's cost.
   *
   * Only the path is cached, never the port: the port is read from
   * `<container>/Documents/hotswan_v2_port` on every save, off the host filesystem. An entry is
   * invalidated by:
   *  1. A reinstall: `simctl uninstall` deletes the data container, so the port-file read fails and the
   *     entry is dropped on the spot.
   *  2. A failed push to a reachable simulator ([pushIosLiteralPatch]). An unreachable or shut-down one
   *     does not evict, or every save would re-enumerate while the simulator is off.
   *  3. [IOS_CONTAINER_MEMO_TTL_MS], for what (1) cannot see: a lingering directory with a readable port
   *     file can name a port that now belongs to another app's server, and the K/N op-stream server has
   *     no heartbeat identity to ask (unlike Android). The TTL bounds that staleness to seconds while a
   *     save burst still collapses to one spawn.
   */
  private val iosContainerCache: MutableMap<String, Pair<Long, String>> = java.util.concurrent.ConcurrentHashMap()

  /** Key of [iosContainerCache]. `\u0000` cannot occur in a UDID or a bundle id. */
  private fun iosContainerCacheKey(udid: String, bundleId: String): String = "$udid\u0000$bundleId"

  /**
   * True only on positive evidence that [bundleId]'s app is not running on [udid]. A port that answers is
   * a running app. One that does not is checked through `launchctl list` rather than refused on the spot:
   * the port file is written after bind, so a server still starting refuses for a moment after launch. A
   * `simctl` that cannot answer proves nothing.
   */
  private fun iosAppNotRunning(udid: String, bundleId: String): Boolean {
    if (bundleId.isEmpty()) return false
    val port = resolveIosServerPort(udid, bundleId)
    if (port != null && loopbackAnswers(port)) return false
    val listing = runCommandBounded(
      ProcessBuilder("xcrun", "simctl", "spawn", udid, "launchctl", "list"),
      SIMCTL_TIMEOUT_MS,
    ).outputOrNull() ?: return false
    return !iosLaunchctlListsRunningApp(listing, bundleId)
  }

  /** Whether something accepts a connection on the simulator's loopback [port] within 300 ms. */
  private fun loopbackAnswers(port: Int): Boolean = try {
    java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 300) }
    true
  } catch (@Suppress("SwallowedException") e: java.io.IOException) {
    false // refused or timed out: the answer asked for, not a failure to report
  }

  /**
   * One standalone Hot Reload at a time: a double press must not queue a second build behind the first.
   * Any other build it meets, including a session's, it waits for at the build permit.
   */
  private val manualReloadInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

  /** Claims the manual reload; `false` when one is already running. */
  internal fun beginManualReload(): Boolean = manualReloadInFlight.compareAndSet(false, true)

  internal fun endManualReload() {
    manualReloadInFlight.set(false)
  }

  /**
   * Tells the literal analyzer which files' compiled bodies this iOS output delivered
   * ([compiledSourceClaims]). A delta that landed but named no files came from an older Gradle plugin:
   * every file the literal path moved away from its compile is then unknown, which costs a structural
   * reload, never a stale screen.
   */
  private fun recordCompiledSources(output: String) {
    val claims = compiledSourceClaims(output)
    com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.compileDelivered(
      claims = claims.filterKeys { it != HOTSWAN_COMPILED_UNNAMED },
      unnamed = compiledSourcesUnnamed(claims, output),
    )
  }

  /** What the instant reload has installed as interpreted bodies; see [IosInterpretedFiles]. */
  private val iosInterpretedFiles = IosInterpretedFiles()

  /** This session found no resident reload task in the project's Gradle plugin; see [iosResidentFirst]. */
  @Volatile private var iosResidentUnsupported: Boolean = false

  /** Resident saves wait out an app that runs a delivered framework; see [IosResidentLatch]. */
  private val iosResidentLatch = IosResidentLatch()

  /** The launch the last iOS reload landed in; see [IosLaunchWatch]. */
  private val iosLaunchWatch = IosLaunchWatch()

  /** The Android app process the last reload landed in; see [AndroidSessionWatch]. */
  private val androidSessionWatch = AndroidSessionWatch()

  /**
   * An Android reload landed: remember the process it landed in, from this save's forward or, when that
   * forward heard none, asked now.
   */
  internal fun noteAndroidReloadLanded() {
    val settings = HotSwanSettings.getInstance(project)
    if (!planReloadTargets(liveSelectedSerials(settings)).includeAndroid) return
    androidSessionWatch.landed(lastAndroidSession ?: probePeerHeartbeat(lastAndroidLocalForwardPort)?.let(::heartbeatSessionId))
  }

  /** A reload landed on [udids]: the launch it landed in is what the next literal save is checked against. */
  internal fun noteIosReloadLanded(udids: List<String>, configuredBundleId: String) {
    if (udids.isNotEmpty()) iosLaunchWatch.landed(iosNewestLaunchStamp(udids, configuredBundleId))
  }

  /** Whether the app launched again on any of [udids] after the last reload landed. */
  internal fun iosRelaunchedSinceLastReload(udids: List<String>, configuredBundleId: String): Boolean =
    udids.isNotEmpty() && iosLaunchWatch.relaunched(iosNewestLaunchStamp(udids, configuredBundleId))

  /** The newest app launch among [udids], or `0` when there are none or any one is unreadable. */
  private fun iosNewestLaunchStamp(udids: List<String>, configuredBundleId: String): Long {
    val stamps = udids.map { udid -> iosAppLaunchStamp(udid, iosBundleIdFor(udid, configuredBundleId)) }
    return if (stamps.isEmpty() || stamps.any { it <= 0L }) 0L else stamps.max()
  }

  /**
   * The [files] whose composables run an interpreted body in the app on every one of [udids], as far as
   * this service knows. Uses the oldest simulator's launch stamp; an unreadable one keeps every mark.
   */
  internal fun iosInterpretedAmong(files: Collection<String>, udids: List<String>, configuredBundleId: String): List<String> {
    if (udids.isEmpty() || files.isEmpty()) return emptyList()
    return iosInterpretedFiles.interpretedAmong(files, iosOldestLaunchStamp(udids, configuredBundleId))
  }

  /**
   * Whether the literal [changes] of the saved [changedFiles] reach every reader on [udids], and the key
   * the iOS leg sends each under ([iosLiteralDecision]). A key's file is the saved file of that name; a
   * compile baseline is matched to the installed streams by its source hash.
   */
  internal fun iosLiteralDecision(
    changes: List<String>,
    changedFiles: Collection<String>,
    udids: List<String>,
    configuredBundleId: String,
  ): IosLiteralDecision {
    if (udids.isEmpty() || changes.isEmpty()) return IosLiteralDecision.Allow(emptyMap())
    val byName = changedFiles.groupBy { File(it).name }
    val located = changes.map { key -> byName[key.substringBeforeLast(':')]?.singleOrNull() to key }
    return iosInterpretedFiles.literalDecision(located, iosOldestLaunchStamp(udids, configuredBundleId)) { path ->
      com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer.compileBaselineTextFor(path)
        ?.let { com.skydoves.compose.hotswan.analyzer.LiteralKeyManifestReader.sourceHash(it) }
    }
  }

  /** The oldest app launch among [udids], or `0` when there are none or any one is unreadable. */
  private fun iosOldestLaunchStamp(udids: List<String>, configuredBundleId: String): Long {
    val stamps = udids.map { udid -> iosAppLaunchStamp(udid, iosBundleIdFor(udid, configuredBundleId)) }
    return if (stamps.isEmpty() || stamps.any { it <= 0L }) 0L else stamps.min()
  }

  /** The app's launch stamp on [udid] ([IOS_CONTAINER_MARKER_NAME]'s mtime), through the admitted container memo. */
  private fun iosAppLaunchStamp(udid: String, bundleId: String): Long {
    if (resolveIosServerPort(udid, bundleId) == null) return 0L
    val container = iosContainerCache[iosContainerCacheKey(udid, bundleId)]?.second ?: return 0L
    return File(container, "Documents/$IOS_CONTAINER_MARKER_NAME").takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L } ?: 0L
  }

  /**
   * The bundle id of the app to act on for simulator [udid], or `""` when it is neither configured nor
   * discoverable. Shares [iosBundleIdCache] and [simctlListApps] with the literal fast path, so callers
   * such as the diagnostics relaunch never spawn an enumeration of their own.
   *
   * Never invalidates on failure the way [pushIosLiteralPatch] does: a relaunch that misses must not
   * evict an id the next literal push would have used.
   */
  internal fun iosBundleIdFor(udid: String, configuredBundleId: String): String =
    resolveIosBundleId(
      udid.trim().removePrefix(IOS_SERIAL_PREFIX),
      configuredBundleId,
      iosBundleIdCache,
      ::simctlListApps,
    ).bundleId

  /**
   * Apps installed on simulator [udid] via `xcrun simctl listapps <udid>` (an old-style plist keyed by
   * bundle id), or `null` when `simctl` is unavailable, fails or prints nothing. Kept separate so the pure
   * [parseSimctlListApps] and [resolveIosBundleId] are testable with an injected enumerator. The output is
   * large, so it is drained on a daemon thread while the deadline is enforced (see [runCommandBounded]).
   */
  private fun simctlListApps(udid: String): String? = simctlIosListApps(udid)

  /**
   * Pushes a pre-encoded LITERAL_PATCH `0x0F` [frame] to one booted simulator's reload server and parses
   * the `0x10` reply. A missing port, unreachable server or rejected patch gives `ok=false`, so the
   * aggregate in [runLiteralPatch] falls back to the full Gradle reload.
   *
   * The target app id comes from [resolveIosBundleId]: [configuredBundleId] (Settings) always wins, and
   * only a blank one triggers auto-detection (the installed app whose data container holds the
   * reload-server port file). A failed push to a discovered id drops the cache entry
   * ([shouldInvalidateIosBundleIdCache]) so a reinstall under a different id recovers on the next save.
   */
  private fun pushIosLiteralPatch(
    udid: String,
    configuredBundleId: String,
    frame: ByteArray,
    log: (String) -> Unit,
    onConfirmNanos: (Long) -> Unit,
  ): IosLiteralSimOutcome {
    val freshlyDetected = !iosBundleIdCache.containsKey(udid)
    val resolution = resolveIosBundleId(udid, configuredBundleId, iosBundleIdCache, ::simctlListApps)
    if (freshlyDetected && resolution.source == IosBundleIdSource.DISCOVERED) {
      log("iOS: auto-detected bundle id '${resolution.bundleId}' on ${udid.take(8)} (it owns $IOS_PORT_FILE_RELATIVE_PATH)")
    }
    val push = pushIosLiteralPatchTo(udid, resolution, frame, log, onConfirmNanos)
    val result = push.result
    // Is this an error, or a simulator that is not running? `simctl` reports both with the same failure,
    // and its prose is neither stable nor localised, so ask for the state instead of pattern matching.
    // Only on this failure path, so a successful push pays nothing. Judged on whether the app took the
    // push, not on the leg: a leg failed for a stopped composition ([iosLiteralStoppedLeg]) still proved
    // the simulator, the id and the container.
    val unreachable = if (push.pushAccepted) null else iosSimulatorUnreachable(udid, simulatorStatus(udid))
    // A skip says nothing about the bundle id: evicting it for a shut-down simulator would re-enumerate
    // `simctl listapps` on every save while it stays off. A failure on a reachable simulator still evicts.
    if (unreachable == null && shouldInvalidateIosBundleIdCache(resolution.source, push.pushAccepted)) {
      iosBundleIdCache.remove(udid)
    }
    // The container memo answers a narrower question (where this id's data lives), so any failed push to
    // a reachable simulator drops it, not only a discovered-id one. Costs one spawn on the next save, and
    // only after a push has already failed.
    if (unreachable == null && !push.pushAccepted) {
      iosContainerCache.remove(iosContainerCacheKey(udid, resolution.bundleId))
    }
    return IosLiteralSimOutcome(udid, result, unreachable, push.confirm, push.pushAccepted)
  }

  /**
   * What the literal fast path already knows about the simulators the booted-UDID gate holds back, or
   * `null` when it has not looked or the situation has changed since. See [iosLiteralSkipSituation] for
   * the key and [reusableIosSkipStates] for the states it may carry.
   *
   * `@Volatile`: written by one literal save, read by the next. A lost update costs at most one extra
   * `xcrun` spawn and one repeated note, never a wrong verdict.
   */
  @Volatile private var iosLiteralSkipMemo: IosLiteralSkipMemo? = null

  /**
   * Forgets the iOS literal skip note already said this session, so the next session says it once again.
   * The session boundary is [HotSwanService.start], the same one that re-arms the iOS pre-warm's
   * once-per-session notice.
   */
  fun forgetIosLiteralSkipAnnouncement() {
    iosLiteralSkipMemo = null
  }

  /**
   * The outcome for a selected simulator the booted-UDID gate held back: the verdict a push would produce,
   * without the bundle-id and container lookup a push would spend on it.
   *
   * The diagnosis is not replaced: [status] is `simctl`'s own answer, the only exact source of the
   * (reason, remedy, bootable) triple. `Shutdown`, `Booting` and a deleted UDID need different sentences,
   * and inferring "it is Shutdown, not Booted" from a booted-list miss would tell a user to
   * `xcrun simctl boot` a simulator that no longer exists. The note, the remedy and the zero contribution
   * to the aggregate match what the push path produces.
   *
   * @param status what `xcrun simctl` says about this simulator, freshly probed or reused from a previous
   *   save in the identical situation ([iosHeldBackSimulatorStates]).
   *
   * The [Result] is read only when the simulator turns out to be reachable after all; see
   * [iosLiteralNotPushedMessage].
   */
  private fun notBootedIosLiteralOutcome(udid: String, status: IosSimStatus): IosLiteralSimOutcome =
    IosLiteralSimOutcome(
      udid,
      Result(false, 0, iosLiteralNotPushedMessage(udid, status)),
      iosSimulatorUnreachable(udid, status),
    )

  /**
   * What `xcrun simctl` says about one simulator right now, asked only after a push failed (see
   * [pushIosLiteralPatch]). A failed or timed-out `simctl list` is [IosSimStatus.Undetermined], not "not
   * booted": inventing a state would turn "no Xcode" or a timeout into "your simulator is off" and hide a
   * real error behind a wrong remedy. Undetermined keeps the hard failure.
   */
  private fun simulatorStatus(udid: String): IosSimStatus {
    val out = runCommandBounded(
      ProcessBuilder("xcrun", "simctl", "list", "devices", udid),
      SIMCTL_TIMEOUT_MS,
    ).outputOrNull() ?: return IosSimStatus.Undetermined
    return parseSimulatorState(out, udid)?.let { IosSimStatus.Known(it) } ?: IosSimStatus.Absent
  }

  /**
   * Has each simulator in [udids] drop [keys] from its app's literal overlay once a structural reload has
   * landed. An instant reload carries only a file's changed declarations, so a literal the save restored
   * to its compiled value inside a declaration it did not carry would otherwise keep the earlier patch.
   * The frame is an uninstall of no blocks with the keys as its trailer; the app drops only keys it
   * holds. Never throws. Kill switch: see [iosLiteralPatchDropEnabled].
   */
  fun dropIosLiteralPatches(keys: List<String>, udids: List<String>, configuredBundleId: String, log: (String) -> Unit) {
    if (keys.isEmpty() || !iosLiteralPatchDropEnabled()) return
    for (udid in udids) {
      val resolution = runCatching { resolveIosBundleId(udid, configuredBundleId, iosBundleIdCache, ::simctlListApps) }.getOrNull()
      val port = resolution?.bundleId?.takeIf { it.isNotEmpty() }?.let { resolveIosServerPort(udid, it) }
      val reply = if (port == null) IosLiteralDrop.NoAnswer("no reload connection") else sendIosLiteralDrop(port, keys)
      log(iosLiteralDropLine(udid, keys.size, reply))
    }
  }

  /**
   * The socket half of [pushIosLiteralPatch], kept apart so the bundle-id policy around it reads as one.
   *
   * `patched` only counts map insertions: the K/N runtime replies before its recompose is posted, and its
   * `registeredSites` registry is append-only, so a screen the user navigated away from still counts. The
   * runtime therefore appends the generation it armed after `message` (invisible to a parser that stops
   * there; see `LiteralPatchReloadCodec`), and [confirmLiteralPatchRender] answers it as on Android. A
   * reply without one (an older runtime, a refusal, or no consumer site) yields
   * [LiteralPatchEvidence.notAsked].
   *
   * [onConfirmNanos] reports the confirm's cost so it is subtracted from the `ios` segment, as the
   * Android leg does with `confirmNanos`.
   */
  private fun pushIosLiteralPatchTo(
    udid: String,
    resolution: IosBundleIdResolution,
    frame: ByteArray,
    log: (String) -> Unit,
    onConfirmNanos: (Long) -> Unit,
  ): LiteralLegPush {
    val port = resolution.bundleId.takeIf { it.isNotEmpty() }?.let { resolveIosServerPort(udid, it) }
      ?: return LiteralLegPush(Result(false, 0, iosNoServerPortMessage(udid, resolution)))
    return try {
      java.net.Socket().use { socket ->
        socket.tcpNoDelay = true
        socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2000)
        socket.soTimeout = 8000
        socket.getOutputStream().apply { write(frame); flush() }
        val input = java.io.DataInputStream(socket.getInputStream())
        val type = input.readByte()
        if (type != 0x10.toByte()) {
          return LiteralLegPush(
            Result(false, 0, "iOS: unexpected response frame 0x${type.toUByte().toString(16)} (expected 0x10) on 127.0.0.1:$port"),
          )
        }
        // The payload size tells a runtime that appends the generation from one that does not, without a
        // version handshake and without blocking on a read an older runtime never answers.
        val size = input.readInt()
        val ok = input.readByte().toInt() != 0
        val patched = input.readInt()
        val msgLen = input.readInt()
        val msgInRange = msgLen in 0..1_000_000
        val msg = if (msgInRange) {
          String(ByteArray(msgLen).also { input.readFully(it) }, Charsets.UTF_8)
        } else {
          ""
        }
        // `9` = ok(1) + patched(4) + msgLen(4). Long arithmetic so a hostile `size` cannot overflow; an
        // out-of-range `msgLen` means the message was not consumed, so nothing further may be read.
        val generation = if (msgInRange && size.toLong() - 9L - msgLen.toLong() >= 8L) {
          input.readLong()
        } else {
          NO_IOS_LITERAL_GENERATION
        }
        log("iOS literal patch → 127.0.0.1:$port: ok=$ok patched=$patched gen=$generation")
        if (!ok) {
          return@use LiteralLegPush(Result(false, patched, "iOS: ${msg.ifEmpty { "rejected" }}"))
        }
        val confirm = if (generation >= 0) {
          val confirmAt = System.nanoTime()
          confirmLiteralPatchRender(port, generation)
            .also { onConfirmNanos(System.nanoTime() - confirmAt) }
        } else {
          LiteralPatchEvidence.notAsked()
        }
        iosLiteralStoppedLeg(patched, confirm) { IosReloadHealthClient.pollJson(port) }?.let { return@use it }
        LiteralLegPush(Result(true, patched, "iOS: patched $patched"), confirm = confirm)
      }
    } catch (e: java.net.ConnectException) {
      LiteralLegPush(
        Result(false, 0, "iOS: couldn't connect to the sim reload server on 127.0.0.1:$port (app not running?)"),
      )
    } catch (e: Exception) {
      LiteralLegPush(Result(false, 0, "iOS literal push failed: ${e.message}"))
    }
  }

  /**
   * Asks the app what its composition did with the literal patch just pushed (`0x1F` request, `0x20`
   * reply).
   *
   * Uses its own connection, never throws and caps its own wait: the patch has already been applied and
   * reported, so no failure here may change that outcome. Every failure becomes a
   * [ConfirmAttribution.NO_REPLY] record, whose [literalVerdictText] is `""`.
   *
   * One implementation for both legs: the frames are the same on the Android device server and on an iOS
   * simulator's K/N server. Only the source of the generation differs (JSON on Android, eight bytes
   * appended to the binary `0x10` on iOS).
   */
  private fun confirmLiteralPatchRender(port: Int, generation: Long): LiteralPatchEvidence = runCatching {
    java.net.Socket(java.net.InetAddress.getByName("127.0.0.1"), port).use { socket ->
      socket.soTimeout = (LITERAL_CONFIRM_WAIT_MS + 2_000L).toInt()
      socket.tcpNoDelay = true
      val body = """{"generation":$generation,"waitMs":$LITERAL_CONFIRM_WAIT_MS}"""
        .toByteArray(Charsets.UTF_8)
      socket.getOutputStream().apply {
        write(
          byteArrayOf(
            FRAME_TYPE_RELOAD_CONFIRM_REQUEST,
            (body.size ushr 24).toByte(), (body.size ushr 16).toByte(),
            (body.size ushr 8).toByte(), body.size.toByte(),
          ) + body,
        )
        flush()
      }
      val input = java.io.DataInputStream(socket.getInputStream())
      if (input.readByte() != FRAME_TYPE_RELOAD_CONFIRM_RESPONSE) return@use noConfirmReply(generation)
      val size = input.readInt()
      if (size !in 0..1_000_000) return@use noConfirmReply(generation)
      literalPatchEvidence(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8), generation)
    }
  }.getOrDefault(noConfirmReply(generation))

  /**
   * A confirm that was asked and answered nothing usable (a dead socket, a frame other than `0x20`, an
   * out-of-range length, or a body without a `settled` field).
   *
   * Deliberately not [LiteralPatchEvidence.notAsked]: "asked and got silence" is what a wedged app looks
   * like, while "never asked" is a failed push or a reply without a generation. Same empty facts,
   * different remedies.
   */
  private fun noConfirmReply(generation: Long): LiteralPatchEvidence =
    LiteralPatchEvidence.unattributed(
      attribution = ConfirmAttribution.NO_REPLY,
      askedGeneration = generation.takeIf { it >= 0 },
      answeredGeneration = null,
    )

  /**
   * The host-local port for agent-driving frames (`0x17` semantics, `0x19` input action) on this
   * session's Android leg, or `null` when the selection has no Android leg (Desktop and iOS are answered
   * elsewhere or refused by name). Uses the same [adbForward] chain as [requestInspectorSnapshot]: the
   * reserved host port (8640+), never the fixed 8601 an iOS simulator may hold.
   */
  fun androidAgentPortOrNull(log: (String) -> Unit): Int? {
    val settings = HotSwanSettings.getInstance(project)
    val plan = planReloadTargets(liveSelectedSerials(settings))
    if (!plan.includeAndroid) return null
    return adbForward(settings.v2HotReloadPort, settings, log)
  }

  /**
   * Sends an `INSPECTOR_REQUEST` (`0x0D`, empty payload) frame to the running app's `HotSwanV2Server`,
   * which walks every live root composition's `CompositionData` on the main thread and replies with an
   * `INSPECTOR_DATA` (`0x0E`) frame of JSON in the `protocol/Messages.InspectorData` shape.
   *
   * Returns `null` on transport failure (app not running, forward missing, decode error; the reason goes
   * to [log]) and on a named refusal when the session targets only iOS simulators, which have no
   * inspector endpoint ([IosUnsupportedFeature.LAYOUT_INSPECTOR]).
   */
  fun requestInspectorSnapshot(log: (String) -> Unit): com.skydoves.compose.hotswan.inspector.InspectorData? {
    val settings = HotSwanSettings.getInstance(project)
    // A Desktop-only session inspects the in-process desktop server (8621, no adb); otherwise the
    // Android device server (8601 via adb forward). Both-selected defaults to the Android device.
    val plan = planReloadTargets(liveSelectedSerials(settings))
    // An iOS-only session has nothing to ask, so refuse by name before opening a socket; sending the
    // inspector frame to 8601 would reach a simulator's op-stream reload handler instead. See
    // [IosUnsupportedFeature.LAYOUT_INSPECTOR].
    iosUnsupportedFeatureRefusal(IosUnsupportedFeature.LAYOUT_INSPECTOR, plan)?.let {
      log("inspector: $it")
      return null
    }
    // Android uses the host-local forward port (8640+) that `adbForward` returns, not the fixed 8601 a
    // running iOS simulator may hold. A Desktop-only session uses its in-process 8621 (no adb).
    val port = when {
      plan.includeAndroid -> adbForward(settings.v2HotReloadPort, settings, log)
      plan.includeDesktop -> DESKTOP_INTERPRETER_PORT
      // Unreachable while [planReloadTargets] guarantees `!includeAndroid` implies Desktop or iOS and the
      // iOS-only case is refused above; kept as a safe default rather than an `error(...)`.
      else -> settings.v2HotReloadPort
    }

    val frame = ByteArray(5).apply {
      this[0] = FRAME_TYPE_INSPECTOR_REQUEST
      // 4-byte payload length: zero, the request body is empty
      this[1] = 0; this[2] = 0; this[3] = 0; this[4] = 0
    }

    return try {
      java.net.Socket(java.net.InetAddress.getByName("127.0.0.1"), port).use { socket ->
        // The inspector walk may post to the main thread and wait; the server caps that wait at 8s, so
        // allow 12s including socket slack.
        socket.soTimeout = 12_000
        socket.tcpNoDelay = true
        socket.getOutputStream().apply { write(frame); flush() }
        val input = java.io.DataInputStream(socket.getInputStream())
        val type = input.readByte()
        if (type != FRAME_TYPE_INSPECTOR_DATA) {
          log("inspector: unexpected response frame 0x${type.toUByte().toString(16)} (expected 0x0E)")
          return null
        }
        val size = input.readInt()
        if (size !in 0..10_000_000) {
          log("inspector: response size $size out of range")
          return null
        }
        val json = String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
        parseInspectorJson(json)
      }
    } catch (e: java.net.ConnectException) {
      log("inspector: couldn't connect to HotSwanV2Server on 127.0.0.1:$port (app not running / `adb forward` missing?)")
      null
    } catch (e: java.net.SocketTimeoutException) {
      log("inspector: socket timed out (UI thread wedged? heavy main-thread work in progress?)")
      null
    } catch (e: Exception) {
      log("inspector: snapshot request failed: ${e.message}")
      null
    }
  }

  /**
   * Parse the JSON payload from an `INSPECTOR_DATA` (`0x0E`) frame into the plugin-local
   * `InspectorData` mirror. Hand-rolled to keep the `:protocol` dep off the plugin
   * module's classpath (the protocol module pulls in kotlinx-serialization, which
   * would clash with the IntelliJ platform's own kotlinx-serialization version).
   *
   * Reads from a plain JSON string (the frame header was already stripped by the caller).
   */
  private fun parseInspectorJson(json: String): com.skydoves.compose.hotswan.inspector.InspectorData {
    val compositionCount = extractInt(json, "compositionCount") ?: 0
    val totalGroups = extractInt(json, "totalGroups") ?: 0
    val nodes = parseNodes(json)
    return com.skydoves.compose.hotswan.inspector.InspectorData(
      compositionCount = compositionCount,
      totalGroups = totalGroups,
      nodes = nodes,
    )
  }

  private fun parseNodes(json: String): List<com.skydoves.compose.hotswan.inspector.InspectorTreeNode> {
    val nodesIdx = json.indexOf("\"nodes\"")
    if (nodesIdx < 0) return emptyList()
    val arrayStart = json.indexOf('[', nodesIdx)
    if (arrayStart < 0) return emptyList()
    val arrayEnd = matchingBracket(json, arrayStart, '[', ']')
    if (arrayEnd < 0) return emptyList()

    val out = ArrayList<com.skydoves.compose.hotswan.inspector.InspectorTreeNode>()
    var i = arrayStart + 1
    while (i < arrayEnd) {
      val objStart = json.indexOf('{', i)
      if (objStart < 0 || objStart > arrayEnd) break
      val objEnd = matchingBracket(json, objStart, '{', '}')
      if (objEnd < 0 || objEnd > arrayEnd) break
      val obj = json.substring(objStart, objEnd + 1)
      out += com.skydoves.compose.hotswan.inspector.InspectorTreeNode(
        groupIndex = extractInt(obj, "groupIndex") ?: 0,
        key = extractInt(obj, "key") ?: 0,
        parentIndex = extractInt(obj, "parentIndex") ?: -1,
        size = extractInt(obj, "size") ?: 0,
        sourceInfo = extractString(obj, "sourceInfo").orEmpty(),
        name = extractString(obj, "name").orEmpty(),
        recomposed = extractBool(obj, "recomposed"),
      )
      i = objEnd + 1
    }
    return out
  }

  /** Find the matching closing bracket, respecting strings and escapes. -1 if unbalanced. */
  private fun matchingBracket(s: String, openIdx: Int, open: Char, close: Char): Int {
    var depth = 0
    var inString = false
    var i = openIdx
    while (i < s.length) {
      val c = s[i]
      if (inString) {
        if (c == '\\' && i + 1 < s.length) {
          i += 2; continue
        }
        if (c == '"') inString = false
      } else {
        when (c) {
          '"' -> inString = true
          open -> depth++
          close -> {
            depth--
            if (depth == 0) return i
          }
        }
      }
      i++
    }
    return -1
  }

  private fun extractInt(json: String, key: String): Int? =
    Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull()

  private fun extractString(json: String, key: String): String? {
    val m = Regex(""""${Regex.escape(key)}"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json) ?: return null
    return unescapeJson(m.groupValues[1])
  }

  private fun extractBool(json: String, key: String): Boolean =
    Regex(""""${Regex.escape(key)}"\s*:\s*(true|false)""").find(json)?.groupValues?.get(1) == "true"

  private fun unescapeJson(s: String): String {
    if ('\\' !in s) return s
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
      val c = s[i]
      if (c == '\\' && i + 1 < s.length) {
        when (s[i + 1]) {
          '"' -> { sb.append('"'); i += 2 }
          '\\' -> { sb.append('\\'); i += 2 }
          'n' -> { sb.append('\n'); i += 2 }
          'r' -> { sb.append('\r'); i += 2 }
          't' -> { sb.append('\t'); i += 2 }
          'b' -> { sb.append('\b'); i += 2 }
          'f' -> { sb.append('\u000C'); i += 2 }
          '/' -> { sb.append('/'); i += 2 }
          'u' -> {
            if (i + 5 < s.length) {
              val hex = s.substring(i + 2, i + 6)
              val cp = hex.toIntOrNull(16)
              if (cp != null) {
                sb.append(cp.toChar()); i += 6
              } else {
                sb.append(c); i++
              }
            } else {
              sb.append(c); i++
            }
          }
          else -> { sb.append(c); i++ }
        }
      } else {
        sb.append(c); i++
      }
    }
    return sb.toString()
  }

  companion object {
    /** Mirrors `Protocol.FRAME_TYPE_LITERAL_PATCH` (`:protocol` isn't on this module's classpath). */
    private const val FRAME_TYPE_LITERAL_PATCH: Byte = 0x0F
    private const val FRAME_TYPE_LITERAL_PATCH_RESPONSE: Byte = 0x10
    private const val FRAME_TYPE_INSPECTOR_REQUEST: Byte = 0x0D
    private const val FRAME_TYPE_INSPECTOR_DATA: Byte = 0x0E

    fun getInstance(project: Project): HotReloadService = project.getService(HotReloadService::class.java)
  }
}

/**
 * Builds the LITERAL_PATCH (`0x0F`) frame in one testable place. The wire format is
 * `[type:1][payloadSize:4 big-endian][payload]` with nothing before it (`Protocol.buildFrame`,
 * `HotSwanV2Server.readFrame`); an extra length prefix would be parsed by the server as type `0x00` and
 * block until its idle timeout. `LiteralPatchFrameTest` pins the payload offset.
 */
internal fun buildLiteralPatchFrame(
  patches: Map<String, String>,
  types: Map<String, String>,
  affectedGroupKeys: List<Int>,
): ByteArray {
  fun escapeJson(s: String): String = s
    .replace("\\", "\\\\").replace("\"", "\\\"")
    .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
  val json = buildString {
    append("""{"patches":{""")
    append(patches.entries.joinToString(",") { (k, v) -> """"${escapeJson(k)}":"${escapeJson(v)}"""" })
    append("""},"types":{""")
    append(types.entries.joinToString(",") { (k, v) -> """"${escapeJson(k)}":"${escapeJson(v)}"""" })
    append("""},"affectedGroupKeys":[""")
    append(affectedGroupKeys.joinToString(","))
    append("]}")
  }
  val payload = json.toByteArray(Charsets.UTF_8)
  return ByteArray(5 + payload.size).apply {
    this[0] = LITERAL_PATCH_FRAME_TYPE
    this[1] = (payload.size ushr 24).toByte()
    this[2] = (payload.size ushr 16).toByte()
    this[3] = (payload.size ushr 8).toByte()
    this[4] = payload.size.toByte()
    System.arraycopy(payload, 0, this, 5, payload.size)
  }
}

/** Mirrors `Protocol.FRAME_TYPE_LITERAL_PATCH` (`:protocol` isn't on this module's classpath). */
internal const val LITERAL_PATCH_FRAME_TYPE: Byte = 0x0F

/**
 * Best human-readable reason for a non-zero `./gradlew <hotReload…>` exit, tried in priority order. The
 * tool window shows it as `hot reload failed: <reason>` and [isRestartRequiredMessage] inspects it, so the
 * order is pinned by unit tests:
 *
 *  1. the hotReload task's own messages (`failed to talk …`, `server replied …`, `wrong-app`,
 *     `version-mismatch`), the most specific;
 *  2. Gradle's `* What went wrong:` body ([extractGradleFailureBody]), present for every ordinary task
 *     failure;
 *  3. the first `Execution failed …` line;
 *  4. the raw output tail ([gradleProcessTail]), for failures that print none of the above, such as
 *     `./gradlew` failing to launch a JVM (`ERROR: JAVA_HOME is set to an invalid directory`), a daemon
 *     startup crash or an OOM kill;
 *  5. only when the process printed nothing: an explicit "likely failed to start" hint.
 *
 * Every extractor is single-shot, so under `--continue` the other failing task paths are appended
 * ([otherFailedLegsNoteOrEmpty]), followed by the JDK, Kotlin/Native cache and compile-error remedies.
 */
internal fun resolveGradleFailureReason(output: String, exit: Int, basePath: String? = null): String {
  // `wrong-app` and `version-mismatch` are self-describing: which app answered, or the two versions and
  // the remedy, are the whole message.
  val base = Regex("hotReload: (failed to talk[^\\n]*|server replied [^\\n]*|wrong-app — [^\\n]*|version-mismatch: [^\\n]*)")
    .find(output)?.value
    ?: extractGradleFailureBody(output)
    ?: output.lineSequence().firstOrNull { it.contains("Execution failed") }
    ?: gradleProcessTail(output)?.let { "exit $exit — $it" }
    ?: "exit $exit — the Gradle process produced no output; it likely failed to start " +
      "(check the JDK / JAVA_HOME the IDE used to launch ./gradlew, or run the task in a terminal)."
  // Remedies are appended in a fixed order. The compile-error note puts the actual
  // `file:line:col unresolved reference: …` into the reason MCP, the HTTP bridge and ReloadOutcome read,
  // and is `""` unless the output carries an `e:` diagnostic.
  return base + otherFailedLegsNoteOrEmpty(output, base) +
    jdkMismatchRemedyOrEmpty(output) + nativeIncrementalCacheRemedyOrEmpty(output) +
    kotlinCompileErrorNoteOrEmpty(output, basePath)
}

/**
 * The single production entry point for "why did this reload fail?": the iOS-aware resolver when an iOS
 * leg was involved, otherwise [resolveGradleFailureReason]. A named pure dispatcher rather than an inline
 * `if` in the process-spawning caller, so both branches are behaviourally testable and the call site is
 * pinned by `IosFailureReasonWiringTest`.
 *
 * [basePath] goes to both branches: the iOS resolver falls through to [resolveGradleFailureReason] for
 * failures without a `hotswan-ios:` line (e.g. a shared-module compile error), which needs it for the
 * project-relative `file:line:col` in [kotlinCompileErrorNoteOrEmpty].
 *
 * A session refusal from Gradle plugin 2.0.0 to 2.2.0 is replaced by its remedy
 * ([rewriteLegacyGradleRefusal]) here, so every surface that reads the reason gets the remedy.
 */
internal fun resolveReloadFailureReason(
  output: String,
  exit: Int,
  basePath: String? = null,
  iosInvolved: Boolean = false,
): String = rewriteLegacyGradleRefusal(
  if (iosInvolved) {
    resolveIosGradleFailureReason(output, exit, basePath)
  } else {
    resolveGradleFailureReason(output, exit, basePath)
  },
)

/**
 * Names the failing tasks whose cause did not make it into [base] (see [resolveGradleFailureReason]).
 * Empty unless more than one task failed, which only happens in `--continue` multi-leg reloads.
 */
internal fun otherFailedLegsNoteOrEmpty(output: String, base: String): String {
  val failedTasks = parseReloadSignals(output).failedTasks
  if (failedTasks.size < 2) return ""
  val unreported = failedTasks.filterNot { base.contains(it) }
  if (unreported.isEmpty()) return ""
  return "\n\n[HotSwan] ${unreported.size} more task(s) FAILED in this reload (`--continue` runs every " +
    "leg, so each one's own cause is in the full log): ${unreported.joinToString(", ")}. Re-run without " +
    "`-q` to see them."
}

/**
 * Appends a remedy when the Gradle output shows a JDK problem. Hot reload spawns its own `./gradlew` with
 * the IDE's `JAVA_HOME`, which can differ from the "Gradle JVM" a normal Android Studio build uses, so the
 * app builds while hot reload's gradlew dies at launch or dependency resolution. No JDK is picked
 * automatically (that could break a build that would otherwise succeed); the message points at the two
 * user-controlled settings. Returns `""` without a JDK signature; matched case-insensitively.
 */
internal fun jdkMismatchRemedyOrEmpty(output: String): String {
  val hit = JDK_FAILURE_SIGNATURES.any { output.contains(it, ignoreCase = true) }
  if (!hit) return ""
  return "\n\n[HotSwan] This looks like a JDK mismatch. Hot reload runs its own ./gradlew with " +
    "the IDE's JAVA_HOME, which may differ from the \"Gradle JVM\" your normal build uses — that " +
    "is why the app builds but hot reload does not. Point hot reload at the right JDK: Settings → " +
    "Tools → Compose HotSwan → Environment Variables (add JAVA_HOME=/path/to/jdk), or set " +
    "org.gradle.java.home=/path/to/jdk in your project's gradle.properties."
}

/**
 * Explains a Kotlin/Native compilation-cache failure. With `kotlin.incremental.native=true`,
 * `linkHotswanReload…FrameworkIosSimulatorArm64` can die inside the K/N cache builder before the task body
 * runs, leaving only a raw compiler assertion:
 *
 * ```
 * AssertionError: Lowering ReturnsInsertion: phases [Autobox, Coroutines, Enums] are required, but not satisfied
 * Failed to build cache for …/klib/shared
 * ```
 *
 * `Failed to build cache for` has a single emitter (`backend.konan.CacheBuilder.tryBuildingLibraryCache`)
 * and identifies Kotlin/Native on its own; `are required, but not satisfied` comes from the shared
 * `config.phaser.NamedCompilerPhase` (also used by JVM, JS and Wasm), and this helper also runs on the
 * non-iOS branch, so it only counts alongside a [NATIVE_CONTEXT_SIGNATURES] marker. The message says
 * "looks like" because HotSwan's own lambda hoisting can produce the same `CacheBuilder` line
 * (`ComposableThunkInjector.rebuiltBodyIsLinkable`), and it also names `kotlin.native.cacheKind=none`,
 * since KGP's auto-cache ignores `kotlin.incremental.native=false`. Returns `""` when nothing matches.
 */
internal fun nativeIncrementalCacheRemedyOrEmpty(output: String): String {
  val cacheBuilderFailed = output.contains("Failed to build cache for")
  val loweringPrerequisiteAssertion = output.contains("are required, but not satisfied") &&
    NATIVE_CONTEXT_SIGNATURES.any { output.contains(it) }
  if (!cacheBuilderFailed && !loweringPrerequisiteAssertion) return ""
  return "\n\n[HotSwan] This looks like a Kotlin/Native compilation-CACHE failure rather than a hot " +
    "reload failure — the compiler aborted inside its own cache builder, so the reload never even " +
    "ran. Clear the cache and retry: re-run with -Pkotlin.incremental.native=false, or delete the " +
    "kotlin-native-ic-cache directory under the FAILING module's build/ folder (each module has its " +
    "own); a clean rebuild also clears it. If incremental native compilation is already off, the " +
    "cache being built is KGP's auto-cache instead, which that flag does not affect — use " +
    "-Pkotlin.native.cacheKind=none for those. If the same error survives a cache-free run it is a " +
    "genuine compile/link error, so report it with the full Gradle log rather than retrying."
}

/**
 * Markers that the failing output really is a Kotlin/Native compile/link, used to qualify the
 * backend-agnostic lowering-prerequisite assertion (see [nativeIncrementalCacheRemedyOrEmpty]).
 * All four are KN-exclusive vocabulary that a JVM/Android Gradle failure has no reason to contain.
 */
private val NATIVE_CONTEXT_SIGNATURES: List<String> = listOf(
  "klib",
  "konan",
  "kotlin-native",
  "cinterop",
)

/** Wrapper / daemon / Gradle phrasings that mean "wrong or missing Java runtime". */
private val JDK_FAILURE_SIGNATURES: List<String> = listOf(
  "JAVA_HOME is set to an invalid directory",
  "JAVA_HOME is not set",
  "no 'java' command could be found",
  "Unable to locate a Java Runtime",
  "requires at least JVM runtime version",
  "has been compiled by a more recent version of the Java Runtime",
  "Unsupported class file major version",
  "Could not determine java version",
)

/**
 * iOS counterpart of [resolveGradleFailureReason], used when an iOS leg was involved. The iOS task throws
 * `GradleException("hotswan-ios: …")`, so the reason is that line, verbatim, plus a signature-matched remedy
 * ([iosFailureRemedyOrEmpty]). Heads in [IosOutcomeMarkers.NEVER_A_FAILURE_REASON] are skipped (the first
 * match wins, so an informational head would displace the real cause), and a cross-leg `hotReload:` server
 * message (`RESTART_REQUIRED`, `failed to talk`) defers to the generic resolver, which surfaces it first.
 *
 * Without a `hotswan-ios:` failure line it falls through to the generic resolver. Causes of failing non-iOS
 * tasks are appended ([nonIosFailureCausesOrEmpty]), and [basePath] keeps compile errors project-relative.
 */
internal fun resolveIosGradleFailureReason(output: String, exit: Int, basePath: String? = null): String {
  val hasServerMessage = Regex("hotReload: (failed to talk|server replied )").containsMatchIn(output)
  val iosLine = if (hasServerMessage) {
    null
  } else {
    output.lineSequence()
      .map { it.trim() }
      .filter { line ->
        // All exclusions live in one list; see [IosOutcomeMarkers.NEVER_A_FAILURE_REASON].
        line.contains("hotswan-ios:") &&
          IosOutcomeMarkers.NEVER_A_FAILURE_REASON.none { head -> line.contains(head) }
      }
      .map { it.substring(it.indexOf("hotswan-ios:")).trim() }
      .firstOrNull()
  }
  return iosLine?.let {
    it + iosFailureRemedyOrEmpty(output) + nonIosFailureCausesOrEmpty(output) +
      // The same Kotlin/Native cache and compile-error remedies the generic resolver appends, so an
      // iOS-led failure still carries the user's own `e: file:line:col` diagnostics (e.g. a `--continue`
      // reload where the Android leg fails to compile). Both are `""` without their signature. The JDK
      // remedy is not appended: a JDK launch failure produces no task output, so no `hotswan-ios:` line
      // can exist.
      nativeIncrementalCacheRemedyOrEmpty(output) + kotlinCompileErrorNoteOrEmpty(output, basePath)
  } ?: resolveGradleFailureReason(output, exit, basePath)
}

/**
 * Causes of every failing task that is not an iOS reload task, appended to an iOS-led failure reason so a
 * mixed `--continue` reload never hides the Android or Desktop error behind the iOS one. `""` when every
 * failing task is an iOS reload task or no task-failure block exists.
 *
 * Attributed per failure block ([failureBlocksByTask]), as in [routeRestartRequired]: under `--continue`
 * (especially with `org.gradle.parallel=true`) legs interleave, so a whole-output scan would attribute by
 * print order. The cause is the block's first `> ` line that is not Gradle boilerplate.
 */
internal fun nonIosFailureCausesOrEmpty(output: String, limit: Int = 3): String {
  val others = failureBlocksByTask(output).filterNot { isIosReloadTaskPath(it.first) }
  if (others.isEmpty()) return ""
  val rendered = others.take(limit).map { (task, block) ->
    val cause = block.lineSequence()
      .map { it.trim() }
      .firstOrNull { it.startsWith("> ") && GRADLE_BOILERPLATE_CAUSES.none { b -> it.startsWith(b) } }
      ?.removePrefix("> ")?.trim()
    if (cause.isNullOrEmpty()) task else "$task — $cause"
  }
  val more = if (others.size > limit) " (+${others.size - limit} more)" else ""
  return "\n\n[HotSwan] Another task in this reload ALSO failed (`--continue` runs every leg, so its own " +
    "cause is in the full log): ${rendered.joinToString("; ")}$more"
}

/** `> ` lines inside a Gradle failure block that are never the cause; see [nonIosFailureCausesOrEmpty]. */
private val GRADLE_BOILERPLATE_CAUSES: List<String> =
  listOf("> Task ", "> Run with", "> Get more help", "> Try:")

/**
 * A fresh, all-lowercase session salt for the iOS reload framework base name: base-36 wall-clock millis
 * (e.g. `m2x7q1ab`).
 *
 * The base name must be unique for the life of the running app process, not just one IDE session. The
 * reload container `dlopen`s a delivered `hotswanreload<N>.framework`, remembers the name in a
 * process-lifetime set (`HotSwanReloadContainer.pollFramework`) and silently skips any later framework
 * with that name. Delivered frameworks stay in the app's `Documents` across IDE sessions, so a counter
 * that restarts with the IDE would reissue names the app already loaded; those deliveries would never be
 * acknowledged and every later save would fall back to a full Kotlin/Native relink.
 *
 * Wall-clock rather than a persisted counter: no state on disk, it survives a project reopen, a plugin
 * reinstall and a second IDE window on the same app, and it is monotonic, so a later session never reuses
 * an earlier one's names. Base 36 keeps it short and lowercase; the base name becomes the framework's
 * ObjC class prefix and Kotlin/Native does not lowercase it.
 */
internal fun newIosReloadSessionTag(epochMillis: Long = System.currentTimeMillis()): String =
  java.lang.Long.toString(epochMillis, Character.MAX_RADIX)

/**
 * The `-PhotswanIosBaseName` value for reload [n] of session [sessionTag]: `hotswanreload<tag><n>`.
 * [sessionTag] makes it unique across sessions (see [newIosReloadSessionTag]) and [n] within one. The
 * `hotswanreload` stem is user-visible in every `hotswan-ios: delivered …` line and in the Gradle task's
 * CLI remedy.
 */
internal fun iosReloadBaseName(sessionTag: String, n: Int): String = "hotswanreload$sessionTag$n"

/**
 * Appends a remedy for a known iOS simulator failure signature, like [jdkMismatchRemedyOrEmpty]: `""`
 * unless a known signature is present, so an unrecognised `hotswan-ios:` failure is still surfaced, just
 * without a hint. Each signature maps to the single actionable next step.
 */
internal fun iosFailureRemedyOrEmpty(output: String): String = when {
  output.contains("no simulator UDID") ->
    "\n\n[HotSwan] Boot an iOS simulator and select it (`iossim:<UDID>`) in the device tool window."
  output.contains("no app bundle id") ->
    "\n\n[HotSwan] Set the iOS bundle id: Settings → Tools → Compose HotSwan → iOS Bundle ID, or " +
      "`hotSwanCompiler { iosBundleId.set(\"…\") }`, or keep a single `.xcodeproj` for auto-detection."
  output.contains("could not resolve the app container") ->
    "\n\n[HotSwan] The simulator must be booted AND the app installed/launched — launch it on the " +
      "simulator and retry."
  output.contains("linked framework not found") ->
    "\n\n[HotSwan] The iOS build failed; check the Gradle output above."
  output.contains("failed to generate stub framework") ->
    "\n\n[HotSwan] Xcode command-line tools are required; run `xcode-select --install`."
  else -> ""
}

/**
 * The body of Gradle's `* What went wrong:` section: every line below the heading until the next
 * `* Section:` heading, `> Get more help`, `BUILD FAILED` or two blank lines, joined with `\n`. Returns
 * `null` if there is no such section. Nested `>` causes keep their indentation so the cause chain stays
 * visible.
 *
 * ```
 * FAILURE: Build failed with an exception.
 *
 * * What went wrong:
 * <actual error message, possibly multi-line>
 * > Could not resolve all files for configuration ':app:debugRuntimeClasspath'.
 *    > Could not find com.example:foo:1.0.
 *
 * * Try:
 * > Run with --stacktrace option to get the stack trace.
 * ```
 */
internal fun extractGradleFailureBody(output: String): String? {
  val lines = output.lines()
  val headerIdx = lines.indexOfFirst { it.trim() == "* What went wrong:" }
  if (headerIdx < 0) return null
  val body = mutableListOf<String>()
  var i = headerIdx + 1
  while (i < lines.size) {
    val line = lines[i]
    val t = line.trim()
    // Section terminators: the next `* Section:` heading (Try / Exception is / Get more help …).
    if (t.startsWith("* ") && t.endsWith(":")) break
    // Some Gradle output omits the blank line between sections; `> Get more help` and the `BUILD FAILED`
    // summary are clear stop markers.
    if (t.startsWith("> Get more help") || t.startsWith("BUILD FAILED")) break
    // Two consecutive blank lines end the body; a single blank line can separate parts of a cause chain.
    if (t.isEmpty() && i + 1 < lines.size && lines[i + 1].trim().isEmpty()) break
    body.add(line)
    i++
  }
  // Trim trailing blanks but keep internal ones (multi-line cause chains).
  while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.size - 1)
  return body.joinToString("\n").takeIf { it.isNotBlank() }
}

/**
 * The last [maxLines] non-blank output lines (trimmed, capped at [maxChars] so a runaway log cannot flood
 * the tool window), or `null` when the process printed nothing. Surfaces failures that have no Gradle
 * failure block, such as `./gradlew` failing to start, instead of a bare `exit N`.
 */
internal fun gradleProcessTail(output: String, maxLines: Int = 12, maxChars: Int = 1200): String? {
  val lines = output.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
  if (lines.isEmpty()) return null
  val tail = lines.takeLast(maxLines).joinToString("\n")
  return if (tail.length > maxChars) "…" + tail.takeLast(maxChars) else tail
}

// Kotlin compile errors in the IDE. kotlinc prints exactly where a typo is
// (`e: file:///…/Foo.kt:12:5 unresolved reference: teamName`), but the Gradle task failure only says
// "Compilation error. See log for more details". The helpers below surface those diagnostics in the
// tool window, in the failure reason and in idea.log.
//
// Both surfaces are empty unless the Gradle process exited non-zero and the output carries an `e:`
// diagnostic, so a healthy reload never changes. `w:` warnings are deliberately not surfaced: a message
// that fires when nothing is wrong is worse than silence.

/** One kotlinc/KSP diagnostic line, parsed out of the Gradle stdout. [line]/[column] are 1-based. */
internal data class KotlinDiagnostic(
  val severity: String,
  val filePath: String?,
  val line: Int?,
  val column: Int?,
  val message: String,
) {
  /** `app/src/main/kotlin/Foo.kt:12:5 unresolved reference: x`, relative to [basePath] when possible. */
  fun render(basePath: String? = null): String {
    val path = filePath ?: return message
    val shown = relativizeUnder(path, basePath)
    val pos = buildString {
      append(shown)
      if (line != null) {
        append(':').append(line)
        if (column != null) append(':').append(column)
      }
    }
    return if (message.isBlank()) pos else "$pos $message"
  }
}

/** `/abs/project/app/src/Foo.kt` + base `/abs/project` → `app/src/Foo.kt`; unchanged when outside. */
private fun relativizeUnder(path: String, basePath: String?): String {
  val base = basePath?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return path
  return if (path.startsWith("$base/")) path.removePrefix("$base/") else path
}

/**
 * kotlinc emits `e: file:///abs/Foo.kt:12:5 message` (KGP 1.8+ uses the `file://` form; older versions
 * and some processors emit a bare path, and a location-less `e: message` is legal too). The path is
 * matched reluctantly so a Windows drive letter (`C:\…`) and a `file://` scheme both backtrack onto the
 * real `:line:col` suffix.
 */
private val KOTLIN_DIAGNOSTIC_RE = Regex("""^([ew]): (?:file://)?(.+?):(\d+):(\d+)(?::)? ?(.*)$""")
private val KOTLIN_DIAGNOSTIC_NO_POS_RE = Regex("""^([ew]): (.*)$""")

/**
 * Turns the matched path back into a filesystem path: `file:///C:/x` strips to `/C:/x`, whose leading
 * slash belongs to the URI. Percent-decoding is limited to `%20`, the only escape seen in practice, so a
 * message quoting a literal `%` is never mangled.
 */
private fun normalizeDiagnosticPath(raw: String): String {
  val decoded = raw.replace("%20", " ")
  return if (Regex("""^/[A-Za-z]:""").containsMatchIn(decoded)) decoded.substring(1) else decoded
}

/** Every kotlinc/KSP diagnostic in [output], in source order. */
internal fun parseKotlinDiagnostics(output: String): List<KotlinDiagnostic> =
  output.lineSequence().mapNotNull { raw ->
    val ln = raw.trim()
    val m = KOTLIN_DIAGNOSTIC_RE.find(ln)
    if (m != null) {
      KotlinDiagnostic(
        severity = m.groupValues[1],
        filePath = normalizeDiagnosticPath(m.groupValues[2]),
        line = m.groupValues[3].toIntOrNull(),
        column = m.groupValues[4].toIntOrNull(),
        message = m.groupValues[5].trim(),
      )
    } else {
      val p = KOTLIN_DIAGNOSTIC_NO_POS_RE.find(ln) ?: return@mapNotNull null
      // A location-less `e: …` is still worth surfacing, but only when it carries a message.
      p.groupValues[2].trim().takeIf { it.isNotEmpty() }
        ?.let { KotlinDiagnostic(p.groupValues[1], null, null, null, it) }
    }
  }.toList()

/** Compile errors only; warnings are excluded by design (see above). */
internal fun kotlinCompileErrors(output: String): List<KotlinDiagnostic> =
  parseKotlinDiagnostics(output).filter { it.severity == "e" }

/**
 * The tool-window lines for one Gradle invocation, in emission order, as a pure function so the keep and
 * drop rules are unit-testable.
 *
 * Compile-error lines are appended after the marker lines (just before the caller's
 * `hot reload failed: …` summary) and only when [buildFailed]. Each diagnostic is its own entry because
 * the tool window renders entries in a `JLabel`, which does not break on `\n`. The `compile error`
 * prefix makes [classifyLogColor] render them red (it classifies on the word `error`).
 *
 * [liveEchoed]: the caller's reader thread already echoes accepted lines as they arrive, so this pass then
 * emits only what the live echo did not, instead of printing the output a second time.
 */
internal fun selectGradleLinesForToolWindow(
  output: String,
  buildFailed: Boolean,
  basePath: String? = null,
  maxDiagnostics: Int = 8,
  /**
   * Set when the caller's reader thread already echoed every line [shouldEchoGradleLine] accepts; this
   * pass then emits only what the live echo did not.
   */
  liveEchoed: Boolean = false,
): List<String> {
  val markerLines = output.lineSequence()
    .filter { it.startsWith("hotReload") || it.contains("HotSwan") }
    .filterNot { it.trim().startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) }
    .map { it.trim() }
    // The per-declaration adapter trace is dropped here as well as from the live echo; otherwise the
    // de-duplication below would re-emit every line the echo refused.
    .filterNot { isCompilerAdapterChatter(it) }
    // The de-duplication predicate is the echo predicate, so this pass never swallows a line the reader
    // did not print. That holds only for lines the first filter admits: the `hotswan-ios:` family starts
    // with neither `hotReload` nor `HotSwan` and is dropped before this point. Admitting it would only add
    // the two machine-only lines the echo withholds (`hotswan-ios: markers=`, `hotswan-ios: stages `), so
    // recovery here is `hotReload:`-only. The predicate is not a record of what was echoed, so a line the
    // reader had not reached when `reader.join(3000)` expired can still go unprinted.
    .filterNot { liveEchoed && shouldEchoGradleLine(it) }
    .map(::rewriteLegacyGradleRefusal)
    .toList()
  if (!buildFailed) return markerLines
  val errors = kotlinCompileErrors(output)
  if (errors.isEmpty()) return markerLines
  val shown = errors.take(maxDiagnostics).map { "compile error — ${it.render(basePath)}" }
  val overflow = errors.size - shown.size
  return markerLines + shown +
    if (overflow > 0) listOf("compile error — …and $overflow more (full list in idea.log)") else emptyList()
}

/**
 * The durable record written to `idea.log` when the hot-reload Gradle invocation exits non-zero: the
 * tasks, the exit code, every compile error (the tool window caps at 8) and the stdout tail, so support
 * can see what the user saw without a reproduction. Pure so the content is testable; [maxChars] bounds
 * the tail.
 */
internal fun buildGradleFailureLogRecord(
  tasks: List<String>,
  exit: Int,
  output: String,
  maxChars: Int = 8000,
): String {
  val errors = kotlinCompileErrors(output)
  val head = "hot reload Gradle invocation FAILED (exit=$exit): ${tasks.joinToString(" ")}"
  val diagnostics =
    if (errors.isEmpty()) {
      ""
    } else {
      "\n${errors.size} Kotlin compile error(s):\n" + errors.joinToString("\n") { "  ${it.render()}" }
    }
  val tail = output.trimEnd().let { if (it.length > maxChars) "…" + it.takeLast(maxChars) else it }
  return "$head$diagnostics\n--- gradle stdout ---\n$tail"
}

/**
 * Appends the user's own compile errors to a Gradle failure reason; empty when the output has no `e:`
 * diagnostic. The tool window gets one entry per diagnostic ([selectGradleLinesForToolWindow]), while
 * `Result.message`, which the MCP tools, the HTTP bridge and `ReloadOutcome` read, gains the same facts.
 */
internal fun kotlinCompileErrorNoteOrEmpty(output: String, basePath: String? = null, max: Int = 3): String {
  val errors = kotlinCompileErrors(output)
  if (errors.isEmpty()) return ""
  val shown = errors.take(max).joinToString("\n") { "  ${it.render(basePath)}" }
  val overflow = errors.size - minOf(max, errors.size)
  val plural = if (errors.size == 1) "error" else "errors"
  return "\n\n[HotSwan] ${errors.size} Kotlin compile $plural — fix these and save again:\n" + shown +
    if (overflow > 0) "\n  …and $overflow more" else ""
}

/**
 * Pure file-to-module routing for [HotReloadService.hotReloadModuleGradlePathForFile], with the
 * library-to-app fallback. Testable against real directory trees.
 *
 *  1. Walk up from [filePath] to the first directory with a `build.gradle(.kts)`: the owning module. If
 *     neither it, nor an app module, nor (for [preferOwningModule]) the iOS entry module
 *     ([anyIosEntryModuleAppliesPluginIn]) applies the plugin, return `null`, so Gradle is never asked for
 *     a task that does not exist.
 *  2. Resolve the owning module's Gradle path (settings-aware, else the directory-derived `:a:b`).
 *  3. Only the application module has a working `hotReload<V>` task (it aggregates the changed
 *     cross-module facades of every propagated library). So an app module returns itself, a library
 *     returns the discovered app module, and with no app module the owning path is kept.
 */
internal fun resolveHotReloadModuleGradlePath(
  baseDir: File,
  filePath: String,
  // Desktop and iOS: return the file's own module, skipping the library-to-app redirect. Android routes a
  // library edit through the app's `hotReload<Variant>`, but `hotswanReloadJvmMain` (and the iOS task)
  // live on the KMP module declaring the target, e.g. `:app:shared`, not on `:app:androidApp`.
  preferOwningModule: Boolean = false,
  // The Gradle path of a module directory: the IDE passes its synced model first (exact for any settings
  // script), and the settings scan is the fallback.
  gradlePathOf: (File) -> String? = { gradlePathForModuleDirIn(it, baseDir) },
): String? {
  var dir: File? = File(filePath).absoluteFile.parentFile
  val appPropagation = anyAppModuleAppliesPluginIn(baseDir)
  // iOS counterpart of [appPropagation]: a Compose Multiplatform iOS project may have no
  // `com.android.application` module, so without this every edit in a non-applying module would return
  // `null` and tell the user to apply a plugin they already applied.
  //
  // Only for `preferOwningModule`: the Android-shaped question ("which module's `hotReload<Variant>`
  // aggregates this file?") has no answer without an application module, and an iOS fact must not answer
  // it, or the default (Android) selection would be handed `:shared:hotReloadDebug`, a task that cannot
  // exist.
  //
  // Lazy and last in the `&&` chain because it reads source files (an entry is a
  // `ComposeUIViewController { }` call) and this function runs several times per save, including on the
  // EDT in [HotReloadAction.actionPerformed]. It is reached only when both cheap gates fail, and the
  // answer is memoised ([iosEntryPropagationMemo]).
  val iosEntryPropagation by lazy(LazyThreadSafetyMode.NONE) {
    preferOwningModule && anyIosEntryModuleAppliesPluginIn(baseDir)
  }
  while (dir != null && dir.startsWith(baseDir)) {
    val buildFile = File(dir, "build.gradle.kts").takeIf { it.isFile }
      ?: File(dir, "build.gradle").takeIf { it.isFile }
    if (buildFile != null) {
      if (!appPropagation && !buildFileAppliesHotSwan(buildFile) && !iosEntryPropagation) return null
      val rel = baseDir.toPath().relativize(dir.toPath()).toString()
      if (rel.isEmpty() || rel == ".") return null // the root project is not a target
      val owningPath = gradlePathOf(dir)
        ?: ":" + rel.replace(File.separatorChar, ':')
      // Desktop and iOS: the per-target task lives on the file's own module, so no app redirect.
      if (preferOwningModule) return owningPath
      // An app-module edit routes to the app itself.
      if (isApplicationModuleDir(dir, baseDir)) return owningPath
      // A library edit routes to the discovered app module, whose `hotReload<V>` aggregates this
      // library's changed cross-module facade.
      appModuleGradlePath(baseDir, gradlePathOf)?.let { return it }
      return owningPath
    }
    dir = dir.parentFile
  }
  return null
}

/**
 * `true` if [moduleDir]'s build script applies the `com.android.application` AGP plugin, either directly
 * (`id("com.android.application")`, an `alias(libs.plugins.…Application)`, or the bare text) or through
 * a `build-logic` convention plugin applied by `id("…")` whose source calls
 * `pluginManager.apply("com.android.application")`.
 *
 * A text scan, since the IDE cannot run Gradle. The convention-plugin chase matters because many app
 * modules contain no `com.android.application` text at all. A false negative only loses the
 * library-to-app fallback; a false positive only skips a fallback that was not needed.
 *
 * [baseDir] is the project root (for locating `build-logic` or `gradle/build-logic`); passing `moduleDir`
 * limits detection to the direct check.
 */
internal fun isApplicationModuleDir(moduleDir: File, baseDir: File = moduleDir): Boolean {
  val buildFile = File(moduleDir, "build.gradle.kts").takeIf { it.isFile }
    ?: File(moduleDir, "build.gradle").takeIf { it.isFile }
    ?: return false
  return try {
    val text = buildFile.readText()
    if (buildFileAppliesAndroidApplicationDirectly(text)) return true
    // Indirect: an applied `id("…")` whose convention plugin (in build-logic) applies AGP.
    val conventionIds = appliedPluginIds(text)
    if (conventionIds.isEmpty()) return false
    val conventionAppliesAgp = conventionPluginsApplyingAndroidApplication(baseDir)
    conventionIds.any { it in conventionAppliesAgp }
  } catch (_: Exception) {
    false
  }
}

/** Direct (no convention-plugin indirection) `com.android.application` apply. */
private fun buildFileAppliesAndroidApplicationDirectly(text: String): Boolean =
  text.contains("com.android.application") ||
    Regex("""alias\(\s*libs\.plugins\.[\w.-]*[Aa]pplication\b""").containsMatchIn(text) ||
    Regex("""id\(\s*["']com\.android\.application["']""").containsMatchIn(text)

/** Every `id("x")` / `id('x')` plugin id applied in a `plugins { }`-style build file. */
private fun appliedPluginIds(buildFileText: String): Set<String> =
  Regex("""\bid\(\s*["']([^"']+)["']\s*\)""")
    .findAll(buildFileText).map { it.groupValues[1] }.toSet()

/**
 * Depth cap for the convention-id apply-graph walk in [conventionPluginsApplyingAndroidApplication]. Real
 * chains are a few hops; the cap (on top of the visited set) guarantees termination on a pathological
 * build-logic graph.
 */
private const val CONVENTION_CHASE_MAX_DEPTH: Int = 6

/**
 * The convention-plugin ids (registered in `build-logic` or `gradle/build-logic` via
 * `gradlePlugin { plugins { register(...) { id = "…"; implementationClass = "…" } } }`) whose
 * implementation class, directly or by applying another convention id of the same build, applies
 * `com.android.application` (`pluginManager.apply(...)`, `apply(plugin = ...)` or `apply(...)`).
 *
 * A breadth-first walk over the id-to-class apply graph with a visited set and a depth cap
 * ([CONVENTION_CHASE_MAX_DEPTH]), so chains such as
 * `app-convention → base-convention → android-convention → com.android.application` resolve and a
 * cyclic graph cannot loop. A text scan, tolerant of `build.gradle` and `.kts`.
 *
 * Memoised per project root for [PROJECT_SCAN_MEMO_TTL_MS] ([conventionAgpIdsMemo]): its caller
 * [isApplicationModuleDir] runs for every module directory [findApplicationModuleDir] visits, several
 * times per save, and each call would otherwise walk and read all of `build-logic`.
 */
private fun conventionPluginsApplyingAndroidApplication(baseDir: File): Set<String> =
  conventionAgpIdsMemo.get(baseDir) { scanConventionPluginsApplyingAndroidApplication(baseDir) }

/** The uncached walk behind [conventionPluginsApplyingAndroidApplication]. */
private fun scanConventionPluginsApplyingAndroidApplication(baseDir: File): Set<String> {
  val buildLogicDirs = listOf(
    File(baseDir, "build-logic"),
    File(baseDir, "gradle/build-logic"),
  ).filter { it.isDirectory }
  if (buildLogicDirs.isEmpty()) return emptySet()

  // id -> implementationClass, parsed from every gradlePlugin { plugins {
  // register("name") { id = "…"; implementationClass = "…" } } }.
  val idToClass = HashMap<String, String>()
  // implementationClass simpleName -> source text (the convention plugin body).
  val classToSource = HashMap<String, String>()
  for (bl in buildLogicDirs) {
    bl.walkTopDown().filter { it.isFile }.forEach { f ->
      when {
        f.name == "build.gradle.kts" || f.name == "build.gradle" -> {
          val t = runCatching { f.readText() }.getOrNull() ?: return@forEach
          // register("x") { id = "a.b"; implementationClass = "Cls" }  (order-tolerant)
          Regex(
            """register\([^)]*\)\s*\{[^}]*?\}""",
            setOf(RegexOption.DOT_MATCHES_ALL),
          ).findAll(t).forEach { block ->
            val body = block.value
            val id = Regex("""\bid\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
            val cls = Regex("""\bimplementationClass\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
            if (id != null && cls != null) idToClass[id] = cls.substringAfterLast('.')
          }
        }
        f.name.endsWith("ConventionPlugin.kt") || f.name.endsWith(".kt") -> {
          val t = runCatching { f.readText() }.getOrNull() ?: return@forEach
          // Index by every top-level class name declared in the file so a
          // multi-class file still resolves; cheap.
          Regex("""\bclass\s+([A-Za-z_]\w*)""").findAll(t).forEach { m ->
            classToSource[m.groupValues[1]] = t
          }
        }
      }
    }
  }
  if (idToClass.isEmpty()) return emptySet()

  fun sourceAppliesAgp(src: String): Boolean =
    Regex("""apply\(\s*["']com\.android\.application["']\s*\)""").containsMatchIn(src) ||
      Regex("""apply\(\s*plugin\s*=\s*["']com\.android\.application["']""").containsMatchIn(src) ||
      src.contains("com.android.application")

  // Convention ids applied (transitively) by a given convention id's class.
  fun appliedConventionIds(id: String): Set<String> {
    val src = idToClass[id]?.let { classToSource[it] } ?: return emptySet()
    return Regex("""apply\(\s*["']([^"']+)["']\s*\)""")
      .findAll(src).map { it.groupValues[1] }
      .filter { it in idToClass }
      .toSet()
  }

  // A convention id applies AGP if its class applies `com.android.application` or, within
  // CONVENTION_CHASE_MAX_DEPTH hops, applies a convention id that does. BFS with a visited set.
  fun chasesAgp(rootId: String): Boolean {
    val seen = HashSet<String>()
    var frontier = setOf(rootId)
    var depth = 0
    while (frontier.isNotEmpty() && depth <= CONVENTION_CHASE_MAX_DEPTH) {
      val next = HashSet<String>()
      for (id in frontier) {
        if (!seen.add(id)) continue
        val src = idToClass[id]?.let { classToSource[it] } ?: continue
        if (sourceAppliesAgp(src)) return true
        next += appliedConventionIds(id)
      }
      frontier = next
      depth++
    }
    return false
  }

  return idToClass.keys.filterTo(HashSet()) { chasesAgp(it) }
}

/**
 * Gradle path of the application module, the fallback target for a library-module edit. Scans the
 * project tree recursively via [findApplicationModuleDir] (nested app modules such as `app/androidApp` =
 * `:app:androidApp` exist), then resolves the settings-aware Gradle path. `null` when none is found; the
 * caller then keeps the owning path.
 */
internal fun appModuleGradlePath(
  baseDir: File,
  gradlePathOf: (File) -> String? = { gradlePathForModuleDirIn(it, baseDir) },
): String? {
  val candidate = findApplicationModuleDir(baseDir) ?: return null
  val rel = runCatching { baseDir.toPath().relativize(candidate.toPath()).toString() }
    .getOrNull()?.takeIf { it.isNotEmpty() && it != "." } ?: return null
  return gradlePathOf(candidate)
    ?: ":" + rel.replace(File.separatorChar, ':')
}

/**
 * Recursively locates the application module directory under [baseDir], skipping `build`, `.gradle`,
 * `.git`, `src`, `build-logic` and hidden directories, and collecting every directory that has a build
 * file and passes [isApplicationModuleDir]. Ordered for a deterministic result: shallower first, then a
 * directory named `app` (or `app/<x>`), then lexicographic. Depth is bounded at 6.
 *
 * Memoised per project root for [PROJECT_SCAN_MEMO_TTL_MS]: [isApplicationModuleDir] falls through to
 * [conventionPluginsApplyingAndroidApplication] for modules that do not apply AGP directly, and routing
 * runs this several times per save.
 */
private fun findApplicationModuleDir(baseDir: File): File? =
  appModuleDirMemo.get(baseDir) {
    java.util.Optional.ofNullable(scanForApplicationModuleDir(baseDir))
  }.orElse(null)

/** The uncached walk behind [findApplicationModuleDir]. */
private fun scanForApplicationModuleDir(baseDir: File): File? {
  val skip = setOf("build", ".gradle", ".git", ".idea", "src", "build-logic")
  data class C(val dir: File, val depth: Int, val rel: String)
  val found = ArrayList<C>()
  fun walk(dir: File, depth: Int) {
    if (depth > 6) return
    val children = dir.listFiles() ?: return
    for (c in children) {
      if (!c.isDirectory) continue
      if (c.name in skip || c.name.startsWith(".")) continue
      val hasBuild = File(c, "build.gradle.kts").isFile || File(c, "build.gradle").isFile
      if (hasBuild && isApplicationModuleDir(c, baseDir)) {
        val rel = runCatching { baseDir.toPath().relativize(c.toPath()).toString() }
          .getOrNull()?.replace(File.separatorChar, '/') ?: c.name
        found += C(c, depth, rel)
      }
      walk(c, depth + 1)
    }
  }
  walk(baseDir, 0)
  if (found.isEmpty()) return null
  return found.sortedWith(
    compareBy(
      { it.depth },
      { if (it.rel == "app" || it.rel.startsWith("app/") || it.dir.name == "app") 0 else 1 },
      { it.rel },
    ),
  ).first().dir
}

/** Pure twin of `HotReloadService.gradlePathForModuleDir` (settings-aware path). */
internal fun gradlePathForModuleDirIn(moduleDir: File, baseDir: File): String? {
  val settings = File(baseDir, "settings.gradle.kts").takeIf { it.isFile }
    ?: File(baseDir, "settings.gradle").takeIf { it.isFile }
    ?: return null
  val rel = runCatching { baseDir.toPath().relativize(moduleDir.toPath()).toString() }
    .getOrNull()?.replace(File.separatorChar, '/')?.trim('/') ?: return null
  return runCatching { resolveGradlePathFromSettings(settings.readText(), rel) }.getOrNull()
}

/** Pure twin of `HotReloadService.moduleAppliesPlugin`. */
internal fun buildFileAppliesHotSwan(buildFile: File): Boolean = try {
  scriptAppliesHotSwan(buildFile.readText())
} catch (_: Exception) {
  false
}

/**
 * `true` when this build-script text applies the HotSwan compiler plugin: either accepted plugin id, or
 * the `hotSwanCompiler { }` (or legacy `interpreter { }`) configuration block, which only a module that
 * applies it can contain. Shared by [buildFileAppliesHotSwan], `HotReloadService.moduleAppliesPlugin` and
 * [resolveDesktopReloadTaskSuffix].
 */
internal fun scriptAppliesHotSwan(buildScriptText: String): Boolean =
  buildScriptText.contains("hotswan.compiler") ||
    buildScriptText.contains("hotswan.v2.interpreter-compiler") ||
    Regex("(^|\\n)\\s*hotSwanCompiler\\s*\\{").containsMatchIn(buildScriptText) ||
    Regex("(^|\\n)\\s*interpreter\\s*\\{").containsMatchIn(buildScriptText)

/**
 * `true` if the project's application module applies the `hotSwanCompiler` plugin, in which case
 * [InterpreterCompilerGradlePlugin.propagateToSubprojects] applied it to every Compose library module and
 * a library build script without an `alias(libs.plugins.hotswan.compiler)` line is still a valid
 * hot-reload target.
 *
 * Uses the recursive, convention-plugin-aware [findApplicationModuleDir], so nested app modules such as
 * `:app:androidApp` are found. Falls back to a shallow scan of root `app`/`app-*` directories when no
 * application module is discovered.
 */
internal fun anyAppModuleAppliesPluginIn(baseDir: File): Boolean {
  val appDir = findApplicationModuleDir(baseDir)
  if (appDir != null) {
    val bf = File(appDir, "build.gradle.kts").takeIf { it.isFile }
      ?: File(appDir, "build.gradle").takeIf { it.isFile }
    if (bf != null && buildFileAppliesHotSwan(bf)) return true
  }
  // Shallow fallback for stand-alone libraries and unusual layouts.
  val appDirs = (baseDir.listFiles() ?: return false).filter { d ->
    d.isDirectory && (d.name == "app" || d.name.startsWith("app-"))
  }
  return appDirs.any { d ->
    val buildFile = File(d, "build.gradle.kts").takeIf { it.isFile }
      ?: File(d, "build.gradle").takeIf { it.isFile }
      ?: return@any false
    buildFileAppliesHotSwan(buildFile)
  }
}

/**
 * Resolves a module's Gradle project path from raw `settings.gradle(.kts)` text, given its
 * baseDir-relative directory ([moduleRelDir], `/`-separated, no leading or trailing slash). Pure.
 *
 * Handles:
 *  - standard `include(":a:b")` → path `:a:b`, dir `a/b`
 *  - multi-argument `include(":a", ":b")`
 *  - explicit `project(":x").projectDir = file("some/dir")` remaps
 *  - the common parent-folder helper `includeProject(":ui-weekly", "features")` → path `:ui-weekly`, dir
 *    `features/ui-weekly`: a `:`-prefixed literal is the Gradle path, a sibling non-`:` literal on the
 *    same statement is a parent dir, and the dir is `<parent>/<last path segment>` (matching the usual
 *    `File(rootDir, "$parent/${name.substring(1)}")` helper body).
 *
 * Returns the Gradle path whose projectDir equals [moduleRelDir], or `null` (the caller then uses the
 * directory-derived path, correct for the standard layout).
 */
internal fun resolveGradlePathFromSettings(settingsText: String, moduleRelDir: String): String? {
  if (moduleRelDir.isBlank()) return null
  // Strip block + line comments so commented-out `include`s don't register.
  val text = settingsText
    .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
    .replace(Regex("""//[^\n]*"""), "")
  val want = moduleRelDir.replace('\\', '/').trim('/')
  val literalRe = Regex("""["']([^"'\n]+)["']""")
  // A composite build or a flat include names a build or a sibling directory, never a project path here.
  val notAProjectRe = Regex("""\binclude(Build|Flat)\b""")

  // explicit `project(":x").projectDir = file("dir")` overrides take precedence.
  val overrides = HashMap<String, String>() // gradlePath -> relDir
  Regex("""project\(\s*["'](:[^"']+)["']\s*\)\s*\.?\s*projectDir\s*=\s*[^\n]*?\bfile\(\s*["']([^"']+)["']""")
    .findAll(text).forEach { m ->
      overrides[m.groupValues[1]] = m.groupValues[2].replace('\\', '/').removePrefix("./").trim('/')
    }

  // dir -> gradlePath; override-sourced entries are never clobbered by heuristics.
  val byDir = HashMap<String, String>()
  val fromOverride = HashSet<String>()
  fun record(dir: String, path: String, isOverride: Boolean) {
    val key = dir.replace('\\', '/').removePrefix("./").trim('/')
    if (key.isEmpty()) return
    if (key in byDir && key !in fromOverride && !isOverride) return
    if (key in fromOverride && !isOverride) return
    byDir[key] = path
    if (isOverride) fromOverride += key
  }
  for ((gp, d) in overrides) record(d, gp, isOverride = true)

  for (line in text.lineSequence()) {
    if (!line.contains("include") || notAProjectRe.containsMatchIn(line)) continue
    val lits = literalRe.findAll(line).map { it.groupValues[1] }.toList()
    if (lits.isEmpty()) continue
    val paths = lits.filter { it.startsWith(":") }
    // A colon-less first literal names a project (`include("app")`, `includeProject("ui", "features")`)
    // unless it holds a path separator: then it is a directory (`includeModule("feature/a")`), the path the
    // helper derives is not in the text, and inventing `:feature/a`, which Gradle can never name, is worse
    // than declining (#29).
    val gradlePaths = when {
      paths.isNotEmpty() -> paths
      lits.first().any { it == '/' || it == '\\' } -> continue
      else -> listOf(":" + lits.first().trimStart(':'))
    }
    val parentDirs = lits.filter { !it.startsWith(":") && it.isNotBlank() }
    for (gp in gradlePaths) {
      if (gp in overrides) continue // already recorded with precedence
      val segs = gp.trim(':').split(':').filter { it.isNotEmpty() }
      if (segs.isEmpty()) continue
      val last = segs.last()
      // parent-folder helper shape: `<parent>/<lastSegment>`
      for (pd in parentDirs) record("$pd/$last", gp, isOverride = false)
      // standard layout: full path as nested dirs
      record(segs.joinToString("/"), gp, isOverride = false)
    }
  }
  return byDir[want]
}

/**
 * `true` if [message] carries the `RESTART_REQUIRED` signal (`HotReloadTask` throws, and `HotSwanV2Server`
 * replies, `… server replied RESTART_REQUIRED …`). Case-insensitive so a wording tweak cannot disable the
 * restart path; `failed to talk` and generic Gradle failures stay ordinary failures.
 */
internal fun isRestartRequiredMessage(message: String?): Boolean =
  message != null && message.contains("RESTART_REQUIRED", ignoreCase = true)

/**
 * The human-readable reason from a `RESTART_REQUIRED` [message] (`… RESTART_REQUIRED … reason: <reason>`):
 * everything after the last `reason:`, trimmed, or the whole message when there is none.
 */
internal fun parseRestartReason(message: String?): String {
  if (message.isNullOrBlank()) return "incompatible class change"
  val idx = message.lastIndexOf("reason:")
  val reason = if (idx >= 0) message.substring(idx + "reason:".length) else message
  return reason.trim().ifEmpty { "incompatible class change" }
}

/**
 * The adb argv sequence for a real process restart of [pkg] on [serial] (null means no `-s`): force-stop,
 * then a LAUNCHER monkey relaunch. Force-stop must come first so the new process starts cold. Returns
 * argv only, so the exact sequence is testable.
 */
internal fun restartCommandSequence(adb: String, serial: String?, pkg: String): List<List<String>> {
  fun base() = buildList {
    add(adb)
    if (serial != null) { add("-s"); add(serial) }
    add("shell")
  }
  return listOf(
    base() + listOf("am", "force-stop", pkg),
    base() + listOf("monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"),
  )
}

/**
 * Task-name prefix for the JVM desktop push, namespaced (`hotswanReload…`) so it coexists with JetBrains
 * Compose Hot Reload's own `hotReloadJvmMain`. The suffix is resolved per module by
 * [resolveDesktopReloadTaskSuffix] (the plugin registers `hotswanReload<TargetNameCap>Main`).
 */
internal const val DESKTOP_HOT_RELOAD_TASK_PREFIX: String = "hotswanReload"

/** The default JVM-desktop push task, for a plain `jvm()` target (`hotswanReloadJvmMain`). Non-default
 *  targets (`jvm("desktop")` ⇒ `hotswanReloadDesktopMain`) are resolved via [resolveDesktopReloadTaskSuffix]. */
internal const val DESKTOP_HOT_RELOAD_TASK: String = DESKTOP_HOT_RELOAD_TASK_PREFIX + "JvmMain"

/**
 * Only the KMP `jvm("<name>")` half of [resolveDesktopReloadTaskSuffix], used for convention sources. The
 * full resolver ends in a plain Kotlin/JVM fallback that returns `Main` for any script applying
 * `kotlin("jvm")` and HotSwan, which is right for a module's own script but wrong for a shared
 * build-logic file: `hotswanReloadMain` for a module whose target is `jvm("desktop")` is a task Gradle
 * cannot find, failing the whole multi-leg invocation.
 */
internal fun kmpJvmTargetReloadTaskSuffix(buildScriptText: String): String? {
  val text = stripBuildScriptComments(buildScriptText)
  val m = KMP_JVM_TARGET_PATTERN.find(text) ?: return null
  val targetName = m.groupValues[2].ifEmpty { "jvm" }
  return targetName.replaceFirstChar { it.uppercase() } + "Main"
}

/**
 * The JVM desktop reload-task suffix for a module, or `null` when it has no `hotswanReload…` task (e.g. an
 * Android-only app module) and must be skipped, since Gradle aborts the invocation on an unknown task. The
 * plugin names the task `hotswanReload<TargetName><CompilationName>`
 * (`InterpreterCompilerGradlePlugin.compilationTaskSuffix`). KMP is checked first:
 *
 *  1. KMP: the literal `jvm("<name>")` target (`jvm()` ⇒ `JvmMain`, `jvm("desktop")` ⇒ `DesktopMain`);
 *     `jvmToolchain(...)` and `androidTarget()` are ignored.
 *  2. Plain `kotlin("jvm")` Compose Desktop: `Main`, but only when the module's own script applies HotSwan.
 *     Propagation reaches only Android-library and Compose subprojects, so otherwise the task does not
 *     exist, and naming it would fail at task-graph construction, which `--continue` cannot mitigate.
 */
internal fun resolveDesktopReloadTaskSuffix(buildScriptText: String): String? {
  // Strip comments first so a commented-out `jvm(...)` cannot register a task Gradle cannot resolve.
  val text = stripBuildScriptComments(buildScriptText)
  // A Kotlin MPP `jvm()` target: jvm(), jvm("desktop"), jvm(name = "desktop"), jvm { }.
  val m = KMP_JVM_TARGET_PATTERN.find(text)
  if (m != null) {
    val targetName = m.groupValues[2].ifEmpty { "jvm" }
    return targetName.replaceFirstChar { it.uppercase() } + "Main"
  }
  // A multiplatform module without a literal jvm() target (one from a convention plugin) must not fall
  // through to the plain-JVM shape: in KMP the target name is never empty, so `Main` would be wrong.
  // Stay `null`; the caller warns.
  if (KOTLIN_MULTIPLATFORM_PLUGIN_PATTERNS.any { it.containsMatchIn(text) }) return null
  // Plain Kotlin/JVM, only when this module applies HotSwan itself, i.e. when `hotswanReloadMain` exists.
  if (buildScriptAppliesKotlinJvmPlugin(text) && scriptAppliesHotSwan(text)) {
    return KOTLIN_JVM_PLUGIN_TARGET_NAME.replaceFirstChar { it.uppercase() } + "Main"
  }
  return null
}

/** The reload-task suffix for the Apple-silicon iOS simulator (`iosSimulatorArm64`). The Gradle plugin
 *  registers a per-target task `hotswanReload<TargetNameCap>`, so the full task is
 *  `$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX` = `hotswanReloadIosSimulatorArm64`. */
internal const val IOS_SIMULATOR_RELOAD_TASK_SUFFIX: String = "IosSimulatorArm64"

/** The full iOS-simulator reload task name (`hotswanReloadIosSimulatorArm64`). Pinned by test. */
internal const val IOS_HOT_RELOAD_TASK: String = DESKTOP_HOT_RELOAD_TASK_PREFIX + IOS_SIMULATOR_RELOAD_TASK_SUFFIX

/**
 * [IOS_SIMULATOR_RELOAD_TASK_SUFFIX] when the module declares `iosSimulatorArm64()`, else `null`, so the
 * module is skipped for the iOS leg instead of emitting a task Gradle aborts on.
 *
 * Only `iosSimulatorArm64` resolves, never `iosX64`: the Gradle plugin registers reload tasks for
 * `IOS_SIMULATOR_TARGET_NAMES = {iossimulatorarm64}` only (the arm64-only `:interpreter-runtime-ios`
 * cannot serve an Intel simulator). An iosX64-only module is classified by [declaresIosX64SimulatorOnly]
 * and skipped with its own log line ([iosX64OnlySkipLine]).
 *
 * Recognises `iosSimulatorArm64()`, `iosSimulatorArm64 { }` and a
 * `listOf(iosArm64(), iosSimulatorArm64()).forEach { }` loop. A device-only `iosArm64()` does not run on
 * the simulator and yields `null`. Comments are stripped first.
 */
internal fun resolveIosReloadTaskSuffix(buildScriptText: String): String? {
  val text = buildScriptText
    .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
    .replace(Regex("""//[^\n]*"""), "")
  return if (Regex("""\biosSimulatorArm64\s*[({]""").containsMatchIn(text)) {
    IOS_SIMULATOR_RELOAD_TASK_SUFFIX
  } else {
    null
  }
}

/**
 * `true` when a build script textually declares only an Intel-simulator target (`iosX64()`, or the old
 * `ios { }` / `ios()` shortcut) and no literal `iosSimulatorArm64()`. Such a module has a simulator target
 * the plugin registers no reload task for, so it gets its own message rather than "no iOS simulator
 * target detected".
 *
 * A text-scan suggestion, not proof: Kotlin 2.0 removed the `ios()` preset, so a modern `ios(…)` is a
 * user-defined helper that may declare `iosSimulatorArm64()` out of sight. When the module plausibly
 * applies KMP, the caller probes the arm64 task instead of skipping ([iosX64OnlyLegAction]), and the skip
 * wording says "build script scan suggests" ([iosX64OnlySkipLine]). Comments are stripped first.
 */
internal fun declaresIosX64SimulatorOnly(buildScriptText: String): Boolean {
  val text = buildScriptText
    .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
    .replace(Regex("""//[^\n]*"""), "")
  if (Regex("""\biosSimulatorArm64\s*[({]""").containsMatchIn(text)) return false
  return Regex("""\biosX64\s*[({]""").containsMatchIn(text) ||
    Regex("""\bios\s*[({]""").containsMatchIn(text)
}

/**
 * `true` when the build script plausibly applies the Kotlin Multiplatform plugin (literal apply, `id(…)`
 * or a version-catalog alias; [KOTLIN_MULTIPLATFORM_PLUGIN_PATTERNS], comments stripped). Only a KMP
 * module can have KMP target helpers or the `hotswanReloadIosSimulatorArm64` task, so
 * [iosX64OnlyLegAction] probes only when this holds.
 */
internal fun plausiblyDeclaresKotlinMultiplatform(buildScriptText: String): Boolean {
  val text = stripBuildScriptComments(buildScriptText)
  return KOTLIN_MULTIPLATFORM_PLUGIN_PATTERNS.any { it.containsMatchIn(text) }
}

/** What the iOS leg does with a module [declaresIosX64SimulatorOnly] classified as x64-only. */
internal enum class IosX64OnlyLegAction {
  /** Confirmed this session: an earlier probe built the arm64 task, so emit it. */
  EMIT,

  /**
   * Unknown and plausibly KMP: emit the arm64 task and let Gradle answer, since a user-defined `ios()`
   * helper can declare `iosSimulatorArm64()` out of sight. The caller records the answer
   * ([HotReloadService.recordIosArm64ProbeOutcomes]).
   */
  PROBE,

  /**
   * Skip with [iosX64OnlySkipLine]: Gradle already reported the task missing this session (so a genuinely
   * x64-only module fails at most once), or the script does not plausibly apply KMP.
   */
  SKIP,
}

/**
 * The optimistic-probe decision for a module classified x64-only ([declaresIosX64SimulatorOnly]): an
 * answer from this session ([sessionProbeResult], from [HotReloadService.recordIosArm64ProbeOutcomes])
 * wins; otherwise probe the arm64 task iff the module plausibly applies KMP
 * ([plausiblyDeclaresKotlinMultiplatform]).
 */
internal fun iosX64OnlyLegAction(
  plausiblyKmp: Boolean,
  sessionProbeResult: Boolean?,
): IosX64OnlyLegAction = when {
  sessionProbeResult == true -> IosX64OnlyLegAction.EMIT
  sessionProbeResult == false -> IosX64OnlyLegAction.SKIP
  plausiblyKmp -> IosX64OnlyLegAction.PROBE
  else -> IosX64OnlyLegAction.SKIP
}

/**
 * `true` when [output] carries Gradle's task-graph failure for exactly [modulePath]'s arm64 reload task
 * ([IOS_HOT_RELOAD_TASK] or its link-free `…Fast` variant): the authoritative "task does not exist"
 * answer the optimistic probe caches.
 *
 * ```
 * Cannot locate tasks that match ':shared:hotswanReloadIosSimulatorArm64Fast' as task
 * 'hotswanReloadIosSimulatorArm64Fast' not found in project ':shared'.
 * ```
 *
 * Matches both clause shapes, always keyed on the exact task name and module path, so another module's
 * missing task, an ambiguous-task failure or a failure inside an existing task never match.
 */
internal fun iosArm64TaskNotFoundInOutput(output: String, modulePath: String): Boolean {
  val task = Regex.escape(IOS_HOT_RELOAD_TASK)
  val module = Regex.escape(modulePath)
  return Regex("[Tt]ask '$task(?:Fast)?' not found in project '$module'").containsMatchIn(output) ||
    Regex("Cannot locate tasks that match '$module:$task(?:Fast)?'").containsMatchIn(output)
}

/**
 * Whether a module's iOS target may be declared in a convention plugin, out of sight of
 * [resolveIosReloadTaskSuffix], which reads only the module's own script (e.g. a module whose whole build
 * file is `plugins { id("example.kmp.multiplatform.compose") }`). Resolving `id` → `implementationClass` →
 * helper calls is too fragile, so this asks whether the build's convention sources declare an iOS simulator
 * target at all; if so, Gradle decides through the optimistic probe ([iosX64OnlyLegAction]), whose session
 * cache limits a module without an iOS target to one failed save.
 *
 * Conservative on both inputs, because a missed probe turns a good Android reload into a failed one:
 * [conventionSourcesDeclareIosSimulatorTarget] is false without such convention sources, and
 * [moduleHasCommonMainSourceSet] (`src/commonMain`) never holds for an Android-only module.
 */
internal fun iosTargetMayBeHiddenInConventionPlugins(
  moduleHasCommonMainSourceSet: Boolean,
  conventionSourcesDeclareIosSimulatorTarget: Boolean,
): Boolean = moduleHasCommonMainSourceSet && conventionSourcesDeclareIosSimulatorTarget

/**
 * The log line announcing the convention-plugin probe ([iosTargetMayBeHiddenInConventionPlugins]): what
 * the scan saw, why it is not trusted, and what a wrong guess costs.
 */
internal fun iosConventionPluginProbeAttemptLine(modulePath: String): String =
  "hotswan-ios: $modulePath declares no iOS target in its own build script, but it has a commonMain " +
    "source set and this build's convention plugins do declare `iosSimulatorArm64()` — the target can " +
    "be applied there invisibly, so attempting $IOS_HOT_RELOAD_TASK rather than silently skipping the " +
    "simulator (if Gradle reports the task not found, this module's iOS leg is skipped for the rest of " +
    "the session)"

/**
 * Log line announcing an optimistic probe ([IosX64OnlyLegAction.PROBE]): states the scan's x64-only
 * suggestion and why it is overridden (a KMP helper can hide the arm64 target), so a later "task not
 * found" explains itself.
 */
internal fun iosArm64ProbeAttemptLine(modulePath: String): String =
  "hotswan-ios: build script scan suggests only iosX64 for $modulePath, but the module applies Kotlin " +
    "Multiplatform and a helper function can declare `iosSimulatorArm64()` invisibly — attempting " +
    "$IOS_HOT_RELOAD_TASK anyway (if Gradle reports the task not found, this module's iOS leg is " +
    "skipped for the rest of the session)"

/**
 * Log line recording a probe's confirmed negative ([HotReloadService.recordIosArm64ProbeOutcomes]):
 * Gradle, not the text scan, said the arm64 task does not exist, so the skip holds for this session.
 */
internal fun iosArm64ProbeNegativeLine(modulePath: String): String =
  "hotswan-ios: Gradle confirmed $modulePath has no $IOS_HOT_RELOAD_TASK task — skipping this " +
    "module's iOS leg for the rest of the session (declare `iosSimulatorArm64()` in its build script " +
    "to enable it)"

/**
 * Skip line for modules whose build script scan suggests only the Intel simulator
 * ([declaresIosX64SimulatorOnly]) and that the optimistic probe cannot rescue (a non-KMP script) or may
 * no longer rescue (a negative Gradle answer cached this session). Worded as a suggestion, since the scan
 * is textual.
 */
internal fun iosX64OnlySkipLine(modulePaths: List<String>): String =
  "hotswan-ios: build script scan suggests only iosX64 for ${modulePaths.joinToString(", ")} " +
    "(`iosX64()` / `ios { }`, no `iosSimulatorArm64()` found) — instant/full reload supports the " +
    "arm64 simulator (`iosSimulatorArm64()`); iOS leg skipped"

/**
 * Strips block and line comments from a build script so a commented-out declaration never counts. Shared
 * by [resolveDesktopReloadTaskSuffix] and [isAndroidOnlyModuleScript], like
 * [resolveGradlePathFromSettings]'s own strip.
 */
internal fun stripBuildScriptComments(buildScriptText: String): String = buildScriptText
  .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
  .replace(Regex("""//[^\n]*"""), "")

/** A Kotlin MPP `jvm()` target block: `jvm()`, `jvm("desktop")`, `jvm(name = "desktop")`, `jvm { }`. */
private val KMP_JVM_TARGET_PATTERN: Regex =
  Regex("""\bjvm\s*(\(\s*(?:name\s*=\s*)?"([^"]*)"\s*\)|\(\s*\)|\{)""")

/**
 * `true` when the build script describes a module whose code cannot be in a Compose Desktop app: it
 * applies an Android Gradle plugin (`com.android.application`, `com.android.library`,
 * `com.android.kotlin.multiplatform.library`, or a catalog alias for one) and declares no JVM target.
 *
 * Used to word the "dropped desktop module" note ([decideDesktopLeg]): for an Android-only module nothing
 * on the desktop went stale, so the note is informational, and a false stale warning would teach users to
 * ignore the real one. A module applying Kotlin Multiplatform is never called Android-only, even with an
 * AGP plugin, because a convention plugin can contribute its `jvm()` target out of sight; it keeps the
 * conservative stale wording.
 */
internal fun isAndroidOnlyModuleScript(buildScriptText: String): Boolean {
  val text = stripBuildScriptComments(buildScriptText)
  if (!ANDROID_GRADLE_PLUGIN_PATTERNS.any { it.containsMatchIn(text) }) return false
  if (KOTLIN_MULTIPLATFORM_PLUGIN_PATTERNS.any { it.containsMatchIn(text) }) return false
  if (KMP_JVM_TARGET_PATTERN.containsMatchIn(text)) return false
  return !buildScriptAppliesKotlinJvmPlugin(text)
}

/**
 * Literal spellings of an Android Gradle plugin apply: the id or a catalog alias
 * (`alias(libs.plugins.androidApplication)`, `alias(libs.plugins.android.library)`,
 * `alias(libs.plugins.androidMultiplatformLibrary)`). An alias only resolves inside Gradle; see
 * [isAndroidOnlyModuleScript].
 */
private val ANDROID_GRADLE_PLUGIN_PATTERNS: List<Regex> = listOf(
  Regex("""["']com\.android\.(application|library|kotlin\.multiplatform\.library)["']"""),
  Regex(
    """\balias\s*\(\s*[A-Za-z0-9_]+\.plugins\.[A-Za-z0-9_.]*[Aa]ndroid[A-Za-z0-9_.]*""" +
      """(?:[Aa]pplication|[Ll]ibrary)\s*\)""",
  ),
)

/**
 * `true` when the script applies the plain Kotlin/JVM plugin, matched per line so an `apply false`
 * declaration (a root build script's version-only entry) is not mistaken for an apply. Plugin
 * declarations are one statement per line in every DSL flavour, which makes the line filter sufficient.
 */
internal fun buildScriptAppliesKotlinJvmPlugin(buildScriptText: String): Boolean =
  stripBuildScriptComments(buildScriptText).lineSequence()
    .filterNot { PLUGIN_APPLY_FALSE_PATTERN.containsMatchIn(it) }
    .any { line -> KOTLIN_JVM_PLUGIN_PATTERNS.any { it.containsMatchIn(line) } }

/** `apply false` / `apply(false)` / `apply = false`: a declaration, not an apply. */
private val PLUGIN_APPLY_FALSE_PATTERN: Regex = Regex("""\bapply\s*(?:=\s*|\(\s*)?false\b""")

/**
 * The target name the `kotlin("jvm")` plugin gives its single Kotlin target: the empty string (the same
 * empty name that makes its compile task `compileKotlin` rather than `compileKotlinJvm`). Through
 * `compilationTaskSuffix(jvm, "", "main")` the registered task is exactly `:<module>:hotswanReloadMain`.
 * A named constant so a future KGP change is a one-line correction.
 */
internal const val KOTLIN_JVM_PLUGIN_TARGET_NAME: String = ""

/**
 * Literal spellings of the plain Kotlin/JVM plugin: `kotlin("jvm")`, `id("org.jetbrains.kotlin.jvm")`
 * (Groovy `id 'org.jetbrains.kotlin.jvm'` too) and catalog aliases (`kotlinJvm`, `jetbrainsKotlinJvm`,
 * `kotlin.jvm`, …). Literal on purpose: an alias resolves to a plugin id only inside Gradle. Always
 * matched through [buildScriptAppliesKotlinJvmPlugin], which drops `apply false` lines.
 *
 * The alias accessor must end in `jvm`/`Jvm`, so an alias such as `kotlinJvmToolchain` does not make a
 * module look like a Compose Desktop target.
 */
private val KOTLIN_JVM_PLUGIN_PATTERNS: List<Regex> = listOf(
  Regex("""kotlin\s*\(\s*["']jvm["']\s*\)"""),
  Regex("""\bid\s*[(\s]\s*["']org\.jetbrains\.kotlin\.jvm["']"""),
  Regex("""\balias\s*\(\s*[A-Za-z0-9_]+\.plugins\.[A-Za-z0-9_.]*[Jj]vm\s*\)"""),
)

/**
 * Where Gradle keeps build logic, and therefore the only places
 * [HotReloadService.conventionSourcesDeclareIosSimulatorTarget] looks: `buildSrc` and an included build
 * named `build-logic`.
 */
private val CONVENTION_SOURCE_ROOTS: List<String> = listOf("build-logic", "buildSrc")

/** Walk caps, so the convention scan can never become the reason a save feels slow. */
private const val MAX_CONVENTION_SOURCE_FILES: Int = 400
private const val MAX_CONVENTION_SOURCE_BYTES: Long = 512L * 1024L

/**
 * Literal spellings of the Kotlin Multiplatform plugin; see the guard in [resolveDesktopReloadTaskSuffix].
 *
 * The alias accessor must end in `multiplatform` and name Kotlin (`kotlinMultiplatform`,
 * `kotlin.multiplatform`, `jetbrainsKotlinMultiplatform`), or be the bare `multiplatform`. Otherwise
 * `alias(libs.plugins.composeMultiplatform)`, the Compose Multiplatform plugin every Compose Desktop
 * module applies, would make a plain-JVM module look like KMP and drop it from every reload.
 */
private val KOTLIN_MULTIPLATFORM_PLUGIN_PATTERNS: List<Regex> = listOf(
  Regex("""kotlin\s*\(\s*["']multiplatform["']\s*\)"""),
  Regex("""\bid\s*[(\s]\s*["']org\.jetbrains\.kotlin\.multiplatform["']"""),
  Regex(
    """\balias\s*\(\s*[A-Za-z0-9_]+\.plugins\.""" +
      """(?:[A-Za-z0-9_.]*[Kk]otlin[A-Za-z0-9_.]*)?[Mm]ultiplatform\s*\)""",
  ),
)

/**
 * Pseudo device serial for the JVM desktop (Compose Desktop) target. It lives in the same tool-window
 * device list and `getSelectedSerials()` selection as adb serials; selecting it (alone or with a device)
 * routes the reload to `:<module>:[DESKTOP_HOT_RELOAD_TASK]`. Never an adb serial, so `adbForward`'s
 * `it in online` filter ignores it.
 */
internal const val DESKTOP_DEVICE_SERIAL: String = "desktop"

/**
 * Serial prefix for a booted iOS simulator shown as a pseudo-device (`iossim:<UDID>`). Selecting one
 * routes shared-module edits to the iOS simulator reload leg (`:<module>:[IOS_HOT_RELOAD_TASK]`) with the
 * UDID passed as `-PhotswanIosUdid`. Never an adb serial, so `adbForward`'s `it in online` filter ignores
 * it.
 */
internal const val IOS_SERIAL_PREFIX: String = "iossim:"

/**
 * Host port the in-process JVM desktop `HotSwanV2Server` binds and the IDE probes. Mirrors
 * `Protocol.DEFAULT_DESKTOP_PORT` (8621); `:plugin` does not depend on `:protocol`, so it is duplicated
 * here and pinned by `PlanReloadTargetsTest`. Fixed rather than a setting, because the desktop server
 * (DesktopBootstrap) and the Gradle push both hardcode it. Above `HotSwanV2Server`'s 8601..8620 scan
 * window, so the two never collide.
 *
 * Known limitation: one desktop app at a time. The desktop server writes no port file
 * (`NoOpPortFilePersistence`), so a second desktop app (which would scan to 8622) is not reloadable.
 * Supporting several would need host-side port-file discovery like Android's
 * `run-as <pkg> cat files/hotswan_v2_port`.
 */
internal const val DESKTOP_INTERPRETER_PORT: Int = 8621

/**
 * Host-side base for the Android `adb forward` local port. Mirrors `Protocol.ANDROID_LOCAL_FORWARD_BASE`
 * (duplicated because `:plugin` does not depend on `:protocol`; pinned by `HotReloadPortIsolationTest`).
 * Above the iOS simulator host window (`8601..8620`, bound on host loopback directly) and the desktop
 * port (`8621`), so Android, iOS and Desktop each own distinct host ports and can be reloaded together.
 */
internal const val ANDROID_LOCAL_FORWARD_BASE: Int = 8640

/**
 * Host loopback port to `adb forward` from (and connect to) for an Android device server on [devicePort]
 * (`8601..8620`), offset by [deviceSlot] so several devices get distinct host ports. The IDE and the
 * Gradle task derive it identically from the same device port, so it never has to be passed (keeping the
 * configuration cache stable). Mirrors `Protocol.androidLocalForwardPort`.
 */
internal fun androidLocalForwardPort(devicePort: Int, deviceSlot: Int = 0): Int {
  val range = 20 // mirrors HotSwanV2Server.PORT_SCAN_RANGE (the 8601..8620 device window)
  val offsetInWindow = (devicePort - DEFAULT_ANDROID_DEVICE_PORT).coerceIn(0, range - 1)
  return ANDROID_LOCAL_FORWARD_BASE + deviceSlot * range + offsetInWindow
}

/** The device + host-local port pair a reload must use, as published by [HotReloadService.adbForward]. */
internal class AndroidEndpoint(val devicePort: Int, val hostPort: Int)

/**
 * The endpoint downstream code must use after [HotReloadService.adbForward]: the port that forward
 * actually established. `adbForward` discovers each device's real server port (`files/hotswan_v2_port`)
 * and forwards `tcp:androidLocalForwardPort(p) -> tcp:p`; the literal fast path
 * ([HotReloadService.androidConnectPort]) and the `-PhotswanDevicePort` hand-off
 * ([androidDevicePortGradleArgs]) must use that port, not the base. Otherwise, when another app holds
 * 8601 and this one bound 8602, the IDE would forward `8641 -> 8602` and then dial the unbound `8640`.
 *
 * [discoveredDevicePorts] is in target order; index 0 is the primary (slot-0) device, matching the
 * `deviceSlot = 0` every `androidLocalForwardPort` call passes. When empty (no target, or the adb fan-out
 * threw first) it falls back to [deviceBasePort], so the ordinary 8601 case adds no `-P` and the
 * configuration-cache entry is unchanged.
 */
internal fun primaryAndroidEndpoint(discoveredDevicePorts: List<Int>, deviceBasePort: Int): AndroidEndpoint {
  val devicePort = discoveredDevicePorts.firstOrNull() ?: deviceBasePort
  return AndroidEndpoint(devicePort, androidLocalForwardPort(devicePort))
}

/**
 * Encodes a LITERAL_PATCH (`0x0F`) frame for the iOS simulator reload server: the IDE side of the K/N
 * `LiteralPatchReloadCodec`. The K/N transport has no kotlinx-serialization, so instead of the JSON body
 * used for Android and Desktop, the iOS body is a compact big-endian binary grammar mirrored byte for
 * byte by the device decoder:
 * ```
 * frame = [0x0F][size:4][ string buildId ][ string pluginVersion ][ count:4 ]{ [string key][string type][string value] }*
 * string = [len:4][utf8]
 * ```
 * There is no leading total-length int (the iOS socket reads `[type:1][size:4][payload]` directly).
 * Values carry the literal's source form (hex such as `0xE58755B1` is fine; the device parses it in
 * `Interpreter.parseLiteralPatchValues`).
 */
internal fun encodeIosLiteralFrame(patches: Map<String, String>, types: Map<String, String>): ByteArray {
  val body = java.io.ByteArrayOutputStream()
  java.io.DataOutputStream(body).use { out -> // DataOutputStream is big-endian, matching the KN reader
    fun writeStr(s: String) {
      val b = s.toByteArray(Charsets.UTF_8); out.writeInt(b.size); out.write(b)
    }
    writeStr("literal-patch") // buildId (informational on the trusted loopback channel)
    writeStr("") // pluginVersion (informational)
    out.writeInt(patches.size)
    for ((k, v) in patches) {
      writeStr(k); writeStr(types[k] ?: "string"); writeStr(v)
    }
  }
  val payload = body.toByteArray()
  val frame = java.io.ByteArrayOutputStream()
  java.io.DataOutputStream(frame).use { out ->
    out.writeByte(0x0F) // FRAME_TYPE_LITERAL_PATCH
    out.writeInt(payload.size) // size (big-endian)
    out.write(payload)
  }
  return frame.toByteArray()
}

//
// iOS literal fast path: bundle-id auto-detection (pure, no process spawns).
//
// Settings promises "leave empty to auto-detect", and the Gradle task does so
// (`HotReloadIosTask.autodetectBundleIdOrNull`, an `.xcodeproj` scan). The IDE detects it from the
// simulator instead, which is better evidence: enumerate the installed apps (`simctl listapps`) and take
// the one whose data container holds `Documents/hotswan_v2_port`. The reload server writes that file
// itself, so its owner is by definition the app the push is meant for.
//

/**
 * Path, relative to an iOS app's data container, of the reload-server port file a HotSwan-enabled app
 * writes at startup (the Android equivalent is `files/hotswan_v2_port`). Its presence is the only
 * reliable "this app is running a HotSwan reload server" signal on a simulator, so bundle-id discovery
 * keys off it.
 */
internal const val IOS_PORT_FILE_RELATIVE_PATH: String = "Documents/hotswan_v2_port"

/** One app installed on a simulator, as reported by `xcrun simctl listapps`: the plist's [bundleId] key
 *  and its `DataContainer` decoded to a local filesystem path ([dataContainer]). */
internal data class SimulatorApp(val bundleId: String, val dataContainer: String)

/**
 * Where the bundle id driving an iOS literal push came from. Drives cache invalidation
 * ([shouldInvalidateIosBundleIdCache]) and which failure the user is told about
 * ([iosNoServerPortMessage]): "you configured X and it is not up" and "nothing on this simulator runs a
 * reload server" need different fixes.
 */
internal enum class IosBundleIdSource {
  /** Taken verbatim from `Settings → iOS Bundle ID` (or the same value the Gradle leg is handed). */
  CONFIGURED,

  /** Auto-detected on the simulator: this app owns [IOS_PORT_FILE_RELATIVE_PATH]. */
  DISCOVERED,

  /** Nothing configured and nothing detected: there is no id to push to. [IosBundleIdResolution.bundleId] is empty. */
  NONE,
}

/** The bundle id an iOS literal push should target, plus [source] (its provenance). An empty [bundleId]
 *  always pairs with [IosBundleIdSource.NONE] and means "skip the push, report why". */
internal data class IosBundleIdResolution(val bundleId: String, val source: IosBundleIdSource)

/**
 * `xcrun simctl get_app_container <udid> <bundleId> data`, bounded: the app's data-container path, or
 * null. One shared copy for callers such as [HotReloadService.resolveIosServerPort] and
 * [resolveIosStatsPort]. Always through [runCommandBounded]: a wedged CoreSimulator never closes the
 * pipe, so reading stdout to EOF before `waitFor` would park the calling thread and defeat the timeout.
 */
internal fun simctlIosAppDataContainer(udid: String, bundleId: String): String? =
  runCommandBounded(
    ProcessBuilder("xcrun", "simctl", "get_app_container", udid, bundleId, "data"),
    SIMCTL_TIMEOUT_MS,
  ).outputOrNull()?.trim()?.takeIf { it.isNotEmpty() }

/**
 * When the app image this simulator runs was linked, or `null` when it cannot be read: the Mach-O inside
 * the bundle from `get_app_container … app` (not `data`), the same image and clock the reload task's
 * `installedAppBundleStampMillis` / `iosAppBundleImage` use. The pre-gate uses it to tell a usable
 * baseline seed from one the task will refuse. It spawns `simctl`, so it is called at most once per
 * reload and only when a seed is in question.
 */
internal fun simctlIosInstalledImageMillis(udid: String, bundleId: String): Long? {
  if (udid.isBlank() || bundleId.isBlank()) return null
  val bundlePath = runCommandBounded(
    ProcessBuilder("xcrun", "simctl", "get_app_container", udid, bundleId, "app"),
    SIMCTL_TIMEOUT_MS,
  ).outputOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val bundle = File(bundlePath).takeIf { it.isDirectory } ?: return null
  // `Foo.app/Foo`, the image the task stamps. A directory mtime changes for reasons unrelated to a link,
  // so neither side uses it.
  val name = bundle.name.removeSuffix(".app").takeIf { it.isNotEmpty() && it != bundle.name } ?: return null
  return File(bundle, name).takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L }
}

/** `xcrun simctl listapps <udid>`, bounded: raw output or null. */
internal fun simctlIosListApps(udid: String): String? =
  runCommandBounded(ProcessBuilder("xcrun", "simctl", "listapps", udid), SIMCTL_TIMEOUT_MS)
    .outputOrNull()?.takeIf { it.isNotBlank() }

/**
 * The iOS simulator's reload-server port for telemetry: bundle id (Settings wins, blank auto-detects),
 * then data container, then `Documents/hotswan_v2_port`. Serves the tool-window counters for an iOS
 * selection; `StatsPoller` is leg-agnostic and the K/N server answers its `0x13` frame.
 *
 * Both process spawns are injected so the decision is testable without a simulator. Every failure yields
 * null, which the poller treats as "no snapshot this tick".
 */
internal fun resolveIosStatsPort(
  udid: String,
  configuredBundleId: String,
  cache: MutableMap<String, String>,
  listApps: (String) -> String? = ::simctlIosListApps,
  dataContainer: (String, String) -> String? = ::simctlIosAppDataContainer,
): Int? = runCatching {
  val resolution = resolveIosBundleId(udid, configuredBundleId, cache, listApps)
  val bundleId = resolution.bundleId.takeIf { it.isNotEmpty() } ?: return null
  val container = dataContainer(udid, bundleId)
  if (container == null) {
    // A discovered id whose container lookup fails is stale (uninstalled, or reinstalled under another
    // id); keeping it would leave telemetry dark for the session. A configured id is never evicted.
    if (resolution.source == IosBundleIdSource.DISCOVERED) cache.remove(udid)
    return null
  }
  readIosServerPortFile(File(container))
}.getOrNull()

/**
 * The reload-server port an app wrote into its own data container ([dataContainer]`/`
 * [IOS_PORT_FILE_RELATIVE_PATH]), or `null` when the file is absent, unreadable or holds no valid port
 * (app not running, or its server not bound yet). Shared by [HotReloadService.resolveIosServerPort] and
 * [discoverIosBundleIdByPortFile] so both agree on what "has a reload server" means. Never throws.
 */
internal fun readIosServerPortFile(dataContainer: File): Int? = runCatching {
  val portFile = File(dataContainer, IOS_PORT_FILE_RELATIVE_PATH)
  if (!portFile.isFile) {
    null
  } else {
    portFile.readText().lineSequence().mapNotNull { it.trim().toIntOrNull() }.firstOrNull { it in 1..65535 }
  }
}.getOrNull()

/**
 * The port file's `image=` line: the Kotlin/Native image that bound the port
 * (`0x<hash>@<Mach-O file name>`), or null when the file or line is absent (an older runtime). Must stay
 * in sync with the runtime's `HOTSWAN_PORT_FILE_IMAGE_PREFIX` and the Gradle side's `parseIosServerImage`.
 */
internal fun readIosServerImageFile(dataContainer: File): String? = runCatching {
  val portFile = File(dataContainer, IOS_PORT_FILE_RELATIVE_PATH)
  if (!portFile.isFile) {
    null
  } else {
    portFile.readText().lineSequence().map { it.trim() }.firstOrNull { it.startsWith(IOS_PORT_FILE_IMAGE_PREFIX) }
      ?.removePrefix(IOS_PORT_FILE_IMAGE_PREFIX)?.trim()?.takeIf { it.isNotEmpty() }
  }
}.getOrNull()

/** Prefix of the port file's second line; kept in sync with the runtime and the Gradle side (see above). */
internal const val IOS_PORT_FILE_IMAGE_PREFIX: String = "image="

/**
 * Parses `xcrun simctl listapps <udid>` into `bundle id → data container` pairs.
 *
 * The output is an old-style (NeXTSTEP) plist: a root dict keyed by bundle id whose values hold
 * `DataContainer = "file:///…";` among other fields, plus nested dicts and arrays. A small brace and
 * paren depth tokenizer makes it independent of pretty-printing: a bundle id is only accepted as a key of
 * the root dict, and `DataContainer` only directly inside an app dict. Unrecognised content is skipped,
 * so an unknown shape yields fewer candidates, never a wrong answer or an exception.
 */
internal fun parseSimctlListApps(output: String): List<SimulatorApp> {
  val apps = LinkedHashMap<String, String>()
  var depth = 0
  var appId: String? = null // the bundle id of the app dict we are currently inside, if any
  var appDepth = -1 // the depth at which that app dict's own entries live
  var lastKey: String? = null
  var expectValue = false
  var i = 0
  while (i < output.length) {
    when (val c = output[i]) {
      '{', '(' -> {
        // `<key> = {` at the root dict's depth (1) is an app entry, keyed by its bundle id.
        if (c == '{' && expectValue && depth == 1) lastKey?.let { appId = it; appDepth = 2 }
        depth++
        expectValue = false
        lastKey = null
        i++
      }
      '}', ')' -> {
        depth--
        if (appId != null && depth < appDepth) { appId = null; appDepth = -1 }
        expectValue = false
        lastKey = null
        i++
      }
      '=' -> { expectValue = true; i++ }
      ';', ',' -> { expectValue = false; lastKey = null; i++ }
      else -> {
        if (c.isWhitespace()) { i++; continue }
        val end = plistTokenEnd(output, i)
        val token = unquotePlistToken(output.substring(i, end))
        i = end
        if (expectValue) {
          val owner = appId
          if (owner != null && depth == appDepth && lastKey == "DataContainer") {
            fileUrlToLocalPath(token)?.let { apps.putIfAbsent(owner, it) }
          }
          expectValue = false
        } else {
          lastKey = token
        }
      }
    }
  }
  return apps.map { (id, container) -> SimulatorApp(id, container) }
}

/** Index just past the plist token starting at [start]: a `"…"` string (escapes honoured) or a bare run up
 *  to the next whitespace/structural character. Always advances by at least one char (no infinite loop). */
private fun plistTokenEnd(text: String, start: Int): Int {
  if (text[start] == '"') {
    var i = start + 1
    while (i < text.length) {
      if (text[i] == '\\') { i += 2; continue }
      if (text[i] == '"') return i + 1
      i++
    }
    return text.length // unterminated quote: consume the rest rather than spin
  }
  var i = start
  while (i < text.length && !text[i].isWhitespace() && text[i] !in "{}()=;,") i++
  return if (i == start) start + 1 else i
}

/** Strip a plist token's surrounding quotes and `\"` / `\\` escapes (a bare token is returned as-is). */
private fun unquotePlistToken(token: String): String =
  if (token.length >= 2 && token.startsWith("\"") && token.endsWith("\"")) {
    token.substring(1, token.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
  } else {
    token
  }

/**
 * A `DataContainer` value as an absolute local path, or `null` when it is not one. `simctl` emits a
 * percent-encoded `file://` URL (`file:///Users/me/…/My%20App/`), which must be decoded or a container
 * under a path with a space is never found. Falls back to a manual decode when the value is not a valid
 * URI, and requires an absolute result so a malformed entry is dropped.
 */
internal fun fileUrlToLocalPath(raw: String): String? {
  val value = raw.trim()
  if (value.isEmpty()) return null
  val decoded = if (value.startsWith("file://")) {
    runCatching { java.net.URI(value).path }.getOrNull()
      ?: runCatching { java.net.URLDecoder.decode(value.removePrefix("file://"), "UTF-8") }.getOrNull()
  } else {
    value
  } ?: return null
  return decoded.trimEnd('/').takeIf { it.isNotEmpty() && it.startsWith("/") }
}

/**
 * The bundle id of the app on this simulator that runs a HotSwan reload server: the one in [apps] whose
 * data container holds a readable [IOS_PORT_FILE_RELATIVE_PATH]. `null` when none does, so the literal
 * fast path has no target and the caller fails the leg (full reload).
 *
 * When several apps qualify, the newest port file wins (the server writes it at startup, so the most
 * recently launched app is the one being worked on); timestamp ties fall back to the smallest bundle id
 * so the answer is deterministic. A port file without a valid port does not qualify, or it would be
 * picked on every save without ever yielding a pushable port.
 */
internal fun discoverIosBundleIdByPortFile(apps: List<SimulatorApp>): String? {
  data class Hit(val bundleId: String, val writtenAt: Long)
  return apps
    .mapNotNull { app ->
      runCatching {
        val container = File(app.dataContainer)
        if (readIosServerPortFile(container) == null) {
          null
        } else {
          Hit(app.bundleId, File(container, IOS_PORT_FILE_RELATIVE_PATH).lastModified())
        }
      }.getOrNull()
    }
    .sortedWith(compareByDescending<Hit> { it.writtenAt }.thenBy { it.bundleId })
    .firstOrNull()
    ?.bundleId
}

/**
 * Resolves the bundle id for one simulator's literal push. An explicit [configuredBundleId] always wins,
 * and [listApps] is then not invoked at all.
 *
 * A blank field means auto-detect, resolved through [cache] (`UDID → id`) so `xcrun simctl listapps` runs
 * at most once per simulator per IDE session; the fast path runs on every save. A negative result is not
 * cached: the app may be launched moments later, and that save was falling back to the full reload
 * anyway.
 *
 * Total: [listApps] returning `null`, blank or garbage, or throwing, yields [IosBundleIdSource.NONE] (leg
 * failed, full reload).
 */
internal fun resolveIosBundleId(
  udid: String,
  configuredBundleId: String,
  cache: MutableMap<String, String>,
  listApps: (String) -> String?,
): IosBundleIdResolution {
  val configured = configuredBundleId.trim()
  if (configured.isNotEmpty()) return IosBundleIdResolution(configured, IosBundleIdSource.CONFIGURED)
  cache[udid]?.let { return IosBundleIdResolution(it, IosBundleIdSource.DISCOVERED) }
  val raw = runCatching { listApps(udid) }.getOrNull()
  if (raw.isNullOrBlank()) return IosBundleIdResolution("", IosBundleIdSource.NONE)
  val discovered = runCatching { discoverIosBundleIdByPortFile(parseSimctlListApps(raw)) }.getOrNull()
    ?: return IosBundleIdResolution("", IosBundleIdSource.NONE)
  cache[udid] = discovered
  return IosBundleIdResolution(discovered, IosBundleIdSource.DISCOVERED)
}

/**
 * Whether a finished push should evict this UDID's cached auto-detected id: only a discovered id, and only
 * when the push failed, so a reinstall under a different id (or an uninstall) cannot pin the fast path to a
 * dead id; the next save re-enumerates. A configured id is never evicted, and a successful push confirms
 * the id.
 */
internal fun shouldInvalidateIosBundleIdCache(source: IosBundleIdSource, pushOk: Boolean): Boolean =
  source == IosBundleIdSource.DISCOVERED && !pushOk

/**
 * The "no reload-server port" failure text for an iOS literal push, by [resolution]'s provenance, so each
 * variant names the one thing to check: whether the configured app is running, that the auto-detected app
 * was restarted or reinstalled, or that no app on the simulator runs a reload server.
 */
internal fun iosNoServerPortMessage(udid: String, resolution: IosBundleIdResolution): String =
  when (resolution.source) {
    IosBundleIdSource.CONFIGURED ->
      "iOS: no reload-server port for the configured bundle id '${resolution.bundleId}' on $udid — is that " +
        "app running on this simulator? (check Settings → Tools → Compose HotSwan → iOS Bundle ID)"
    IosBundleIdSource.DISCOVERED ->
      "iOS: the auto-detected app '${resolution.bundleId}' on $udid no longer has a reload-server port file " +
        "($IOS_PORT_FILE_RELATIVE_PATH) — it was restarted or reinstalled; re-detecting on the next save"
    IosBundleIdSource.NONE ->
      "iOS: no bundle id configured, and no app installed on $udid has a reload-server port file " +
        "($IOS_PORT_FILE_RELATIVE_PATH) — is the app running on this simulator? Set Settings → Tools → " +
        "Compose HotSwan → iOS Bundle ID if it can't be auto-detected."
  }

//
// iOS literal fast path: a simulator that is not booted is skipped, not a failure. Nothing on it can be
// stale, so failing the leg would only force a full rebuild on every save; N skipped simulators are not a
// failure either ([planIosLiteralLegs], [iosLiteralAllSimulatorsSkippedNote], worded like [decideIosLeg]).
//
// Deliberate duplicate of `HotReloadIosTask.kt`'s `IosSimStatus` / `parseSimulatorState` /
// `iosSimulatorUnreachable` / `iosSimulatorSkipNote`: that copy lives in the Gradle plugin, which is not on
// this classpath (nor is `:protocol`, whose kotlinx-serialization clashes with the IntelliJ platform's).
// `IosLiteralShutdownSimulatorSkipTest` pins both copies to the same fixtures and asserts they agree.
//

/** What `xcrun simctl` says about one simulator; see [HotReloadService.simulatorStatus]. */
internal sealed interface IosSimStatus {

  /** `simctl` knows this simulator and reports [state] verbatim (`Booted`, `Shutdown`, `Booting`, …). */
  data class Known(val state: String) : IosSimStatus

  /** `simctl` ran and lists no such simulator: deleted, or a device selection that outlived it. */
  object Absent : IosSimStatus

  /**
   * `simctl` could not be asked at all (no Xcode, a timeout, a non-zero exit). Not a state: the caller
   * keeps its original hard failure rather than blame a simulator it never managed to query.
   */
  object Undetermined : IosSimStatus
}

/**
 * The state `xcrun simctl list devices [<udid>]` reports for [udid], or null when it lists no such device.
 *
 * The row is `    <name> (<udid>) (<state>) [(unavailable, …)]`, so the state is the first parenthesised
 * group after the UDID. Anchoring on the UDID keeps a name containing parentheses (`iPhone 16 (work)`)
 * from being read as the state, and taking the first group keeps a trailing
 * `(unavailable, runtime profile not found)` out of it. Case-insensitive, since UDID casing may differ.
 * Identical to the Gradle plugin's copy (see the section comment above).
 */
internal fun parseSimulatorState(listOutput: String, udid: String): String? {
  val marker = "($udid)"
  for (line in listOutput.lineSequence()) {
    val at = line.indexOf(marker, ignoreCase = true)
    if (at < 0) continue
    val rest = line.substring(at + marker.length)
    val open = rest.indexOf('(')
    val close = if (open < 0) -1 else rest.indexOf(')', open)
    return if (close < 0) null else rest.substring(open + 1, close).trim().takeIf { it.isNotEmpty() }
  }
  return null
}

/**
 * Why a simulator could not be reached, and what to do about that reason ([iosSimulatorUnreachable]).
 * [bootable] lets the aggregate note ([iosLiteralAllSimulatorsSkippedNote]) decide whether "boot it" is
 * advice at all without pattern-matching [remedy].
 */
internal data class IosSimUnreachable(val reason: String, val remedy: String, val bootable: Boolean)

/**
 * Why this simulator cannot be reached at all, or null when the push failure is a genuine error the fast
 * path must still report.
 *
 * `Booted` gives null: the simulator is running, so a failed push failed for a real reason (app not
 * running, wrong bundle id) and stays a hard failure; otherwise the fast path would silently do nothing on
 * a live simulator. [IosSimStatus.Undetermined] gives null too: an unanswerable state question is never
 * upgraded into a diagnosis. The remedy travels with the reason because they differ: "boot it" fixes a
 * shut-down simulator and is nonsense for a UDID that no longer names one.
 */
internal fun iosSimulatorUnreachable(udid: String, status: IosSimStatus): IosSimUnreachable? = when (status) {
  is IosSimStatus.Known ->
    if (status.state.equals("Booted", ignoreCase = true)) {
      null
    } else {
      IosSimUnreachable(
        reason = "it is ${status.state}, not Booted",
        remedy = "Boot it (`xcrun simctl boot $udid`) and launch the app on it to include it in the reload.",
        bootable = true,
      )
    }
  IosSimStatus.Absent -> IosSimUnreachable(
    reason = "no simulator with this UDID exists any more (deleted, or a stale selection)",
    remedy = "Nothing can be delivered to it; un-tick it in HotSwan's device popup to stop targeting it.",
    bootable = false,
  )
  IosSimStatus.Undetermined -> null
}

/**
 * Mirrors `HotReloadIosTask.IOS_DIAGNOSTIC_NOTE_HEAD`, so the literal fast path's skip note is the same
 * line the reload leg prints for the same simulator. Listed in [IosOutcomeMarkers.NEVER_A_FAILURE_REASON],
 * so it is never picked as a failure reason.
 */
internal const val IOS_DIAGNOSTIC_NOTE_HEAD: String = "hotswan-ios: note — "

/**
 * The per-simulator skip note, one line under [IOS_DIAGNOSTIC_NOTE_HEAD]. It names the simulator and its
 * state, because when the other simulators were patched this is the only place the skipped one is
 * mentioned. It never claims the patch landed elsewhere: in a run with no booted simulator that would be
 * false. [iosLiteralAllSimulatorsSkippedNote] replaces it when every selected simulator is skipped.
 */
internal fun iosSimulatorSkipNote(udid: String, unreachable: IosSimUnreachable): String =
  "simulator $udid was SKIPPED — ${unreachable.reason}. ${unreachable.remedy}"

/** Mirrors `Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST`/`RESPONSE`; `ProtocolMirrorParityTest` pins both. */
internal const val FRAME_TYPE_IOS_UNINSTALL_REQUEST: Byte = 0x23
internal const val FRAME_TYPE_IOS_UNINSTALL_RESPONSE: Byte = 0x24

/** Kill switch: `-Dhotswan.iosLiteralPatchDrop=false` leaves the app's literal patches in place after a structural reload. */
internal fun iosLiteralPatchDropEnabled(): Boolean = System.getProperty("hotswan.iosLiteralPatchDrop") != "false"

/** What the app answered to a literal drop. */
internal sealed interface IosLiteralDrop {
  /** [dropped] is null when the app put nothing on its reply, which an app that cannot drop literals does. */
  data class Done(val dropped: Int?) : IosLiteralDrop
  data class Refused(val reason: String) : IosLiteralDrop
  data class NoAnswer(val why: String) : IosLiteralDrop
}

/**
 * The `0x23` frame with no block keys and [keys] as the literal trailer: byte for byte what the Gradle
 * task's `encodeIosUninstallRequest(null, IntArray(0), keys)` writes and the K/N runtime's
 * `IosUninstallHandler` decodes.
 */
internal fun encodeIosLiteralDropRequest(keys: List<String>): ByteArray {
  val strings = keys.map { it.toByteArray(Charsets.UTF_8) }
  val trailer = if (strings.isEmpty()) 0 else 4 + strings.sumOf { 4 + it.size }
  val payloadSize = 2 + 4 + trailer
  val out = java.nio.ByteBuffer.allocate(5 + payloadSize)
  out.put(FRAME_TYPE_IOS_UNINSTALL_REQUEST).putInt(payloadSize)
  out.putShort(0).putInt(0)
  if (strings.isNotEmpty()) {
    out.putInt(strings.size)
    for (bytes in strings) out.putInt(bytes.size).put(bytes)
  }
  return out.array()
}

/** Reads a `0x24` JSON payload. */
internal fun parseIosLiteralDropReply(json: String): IosLiteralDrop = when {
  Regex(""""ok"\s*:\s*true""").containsMatchIn(json) ->
    IosLiteralDrop.Done(Regex(""""literalsDropped"\s*:\s*(\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull())
  Regex(""""ok"\s*:\s*false""").containsMatchIn(json) ->
    IosLiteralDrop.Refused(Regex(""""reason"\s*:\s*"([^"]*)"""").find(json)?.groupValues?.get(1) ?: "no reason given")
  else -> IosLiteralDrop.NoAnswer("the reply carries no verdict")
}

/** Sends the drop to `127.0.0.1:[port]` and reads the answer. Never throws. */
internal fun sendIosLiteralDrop(port: Int, keys: List<String>): IosLiteralDrop = try {
  java.net.Socket().use { socket ->
    socket.tcpNoDelay = true
    socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2000)
    // The app answers after a hop to its compose thread, which waits for the frame being composed.
    socket.soTimeout = 3000
    socket.getOutputStream().apply { write(encodeIosLiteralDropRequest(keys)); flush() }
    val input = java.io.DataInputStream(socket.getInputStream())
    val type = input.readByte()
    val size = input.readInt()
    when {
      type != FRAME_TYPE_IOS_UNINSTALL_RESPONSE ->
        IosLiteralDrop.NoAnswer("frame type 0x%02x, so the app's runtime predates the drop".format(type))
      size !in 0..(256 * 1024) -> IosLiteralDrop.NoAnswer("the reply declares $size bytes")
      else -> parseIosLiteralDropReply(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
    }
  }
} catch (e: Exception) {
  IosLiteralDrop.NoAnswer("no reply (${e.javaClass.simpleName})")
}

/** The log line for one simulator's drop. */
internal fun iosLiteralDropLine(udid: String, asked: Int, reply: IosLiteralDrop): String {
  val sim = udid.take(8)
  return when (reply) {
    is IosLiteralDrop.Done -> when (val n = reply.dropped) {
      null -> "iOS: the app on $sim cannot drop literal patches, so $asked patch(es) this IDE sent may shadow the reload"
      0 -> "iOS: no literal patch of this save's files was left on $sim"
      else -> "iOS: $n literal patch(es) this IDE had sent dropped on $sim, so the reload's compiled values show"
    }
    is IosLiteralDrop.Refused -> "iOS: the app on $sim refused to drop $asked literal patch(es) (${reply.reason})"
    is IosLiteralDrop.NoAnswer -> "iOS: $asked literal patch(es) this IDE had sent were not dropped on $sim (${reply.why})"
  }
}

/**
 * What a simulator the booted-list gate held back reports when it turns out to be reachable after all.
 * Read only in the two states [iosSimulatorUnreachable] refuses to call unreachable:
 *  - `Booted`: the memo behind [iosSimulatorIsLive] can be up to [BOOTED_IOS_MEMO_TTL_MS] old, so a freshly
 *    booted simulator can read as not live. The leg is red and the save falls back to the full reload,
 *    which delivers to it; one save loses the fast path, no patch is missed.
 *  - `Undetermined`: `xcrun simctl` could not be asked, which stays a hard error.
 *
 * It says no push was attempted rather than reusing "couldn't connect", since no connection was opened.
 * `Absent` is covered for totality but never surfaces.
 */
internal fun iosLiteralNotPushedMessage(udid: String, status: IosSimStatus): String {
  val now = when (status) {
    is IosSimStatus.Known -> "is ${status.state} now"
    IosSimStatus.Absent -> "no longer exists"
    IosSimStatus.Undetermined -> "could not be confirmed by `xcrun simctl`"
  }
  return "iOS: no literal patch was pushed to $udid — it was not among the booted simulators when this " +
    "save started, and it $now, so this save takes the full reload instead"
}

/**
 * The iOS leg's note when not one selected simulator could be reached: a note, not a failure. It replaces
 * the per-simulator [iosSimulatorSkipNote]s (it names every simulator, its state and its remedy), and the
 * iOS leg contributes no leg at all ([planIosLiteralLegs]). The full-reload path also skips the iOS leg in
 * this state ([decideIosLeg]), so a red here would only force a pointless full reload on every save.
 *
 * Wording rules:
 *  1. It covers the iOS leg only and says nothing about the Android or Desktop legs; the aggregate states
 *     their outcome.
 *  2. Every simulator carries its own remedy, so `xcrun simctl boot` is never offered for a UDID that
 *     names no simulator.
 *  3. The popup sentence offers unticking, never booting, so it is true for every entry, a deleted UDID
 *     included (`HotSwanToolWindow.offlineSelectedTargets` gives every selected pseudo-device a row).
 *  4. It opens with the full-reload path's own phrases, `iOS leg SKIPPED` and `so nothing there can be
 *     stale` ([decideIosLeg.logLine]), so both paths describe the same state in the same words; both
 *     sides are pinned.
 */
internal fun iosLiteralAllSimulatorsSkippedNote(
  skipped: Map<String, IosSimUnreachable>,
  bundleId: String,
): String {
  val listed = skipped.entries.joinToString(" ") { (udid, why) -> "$udid (${why.reason}) — ${why.remedy}" }
  val app = if (bundleId.isBlank()) "" else " The app to launch on it is `$bundleId`."
  // True for a deleted UDID and a shut-down one alike: every selected simulator has its own popup row
  // even while it is not booted.
  val popup = " Each selected simulator has its own row in HotSwan's device popup even while it is not " +
    "booted (`iOS Simulator <udid> (not booted)`) — un-tick it there to stop targeting iOS."
  return "iOS leg SKIPPED — not one of the ${skipped.size} selected simulator(s) is reachable, " +
    "so nothing there can be stale. $listed$app$popup"
}

/**
 * One selected simulator's literal push as [planIosLiteralLegs] sees it: what the socket said and, only
 * when that failed, whether the simulator is reachable at all ([iosSimulatorUnreachable]).
 */
internal class IosLiteralSimOutcome(
  val udid: String,
  val result: HotReloadService.Result,
  val unreachable: IosSimUnreachable?,
  /**
   * What the app's composition did with the patch (the `0x1F` render-confirm's answer), or `null` for a
   * leg that was never asked (a failed push, a runtime without a generation, a skip). Kept beside
   * [result], never inside its message, so the aggregate cannot drop it (see [LiteralLegPush]).
   */
  val confirm: LiteralPatchEvidence? = null,
  /** Whether the app's `0x10` reply said `ok`, which [result] may not ([LiteralLegPush.pushAccepted]). */
  val pushAccepted: Boolean = result.ok,
)

/**
 * What the iOS leg contributes to the literal aggregate: the [legs] it is judged on and the skip [notes]
 * to stream. Notes are returned rather than logged so the decision stays pure. Legs use [LiteralLegPush],
 * the same carrier as the Android and Desktop legs, so the aggregate, its verdict line and its evidence
 * array read one list of one type.
 */
internal class IosLiteralLegPlan(
  val legs: List<Pair<String, LiteralLegPush>>,
  val notes: List<String>,
)

/**
 * What the literal fast path has already said and learned about a skipped iOS selection (see
 * [HotReloadService.iosLiteralSkipMemo]): the [situation] the note was said for, and the per-simulator
 * [states] `simctl` gave meanwhile (limited by [reusableIosSkipStates]).
 */
internal class IosLiteralSkipMemo(val situation: String, val states: Map<String, IosSimStatus>)

/**
 * The situation an iOS skip note describes, from evidence that costs nothing: which of [selectedUdids]
 * the shared booted list ([HotReloadService.bootedIosUdidsCached], at most [BOOTED_IOS_MEMO_TTL_MS] old
 * and refreshed by the connection poll) shows as live. A permanent condition is stated once; booting or
 * shutting down a simulator, or changing the selection, changes the key and the note is said again.
 *
 * Deliberately not the note's own text: that would require probing `xcrun simctl` on every save just to
 * learn whether there is anything to say. The trade-off: a change invisible to the booted list
 * (`Shutdown` to `Booting`, a simulator deleted mid-session) does not re-word the note until a visible
 * change does. Liveness goes through [iosSimulatorIsLive], so this key and the push gate never disagree.
 */
internal fun iosLiteralSkipSituation(selectedUdids: List<String>, bootedUdids: Collection<String>): String =
  selectedUdids.joinToString(",") { udid -> udid + if (iosSimulatorIsLive(udid, bootedUdids)) "=live" else "=held" }

/**
 * What `xcrun simctl` says about each simulator the booted gate held back, probing only when needed. The
 * spawn ([probe]) is injected, so the number of spawns a steady-state save pays is testable.
 *
 * A [remembered] answer is reused; everything else is probed. The caller passes [remembered] only for an
 * unchanged [iosLiteralSkipSituation] and only from [reusableIosSkipStates], so `Booted` and
 * `Undetermined` are re-probed on every save and keep their hard red.
 */
internal fun iosHeldBackSimulatorStates(
  heldBack: List<String>,
  remembered: Map<String, IosSimStatus>,
  probe: (String) -> IosSimStatus,
): Map<String, IosSimStatus> = heldBack.associateWith { udid -> remembered[udid] ?: probe(udid) }

/**
 * The [IosSimStatus] answers a later save may reuse instead of asking `simctl` again: only those a real
 * probe called definitely unreachable, as decided by [iosSimulatorUnreachable] itself. `Booted` and
 * `Undetermined` drop out for the same reason they are not diagnoses there. Nothing is inferred from the
 * booted-list miss that held the simulator back.
 */
internal fun reusableIosSkipStates(states: Map<String, IosSimStatus>): Map<String, IosSimStatus> =
  states.filter { (udid, status) -> iosSimulatorUnreachable(udid, status) != null }

/**
 * Turns the per-simulator pushes into the iOS leg's contribution to the literal aggregate, deciding each
 * simulator by [iosSimulatorUnreachable] alone:
 *  - unreachable: no leg (it cannot flip `allOk` or drag the minimum count to 0); its note names it;
 *  - booted but failed (or `Undetermined`): a red leg, so a live simulator without the app is never
 *    reported as success;
 *  - all skipped: still no leg, and one aggregate note instead of per-simulator ones. An iOS-only session
 *    then has empty `results` in [HotReloadService.runLiteralPatch], which is red there.
 * [notApplicableKeyCount] (stripped `res:*` keys) is added to a successful leg's count. [alreadySaid]
 * silences the notes and nothing else.
 *
 * @param alreadySaid this exact skip was already reported for the current [iosLiteralSkipSituation].
 */
internal fun planIosLiteralLegs(
  outcomes: List<IosLiteralSimOutcome>,
  bundleId: String,
  notApplicableKeyCount: Int,
  alreadySaid: Boolean = false,
): IosLiteralLegPlan {
  val legs = ArrayList<Pair<String, LiteralLegPush>>(outcomes.size)
  val skipped = LinkedHashMap<String, IosSimUnreachable>()
  for (outcome in outcomes) {
    val why = outcome.unreachable
    if (why != null) {
      skipped[outcome.udid] = why
      continue
    }
    val result = outcome.result
    legs += "iOS(${outcome.udid.take(8)})" to LiteralLegPush(
      if (result.ok) result.copy(reloadedCount = (result.reloadedCount ?: 0) + notApplicableKeyCount) else result,
      // The confirm is passed through untouched: `notApplicableKeyCount` is an Android-only key count added
      // for the caller's coverage gate, not something the iOS composition read.
      outcome.confirm,
      outcome.pushAccepted,
    )
  }
  val notes = when {
    skipped.isEmpty() -> emptyList()
    // Unchanged since the caller last reported it; the legs above are unaffected.
    alreadySaid -> emptyList()
    // Every selected simulator skipped: one line naming them all, like the full-reload path's single
    // `iOS leg SKIPPED` warning for the same state.
    legs.isEmpty() -> listOf(IOS_DIAGNOSTIC_NOTE_HEAD + iosLiteralAllSimulatorsSkippedNote(skipped, bundleId))
    // Some simulator was reached: the skipped one is mentioned nowhere else, so it gets its own note.
    else -> skipped.map { (udid, why) -> IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(udid, why) }
  }
  return IosLiteralLegPlan(legs, notes)
}

/** Android device-server scan base (mirrors `Protocol.DEFAULT_INTERPRETER_PORT` / `v2HotReloadPort` default). */
internal const val DEFAULT_ANDROID_DEVICE_PORT: Int = 8601

/**
 * The Gradle `-P` arguments that pass the IDE's discovered Android device server port to the `hotReload`
 * task, or an empty list. Emitted only when the Android leg runs and [devicePort] is not the default
 * (another HotSwan app holds 8601, so this app's server bound 8603 or similar). The task then uses that
 * port instead of its own discovery (which depends on the daemon seeing `ANDROID_SERIAL`), so both derive
 * the same `androidLocalForwardPort`. The default port adds nothing, keeping the command line and
 * configuration-cache entry unchanged.
 */
internal fun androidDevicePortGradleArgs(androidInvolved: Boolean, devicePort: Int): List<String> =
  if (androidInvolved && devicePort != DEFAULT_ANDROID_DEVICE_PORT) {
    listOf("-PhotswanDevicePort=$devicePort")
  } else {
    emptyList()
  }

/**
 * Which reload legs to run, derived from the device selection ([planReloadTargets]). [iosUdids] carries
 * the UDID(s) of the selected `iossim:<UDID>` pseudo-device(s) so the iOS leg can thread `-PhotswanIosUdid`.
 */
internal data class ReloadPlan(
  val includeAndroid: Boolean,
  val includeDesktop: Boolean,
  val includeIos: Boolean = false,
  val iosUdids: List<String> = emptyList(),
)

/**
 * Turns the tool-window device selection (adb serials, the [DESKTOP_DEVICE_SERIAL] pseudo-device and any
 * [IOS_SERIAL_PREFIX]`<UDID>` simulators) into a [ReloadPlan]:
 *  - Desktop runs whenever its pseudo-device is selected.
 *  - iOS runs whenever an `iossim:<UDID>` pseudo-device is selected (UDIDs in [ReloadPlan.iosUdids]).
 *  - Android runs unless the selection is Desktop- and/or iOS-only, so an empty selection means Android
 *    (auto-detect across devices).
 *  - Any combination runs the corresponding legs together in one Gradle invocation.
 */
internal fun planReloadTargets(selectedSerials: Collection<String>): ReloadPlan {
  val desktop = selectedSerials.any { it.trim().equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true) }
  val iosUdids = selectedSerials
    .map { it.trim() }
    .filter { it.startsWith(IOS_SERIAL_PREFIX) }
    .map { it.removePrefix(IOS_SERIAL_PREFIX) }
    .filter { it.isNotEmpty() }
  val includeIos = iosUdids.isNotEmpty()
  val anyAndroid = selectedSerials.any {
    val s = it.trim()
    s.isNotBlank() && !s.equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true) && !s.startsWith(IOS_SERIAL_PREFIX)
  }
  return ReloadPlan(
    // An empty or Android-only selection means Android; a Desktop and/or iOS-only selection means no Android.
    includeAndroid = anyAndroid || !(desktop || includeIos),
    includeDesktop = desktop,
    includeIos = includeIos,
    iosUdids = iosUdids,
  )
}

/**
 * IDE features without an iOS implementation, which must refuse an iOS-only session by name instead of
 * failing on a transport that cannot answer. [availableOn] names what the user can switch to.
 */
internal enum class IosUnsupportedFeature(val displayName: String, val availableOn: String) {
  /**
   * `INSPECTOR_REQUEST` is frame `0x0D`. The iOS runtime's socket server dispatches only `0x0F` (literal
   * patch), `0x13` (stats), `0x17` (semantics), `0x19` (input action) and `0x1D` (reload health); anything
   * else reaches the op-stream reload handler, which answers `0x1C Failed`, surfacing as an opaque
   * `unexpected response frame 0x1c (expected 0x0E)`.
   */
  LAYOUT_INSPECTOR(
    displayName = "Layout Inspector",
    availableOn = "an Android device, or the Desktop (JVM) target",
  ),

  /**
   * Preview is `adb shell am start` of the app's preview Activity; an iOS simulator has no adb, Activity
   * or preview entry point. With an Android emulator also attached, routing it anyway would launch the
   * preview on Android while the user works on iOS.
   */
  PREVIEW(
    displayName = "Preview",
    availableOn = "an Android device",
  ),
}

/**
 * The named refusal for [feature] when [plan] targets only iOS simulators, or `null` when an Android or
 * Desktop leg can serve the request. A refusal rather than a route: neither feature has an iOS
 * counterpart, and a half-working path would mislead. The guard is spelled out in full rather than relying
 * on [planReloadTargets]' invariant that `!includeAndroid` implies `includeDesktop || includeIos`, so a
 * future leg cannot silently widen it.
 */
internal fun iosUnsupportedFeatureRefusal(feature: IosUnsupportedFeature, plan: ReloadPlan): String? {
  if (!plan.includeIos || plan.includeAndroid || plan.includeDesktop) return null
  return "${feature.displayName} is not available for iOS simulator sessions yet — the iOS runtime has " +
    "no endpoint for it. Select ${feature.availableOn} to use it."
}

/**
 * Drops persisted Android serials that are no longer in `adb devices` before a reload is planned, so a
 * disconnected device left in the selection cannot force an Android leg that only fails and, in a
 * simultaneous push, masks a live iOS or Desktop leg. Pseudo-serials (Desktop,
 * [IOS_SERIAL_PREFIX]`<UDID>`) are always kept: their legs validate themselves. If filtering would empty
 * the selection (only disconnected Android devices), the original is returned, so the Android fallback
 * still reports its actionable "connect a device" error instead of doing nothing.
 */
internal fun effectiveReloadSelection(
  selectedSerials: Collection<String>,
  connectedAndroidSerials: Collection<String>,
): List<String> {
  val connected = connectedAndroidSerials.mapTo(HashSet()) { it.trim() }
  val kept = selectedSerials.filter { s ->
    val t = s.trim()
    t.equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true) || t.startsWith(IOS_SERIAL_PREFIX) || t in connected
  }
  return kept.ifEmpty { selectedSerials.toList() }
}

/**
 * The first selected simulator UDID ([selectedUdids], from [ReloadPlan.iosUdids]) that is still booted
 * ([bootedUdids], from `xcrun simctl list devices booted`), or `null`. The iOS analogue of the Desktop
 * leg's [isDesktopServerReachable]: a booted simulator is the "app is up" signal that moves the
 * tool-window indicator to WATCHING.
 */
internal fun firstBootedIosUdid(selectedUdids: List<String>, bootedUdids: Collection<String>): String? =
  selectedUdids.firstOrNull { it in bootedUdids }

/**
 * Whether `simctl spawn <udid> launchctl list` shows [bundleId]'s app running: a running app is a
 * `<pid>\t<status>\tUIKitApplication:<bundleId>[…]` line with a numeric pid, and a closed one has no
 * line. Matching up to the `[` after the id keeps `com.x.app` from matching `com.x.app2`.
 */
internal fun iosLaunchctlListsRunningApp(listing: String, bundleId: String): Boolean {
  if (bundleId.isEmpty()) return false
  val label = "UIKitApplication:$bundleId["
  return listing.lineSequence().any { line ->
    val columns = line.split('\t')
    columns.size >= 3 && columns[2].startsWith(label) && (columns[0].trim().toLongOrNull() ?: 0L) > 0L
  }
}

/**
 * What a save says when the app is closed on [which]. "That save carries this edit too" holds because the
 * next save is derived against the build the relaunch runs.
 */
internal fun iosAppNotRunningReason(which: String): String =
  "the iOS app is not running on $which (its process is not in `launchctl list`), so nothing was reloaded. " +
    "Launch it, then save again: that save carries this edit too."

/**
 * The booted simulators the reload path plans with. When `simctl` could not say ([booted] is `null`), the
 * selected ones are assumed booted, so the iOS leg runs and its own outcome reports a precise failure
 * rather than the benign "not booted" skip that would leave a live simulator silently stale.
 */
internal fun iosBootedOrAssumeSelected(booted: List<String>?, selected: List<String>, log: (String) -> Unit): List<String> {
  if (booted != null) return booted
  log("hotswan-ios: the simulator list could not be read (simctl failed), so the iOS leg runs and its own outcome says what happened")
  return selected
}

/** Kill switch for the app-liveness check: `-Dhotswan.ios.appLiveness=false` restores the Gradle-first path. */
internal fun iosAppLivenessEnabled(): Boolean = System.getProperty("hotswan.ios.appLiveness") != "false"

/**
 * Whether this simulator is live right now: the per-UDID form of [firstBootedIosUdid], used by the
 * literal fast path to decide which simulators are worth an `xcrun` spawn. It calls [firstBootedIosUdid]
 * instead of restating the membership test, so the log tail, the pre-warm, the full-reload preflight and
 * this gate share one rule.
 *
 * `false` means "not in the list we have", not "unreachable": an empty [bootedUdids] (a failed `simctl`, a
 * memo a few seconds old) makes every simulator read as not live. That is safe only because the caller
 * uses it to skip a push and still reads the simulator's real state before deciding
 * ([HotReloadService.notBootedIosLiteralOutcome]).
 */
internal fun iosSimulatorIsLive(udid: String, bootedUdids: Collection<String>): Boolean =
  firstBootedIosUdid(listOf(udid), bootedUdids) != null

/** TTL of the booted-simulator memo shared by the connection poll and the reload preflight. */
internal const val BOOTED_IOS_MEMO_TTL_MS: Long = 3_000L

/**
 * TTL of the `adb devices` memo ([HotReloadService.connectedAndroidSerialsCached]). It must exceed
 * [HotSwanService.CONNECTION_POLL_INTERVAL_MS], or the poll, its most frequent caller, would never hit.
 * Equal to [BOOTED_IOS_MEMO_TTL_MS] because plugging in a phone, like booting a simulator, is a slow human
 * action, and the tool window's device list refreshes on a 3 s timer anyway.
 * [connectedAndroidMemoMissesPerMinute] measures the effect.
 */
internal const val CONNECTED_ANDROID_MEMO_TTL_MS: Long = 3_000L

/**
 * How long a remembered iOS data-container path may be used before `simctl` is asked again. Sized for the
 * one case the port-file check cannot see (a reinstall to a new container while the old directory lingers
 * with a readable port file), which takes at least a build and install, while a save burst still costs a
 * single spawn. Far shorter than [IOS_ENTRY_MEMO_TTL_MS]: a stale container memo routes a push.
 */
internal const val IOS_CONTAINER_MEMO_TTL_MS: Long = 30_000L

/**
 * TTL of the iOS entry-module scan memo: long enough to be free per keystroke, short enough that an added
 * or moved entry is picked up within a minute.
 */
private const val IOS_ENTRY_MEMO_TTL_MS: Long = 60_000L

/** The head both cancelled messages share; the announcement keeps what follows it, leg notes included. */
internal const val RELOAD_CANCELLED_HEAD: String = "Reload cancelled — "

/**
 * What a reload the user cancelled reports: a distinct message rather than a Gradle failure, since "your
 * build is broken" and "what you asked me to stop, stopped" mean opposite things. The reload still did
 * not succeed.
 */
internal const val GRADLE_CANCELLED_MESSAGE: String =
  "${RELOAD_CANCELLED_HEAD}the Gradle build was stopped"

/** How long a SIGKILL-ed Gradle child is given to be reaped before the next build may start. */
internal const val GRADLE_REAP_MS: Long = 2_000L

/** What a reload cancelled before its Gradle build started reports; it started none. */
internal const val GRADLE_NOT_STARTED_MESSAGE: String =
  "${RELOAD_CANCELLED_HEAD}its Gradle build was not started"

/**
 * Ceiling on one `xcrun simctl` spawn, enforced through
 * [com.skydoves.compose.hotswan.device.runCommandBounded]. A healthy `simctl` answers in a few hundred ms;
 * this bounds a wedged CoreSimulator, which would otherwise block threads the user cannot recover (the
 * device and connection polls, the reload coroutine, the bridge's small HTTP executor). Every `xcrun` call
 * site shares this one value.
 */
internal const val SIMCTL_TIMEOUT_MS: Long = 15_000L

/**
 * Per-`pidof` bound for the pre-Gradle variant probe: a healthy device answers in tens of ms, so this only
 * bounds a wedged adb. It must be enforced with `waitFor` before `readText`; reading first (as the
 * post-Gradle [HotReloadService.detectForegroundPackageOn] does) blocks forever on a wedged adb, which
 * would hang every save on this path.
 */
private const val PIDOF_PROBE_TIMEOUT_MS: Long = 2_000L

/**
 * Wall-clock ceiling for the whole probe's device leg across every candidate and serial;
 * [PIDOF_PROBE_TIMEOUT_MS] bounds only one spawn. Running out is a decline, never a guess: the probe
 * returns what it has established so far and the resolver falls back to the text scan.
 */
private const val PIDOF_PROBE_BUDGET_MS: Long = 3_000L

/**
 * TTL of the per-(serial, applicationId) `pidof` memo ([HotReloadService.androidProcessIsAliveCached]).
 * Equal to [CONNECTED_ANDROID_MEMO_TTL_MS]: the same kind of device fact on the same path. A flavor switch
 * takes at least an app launch, so it is still caught on the next save.
 */
private const val PIDOF_MEMO_TTL_MS: Long = CONNECTED_ANDROID_MEMO_TTL_MS

/** AGP's per-variant output listing, the file [resolveVariantFromDeviceAndDisk] reads. */
private const val AGP_OUTPUT_LISTING_NAME: String = "output-metadata.json"

/**
 * Depth cap on the `build/outputs` walk. Listings sit at `outputs/apk/<flavor>/<type>/` (depth 4), so 6
 * clears every shape AGP writes.
 *
 * It bounds depth, not breadth: a symlink under `build/outputs` pointing at a large tree can still make the
 * walk enumerate many entries. What limits that is [AGP_OUTPUT_LISTING_MAX_FILES] and, for the answer, the
 * completeness gate in [resolveVariantFromDeviceAndDisk].
 * TODO: also bound the walk by breadth or wall-clock time.
 */
private const val AGP_OUTPUT_LISTING_MAX_DEPTH: Int = 6

/**
 * Count cap on the same walk; 32 leaves slack over real projects (five flavors × two build types is 10).
 *
 * This is an answer input, not only a cost knob, which is why [probeVariantSuffixIn] asks for one more:
 * the cap applies before the `interp/` intersection and in filesystem order, so hitting it would silently
 * shrink the candidate set. Hitting it sets `enumerationComplete = false`, which withholds the no-device
 * single-candidate rule (see [resolveVariantFromDeviceAndDisk]).
 */
internal const val AGP_OUTPUT_LISTING_MAX_FILES: Int = 32

/**
 * Whether a memo entry stamped at [stampMs] is still usable at [nowMs], shared by the short-TTL memos in
 * this file. `in 0..ttl` also rejects a stamp from the future, which a wall-clock adjustment can produce
 * and which would otherwise pin an answer for as long as the skew lasts.
 */
internal fun memoIsFresh(stampMs: Long, nowMs: Long, ttlMs: Long): Boolean = nowMs - stampMs in 0..ttlMs

/**
 * Per-project-root TTL memo for the whole-tree scans the routing path runs on every keystroke.
 *
 * [findApplicationModuleDir] and [conventionPluginsApplyingAndroidApplication] are pure functions of one
 * project tree, and nested: the former asks [isApplicationModuleDir] about every module directory, and
 * each module that does not apply AGP directly falls through to the latter, which walks and reads all of
 * `build-logic`. Routing calls them several times per save, per changed file. A global memo avoids
 * threading a context object through every call site.
 *
 * A TTL rather than forever: a user can add `com.android.application` to a module or write a new
 * convention plugin, and a session-lifetime cache would mis-route every reload until restart. Keyed by
 * absolute path so two open projects (and test temp trees) never share an answer; [MAX_ENTRIES] bounds it.
 */
internal class ProjectScanMemo<V : Any>(private val ttlMs: Long) {

  private val entries = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, V>>()

  /**
   * How many times [get] has run [compute], i.e. how many scans this memo paid for. For tests; production
   * never reads it.
   */
  private val computeCount = java.util.concurrent.atomic.AtomicInteger(0)

  val computations: Int get() = computeCount.get()

  fun get(key: File, nowMs: Long = System.currentTimeMillis(), compute: () -> V): V {
    val k = key.absolutePath
    entries[k]?.let { (stamp, value) -> if (memoIsFresh(stamp, nowMs, ttlMs)) return value }
    val value = compute()
    computeCount.incrementAndGet()
    if (entries.size >= MAX_ENTRIES) entries.clear()
    entries[k] = nowMs to value
    return value
  }

  /** Drops every entry and the [computations] tally. For test isolation; production never calls it. */
  fun clear() {
    entries.clear()
    computeCount.set(0)
  }

  private companion object {
    private const val MAX_ENTRIES = 32
  }
}

/**
 * TTL of the project-tree scan memos ([appModuleDirMemo], [conventionAgpIdsMemo],
 * [iosEntryPropagationMemo]): a burst of saves pays for at most one scan, and a build-script edit is still
 * picked up quickly. Shorter than [IOS_ENTRY_MEMO_TTL_MS] because these answers decide which module a
 * reload targets.
 */
internal const val PROJECT_SCAN_MEMO_TTL_MS: Long = 10_000L

/** Memo of [findApplicationModuleDir]. `Optional`-shaped because "no app module" is a cacheable answer. */
internal val appModuleDirMemo = ProjectScanMemo<java.util.Optional<File>>(PROJECT_SCAN_MEMO_TTL_MS)

/** Memo of [conventionPluginsApplyingAndroidApplication], the build-logic walk. */
internal val conventionAgpIdsMemo = ProjectScanMemo<Set<String>>(PROJECT_SCAN_MEMO_TTL_MS)

/**
 * Memo of [anyIosEntryModuleAppliesPluginIn], the iOS entry scan, which reads source files and is the most
 * expensive of the three. It uses [PROJECT_SCAN_MEMO_TTL_MS] rather than [IOS_ENTRY_MEMO_TTL_MS] because
 * this answer decides whether a save is routed at all.
 */
internal val iosEntryPropagationMemo = ProjectScanMemo<Boolean>(PROJECT_SCAN_MEMO_TTL_MS)

/**
 * How many `adb devices` spawns a minute of idle connection polling costs for a memo of [ttlMs] driven by
 * a poll of [pollMs], simulated tick by tick over [windowMs]. Models
 * [HotReloadService.connectedAndroidSerialsCached] exactly (a miss recomputes and re-stamps, a hit does
 * neither), which is why the answer is not `windowMs / ttlMs`.
 */
internal fun connectedAndroidMemoMissesPerMinute(
  ttlMs: Long,
  pollMs: Long = HotSwanService.CONNECTION_POLL_INTERVAL_MS,
  windowMs: Long = 60_000L,
): Int {
  var stamp: Long? = null
  var misses = 0
  var now = 0L
  while (now < windowMs) {
    if (stamp == null || !memoIsFresh(stamp, now, ttlMs)) {
      misses++
      stamp = now
    }
    now += pollMs
  }
  return misses
}

/**
 * The iOS leg's fate for one reload, the iOS counterpart of [DesktopLegDecision]. See [decideIosLeg].
 *
 * @property emitTasks add the resolved `hotswanReload…` iOS tasks to the Gradle invocation.
 * @property note appended (parenthesised) to the result message; `""` means nothing to say.
 * @property logLine what to write to the tool-window log; `""` means nothing.
 * @property targetStale this note reports a simulator that is now stale; like
 *   [DesktopLegDecision.targetStale], the only thing that may set [HotReloadService.Result.legSkipped]. A
 *   not-booted simulator is not stale.
 */
internal data class IosLegDecision(
  val emitTasks: Boolean,
  val note: String,
  val logLine: String,
  val targetStale: Boolean = false,
)

/**
 * The iOS leg's reachability preflight, mirroring [decideDesktopLeg]: a selected but shut-down simulator
 * would fail the reload task and, under `--continue`, turn a good Android reload partial. It uses the same
 * booted-simulator signal as the tool window ([firstBootedIosUdid], from a short-TTL memo, so no extra
 * spawn). Not booted is informational, never red; when every booted target's app is closed the leg is
 * skipped and reported stale, since the next launch runs the installed build without the edit.
 *
 * The literal fast path reaches the same verdict through its own code, so both use the same pinned
 * wording: `iOS leg SKIPPED` and `so nothing there can be stale` (see [iosLiteralAllSimulatorsSkippedNote]).
 *
 * @param iosTaskCount iOS tasks resolved by module routing; 0 is inert (the dropped-module diagnostics own
 *   that case).
 * @param bootedUdids UDIDs currently booted, from `xcrun simctl list devices booted`.
 */
internal fun decideIosLeg(
  plan: ReloadPlan,
  iosTaskCount: Int,
  bootedUdids: Collection<String>,
  /** Booted simulators whose app is positively not running ([iosLaunchctlListsRunningApp]). */
  appNotRunning: Collection<String> = emptyList(),
): IosLegDecision {
  if (!plan.includeIos || iosTaskCount == 0) return IosLegDecision(plan.includeIos, note = "", logLine = "")
  val booted = plan.iosUdids.filter { it in bootedUdids }
  // Every booted target's app is closed: the reload task would spend tens of seconds and fail. Stale
  // rather than benign, because the next launch runs the installed build without this edit.
  if (booted.isNotEmpty() && booted.all { it in appNotRunning }) {
    val which = booted.joinToString(", ")
    return IosLegDecision(
      emitTasks = false,
      targetStale = true,
      note = "⚠ iOS leg not run: the app is not running on $which",
      logLine = "iOS leg SKIPPED — ${iosAppNotRunningReason(which)}",
    )
  }
  if (firstBootedIosUdid(plan.iosUdids, bootedUdids) != null) {
    return IosLegDecision(emitTasks = true, note = "", logLine = "")
  }
  val which = plan.iosUdids.joinToString(", ")
  return IosLegDecision(
    emitTasks = false,
    // Informational: a simulator that is not booted shows nothing, so nothing there is stale.
    targetStale = false,
    note = "ℹ iOS leg skipped — the selected simulator is not booted",
    logLine = "iOS leg SKIPPED — no selected simulator is booted ($which), so nothing there can be " +
      "stale and the reload task would only fail (dragging any Android/Desktop leg to a partial " +
      "failure under `--continue`). Boot the simulator, launch the app, and save again.",
  )
}

/**
 * Wall-clock ceiling for the session-start iOS pre-warm compile ([HotReloadService.runGradlePrewarm]). A
 * cold Kotlin/Native build takes far longer than a warm one, so it gets the same headroom as the iOS
 * reload leg; the child is stopped if the session ends first.
 */
internal const val IOS_PREWARM_TIMEOUT_SEC: Long = 300L

/** How long the one `help` run of [GradleDiscovery] may take: a whole-build configuration, cold daemon included. */
internal const val DISCOVERY_TIMEOUT_MIN: Long = 10L

/**
 * Why no module can carry a reload of the changed files. The module-path setting routes the Android leg only, so a
 * Desktop-only reload, which ignores it, is not told to set it.
 */
internal fun noReloadModuleMessage(desktopOnly: Boolean): String = if (desktopOnly) {
  "no module with HotSwan contains the changed file(s): the Desktop reload runs on the module that declares `jvm()` " +
    "and holds the file, and neither its build script nor Gradle shows HotSwan applied there. Apply the " +
    "`com.github.skydoves.compose.hotswan.compiler` plugin to that module."
} else {
  "no hot-reload-enabled Gradle module for the changed file(s) — apply the " +
    "`com.github.skydoves.compose.hotswan.compiler` plugin (1-line apply on the " +
    "app module; auto-propagates to every Compose library), or set the module path " +
    "in Settings → Tools → Compose HotSwan → 'Gradle module path'."
}

/** A cold reload-framework link takes tens of seconds; 180 s is a stop, not a budget. */
internal const val IOS_LINK_PREWARM_TIMEOUT_SEC: Long = 180L

/**
 * Whether to fire the iOS compiler pre-warm: only when the session targets iOS ([includeIos]), it has not
 * fired this session ([alreadyFired]), and the session is armed for reloads ([isArmedForReload]).
 *
 * Asks [isArmedForReload] rather than `state == WATCHING`: the connection poll asks on every tick so a
 * simulator booted mid-session still gets a pre-warm, and [ReloadState.ERROR] is a resting state (a
 * failed reload parks there while the session keeps watching). Keying on WATCHING alone would stop
 * pre-warming after one failed reload.
 */
internal fun shouldPrewarmIos(includeIos: Boolean, alreadyFired: Boolean, state: ReloadState): Boolean =
  includeIos && !alreadyFired && isArmedForReload(state)

/**
 * A hot-reload-enabled module declaring an iOS simulator target, a pre-warm candidate. [gradlePath] is its
 * Gradle path (`:app:shared`), [iosSuffix] the simulator target suffix
 * ([IOS_SIMULATOR_RELOAD_TASK_SUFFIX]), and [ownScriptAppliesHotSwan] whether its own build script applies
 * the plugin (rather than only through propagation), the primary tie-breaker in
 * [pickIosPrewarmCompileTask].
 */
internal data class IosPrewarmCandidate(
  val gradlePath: String,
  val iosSuffix: String,
  val ownScriptAppliesHotSwan: Boolean,
)

/**
 * Deterministically picks the `:<module>:compileKotlin<Suffix>` pre-warm task from [candidates], or `null`
 * to skip. Any iOS simulator compile warms the shared daemon and the Kotlin/Native frontend, so the pick
 * only has to be stable and favour the module the user most likely edits: (1) a module whose own script
 * applies the plugin, (2) a module named `shared`, (3) the shallowest Gradle path, (4) lexicographic.
 */
internal fun pickIosPrewarmCompileTask(candidates: List<IosPrewarmCandidate>): String? {
  val picked = candidates.sortedWith(
    compareByDescending<IosPrewarmCandidate> { it.ownScriptAppliesHotSwan }
      .thenBy { if (it.gradlePath.substringAfterLast(':').equals("shared", ignoreCase = true)) 0 else 1 }
      .thenBy { it.gradlePath.count { ch -> ch == ':' } }
      .thenBy { it.gradlePath },
  ).firstOrNull() ?: return null
  return "${picked.gradlePath}:compileKotlin${picked.iosSuffix}"
}

/**
 * Walks [baseDir] for the iOS simulator compile task to pre-warm at session start, or `null` to skip.
 * Collects every module that declares an iOS simulator target ([resolveIosReloadTaskSuffix]) and is
 * hot-reload-enabled (its own script applies the plugin, or an app module does), then picks one via
 * [pickIosPrewarmCompileTask]. Bounded depth, skipping `build`, `.gradle`, `src` and `build-logic`, with
 * settings-aware Gradle paths ([gradlePathForModuleDirIn]).
 */
internal fun resolveIosPrewarmCompileTaskIn(
  baseDir: File,
  gradlePathOf: (File) -> String? = { gradlePathForModuleDirIn(it, baseDir) },
): String? {
  val appPropagation = anyAppModuleAppliesPluginIn(baseDir)
  val skip = setOf("build", ".gradle", ".git", ".idea", "src", "build-logic")
  val candidates = ArrayList<IosPrewarmCandidate>()
  fun walk(dir: File, depth: Int) {
    if (depth > 6) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      if (!child.isDirectory || child.name in skip || child.name.startsWith(".")) continue
      val buildFile = File(child, "build.gradle.kts").takeIf { it.isFile }
        ?: File(child, "build.gradle").takeIf { it.isFile }
      if (buildFile != null) {
        val text = runCatching { buildFile.readText() }.getOrNull()
        val suffix = text?.let { resolveIosReloadTaskSuffix(it) }
        val ownApplies = buildFile.let { buildFileAppliesHotSwan(it) }
        if (suffix != null && (appPropagation || ownApplies)) {
          val rel = runCatching { baseDir.toPath().relativize(child.toPath()).toString() }
            .getOrNull()?.replace(File.separatorChar, '/')?.trim('/')
          if (!rel.isNullOrEmpty() && rel != ".") {
            val gradlePath = gradlePathOf(child) ?: (":" + rel.replace('/', ':'))
            candidates += IosPrewarmCandidate(gradlePath, suffix, ownApplies)
          }
        }
      }
      walk(child, depth + 1)
    }
  }
  walk(baseDir, 0)
  return pickIosPrewarmCompileTask(candidates)
}

// The full (warm-restart) leg must link from the module that owns the iOS entry.
//
// The fast leg pushes op streams into the live composition, so it is per module: the changed file's own
// module compiles and its streams are pushed. The full leg instead links a dynamic framework from the
// task's module, and the device container `dlopen`s it and calls the app's zero-argument entry inside that
// image. A framework linked from a leaf module (`:ui-components`) has no entry, so the container refuses
// it and nothing reloads. Like the Android leg's library-to-app redirect, the full leg is routed to the one
// module that can receive a reload: the entry module, whose link also includes the leaf's code.

/**
 * The reload framework's link task for an entry module, the pre-warm target that matters for structural
 * reloads.
 *
 * A compile and a link warm disjoint halves of the toolchain, so the compile pre-warm does not make the
 * first link cheaper, and a cold first link costs several times a warm one. The difference is JVM warm-up
 * inside the Gradle daemon (konanc runs in-process on a cached classloader), not file caching.
 *
 * Linking a framework nobody installs is safe: delivery is a separate task. The link task only writes
 * `build/bin/<target>/hotswanReloadDebugFramework/<baseName>/`, and only frameworks copied into the
 * container's `Documents/` are ever `dlopen`ed, so a pre-warm output cannot collide with a reload (iOS
 * `dlclose` is a no-op, so a repeated ObjC class prefix would resolve the stale class). The base name
 * still follows the same rule, with a stem no delivery uses ([iosPrewarmLinkBaseName]).
 *
 * Unlike the compile pre-warm, this always does work: `baseName` is a per-run `@Input` that never repeats,
 * so a build-cache hit is impossible.
 */
internal fun iosPrewarmLinkTaskFor(entry: IosEntryModule): String =
  entry.gradlePath.trimEnd(':') + ":link" + IOS_RELOAD_FRAMEWORK_TASK_INFIX + entry.iosSuffix

/**
 * The middle of `linkHotswanReloadDebugFramework<Target>`: the Gradle plugin's
 * `IOS_FRAMEWORK_NAME_PREFIX = "hotswanReload"` plus KGP's `<Framework><BuildType>Framework` naming.
 * [IosPrewarmLinkTaskTest] pins the composed name against a task path observed on a real build.
 */
internal const val IOS_RELOAD_FRAMEWORK_TASK_INFIX: String = "HotswanReloadDebugFramework"

/**
 * The base name for a pre-warm link. Must satisfy the Gradle side's `[a-z][a-z0-9]*` rejection rule
 * (`iosReloadBaseNameRejection`), and must use a stem no delivery ever mints, so a pre-warm output can
 * never be mistaken for a reload's.
 */
internal fun iosPrewarmLinkBaseName(nowMillis: Long): String = "hotswanprewarm" + nowMillis

/**
 * A module that declares an iOS simulator target and the Compose iOS entry: the full leg's only correct
 * link target. [iosSuffix] is its reload-task suffix (`IosSimulatorArm64`). [ownScriptAppliesHotSwan]
 * answers the iOS form of "does the app module apply the plugin", since on iOS the entry module is the
 * app module. [resolveIosEntryModulesIn] always fills it in.
 */
internal data class IosEntryModule(
  val gradlePath: String,
  val iosSuffix: String,
  val ownScriptAppliesHotSwan: Boolean = false,
)

/**
 * Source-level signatures of a Compose Multiplatform iOS entry; any of them in a module's sources means the
 * module owns an entry the reload container can call. `ComposeUIViewController` is the near-universal one
 * and exactly what the compiler plugin keys on: `ComposeEntryRootWrapper` rewrites that call into
 * `hotSwanHostInReloadContainer(hotSwanComposeUIViewController { … }, "<Facade>Kt", "<EntryFn>")`, which
 * creates the container the full leg delivers to. The other two cover sources already hosted by hand.
 */
private val IOS_ENTRY_SIGNATURES: List<Regex> = listOf(
  // `[({]` because the usual spelling is a trailing lambda, `ComposeUIViewController { App() }`. `\b`
  // keeps it from matching inside `hotSwanComposeUIViewController`, which is listed separately.
  Regex("""\bComposeUIViewController\s*[({]"""),
  Regex("""\bhotSwanComposeUIViewController\s*[({]"""),
  Regex("""\bhotSwanReloadContainerViewController\s*[({]"""),
)

/** Source-set directory names that can hold an iOS entry (Kotlin/Native + shared source sets). */
private val IOS_ENTRY_SOURCE_SETS: List<String> = listOf(
  "iosMain", "iosSimulatorArm64Main", "iosX64Main", "iosArm64Main",
  "appleMain", "nativeMain", "uikitMain", "commonMain",
)

/**
 * Walks [baseDir] for every module that declares an iOS simulator target and a Compose iOS entry in its
 * sources: the candidates for the full leg's link target. Pure; the module walk mirrors
 * [resolveIosPrewarmCompileTaskIn].
 *
 * Conservative in both directions: modules without a simulator target are filtered first
 * ([resolveIosReloadTaskSuffix]); only iOS and shared source sets are scanned (never `androidMain` or
 * `jvmMain`), bounded in depth and file count; and finding nothing returns an empty list, which the
 * caller treats as "keep the existing routing".
 */
internal fun resolveIosEntryModulesIn(
  baseDir: File,
  // A cost filter, not a semantic one: `moduleDeclaresIosEntry` reads up to 4000 `.kt` files across eight
  // source sets including `commonMain`, and a negative answer reads them all.
  // [anyIosEntryModuleAppliesPluginIn] runs on the routing path and only cares about modules that apply
  // the plugin, so it passes [scriptAppliesHotSwan] and a project without HotSwan reads no sources. The
  // default accepts everything.
  // Before [moduleScriptFilter], so existing trailing-lambda calls still bind to the filter.
  gradlePathOf: (File) -> String? = { gradlePathForModuleDirIn(it, baseDir) },
  moduleScriptFilter: (buildScriptText: String) -> Boolean = { true },
): List<IosEntryModule> {
  val skip = setOf("build", ".gradle", ".git", ".idea", "src", "build-logic")
  val found = ArrayList<IosEntryModule>()
  fun walk(dir: File, depth: Int) {
    if (depth > 6) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      if (!child.isDirectory || child.name in skip || child.name.startsWith(".")) continue
      val buildFile = File(child, "build.gradle.kts").takeIf { it.isFile }
        ?: File(child, "build.gradle").takeIf { it.isFile }
      if (buildFile != null) {
        val script = runCatching { buildFile.readText() }.getOrNull()
        val suffix = script?.let { resolveIosReloadTaskSuffix(it) }
        // The filter runs before `moduleDeclaresIosEntry`; that ordering is what saves the source reads.
        if (suffix != null && moduleScriptFilter(script) && moduleDeclaresIosEntry(child)) {
          val rel = runCatching { baseDir.toPath().relativize(child.toPath()).toString() }
            .getOrNull()?.replace(File.separatorChar, '/')?.trim('/')
          if (!rel.isNullOrEmpty() && rel != ".") {
            found += IosEntryModule(
              gradlePathOf(child) ?: (":" + rel.replace('/', ':')),
              suffix,
              // The script is already in hand, so this answer is free and lets
              // [anyIosEntryModuleAppliesPluginIn] reuse this walk.
              ownScriptAppliesHotSwan = scriptAppliesHotSwan(script),
            )
          }
        }
      }
      walk(child, depth + 1)
    }
  }
  walk(baseDir, 0)
  return found.distinctBy { it.gradlePath }
}

/**
 * iOS counterpart of [anyAppModuleAppliesPluginIn]: `true` when a module owning a Compose iOS entry applies
 * the HotSwan plugin in its own script. A Compose Multiplatform iOS project (`:composeApp` with the entry,
 * `:shared` a plain Compose library) may have no Android application module, so without this a `:shared`
 * save would resolve to `null` and tell the user to apply a plugin they already applied. (A pure-KMP
 * `:shared` may still lack its own reload task; the iOS leg then uses the entry module's full task.)
 *
 * Reuses the full leg's entry scan ([resolveIosEntryModulesIn]) and requires the entry module itself to
 * apply the plugin, so a project without HotSwan still gets the "not enabled" message. Memoised with a TTL
 * ([iosEntryPropagationMemo]) because it reads source files; fails closed.
 */
internal fun anyIosEntryModuleAppliesPluginIn(baseDir: File): Boolean =
  iosEntryPropagationMemo.get(baseDir) {
    runCatching {
      resolveIosEntryModulesIn(baseDir, moduleScriptFilter = ::scriptAppliesHotSwan)
        .any { it.ownScriptAppliesHotSwan }
    }.getOrDefault(false)
  }

/** `true` when any iOS/shared source set of [moduleDir] holds one of [IOS_ENTRY_SIGNATURES]. */
private fun moduleDeclaresIosEntry(moduleDir: File): Boolean {
  val srcDir = File(moduleDir, "src").takeIf { it.isDirectory } ?: return false
  for (sourceSet in IOS_ENTRY_SOURCE_SETS) {
    val dir = File(srcDir, sourceSet).takeIf { it.isDirectory } ?: continue
    val hit = runCatching {
      dir.walkTopDown().maxDepth(12)
        .filter { it.isFile && it.extension == "kt" }
        .take(4000)
        .any { file ->
          val text = runCatching { file.readText() }.getOrNull() ?: return@any false
          IOS_ENTRY_SIGNATURES.any { it.containsMatchIn(text) }
        }
    }.getOrDefault(false)
    if (hit) return true
  }
  return false
}

/**
 * The full iOS leg's link target(s); see the section comment above.
 *
 * @property modules the modules to run the full `hotswanReload<Target>` task on; empty with a non-null
 *   [refusal] means emit no task.
 * @property refusal an actionable diagnostic naming the ambiguity, or null. Refusing beats a task that
 *   would deliver an entry-less framework, because that delivery looks successful from Gradle and only the
 *   device log shows the container refused it.
 * @property note a log line when the full leg was redirected away from the changed file's own module, so
 *   the user can see why its task path differs from the fast leg's.
 */
internal data class IosFullLegRouting(
  val modules: List<String>,
  val refusal: String?,
  val note: String?,
)

/**
 * Decides the full iOS leg's module set.
 *
 * @param changedFileModules the changed files' own iOS modules, the fallback when the scan finds no entry.
 * @param entryModules the auto-detected entry owners ([resolveIosEntryModulesIn]).
 * @param explicitEntryModule [HotSwanSettings.iosEntryGradleModulePath] (trimmed; `""` = unset).
 */
internal fun decideIosFullLegRouting(
  changedFileModules: List<String>,
  entryModules: List<String>,
  explicitEntryModule: String = "",
): IosFullLegRouting {
  val explicit = explicitEntryModule.trim()
  if (explicit.isNotEmpty()) {
    return IosFullLegRouting(
      modules = listOf(explicit),
      refusal = null,
      note = if (changedFileModules == listOf(explicit)) {
        null
      } else {
        "iOS full reload → $explicit (the configured iOS entry module)"
      },
    )
  }
  return when {
    // No entry found: use the changed files' modules. Single-module projects whose entry is written in
    // Swift/UIKit land here too, and there the changed file's module is the only module anyway.
    entryModules.isEmpty() -> IosFullLegRouting(changedFileModules.toList(), refusal = null, note = null)
    entryModules.size == 1 -> {
      val target = entryModules.single()
      IosFullLegRouting(
        modules = listOf(target),
        refusal = null,
        note = if (changedFileModules == listOf(target)) {
          null
        } else {
          "iOS full reload → $target (the module that owns the iOS entry; the framework is linked from " +
            "there so the simulator can host it — your edit rides along through the dependency graph)"
        },
      )
    }
    // Several entries: if the edit is in one of them, that is the app being worked on.
    else -> {
      val edited = changedFileModules.filter { it in entryModules }
      if (edited.isNotEmpty()) {
        IosFullLegRouting(edited, refusal = null, note = null)
      } else {
        IosFullLegRouting(
          modules = emptyList(),
          refusal = "the iOS full reload could not decide WHICH module owns the app's entry — " +
            "${entryModules.sorted().joinToString(", ")} each declare a Compose iOS entry, and the " +
            "changed file belongs to none of them. The full reload links a framework from the entry " +
            "module (a framework without an entry cannot be hosted by the simulator), so it is not run " +
            "rather than delivered as a no-op. Set Settings → Tools → Compose HotSwan → 'iOS entry " +
            "module path' to the one you are running.",
          note = null,
        )
      }
    }
  }
}

/**
 * Pure classifier for a `hotReload` invocation's combined stdout, the iOS-only path of
 * [composeReloadResult]; the RESTART_REQUIRED side effect stays in the caller. Android and Desktop legs log
 * `hotReload: applied` with `reloadedCount=N` (summed here), `hotReload: nothing-applied` or
 * `hotReload: partial`; the iOS leg logs `hotswan-ios: delivered …` and has no class count, so it is a
 * separate signal gated by [iosInvolved].
 *
 *  - Non-zero exit, multi-leg, something applied: partial, `ok=false` with a non-null `reloadedCount`
 *    (which also keeps the ambiguous-variant recovery from firing).
 *  - Any other non-zero exit: `Result(false, null, why)`; the recovery keys on that null count.
 *  - Exit 0: "nothing applied" only when no leg or module applied anything, so one never masks another.
 */
internal fun parseReloadResult(
  output: String,
  exit: Int,
  why: String,
  multiLeg: Boolean,
  iosInvolved: Boolean,
): HotReloadService.Result {
  val appliedCount = Regex("hotReload: applied — reloadedCount=(\\d+)").findAll(output)
    .map { it.groupValues[1].toIntOrNull() ?: 0 }.fold(0) { a, b -> a + b }
  // Every iOS signal (success / fast-miss / unconsumed delivery / incidental declines) comes from one
  // parser shared with the mixed-leg composer, so the two paths can never disagree on what a head means.
  val ios = parseIosLegSignals(output, iosInvolved)
  val iosDelivered = ios.applied
  val iosFastMissed = ios.fastMissed

  // Human-readable "what reloaded": for a single Android/Desktop leg exactly "$N class(es)". When the
  // instant path reported its update count it is included ([describeIosLeg]), since a 0-update no-op must
  // not read like a 12-update reload.
  fun describe(): String = when {
    appliedCount > 0 && iosDelivered -> "$appliedCount class(es) + ${describeIosLeg(ios)}"
    iosDelivered -> describeIosLeg(ios)
    else -> "$appliedCount class(es)"
  }

  if (exit != 0) {
    return if (multiLeg && (appliedCount > 0 || iosDelivered)) {
      HotReloadService.Result(
        ok = false,
        reloadedCount = appliedCount,
        message = "partial reload — ${describe()} applied, but a leg FAILED: ${why.trim()}",
        iosFastMissed = iosFastMissed,
        partial = true,
      )
    } else {
      HotReloadService.Result(false, null, why.trim(), iosFastMissed = iosFastMissed)
    }
  }

  // exit == 0
  // The simulators disagreed: one got the edit, another did not. Decided first, because every branch
  // below reduces the leg to one verdict from a first or any match, which with two simulators would depend
  // on output order. A non-null `reloadedCount` keeps the ambiguous-variant recovery from firing.
  if (ios.sims.mixed) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = appliedCount,
      message = "partial reload — " +
        (if (appliedCount > 0) "$appliedCount class(es) applied and " else "") +
        iosMixedSimReport(ios),
      iosFastMissed = iosFastMissed,
      partial = true,
    )
  }
  // The framework was copied but no reload container hosts the app, so nothing will load it and the edit
  // is stale. The `delivery NOT consumed` head is distinct from the `delivered` success head; the report
  // text becomes the result's reason.
  if (ios.unconsumedReport != null) {
    return if (appliedCount > 0) {
      HotReloadService.Result(
        ok = false,
        reloadedCount = appliedCount,
        message = "partial reload — $appliedCount class(es) applied, but the iOS delivery was NOT " +
          "consumed: ${ios.unconsumedReport}",
        iosFastMissed = iosFastMissed,
        partial = true,
      )
    } else {
      // Count 0, not null: the task graph built and ran, so the ambiguous-variant recovery must not fire.
      // nothingApplied, because the edit did not take effect on the simulator.
      HotReloadService.Result(
        ok = false,
        reloadedCount = 0,
        message = ios.unconsumedReport,
        nothingApplied = true,
        iosFastMissed = iosFastMissed,
      )
    }
  }
  val nothing = Regex("hotReload: nothing-applied — ([^\\n]+)").find(output)?.groupValues?.get(1)?.trim()
  if (appliedCount == 0 && !iosDelivered && !nothing.isNullOrEmpty()) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "nothing applied — $nothing",
      nothingApplied = true,
      iosFastMissed = iosFastMissed,
    )
  }
  val partial = Regex("hotReload: partial — ([^\\n]+)").find(output)?.groupValues?.get(1)?.trim()

  // The instant path accepted the push but installed zero updates, so the edit did not reach the screen.
  // Same shape as the unconsumed delivery above: `ok=false`, `nothingApplied=true`, count 0 (not null).
  if (iosDelivered && ios.unprovenZeroes > 0 && appliedCount == 0) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "nothing applied — the iOS instant reload was accepted but installed 0 update(s), so " +
        "your edit did NOT reach the screen. Edit the composable again (or restart the app) to force a " +
        "full reload.",
      nothingApplied = true,
      iosFastMissed = iosFastMissed,
    )
  }
  // Every simulator's zero was proven to be nothing to do (`route=noop`): no declaration iOS compiles
  // moved and the app runs the build the baseline describes, e.g. a comment-only save or one in a source
  // set iOS does not compile. A red here would be a false alarm.
  if (iosDelivered && appliedCount == 0 && ios.provenNoOps > 0 && ios.instantUpdateCounts.all { it == 0 }) {
    return HotReloadService.Result(
      ok = true,
      reloadedCount = 0,
      message = IOS_NOTHING_TO_RELOAD,
      iosFastMissed = iosFastMissed,
    )
  }

  // A markers-capable iOS task that printed nothing is not green (see [iosReportedNothing]). Placed after
  // every recognised-signal branch so it only fires on true silence.
  val otherLegReported = appliedCount > 0 || !nothing.isNullOrEmpty() || !partial.isNullOrEmpty()
  if (iosReportedNothing(ios, otherLegReported)) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "the iOS reload task exited 0 but printed NO outcome line, so nothing reached the " +
        "simulator. A marker-capable HotSwan Gradle plugin always reports delivered / reloaded / " +
        "instant-reload-unavailable, so the task likely never really ran (an excluded or renamed task, " +
        "or a plugin/IDE version skew). Run the task in a terminal without `-q` to see the full log.",
      nothingApplied = true,
    )
  }

  // A success with declined updates is a latent coverage hole: fold it into the `partial:` channel (amber,
  // `partial_reinstall` health) rather than a clean green.
  val partialPieces = listOfNotNull(
    partial.takeUnless { it.isNullOrEmpty() },
    ios.declinedNote.takeIf { iosDelivered },
    // The device installed the edit but cannot vouch for the screen: amber, in the device's words.
    ios.renderChecks.joinToString(" | ").takeIf { iosDelivered && it.isNotEmpty() },
    // Reachable only when another leg applied classes (the 0-update-only case returned above): that
    // success stands, but the simulator half of the edit is stale and must be said.
    IOS_ZERO_UPDATE_NOTE.takeIf { iosDelivered && ios.unprovenZeroes > 0 },
  )
  return if (partialPieces.isEmpty()) {
    HotReloadService.Result(true, appliedCount, "reloaded (${describe()})", iosFastMissed = iosFastMissed)
  } else {
    HotReloadService.Result(
      true,
      appliedCount,
      "reloaded (${describe()}) — partial: ${partialPieces.joinToString(" | ")}",
      iosFastMissed = iosFastMissed,
      partial = true,
    )
  }
}

/**
 * The iOS leg's machine signals, parsed once and shared by [parseReloadResult] and
 * [composeMixedLegReloadResult] so both read `hotswan-ios:` heads the same way. All `false`/`null` unless
 * [iosInvolved].
 *
 * @property applied `hotswan-ios: delivered …` or `hotswan-ios: reloaded … instantly`, and no unconsumed
 *   report (a delivered but unconsumed payload is stale). The `instant reload unavailable` line matches
 *   neither.
 * @property fastMissed the fast leg fell back with exit 0; [HotReloadService.run] then runs phase 2.
 * @property unconsumedReport the full report line when a payload was copied but no reload container hosts
 *   the app, or null.
 * @property declinedNote the app declined updates outside the edit; becomes a `partial:` note.
 * @property instantUpdateCounts each simulator's `(N update(s)` count from the instant path; `0` means
 *   nothing was installed there.
 * @property sims the per-simulator roll-up ([parseIosSimVerdicts]).
 * @property markersCapable the task announced [IosOutcomeMarkers.CAPABILITY], so "exit 0 with no outcome
 *   line" counts as not green; older plugins keep the lenient behaviour.
 * @property reportedOutcome a recognised terminal outcome line was printed
 *   ([IosOutcomeMarkers.OUTCOME_HEADS]).
 */
internal data class IosLegSignals(
  val applied: Boolean,
  val fastMissed: Boolean,
  val unconsumedReport: String?,
  val declinedNote: String?,
  val instantUpdateCounts: List<Int> = emptyList(),
  val markersCapable: Boolean = false,
  val reportedOutcome: Boolean = false,
  val sims: IosSimVerdicts = IosSimVerdicts.EMPTY,
  /**
   * Zero-update lines the task did not prove to be nothing to do: each is a push that installed nothing
   * over a screen that may not show the edit.
   */
  val unprovenZeroes: Int = 0,
  /** Zero-update lines the task proved to be nothing to do (`route=noop`): the app already runs the source. */
  val provenNoOps: Int = 0,
  /**
   * The device's render verdicts that must not read as a clean green ([IosOutcomeMarkers.RENDER_CHECK]),
   * one sentence per distinct line, for the outcome's amber `partial:`.
   */
  val renderChecks: List<String> = emptyList(),
) {
  /**
   * The worst simulator's installed-update count (`null` when none reported one), so one simulator that
   * installed nothing is never hidden behind another's healthy count.
   */
  val instantUpdates: Int? get() = instantUpdateCounts.minOrNull()
}

/**
 * One iOS leg's outcome per simulator. `HotReloadIosTask.deliver` prints a terminal line for each selected
 * simulator, and aggregating them by first or any match would make the verdict depend on output order.
 *
 * @property live UDIDs whose line says the edit is live: `hotswan-ios: delivered …` (printed only after
 *   the container acknowledges) or an instant reload that installed at least one update.
 * @property stale UDIDs whose line says it is not: a `delivery NOT consumed` report, or an instant reload
 *   that installed 0 updates.
 *
 * Only named simulators are recorded, and [mixed] also requires the two sets to be disjoint: a line whose
 * UDID cannot be read cannot be attributed, and guessing would let one simulator's `delivered` line plus
 * its own `NOT consumed` report read as two simulators disagreeing. Without two distinct simulators the
 * leg keeps its single verdict, and a UDID on both sides resolves to stale, as in `IosLegSignals.applied`.
 */
internal data class IosSimVerdicts(
  val live: List<String>,
  val stale: List<String>,
) {
  /** Two distinct simulators, one with the edit and one without: what a first/any aggregate cannot express. */
  val mixed: Boolean get() = live.isNotEmpty() && stale.isNotEmpty() && live.none { it in stale }

  companion object {
    val EMPTY: IosSimVerdicts = IosSimVerdicts(emptyList(), emptyList())
  }
}

/**
 * The `hotswan-ios:` markers this parser reads: the only contract between `HotReloadIosTask` and the IDE.
 * iOS counterpart of [HotReloadOutcomeMarkers]; `:plugin` cannot depend on the Gradle plugin module, so
 * the strings are duplicated here and pinned by tests.
 *
 * All of them must be logged at `logger.quiet` on the Gradle side so they survive the `-q` the IDE
 * passes; a marker demoted to `lifecycle` becomes invisible.
 */
internal object IosOutcomeMarkers {
  /** Full warm-restart success: `hotswan-ios: delivered <base>.framework → …`. */
  const val DELIVERED: String = "hotswan-ios: delivered"

  /** Socket instant success: `hotswan-ios: reloaded <base> instantly (N update(s), no rebuild needed) …`. */
  const val RELOADED: String = "hotswan-ios: reloaded"

  /** Delivered, but no reload container will load it, so the edit is stale. */
  const val UNCONSUMED: String = "hotswan-ios: delivery NOT consumed"

  /** Applied, but the app declined updates that were not part of the edit. */
  const val DECLINED: String = "hotswan-ios: the app declined"

  /**
   * Installed, but the device's render verdict says the screen may not show it (nothing re-ran, what
   * re-ran was reverted, bodies run ungated, or nothing answered). Folded into the outcome as an amber
   * `partial:`, like [DECLINED]; other render verdicts stay neutral notes.
   */
  const val RENDER_CHECK: String = "hotswan-ios: render check"

  /**
   * A previous push was applied and then reverted on the device; this run does the full reload instead,
   * inside the same task. Informational only.
   *
   * ASCII-anchored: the emitted line continues with the device's reason and a non-ASCII dash, both left
   * out so a charset round-trip that mangles the dash cannot break the match.
   */
  const val LATCHED_REVERT: String = "hotswan-ios: a previous instant reload was REVERTED"

  /**
   * The capability handshake, printed once per `HotReloadIosTask` run before any work that can throw. It is
   * the only proof that the Gradle plugin prints a terminal outcome line for every run, which licenses the
   * strict "exit 0 with no outcome is not green" rule; without it the lenient path applies, so an older
   * Gradle plugin never turns every save red. The number is a capability generation: any generation of 1
   * or more counts.
   */
  const val CAPABILITY: String = "hotswan-ios: markers=1"

  /** Generation-agnostic prefix of [CAPABILITY]. */
  const val CAPABILITY_PREFIX: String = "hotswan-ios: markers="

  /**
   * The reload task's stage clocks: `hotswan-ios: stages v=1 start=<epoch> task=<ms> [container=<ms>]
   * [gate=<ms>] [push=<ms>] [settle=<ms>] [copy=<ms>] [ack=<ms>]`.
   *
   * Machine-only, like [CAPABILITY_PREFIX]: folded into the IDE's single `ios reload: …` line
   * ([iosReloadTimingLine]) and never echoed. Emitted from `HotReloadIosTask.deliver()`'s `finally`, so it
   * survives a leg that threw, which is why it is also excluded from failure-reason picking. A stage that
   * did not run is absent, never `0`, so the parser must not default a missing key.
   */
  const val STAGE_TIMING_PREFIX: String = "hotswan-ios: stages "

  /**
   * Every head that counts as "this run reported an outcome"; the strict rule fires only when a
   * markers-capable run printed none of them. A new terminal outcome on the Gradle side must be added
   * here, or it will read as silence.
   */
  val OUTCOME_HEADS: List<String> = listOf(DELIVERED, RELOADED, UNCONSUMED)

  /**
   * A leaf module's delta is built in the app module's topology (emitted by `IosBorrowedTopology.kt` at
   * `logger.quiet` on a run that is applying the edit). Excluded because it precedes any later failure in
   * the same task.
   */
  const val BORROWED_TOPOLOGY: String = "hotswan-ios: this module has no klib topology of its own"

  /**
   * Every `hotswan-ios:` head that must never be picked as the failure reason;
   * [resolveIosGradleFailureReason] filters on this one list.
   *
   * All are exit-0 diagnostics or successes. A `--continue` multi-leg reload prints them next to another
   * leg's real failure, and the resolver takes the first matching line, so an unlisted informational head
   * would displace the cause the user has to fix.
   *
   * Only add a head this run prints while still doing the right thing (a success, a fallback that still
   * applies the edit, a diagnostic note). Entries are ASCII-anchored: match only up to the first non-ASCII
   * character of the emitted line (see [LATCHED_REVERT]). Pinned against the emitting sources by
   * `IosGradleFailureReasonTest`.
   */
  val NEVER_A_FAILURE_REASON: List<String> = listOf(
    // Successes and the graceful fallback: a socket `reloaded`, the warm-restart `delivered`, and the
    // exit-0 `instant reload unavailable` line.
    DELIVERED,
    RELOADED,
    "hotswan-ios: instant reload unavailable",
    // Exit-0 diagnostics folded into the outcome by [parseIosLegSignals] and `composeMixedLegReloadResult`.
    "hotswan-ios: instant reload rejected",
    "hotswan-ios: instant reload not applicable",
    DECLINED,
    // Printed only after the edit was installed, so a run that also failed did so for another reason.
    RENDER_CHECK,
    UNCONSUMED,
    // The diagnostic note head ([IOS_DIAGNOSTIC_NOTE_HEAD]), ASCII-anchored because the non-ASCII dash
    // after `note` degrades to `?` on non-UTF-8 JVMs.
    "hotswan-ios: note",
    // The capability handshake: printed first, before any work that can throw, so it is present in every
    // iOS failure's output. Generation-agnostic.
    CAPABILITY_PREFIX,
    // A previous reload was reverted; this run does the full reload instead.
    LATCHED_REVERT,
    // The stage timing line, printed from the task's `finally`, so present in every iOS failure's output.
    STAGE_TIMING_PREFIX,
    // A leaf module's delta is built in the app module's topology: the tier working, not failing. Emitted
    // from `IosBorrowedTopology.kt`, so the drift pin reads both emitting sources.
    BORROWED_TOPOLOGY,
    // A success-path notice that precedes every later throw in `deliver()`. It is `logger.lifecycle`, so
    // `-q` drops it today; listed in case it is ever promoted to `quiet`.
    "hotswan-ios: auto-detected iOS bundle id",
    // The old name of the fast-path miss head. No shipped plugin prints it, so it is excluded from the
    // cross-module drift pin ([DEAD_HEADS]) while still defending against a stale local snapshot.
    FAST_PATH_UNAVAILABLE_PRE_RENAME,
    // The stub task's SDK-frameworks warning. `HotReloadIosStubTask` runs before the framework link and
    // logs it at `logger.warn` on any machine where `xcrun` cannot resolve the simulator SDK dir; it
    // reports work that still succeeded ("This is link-safe (dynamic_lookup)").
    "hotswan-ios: could not resolve the iOS-simulator SDK frameworks dir",
    // The note that the baseline promote ran without the cross-process lock: a diagnostic about work that
    // still happened ("Your app and this reload are unaffected"). Anchored before the shard name.
    "hotswan-ios: promoting ",
  )

  /** The old fast-path-miss head, kept as a defence although no current emitter prints it. */
  const val FAST_PATH_UNAVAILABLE_PRE_RENAME: String = "hotswan-ios: fast-path unavailable"

  /**
   * Entries of [NEVER_A_FAILURE_REASON] that no current emitter prints, and which a cross-module drift
   * pin must therefore not require to be present in `HotReloadIosTask.kt`. Keep this as small as it can
   * be: every head outside it is mechanically checked against the source that emits it.
   */
  val DEAD_HEADS: Set<String> = setOf(FAST_PATH_UNAVAILABLE_PRE_RENAME)
}

/**
 * Whether a trimmed Gradle stdout line should be echoed to the tool-window log. One rule for both marker
 * families, so the machine-only handshakes ([HotReloadOutcomeMarkers.CAPABILITY_PREFIX],
 * [IosOutcomeMarkers.CAPABILITY_PREFIX]), which only let the parser tell a silent run from an old plugin
 * ([iosReportedNothing]), never add a noise line to every save. Everything else in the `hotReload`,
 * `hotswan-ios` and `HotSwan` families echoes live, so a fast Android result appears while a slow iOS
 * link is still running.
 */
internal fun shouldEchoGradleLine(line: String): Boolean =
  (line.startsWith("hotReload") || line.startsWith("hotswan-ios") || line.contains("HotSwan")) &&
    !line.startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) &&
    !line.startsWith(IosOutcomeMarkers.CAPABILITY_PREFIX) &&
    // The stage timing marker too: the IDE renders those numbers itself ([iosReloadTimingLine]).
    !line.startsWith(IosOutcomeMarkers.STAGE_TIMING_PREFIX) &&
    !isCompilerAdapterChatter(line)

/**
 * The compiler plugin's per-declaration adapter log. `ReloadableAdapterInjector` prints one
 * `[HotSwan v2] generated <kind> adapter for \`<fqName>\` (funKey=…)` line per instrumented `@Composable`,
 * and the echo rule's `line.contains("HotSwan")` would let every one into the tool window, burying the
 * few lines the user is waiting for. It only appears on saves that recompile, where it can be most of the
 * output.
 *
 * Matched on the emitter's prefix plus the backtick that opens the FQN, so nothing else the compiler
 * plugin prints is affected: the per-module roll-up (`[HotSwan v2] reloadable adapters: …`), every
 * `STRONG_WARNING`, the `value-adapter group balance check failed for …` diagnostic, and the user's own
 * `e:` lines (appended by [selectGradleLinesForToolWindow], never routed through here).
 */
internal fun isCompilerAdapterChatter(line: String): Boolean =
  ADAPTER_GENERATION_CHATTER.containsMatchIn(line)

private val ADAPTER_GENERATION_CHATTER: Regex = Regex("""\[HotSwan v2] generated \S+ adapter for `""")

/**
 * The body of `invokeGradleHotReload`'s stdout reader thread, extracted so the streaming half of the reload
 * can be driven over a plain byte stream in tests. Per line, in this order:
 *
 *  1. accumulate every raw line, unfiltered, for the outcome parse at EOF;
 *  2. echo the lines [shouldEchoGradleLine] accepts as they arrive, so a fast leg's result appears while a
 *     slow leg is still linking (and why the post-drain pass runs with `liveEchoed = true`);
 *  3. report each leg's first terminal marker to [legProgress].
 *
 * Decoded as UTF-8, never the platform default: the outcome markers contain a non-ASCII dash. Returns
 * normally at EOF or when the stream is closed underneath it (as `destroyForcibly` does on timeout); the
 * timeout path reads its partial tail from the caller's buffer, which `accumulate` already filled.
 */
internal fun readGradleStdout(
  input: java.io.InputStream,
  accumulate: (String) -> Unit,
  echo: (String) -> Unit,
  legProgress: ReloadLegProgressReader,
) {
  try {
    input.bufferedReader(Charsets.UTF_8).forEachLine { line ->
      accumulate(line)
      val trimmed = line.trim()
      if (shouldEchoGradleLine(trimmed)) echo(rewriteLegacyGradleRefusal(trimmed))
      legProgress.onLine(trimmed)
    }
  } catch (_: Exception) { /* stream closed by destroyForcibly on timeout */ }
}

/**
 * The fast-leg miss line, matched structurally rather than by sentence: the namespaced `hotswan-ios:` head
 * and `unavailable`, with both known spellings of the middle (`instant reload` and the older `fast-path`),
 * so an older Gradle plugin's miss still triggers phase 2 instead of a green `reloaded (0 class(es))`. Not a
 * bare `hotswan-ios:.*unavailable`: the stub generator logs `hotswan-ios: could not resolve the
 * iOS-simulator SDK frameworks dir (xcrun unavailable?)`, which is a build failure, not a miss.
 */
private val IOS_FAST_MISS_LINE: Regex =
  Regex("""hotswan-ios:[^\n]*\b(?:instant reload|fast-path) unavailable\b""")

/**
 * The socket instant path's installed-update count:
 * `hotswan-ios: reloaded <base> instantly (<N> update(s), no rebuild needed)`. Anchored on
 * `reloaded … instantly (` so it never picks up `hotswan-ios: the app declined 3 of 7 pushed update(s)`.
 */
internal val IOS_INSTANT_UPDATE_COUNT: Regex =
  Regex("""hotswan-ios: reloaded[^\n]*?instantly \((\d+) update\(s\)""")

/**
 * The `route=` token the Gradle side prints on a zero-update it proved is nothing to do
 * (`HotReloadIosTask.IOS_ROUTE_NOOP`). A wire word across two modules that cannot share a constant; an older
 * Gradle plugin never prints it, so its zeroes stay red.
 */
internal const val IOS_ROUTE_NOOP_TOKEN: String = " route=noop"

/** The socket arm's route token, on the same line and under the same rule as [IOS_ROUTE_NOOP_TOKEN]. */
internal const val IOS_ROUTE_INSTANT_TOKEN: String = " route=instant"

/** The delta arm's route token. */
internal const val IOS_ROUTE_DELTA_TOKEN: String = " route=delta"

/**
 * Mirrors `HotReloadIosTask.IOS_INTERPRETED_SOURCE_HEAD`: one line per file an instant push left running an
 * installed body. It carries no `hotswan-ios:`, so the tool window never shows it and it is never a failure
 * reason; [IosInterpretedFiles.record] reads it.
 */
internal const val IOS_INTERPRETED_SOURCE_HEAD: String = "hotswan-ios-interpreted: "

/**
 * Mirrors `HotReloadIosTask.HOTSWAN_COMPILED_SOURCE_HEAD`: one line per source file whose compiled bodies a
 * reload delivered, `<hash of the compiled text, or -> <path>`. No `hotswan-ios:`, so never shown.
 */
internal const val HOTSWAN_COMPILED_SOURCE_HEAD: String = "hotswan-compiled: "

/** The path on the line for carried declarations whose file no manifest named. */
internal const val HOTSWAN_COMPILED_UNNAMED: String = "*"

/** The [HOTSWAN_COMPILED_SOURCE_HEAD] claims in [output]: path to the compiled text's hash, or null. */
internal fun compiledSourceClaims(output: String): Map<String, String?> =
  output.lineSequence()
    .filter { HOTSWAN_COMPILED_SOURCE_HEAD in it }
    .map { it.substringAfter(HOTSWAN_COMPILED_SOURCE_HEAD).trim() }
    .mapNotNull { rest ->
      val path = rest.substringAfter(' ', "").trim()
      if (path.isEmpty()) null else path to rest.substringBefore(' ').takeIf { it != "-" }
    }
    .toMap()

/**
 * Whether [output] delivered compiled bodies it did not name: a `*` claim, or a delta that landed with no
 * claim at all (a Gradle plugin that predates these lines).
 */
internal fun compiledSourcesUnnamed(claims: Map<String, String?>, output: String): Boolean =
  HOTSWAN_COMPILED_UNNAMED in claims || (claims.isEmpty() && iosDeltaLanded(output))

/** Whether a reload in [output] landed through the delta. */
internal fun iosDeltaLanded(output: String): Boolean =
  output.lineSequence().any { it.contains(IosOutcomeMarkers.RELOADED) && it.trimEnd().endsWith(IOS_ROUTE_DELTA_TOKEN) }

/**
 * Mirrors `HotReloadIosTask.HOTSWAN_CONTAINER_MARKER_NAME` (the modules cannot share a constant): the
 * hosting container recreates it on every app launch and never on a reload, so its mtime is the launch stamp.
 */
internal const val IOS_CONTAINER_MARKER_NAME: String = "hotswan_v2_container"

/**
 * What the instant reload left running in the app, as the literal fast path needs to know it.
 *
 * An installed body is an op stream. It reads a literal of its own file through the patch overlay under
 * [IOS_INTERPRETED_LITERAL_KEY_PREFIX]`<file>:<offset>` (an offset into the text it was compiled from) and
 * any other literal as a constant. The file's compiled bodies read `<file>:<offset>` into the text of their
 * own build. An instant save re-bases the IDE's keys on the saved text
 * (`LiteralDiffAnalyzer.structuralReloadLanded`) but leaves those compiled bodies as they were, so a literal
 * below the edit gets a key its compiled reader never reads.
 *
 * Three facts, each wrong only in the safe direction (a structural reload, never a stale screen):
 *  - [drift]: files an instant save re-based. A literal there is patched only when no compiled code reads
 *    it, i.e. one of an installed body's own ([IosLiteralHome.own]).
 *  - [state]: the streams left running, per file, as the last instant push printed them
 *    ([IOS_LITERAL_STATE_HEAD]); it replaces what was held. Null when that push printed none (an older
 *    Gradle plugin, a refused row), and then [marks] decide by the whole-file rule.
 *  - [marks]: every file with an installed body, for that rule.
 *
 * A delta of a file unmarks it and forgets its streams (every subject of a changed file rides the delta,
 * compiled with its literal wrappers); a delivered framework clears everything (a fresh image runs no
 * installed body); anything older than the app's launch is dropped. Pure; the clock is passed in.
 */
internal class IosInterpretedFiles {
  private val marks = java.util.concurrent.ConcurrentHashMap<String, Long>()
  private val drift = java.util.concurrent.ConcurrentHashMap<String, Long>()

  @Volatile private var state: IosLiteralState? = null

  /**
   * Fold one Gradle invocation's iOS output into what is known, for the [files] that save changed.
   *
   * An instant route marks the save's files and every file its push names ([IOS_INTERPRETED_SOURCE_HEAD]); a Gradle
   * plugin too old to name them leaves [overlaid], the files the literal path moved off their compile. The saved files
   * are re-based ([drift]), and the push's literal state replaces the held one. A delta unmarks the saved files and
   * forgets the streams of every file it delivered compiled bodies of.
   */
  fun record(files: Collection<String>, output: String, nowMs: Long, overlaid: () -> Collection<String> = { emptyList() }) {
    val routes = output.lineSequence().filter { it.contains(IosOutcomeMarkers.RELOADED) }.map { it.trimEnd() }.toList()
    if (output.contains(IosOutcomeMarkers.DELIVERED)) {
      marks.clear()
      drift.clear()
      state = null
    }
    when {
      routes.any { it.endsWith(IOS_ROUTE_INSTANT_TOKEN) } -> {
        val named = output.lineSequence()
          .filter { it.contains(IOS_INTERPRETED_SOURCE_HEAD) }
          .map { it.substringAfter(IOS_INTERPRETED_SOURCE_HEAD).trim() }
          .filter { it.isNotEmpty() }
          .toList()
        (files + named.ifEmpty { overlaid() }).forEach { marks[it] = nowMs }
        files.forEach { drift[it] = nowMs }
        state = parseIosLiteralState(output, nowMs)
      }
      routes.any { it.endsWith(IOS_ROUTE_DELTA_TOKEN) } -> {
        files.forEach {
          marks.remove(it)
          drift.remove(it)
        }
        // A delta also carries the declarations of every other file that differs from the installed build, compiled
        // over any stream of theirs; its compiled-source lines name those files ([compiledSourceClaims]). A delta
        // that cannot name them all leaves no stream it can vouch for.
        val claims = compiledSourceClaims(output)
        state = if (compiledSourcesUnnamed(claims, output)) null else state?.without(files + claims.keys)
      }
    }
  }

  /** An iOS leg ran whose output this service could not read: mark [files], the direction that cannot go stale. */
  fun markUnobserved(files: Collection<String>, nowMs: Long) {
    files.forEach {
      marks[it] = nowMs
      drift[it] = nowMs
    }
    state = null
  }

  /**
   * The [files] that run an installed body in the app launched at [launchStampMs] (a mark before it is dropped); `0`
   * means unknown, and keeps every mark. The whole-file rule, for a push that printed no literal state.
   */
  fun interpretedAmong(files: Collection<String>, launchStampMs: Long): List<String> {
    dropBefore(launchStampMs)
    // `containsKey`, never `in`: on a ConcurrentHashMap `in` is `contains`, which is `containsValue` (KT-18053).
    return files.filter { marks.containsKey(it) }
  }

  /** [iosLiteralDecision] over what is known for the app launched at [launchStampMs]. */
  fun literalDecision(
    changes: List<Pair<String?, String>>,
    launchStampMs: Long,
    baselineHash: (String) -> String?,
  ): IosLiteralDecision {
    dropBefore(launchStampMs)
    return iosLiteralDecision(changes, state, drift.keys.toSet(), marks.keys.toSet(), baselineHash)
  }

  private fun dropBefore(launchStampMs: Long) {
    if (launchStampMs <= 0L) return
    marks.entries.removeIf { it.value < launchStampMs }
    drift.entries.removeIf { it.value < launchStampMs }
    state?.let { if (it.stampMs < launchStampMs) state = null }
  }
}

/**
 * One file's installed streams, as `HotReloadIosTask.iosLiteralStateLines` printed them: [base] is the
 * source hash of the text they were compiled from, and the sets are offsets into it: every literal they
 * read through the overlay ([read]), those of the installed declarations' own bodies ([own]), and those
 * they read as constants ([blind]). [foreign] holds the paths of other files whose literals they read as
 * constants.
 */
internal class IosLiteralHome(
  val base: String?,
  val read: Set<Int>,
  val own: Set<Int>,
  val blind: Set<Int>,
  val foreign: Set<String>,
)

/** Every file with installed streams ([homes], by path), as the push at [stampMs] left them. */
internal class IosLiteralState(val homes: Map<String, IosLiteralHome>, val stampMs: Long) {
  /** The streams a delta of [files] did not replace. */
  fun without(files: Collection<String>): IosLiteralState = IosLiteralState(homes - files.toSet(), stampMs)
}

/** Mirrors `HotReloadIosTask.IOS_LITERAL_STATE_HEAD`: the number of home lines that follow. */
internal const val IOS_LITERAL_STATE_HEAD: String = "hotswan-ios-literal-state: "

/** Mirrors `HotReloadIosTask.IOS_LITERAL_HOME_HEAD`: `<base>` TAB `<path>` TAB offsets, then other paths. */
internal const val IOS_LITERAL_HOME_HEAD: String = "hotswan-ios-literal-home: "

/** Mirrors the runtime's `INTERPRETED_LITERAL_KEY_PREFIX`: the key an installed body reads a literal under. */
internal const val IOS_INTERPRETED_LITERAL_KEY_PREFIX: String = "i:"

/**
 * The literal state in [output], or null when there is none or it cannot be read whole (a head whose home
 * lines fall short, a malformed line, or two simulators that disagree). Null keeps the whole-file rule.
 */
internal fun parseIosLiteralState(output: String, nowMs: Long): IosLiteralState? {
  val blocks = ArrayList<Map<String, IosLiteralHome>>()
  var current: LinkedHashMap<String, IosLiteralHome>? = null
  var expected = 0
  for (raw in output.lineSequence()) {
    val line = raw.trimEnd('\r')
    if (IOS_LITERAL_STATE_HEAD in line) {
      if (current != null && current.size != expected) return null
      current?.let { blocks += it }
      expected = line.substringAfter(IOS_LITERAL_STATE_HEAD).trim().toIntOrNull() ?: return null
      current = LinkedHashMap()
      continue
    }
    if (IOS_LITERAL_HOME_HEAD !in line) continue
    val block = current ?: return null
    if (block.size >= expected) return null
    val fields = line.substringAfter(IOS_LITERAL_HOME_HEAD).split('\t')
    if (fields.size < 5 || fields[1].isEmpty()) return null
    block[fields[1]] = IosLiteralHome(
      base = fields[0].takeIf { it.isNotEmpty() && it != "-" },
      read = iosLiteralOffsets(fields[2]) ?: return null,
      own = iosLiteralOffsets(fields[3]) ?: return null,
      blind = iosLiteralOffsets(fields[4]) ?: return null,
      foreign = fields.drop(5).filter { it.isNotEmpty() }.toSet(),
    )
  }
  if (current != null && current.size != expected) return null
  current?.let { blocks += it }
  val homes = blocks.firstOrNull() ?: return null
  return if (blocks.all { sameHomes(it, homes) }) IosLiteralState(homes, nowMs) else null
}

private fun sameHomes(a: Map<String, IosLiteralHome>, b: Map<String, IosLiteralHome>): Boolean =
  a.keys == b.keys && a.all { (path, h) ->
    val o = b.getValue(path)
    h.base == o.base && h.read == o.read && h.own == o.own && h.blind == o.blind && h.foreign == o.foreign
  }

/** Comma-separated offsets, or null when one is not a number. */
private fun iosLiteralOffsets(field: String): Set<Int>? =
  if (field.isEmpty()) emptySet() else field.split(',').map { it.toIntOrNull() ?: return null }.toSet()

/** What the literal fast path may do on the iOS leg. */
internal sealed interface IosLiteralDecision {
  /** It may go on; [iosKeys] maps a change's key to the one the iOS leg sends, and a key it omits goes as it is. */
  data class Allow(val iosKeys: Map<String, String>) : IosLiteralDecision

  /** It may not, for [reason]; the structural reload re-sends the edit. */
  data class Decline(val reason: String) : IosLiteralDecision
}

/**
 * Whether a literal patch reaches every reader of each changed literal on iOS, and under which key.
 *
 * [changes] are (saved file, key at its compile baseline); the file is null when no single saved file has
 * the key's name. For each literal, in order:
 *  1. an installed body reads a literal of the key's file as a constant ([IosLiteralHome.foreign]): decline;
 *  2. where the key's file has installed streams, they must have been compiled from the text the key is an
 *     offset into ([baselineHash]), or their offsets cannot be matched, and the literal must not be one
 *     they read as a constant;
 *  3. a literal of an installed body's own body has no compiled reader: its patch goes under the
 *     interpreted key;
 *  4. a literal read by installed streams and by compiled code (a `val`, an expanded private callee) would
 *     need two keys from two texts: decline;
 *  5. otherwise only compiled code reads it, under its existing key, unless an instant save re-based the
 *     file ([drift]), since its compiled bodies may then read another offset: decline.
 * With no [state] (an older Gradle plugin, a refused row) a [marked] file declines as a whole.
 */
internal fun iosLiteralDecision(
  changes: List<Pair<String?, String>>,
  state: IosLiteralState?,
  drift: Set<String>,
  marked: Set<String>,
  baselineHash: (String) -> String?,
): IosLiteralDecision {
  if (state == null) {
    val files = changes.mapNotNull { it.first }.distinct().filter { it in marked }
    return if (files.isEmpty()) {
      IosLiteralDecision.Allow(emptyMap())
    } else {
      IosLiteralDecision.Decline(
        "interpreted-body: ${files.joinToString(", ") { File(it).name }} run(s) a body the instant reload installed " +
          "in this app launch, and its build did not say which literals that body reads from a patch",
      )
    }
  }
  val keys = LinkedHashMap<String, String>()
  for ((path, key) in changes) {
    val name = key.substringBeforeLast(':')
    val offset = key.substringAfterLast(':').toIntOrNull()
    if (path == null || offset == null) {
      return IosLiteralDecision.Decline("interpreted-body: $key names no single saved file")
    }
    state.homes.entries.firstOrNull { path in it.value.foreign }?.let {
      return IosLiteralDecision.Decline(
        "interpreted-body: a body the instant reload installed in ${File(it.key).name} reads a literal of $name as a " +
          "constant, where a patch does not reach",
      )
    }
    val home = state.homes[path]
    if (home != null) {
      if (home.base == null || home.base != baselineHash(path)) {
        return IosLiteralDecision.Decline(
          "interpreted-body: the bodies the instant reload installed from $name were compiled from a text other than " +
            "the one this edit is keyed against",
        )
      }
      if (offset in home.blind) {
        return IosLiteralDecision.Decline(
          "interpreted-body: $key is read as a constant by a body the instant reload installed, where a patch does not reach",
        )
      }
    }
    keys[key] = when {
      home != null && offset in home.own -> IOS_INTERPRETED_LITERAL_KEY_PREFIX + key
      home != null && offset in home.read -> return IosLiteralDecision.Decline(
        "interpreted-body: $key is read both by a body the instant reload installed and by compiled code, from two texts",
      )
      path in drift -> return IosLiteralDecision.Decline(
        "interpreted-body: $key is in $name, whose compiled bodies an instant reload left on the offsets of their own " +
          "build; only a literal of an installed body is patched there",
      )
      else -> key
    }
  }
  return IosLiteralDecision.Allow(keys)
}

/**
 * The newest app launch among the iOS simulators when a reload last landed, `0` before any has in this IDE
 * session. A later launch runs the installed build again, without this session's literal patches and
 * installed bodies, so a literal patch would apply one file on top of that.
 */
internal class IosLaunchWatch {
  @Volatile private var landedIn: Long = 0L

  /** A reload landed in the launch stamped [newestLaunchMs]; an unreadable stamp (`0`) keeps the one before. */
  fun landed(newestLaunchMs: Long) {
    if (newestLaunchMs > 0L) landedIn = newestLaunchMs
  }

  fun relaunched(newestLaunchMs: Long): Boolean = iosRelaunchedSince(landedIn, newestLaunchMs)
}

/**
 * A launch newer than the one the last reload landed in. Either stamp unknown (`0`) means no, which keeps
 * the existing path.
 */
internal fun iosRelaunchedSince(lastReloadLaunchMs: Long, newestLaunchMs: Long): Boolean =
  lastReloadLaunchMs > 0L && newestLaunchMs > lastReloadLaunchMs

/** Whether an iOS leg's output says a reload landed: an instant, delta or proven no-op line, or a delivery. */
internal fun iosReloadLandedIn(output: String): Boolean =
  output.lineSequence().any { line ->
    (IosOutcomeMarkers.RELOADED in line && IOS_ROUTE_TOKENS.any { line.trimEnd().endsWith(it) }) ||
      line.trimStart().startsWith(IosOutcomeMarkers.DELIVERED)
  }

private val IOS_ROUTE_TOKENS = listOf(IOS_ROUTE_INSTANT_TOKEN, IOS_ROUTE_DELTA_TOKEN, IOS_ROUTE_NOOP_TOKEN)

/**
 * The Android app process the last reload landed in, identified by the heartbeat's `sessionId` (new for
 * each process). A newer process runs the installed APK without the session's literal patches and swapped
 * classes, so a literal save would apply one file on top of that. Unknown on either side is not a
 * relaunch. Only a confirmed landing is recorded: missing one costs one structural reload, while recording
 * one that did not happen could leave the screen stale.
 */
internal class AndroidSessionWatch {
  @Volatile private var landedIn: String? = null

  fun landed(session: String?) {
    if (!session.isNullOrEmpty()) landedIn = session
  }

  fun landedIn(): String? = landedIn

  fun relaunched(current: String?): Boolean {
    val landed = landedIn
    return landed != null && !current.isNullOrEmpty() && current != landed
  }
}

/**
 * The literal path's decline reason when the Android app relaunched since the last reload landed, else
 * null. [current] (the process the app answers as now) is asked only when a landing is on record.
 */
internal fun androidLiteralDecline(asked: Boolean, watch: AndroidSessionWatch, current: () -> String?): String? {
  if (!asked || !androidRelaunchDeclineEnabled() || watch.landedIn() == null) return null
  return ANDROID_LITERAL_RELAUNCH_DECLINE.takeIf { watch.relaunched(current()) }
}

/** Why the literal path declined after an Android relaunch. */
internal const val ANDROID_LITERAL_RELAUNCH_DECLINE: String =
  "app-relaunched: the Android app restarted since the last reload landed, so it runs its installed APK without this " +
    "session's reloads; the structural reload sends them again"

/** Kill switch: `-Dhotswan.androidRelaunchDecline=false` keeps the literal path after a relaunch. */
internal fun androidRelaunchDeclineEnabled(): Boolean = System.getProperty("hotswan.androidRelaunchDecline") != "false"

/** The literal fast path's decline after an iOS relaunch: the structural reload re-sends what the relaunch lost. */
internal const val IOS_LITERAL_RELAUNCH_DECLINE: String =
  "app-relaunched: the app launched again since the last reload landed, so it runs its installed build without this " +
    "session's reloads; the structural reload sends them again"

/** The outcome of a save whose every iOS zero was proven: the app already runs this source. */
internal const val IOS_NOTHING_TO_RELOAD: String =
  "nothing to reload on iOS — no declaration it compiles changed, and the app already runs this source"

/** The iOS reload lines that installed 0 updates, one per simulator. */
internal fun iosZeroUpdateLines(output: String): List<String> =
  output.lineSequence().filter { IOS_INSTANT_UPDATE_COUNT.find(it)?.groupValues?.get(1)?.toIntOrNull() == 0 }.toList()

/** Whether [line] is a zero the Gradle side proved is nothing to do. */
internal fun iosLineIsProvenNoOp(line: String): Boolean = line.trimEnd().endsWith(IOS_ROUTE_NOOP_TOKEN)

/**
 * The `partial:` note for an instant reload that was accepted but installed zero updates, used when another
 * leg applied classes (the result stays green for that leg). When iOS is the only leg the same fact is the
 * whole outcome, a `nothingApplied` red.
 */
internal const val IOS_ZERO_UPDATE_NOTE: String =
  "⚠ the iOS instant reload installed 0 update(s) — that half of the edit did NOT reach the simulator"

/**
 * The `(udid=<U>, bundle=<B>)` tail of both per-simulator success lines (the `reloaded … instantly` and the
 * `delivered … .framework` lines). Used only to label a simulator in the aggregate; a line without it (from
 * an older Gradle plugin) is not attributed to any simulator.
 */
private val IOS_SIM_UDID_TAIL: Regex = Regex("""\(udid=([^,)\s]+)""")

/**
 * The UDID inside an unconsumed-delivery report (`… was delivered to simulator <U> but …`). Both report
 * variants share that clause and carry the UDID, since a multi-simulator delivery prints one report per
 * simulator without a container.
 */
private val IOS_SIM_UNCONSUMED_UDID: Regex = Regex("""was delivered to simulator (\S+)""")

/**
 * Rolls the per-simulator outcome lines up into [IosSimVerdicts]: every simulator, in reporting order. Each
 * iteration of `HotReloadIosTask`'s per-simulator loop prints exactly one terminal line, so one line is one
 * simulator by the emitter's own structure. The unconsumed head is tested first, as in
 * [parseIosLegSignals]: a delivery nothing will load is stale, never a success.
 */
internal fun parseIosSimVerdicts(output: String): IosSimVerdicts {
  val live = LinkedHashSet<String>()
  val stale = LinkedHashSet<String>()
  for (line in output.lineSequence()) {
    when {
      line.contains(IosOutcomeMarkers.UNCONSUMED) ->
        IOS_SIM_UNCONSUMED_UDID.find(line)?.groupValues?.get(1)?.let { stale += it }
      line.contains(IosOutcomeMarkers.RELOADED) ->
        IOS_SIM_UDID_TAIL.find(line)?.groupValues?.get(1)?.let { udid ->
          // An unparseable count counts as live, as the bare `RELOADED` head does for `applied`, so the two
          // definitions of success cannot drift apart. A zero the task proved is nothing to do is live too.
          if (IOS_INSTANT_UPDATE_COUNT.find(line)?.groupValues?.get(1)?.toIntOrNull() == 0 && !iosLineIsProvenNoOp(line)) {
            stale += udid
          } else {
            live += udid
          }
        }
      line.contains(IosOutcomeMarkers.DELIVERED) ->
        IOS_SIM_UDID_TAIL.find(line)?.groupValues?.get(1)?.let { live += it }
    }
  }
  return IosSimVerdicts(live.toList(), stale.toList())
}

/** Parse [IosLegSignals] from combined Gradle stdout; inert (all-false/null) unless [iosInvolved]. */
internal fun parseIosLegSignals(output: String, iosInvolved: Boolean): IosLegSignals {
  if (!iosInvolved) {
    return IosLegSignals(applied = false, fastMissed = false, unconsumedReport = null, declinedNote = null)
  }
  val unconsumed = Regex(Regex.escape(IosOutcomeMarkers.UNCONSUMED) + "[^\\n]*").find(output)?.value?.trim()
  return IosLegSignals(
    // The socket fast path never logs "delivered", so both heads count as success, but a delivery nothing
    // will consume is a stale edit and wins over `delivered`.
    applied = unconsumed == null &&
      (output.contains(IosOutcomeMarkers.DELIVERED) || output.contains(IosOutcomeMarkers.RELOADED)),
    fastMissed = IOS_FAST_MISS_LINE.containsMatchIn(output),
    unconsumedReport = unconsumed,
    declinedNote = Regex(Regex.escape(IosOutcomeMarkers.DECLINED) + "[^\\n]*").find(output)?.value?.trim(),
    // Every count, not just the first; see [IosLegSignals.instantUpdates].
    instantUpdateCounts = IOS_INSTANT_UPDATE_COUNT.findAll(output)
      .mapNotNull { it.groupValues[1].toIntOrNull() }.toList(),
    unprovenZeroes = iosZeroUpdateLines(output).count { !iosLineIsProvenNoOp(it) },
    provenNoOps = iosZeroUpdateLines(output).count { iosLineIsProvenNoOp(it) },
    renderChecks = output.lineSequence()
      .filter { it.contains(IosOutcomeMarkers.RENDER_CHECK) }
      .map { stripMarkerSeparator(it.substringAfter(IosOutcomeMarkers.RENDER_CHECK)) }
      .filter { it.isNotEmpty() }
      .distinct()
      .toList(),
    sims = parseIosSimVerdicts(output),
    // A superset contract, like the Android handshake: any generation of 1 or more licenses strictness.
    markersCapable = Regex(Regex.escape(IosOutcomeMarkers.CAPABILITY_PREFIX) + """(\d+)""")
      .findAll(output)
      .any { (it.groupValues[1].toIntOrNull() ?: 0) >= 1 },
    reportedOutcome = IosOutcomeMarkers.OUTCOME_HEADS.any { output.contains(it) } ||
      IOS_FAST_MISS_LINE.containsMatchIn(output),
  )
}

/**
 * The iOS half of a result message, shared by [parseReloadResult] and [composeMixedLegReloadResult]. With
 * several simulators it names every count and how many simulators the edit reached, so one simulator's
 * line cannot read like the whole leg's.
 */
internal fun describeIosLeg(ios: IosLegSignals): String {
  val head = if (ios.instantUpdateCounts.isEmpty()) {
    "iOS framework"
  } else {
    "iOS instant reload (${ios.instantUpdateCounts.joinToString(", ")} update(s))"
  }
  return if (ios.sims.live.size > 1) "$head on ${ios.sims.live.size} simulators" else head
}

/**
 * The aggregate sentence for a leg whose simulators disagreed: names both the simulators that got the edit
 * and those that did not.
 */
internal fun iosMixedSimReport(ios: IosLegSignals): String {
  val why = ios.unconsumedReport ?: "the instant reload installed 0 update(s) there"
  return "the edit is live on ${ios.sims.live.size} simulator(s) (${ios.sims.live.joinToString(", ")}) " +
    "but NOT on ${ios.sims.stale.size} (${ios.sims.stale.joinToString(", ")}), which still shows the " +
    "old build: $why"
}

/**
 * iOS strictness gate: a markers-capable run that reported nothing must not become a green.
 *
 * The pure-iOS branch of [parseReloadResult] is lenient, because iOS tasks print no `hotReload:` markers
 * and the Android handshake never arrives there. Without this gate, a run that exited 0 having printed
 * nothing (an excluded or renamed task, version skew, an early return) would read as
 * `reloaded (0 class(es))` to the user and to the MCP surface.
 *
 * `true` (refuse the green) requires all of:
 *  - the iOS leg announced [IosOutcomeMarkers.CAPABILITY] (without it, an older plugin keeps the lenient
 *    behaviour: the version-skew guard);
 *  - it printed no recognisable outcome line (delivered, reloaded, unconsumed, fast-miss);
 *  - no Android or Desktop leg reported anything ([otherLegReported]); in a mixed invocation the other
 *    leg's verdict owns the result.
 */
internal fun iosReportedNothing(ios: IosLegSignals, otherLegReported: Boolean): Boolean =
  ios.markersCapable && !ios.reportedOutcome && !otherLegReported

/**
 * The single place a Gradle invocation's combined stdout becomes a [HotReloadService.Result], routed by
 * leg set:
 *  - No iOS leg: the marker-strict [parseReloadOutcome] (capability handshake, "exit 0 with no marker is
 *    red", max counts, per-leg attribution).
 *  - iOS only: the iOS-aware [parseReloadResult]. No `HotReloadTask` ran, so no handshake can arrive and
 *    marker strictness would always be a false red.
 *  - Android/Desktop plus iOS in one invocation: [composeMixedLegReloadResult], which computes the
 *    Android/Desktop verdict with the strict parser and the iOS verdict with [parseIosLegSignals] over the
 *    same output and merges them, so an Android leg that printed no marker is not reported green just
 *    because iOS rode along.
 *
 * [androidInvolved] and [desktopInvolved] are `true` only when that leg contributes tasks to this
 * invocation.
 */
internal fun composeReloadResult(
  output: String,
  exit: Int,
  why: String,
  multiLeg: Boolean,
  iosInvolved: Boolean,
  androidInvolved: Boolean,
  desktopInvolved: Boolean,
): HotReloadService.Result = when {
  !iosInvolved -> parseReloadOutcome(output, exit, why)
  !androidInvolved && !desktopInvolved -> parseReloadResult(output, exit, why, multiLeg, iosInvolved = true)
  else -> composeMixedLegReloadResult(output, exit, why)
}

/**
 * Reconciles a mixed (Android/Desktop plus iOS) invocation's combined stdout; see [composeReloadResult].
 * The Android/Desktop verdict comes from the strict [parseReloadOutcome], the iOS verdict from
 * [parseIosLegSignals], and the merge keeps three invariants:
 *
 *  1. [HotReloadService.Result.iosFastMissed] is always carried, so the phase-2 fallback fires regardless
 *     of the other legs.
 *  2. An iOS success never masks an Android/Desktop red: an iOS delivery on top of a marker-silent,
 *     nothing-applied or unrecognised Android leg is a partial (`ok=false`) naming both.
 *  3. `reloadedCount == null` is reserved for "no leg ran" (the ambiguous-variant recovery keys on it). Any
 *     applied leg, iOS included, pins a non-null count, because an iOS delivery proves the task graph built.
 */
internal fun composeMixedLegReloadResult(
  output: String,
  exit: Int,
  why: String,
): HotReloadService.Result {
  val ios = parseIosLegSignals(output, iosInvolved = true)
  val signals = parseReloadSignals(output)
  if (exit != 0) {
    // A mixed invocation always runs with `--continue`; reconcile like [parseReloadResult]'s multi-leg
    // branch, but with the strict max count, never the sum.
    return if (signals.anyApplied || ios.applied) {
      val describe = when {
        signals.anyApplied && ios.applied -> "${signals.appliedClasses} class(es) + iOS framework"
        ios.applied -> "iOS framework"
        else -> "${signals.appliedClasses} class(es)"
      }
      // A leg failed and the iOS delivery landed unconsumed: append the report so the iOS staleness is not
      // hidden. [parseIosLegSignals] already forces `ios.applied` false when the report is present.
      val iosStaleness = ios.unconsumedReport?.let { "; also: $it" } ?: ""
      HotReloadService.Result(
        ok = false,
        reloadedCount = signals.appliedClasses,
        message = "partial reload — $describe applied, but a leg FAILED: ${why.trim()}$iosStaleness",
        iosFastMissed = ios.fastMissed,
        partial = true,
      )
    } else {
      HotReloadService.Result(false, null, why.trim(), iosFastMissed = ios.fastMissed)
    }
  }

  // exit == 0: the Android/Desktop verdict is the strict one (capability handshake, marker silence,
  // nothing-applied folding); this invocation always contains an Android/Desktop `HotReloadTask` leg.
  val strict = parseReloadOutcome(output, exit, why)

  // The simulators disagreed: decided before every branch that collapses the iOS leg to one verdict, as
  // in [parseReloadResult]. The Android/Desktop result is kept alongside it either way.
  if (ios.sims.mixed) {
    val count = strict.reloadedCount ?: 0
    return HotReloadService.Result(
      ok = false,
      reloadedCount = count,
      message = "partial reload — " +
        (if (strict.ok && count > 0) "$count class(es) applied and " else "") +
        iosMixedSimReport(ios) +
        (if (strict.ok) "" else "; also: ${strict.message}"),
      iosFastMissed = ios.fastMissed,
      partial = true,
    )
  }

  // A delivered but unconsumed iOS edit is stale: never a green, whatever the other legs did.
  if (ios.unconsumedReport != null) {
    return when {
      strict.ok && (strict.reloadedCount ?: 0) > 0 -> HotReloadService.Result(
        ok = false,
        reloadedCount = strict.reloadedCount,
        message = "partial reload — ${strict.reloadedCount} class(es) applied, but the iOS delivery " +
          "was NOT consumed: ${ios.unconsumedReport}",
        iosFastMissed = ios.fastMissed,
        partial = true,
      )
      strict.ok -> HotReloadService.Result(
        ok = false,
        reloadedCount = 0,
        message = ios.unconsumedReport,
        nothingApplied = true,
        iosFastMissed = ios.fastMissed,
      )
      // Both halves went wrong: the strict red leads and the iOS staleness is appended. `reloadedCount` is
      // non-null because the unconsumed delivery proves the task graph built, so the ambiguous-variant
      // recovery must not re-run the whole invocation.
      else -> strict.copy(
        reloadedCount = strict.reloadedCount ?: 0,
        message = "${strict.message}; also: ${ios.unconsumedReport}",
        iosFastMissed = ios.fastMissed,
      )
    }
  }

  if (ios.applied) {
    if (strict.ok) {
      val count = strict.reloadedCount ?: 0
      // Keep the strict verdict's `partial:` notes (per-leg reinstall hints, the nothing-applied fold) and
      // add the iOS declined, render-check and zero-update notes; an accepted push that installed nothing
      // means the simulator half of the edit is stale behind a green.
      val strictNotes = strict.message.substringAfter(" — partial: ", missingDelimiterValue = "")
      val notes = listOfNotNull(
        strictNotes.takeIf { it.isNotEmpty() },
        ios.declinedNote,
        ios.renderChecks.joinToString(" | ").takeIf { it.isNotEmpty() },
        IOS_ZERO_UPDATE_NOTE.takeIf { ios.unprovenZeroes > 0 },
      )
      val iosHead = describeIosLeg(ios)
      val head = if (count > 0) "reloaded ($count class(es) + $iosHead)" else "reloaded ($iosHead)"
      return HotReloadService.Result(
        ok = true,
        reloadedCount = count,
        message = head + if (notes.isEmpty()) "" else " — partial: ${notes.joinToString(" | ")}",
        iosFastMissed = ios.fastMissed,
        partial = notes.isNotEmpty(),
      )
    }
    // Invariant 2: the iOS delivery must not round an Android/Desktop red up to green, and the red must
    // not erase the iOS result. A partial naming both, with a non-null count (invariant 3).
    return HotReloadService.Result(
      ok = false,
      reloadedCount = strict.reloadedCount ?: 0,
      message = "partial reload — iOS framework applied, but the Android/Desktop leg: ${strict.message}",
      iosFastMissed = ios.fastMissed,
      partial = true,
    )
  }

  // A markers-capable iOS task reported nothing while the other leg succeeded. Inverting the Android
  // success to red would be a false red, but a plain green would hide a stale simulator, so append a note
  // and set the structured `partial` bit.
  if (strict.ok && !ios.reportedOutcome && ios.markersCapable) {
    return strict.copy(
      message = strict.message + " (⚠ the iOS leg reported NO outcome — the simulator may be stale)",
      iosFastMissed = ios.fastMissed,
      partial = true,
    )
  }
  // No iOS success signal: the strict verdict stands (marker silence stays red even with iOS along),
  // with the fast-miss flag carried for the phase-2 fallback.
  return strict.copy(iosFastMissed = ios.fastMissed)
}

/** One routed module's full-reload task, and whether naming it is a probe Gradle must confirm. */
internal data class IosFullLegTask(val task: String, val probed: Boolean)

/**
 * The full reload's task for [modulePath], or `null` when none can be named ([iosFullLegCannotRunReason]
 * then says so). In order of authority:
 *  1. the fast leg's own task for the module, which carries that leg's dropped-module and probe verdicts;
 *  2. the target the module's build script names;
 *  3. the configured entry module, trusted as typed (Gradle's "task not found" beats a second guess);
 *  4. for a detected entry module whose script names none, the arm64 task by the fast leg's probe rule. A
 *     module holding a Compose iOS entry compiles for iOS, so a silent script means a convention plugin
 *     declares the target (e.g. a module that only has an `iosSimulatorArm64Main` source set). Gradle's
 *     answer is recorded like phase 1's probes.
 */
internal fun iosFullLegTask(
  modulePath: String,
  fastTasks: List<String>,
  buildScript: String,
  explicitEntry: Boolean,
  detectedEntry: Boolean,
  sessionProbeResult: Boolean?,
): IosFullLegTask? {
  fastTasks.firstOrNull { it.substringBeforeLast(':') == modulePath }?.let { return IosFullLegTask(it, probed = false) }
  resolveIosReloadTaskSuffix(buildScript)?.let {
    return IosFullLegTask("$modulePath:$DESKTOP_HOT_RELOAD_TASK_PREFIX$it", probed = false)
  }
  val arm64 = "$modulePath:$IOS_HOT_RELOAD_TASK"
  if (explicitEntry) return IosFullLegTask(arm64, probed = false)
  if (!detectedEntry) return null
  return when (iosX64OnlyLegAction(plausiblyKmp = true, sessionProbeResult = sessionProbeResult)) {
    IosX64OnlyLegAction.EMIT -> IosFullLegTask(arm64, probed = false)
    IosX64OnlyLegAction.PROBE -> IosFullLegTask(arm64, probed = true)
    IosX64OnlyLegAction.SKIP -> null
  }
}

/** The log line announcing [iosFullLegTask]'s entry probe. */
internal fun iosEntryProbeAttemptLine(modulePath: String): String =
  "hotswan-ios: $modulePath holds the app's iOS entry, but its build script names no iOS-simulator target (a " +
    "convention plugin can declare it), so the full reload attempts $IOS_HOT_RELOAD_TASK there (if Gradle reports " +
    "the task not found, the full reload skips $modulePath for the rest of the session)"

/**
 * Why the full reload cannot run, with the remedy. [instantTried] is false when the pre-gate skipped the
 * instant reload because it could not carry the edit.
 */
internal fun iosFullLegCannotRunReason(routing: IosFullLegRouting, instantTried: Boolean): String {
  val head = if (instantTried) "the iOS instant reload did not apply" else "the iOS instant reload cannot carry this edit"
  // A routing refusal reaches the message through the leg note, remedy included, so it is not said twice.
  if (routing.refusal != null) return "$head, and the full reload was not run"
  val what = if (routing.modules.isEmpty()) {
    "no module was found to link the app's framework from"
  } else {
    "${routing.modules.joinToString(", ")} names no iOS-simulator target HotSwan can find"
  }
  return "$head, and the full reload has no task to run: $what. Set Settings → Tools → Compose HotSwan → " +
    "'iOS entry module path' to the module that links your app's framework, and the full reload runs there"
}

/**
 * A reload whose iOS leg needed the full reload but had no task to run it with: refused in the words of
 * [why], never reported as phase 1's green. Folded through [mergeIosFallback] as a failed phase 2, so a
 * mixed save keeps the classes Android applied and says the simulator did not get them.
 */
internal fun iosOutcomeWithoutFullLeg(phase1: HotReloadService.Result, why: String): HotReloadService.Result =
  mergeIosFallback(phase1, HotReloadService.Result(ok = false, reloadedCount = 0, message = why, nothingApplied = true))

/**
 * Merges the phase-1 result ([first]) with the phase-2 iOS-only full warm-restart result ([iosFull]).
 * [HotReloadService.run] calls it only when [first] had `iosFastMissed` (the fast leg fell back).
 *
 * The Android/Desktop legs in [first] already applied, but its iOS part was a miss, so the iOS outcome
 * comes entirely from [iosFull]:
 *  - ok: both [first] and [iosFull] are ok (for an iOS-only reload, [first].ok is trivially true);
 *  - reloadedCount: [first]'s class count when it applied any, else [iosFull]'s;
 *  - message: what the Android/Desktop legs applied plus the iOS outcome; a failure on either side is a
 *    partial, and when both failed both causes are named;
 *  - nothingApplied: phase 1 was nothing-applied and the iOS full reload failed, or the iOS full reload
 *    was nothing-applied and phase 1 applied no classes;
 *  - restartRequired: from either side (neither can latch it on this path).
 */
internal fun mergeIosFallback(
  first: HotReloadService.Result,
  iosFull: HotReloadService.Result,
): HotReloadService.Result {
  val androidCount = first.reloadedCount ?: 0
  val fastLegApplied = androidCount > 0 // the phase-1 Android/Desktop legs applied ≥1 class
  val ok = first.ok && iosFull.ok
  // A cancelled phase 2 did not fail; saying FAILED would show a cancel as amber or red.
  val iosFullEnd = if (reloadWasCancelled(iosFull.message)) "was cancelled" else "FAILED: ${iosFull.message}"
  val message = when {
    ok && fastLegApplied -> "reloaded ($androidCount class(es) + iOS via full reload)"
    ok -> "reloaded (iOS via full reload)"
    // iOS reloaded, but a phase-1 leg (Android/Desktop) failed → partial, surface the phase-1 failure.
    iosFull.ok -> "iOS reloaded (full reload), but another leg FAILED: ${first.message}"
    // iOS full-link fallback failed after Android/Desktop applied → partial, surface the iOS failure.
    fastLegApplied && first.ok ->
      "partial reload — $androidCount class(es) applied, but the iOS full reload $iosFullEnd"
    // iOS-only reload (nothing else applied) whose full-link fallback failed: the iOS failure is the story.
    first.ok -> iosFull.message
    // Both halves failed: name both causes, since they are independent and separately actionable.
    // `first.ok` (not `fastLegApplied`) is the discriminator, so a phase 1 that applied classes and failed
    // a leg keeps its own count-bearing text too.
    else -> "${first.message}; and the iOS full reload $iosFullEnd"
  }
  return HotReloadService.Result(
    ok = ok,
    reloadedCount = if (fastLegApplied) androidCount else iosFull.reloadedCount,
    message = message,
    // Also carry phase 2's own `nothingApplied` (an unconsumed delivery) when phase 1 applied nothing, so
    // the ReloadOutcome/MCP health keeps the distinct `nothing_applied` state. With classes applied the
    // merged result is a partial instead.
    nothingApplied = (first.nothingApplied && !iosFull.ok) ||
      (iosFull.nothingApplied && (first.reloadedCount ?: 0) == 0),
    restartRequired = first.restartRequired || iosFull.restartRequired,
    // The structured `partial` bit follows the "one half made it, the other did not" branches above, plus
    // anything either phase already flagged.
    partial = first.partial || iosFull.partial || (!ok && (fastLegApplied || iosFull.ok)),
    legSkipped = first.legSkipped || iosFull.legSkipped,
  )
}

/**
 * Builds the RESTART_REQUIRED [HotReloadService.Result]; the adb app restart itself stays in the caller.
 *
 *  - [androidInvolved]: the Android app was (or will be) relaunched via adb. In a [multiLeg] reload another
 *    leg with a schema change and no adb (a Desktop JVM app) needs a manual restart, so a leg-agnostic hint
 *    is appended (not naming Desktop, since the reload could be Android plus iOS).
 *  - Otherwise a Desktop- or iOS-only reload latched it. Only the Desktop leg uses the restart path (an iOS
 *    warm restart never latches it), so the user restarts the Desktop app manually.
 */
internal fun buildRestartResult(
  reason: String,
  androidInvolved: Boolean,
  multiLeg: Boolean,
): HotReloadService.Result = if (androidInvolved) {
  val extra = if (multiLeg) " (other legs with a schema change may need a manual restart/rebuild)" else ""
  HotReloadService.Result(false, null, "restart required — app relaunched (reason: $reason)$extra", restartRequired = true)
} else {
  HotReloadService.Result(false, null, "restart required — restart the Desktop app manually (reason: $reason)", restartRequired = true)
}

/**
 * The serial the Gradle hot-reload build must target, exported as `ANDROID_SERIAL`, or `null` for "do not
 * guess".
 *
 * The Gradle task's `adb` calls are unqualified, so with a phone and an emulator attached they fail with
 * `adb: more than one device/emulator`, the forward never happens and the push dies with
 * `ConnectException`. `adb` and `HotReloadTask` both honour an inherited `ANDROID_SERIAL`, so exporting it
 * fixes the chain with no new flag. An environment variable rather than a `-P`/`-D`, because those split
 * Gradle's configuration-cache entry away from Android Studio's, which can crash KSP builds; an env var is
 * not part of that fingerprint.
 *
 * `null` (leave the environment alone) whenever naming a device would be a guess:
 *  - nothing is selected and more than one device is online (the Gradle side then prints adb's complaint
 *    plus the `ANDROID_SERIAL` remedy);
 *  - more than one real device is selected (one name would be wrong for the others).
 * Silently picking the first could install onto the wrong device.
 */
internal fun gradleAndroidSerialOrNull(
  selectedSerials: Collection<String>,
  onlineSerials: Collection<String>,
): String? {
  fun realOnes(xs: Collection<String>) = xs
    .map { it.trim() }
    .filter { it.isNotBlank() && !it.equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true) }
  val online = realOnes(onlineSerials).distinct()
  val selected = realOnes(selectedSerials).distinct().filter { it in online }
  return when {
    selected.size == 1 -> selected.single()
    selected.isNotEmpty() -> null // several selected: naming one would mis-route the others
    online.size == 1 -> online.single() // unambiguous anyway; naming it costs nothing and self-documents
    else -> null // 0 or 2+ online and nothing chosen: refuse to guess
  }
}

/**
 * The remedy for the one `adb` failure the IDE can fix, and only for that one. [gradleAndroidSerialOrNull]
 * refuses to guess between two attached devices, so the IDE's own `adb forward` and restart commands run
 * unqualified and adb refuses them with "more than one device/emulator"; without a remedy the user would
 * next see a connect failure asking them to check a forward that never happened.
 *
 * The Gradle side prescribes `ANDROID_SERIAL=<serial>` (`HotReloadMarkers.adbForwardFailed`), but an IDE
 * user has no shell to export it for Android Studio, so this names the lever they do have: the tool
 * window's device list, which [gradleAndroidSerialOrNull] reads. Attached only when adb's own output says
 * the devices were ambiguous; empty otherwise.
 */
internal fun adbAmbiguousDeviceRemedyOrEmpty(adbOutput: String): String =
  if (adbOutput.contains("more than one device", ignoreCase = true)) {
    ". More than one device is attached and none is selected, so HotSwan will not guess between " +
      "them: pick the device you are running in the HotSwan tool window's device list, or detach " +
      "the others."
  } else {
    ""
  }

/**
 * True if a `HotSwanV2Server` answers a direct (no adb) TCP connect on `127.0.0.1:[port]`, i.e. an
 * in-process JVM desktop server is running. The tool window shows the Desktop pseudo-device only while it
 * is; a short connect timeout keeps the device refresh responsive, and any failure means false.
 */
internal fun isDesktopServerReachable(port: Int): Boolean = try {
  java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 250); true }
} catch (_: Exception) {
  false
}

internal sealed interface HotReloadTaskSuffix {
  /** The resolved `hotReload` task suffix, e.g. `Debug`, `DevDebug`, `Main`. */
  data class Resolved(val suffix: String) : HotReloadTaskSuffix
  /** Could not disambiguate; [message] is user-facing and actionable. */
  data class Ambiguous(val message: String) : HotReloadTaskSuffix
}

/**
 * Flavor-aware `hotReload<Variant>` resolution by a pure scan of the module's build script. AGP names
 * variant compilations `<flavor><BuildType>`, so with flavors `dev` and `prod` only `hotReloadDevDebug` and
 * `hotReloadProdDebug` exist. In order:
 *
 *  1. A non-blank `Settings → buildVariant` is resolved against the real variant set by
 *     [resolveExplicitVariant] (`dev` becomes `DevDebug`); it is used verbatim only when the build script
 *     is blank.
 *  2. AGP-KMP library: `hotReloadMain` (an explicit value other than `main` is used verbatim).
 *  3. No product flavors: `hotReload<BuildType>`.
 *  4. Flavors: the `isDefault = true` flavor, or the only one; otherwise [HotReloadTaskSuffix.Ambiguous]
 *     with an actionable message, never an ambiguous Gradle invocation.
 *
 * Only one `productFlavors { }` dimension is scanned; multi-dimension matrices rely on the explicit
 * setting.
 *
 * @param buildScriptText the module's build script (empty if unreadable, treated as no flavors).
 * @param isAgpKmpLibrary result of [scriptIsAgpKmpLibrary].
 * @param explicitVariant raw `Settings → buildVariant` (may be blank).
 * @param buildTypeCap capitalized build-type fallback (`Debug` / `Release`).
 * @param modulePath the Gradle path, for the [HotReloadTaskSuffix.Ambiguous] message.
 */
internal fun resolveHotReloadTaskSuffix(
  buildScriptText: String,
  isAgpKmpLibrary: Boolean,
  explicitVariant: String,
  buildTypeCap: String,
  modulePath: String,
): HotReloadTaskSuffix {
  val explicit = explicitVariant.trim()
  val flavors = parseProductFlavors(buildScriptText)

  // 1. Explicit override, resolved against the module's real variant set rather than used verbatim
  //    (see [resolveExplicitVariant]).
  if (explicit.isNotEmpty()) {
    // AGP-KMP library: the only variant is `Main` (build types collapse).
    if (isAgpKmpLibrary) {
      return if (explicit.equals("main", ignoreCase = true)) {
        HotReloadTaskSuffix.Resolved("Main")
      } else {
        // Honor an explicit non-`main` override verbatim, as an escape hatch for an unusual AGP-KMP shape;
        // KMP libraries otherwise ignore the build variant.
        HotReloadTaskSuffix.Resolved(explicit.replaceFirstChar { it.uppercase() })
      }
    }
    // A blank build script cannot validate the explicit string against a real variant set, so keep the
    // verbatim escape hatch (multi-dimension matrices, any shape this scan cannot see).
    if (buildScriptText.isBlank()) {
      return HotReloadTaskSuffix.Resolved(explicit.replaceFirstChar { it.uppercase() })
    }
    // Build the real variant set (flavors × build types).
    val buildTypes = parseBuildTypes(buildScriptText)
    val variants = enumerateVariants(flavors, buildTypes, buildTypeCap)
    return resolveExplicitVariant(
      explicit = explicit,
      variants = variants,
      flavors = flavors,
      buildTypes = buildTypes,
      defaultBuildTypeCap = buildTypeCap,
      modulePath = modulePath,
    )
  }
  // 2. AGP-KMP library: only compilation is `main`.
  if (isAgpKmpLibrary) return HotReloadTaskSuffix.Resolved("Main")

  // 3. No product flavors: classic build-type-only variant.
  if (flavors.isEmpty()) return HotReloadTaskSuffix.Resolved(buildTypeCap)

  // 4. Flavored app module → AGP variant is `<flavor><BuildType>`.
  val chosen = when {
    flavors.size == 1 -> flavors.first().name
    else -> flavors.firstOrNull { it.isDefault }?.name
  }
  if (chosen == null) {
    val candidates = flavors.joinToString(", ") {
      // AGP variant name = <flavorLowerFirst><BuildTypeCap>, e.g. `devDebug`.
      "${it.name.replaceFirstChar { c -> c.lowercase() }}$buildTypeCap"
    }
    return HotReloadTaskSuffix.Ambiguous(
      "module '$modulePath' declares ${flavors.size} product flavors " +
        "(${flavors.joinToString(", ") { it.name }}) and none is `isDefault = true`, " +
        "so the hot-reload variant is ambiguous (candidates: $candidates). " +
        "Set the exact variant in Settings → Tools → Compose HotSwan → " +
        "'Build variant' (e.g. ${flavors.first().name.replaceFirstChar { it.lowercase() }}" +
        "${buildTypeCap}), or mark one flavor `isDefault = true`.",
    )
  }
  val flavorCap = chosen.replaceFirstChar { it.uppercase() }
  return HotReloadTaskSuffix.Resolved("$flavorCap$buildTypeCap")
}

/** A single `productFlavors { }` entry: its [name] and whether it is `isDefault = true`. */
internal data class ProductFlavorDecl(val name: String, val isDefault: Boolean)

/**
 * Pure scan of an AGP `productFlavors { }` block for the declared flavor names and which (if any) is
 * marked `isDefault = true` / `isDefault.set(true)`. Handles `create("dev") { … }` and bare `dev { … }`.
 * Only the first `productFlavors { … }` block is scanned (a build script declares it once inside
 * `android { }`), and blocks are brace-matched so nested blocks (`buildConfigField(...)`,
 * `manifestPlaceholders`, …) do not leak past a flavor's boundary. Returns empty when there is no
 * `productFlavors` block.
 */
internal fun parseProductFlavors(buildScriptText: String): List<ProductFlavorDecl> {
  val pfIdx = Regex("""\bproductFlavors\s*\{""").find(buildScriptText)?.range?.last ?: return emptyList()
  // Brace-match the productFlavors { … } body.
  var depth = 1
  var i = pfIdx + 1
  val n = buildScriptText.length
  while (i < n && depth > 0) {
    when (buildScriptText[i]) {
      '{' -> depth++
      '}' -> depth--
    }
    if (depth == 0) break
    i++
  }
  val body = buildScriptText.substring(pfIdx + 1, i.coerceAtMost(n))

  val flavors = mutableListOf<ProductFlavorDecl>()
  // Each flavor declaration opens a `{ … }` block. Match `create("x") {`,
  // `create('x') {`, or a bare `x {` (identifier directly followed by `{`).
  val declRe = Regex(
    """(?:create\s*\(\s*["']([A-Za-z][\w]*)["']\s*\)|(?<![\w.])([A-Za-z][\w]*))\s*\{""",
  )
  var scan = 0
  while (scan < body.length) {
    val m = declRe.find(body, scan) ?: break
    val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
    val open = m.range.last // index of the `{`
    // Brace-match this flavor's body to read its `isDefault` and to skip past it.
    var d = 1
    var j = open + 1
    while (j < body.length && d > 0) {
      when (body[j]) {
        '{' -> d++
        '}' -> d--
      }
      if (d == 0) break
      j++
    }
    val flavorBody = body.substring(open + 1, j.coerceAtMost(body.length))
    val isDefault = Regex("""\bisDefault\b\s*(?:=\s*true\b|\.set\(\s*true\s*\))""")
      .containsMatchIn(flavorBody)
    // The identifier-before-`{` alternative can also catch a non-flavor block such as `dimension`
    // config; skip known non-flavor DSL names.
    if (name !in NON_FLAVOR_DSL_NAMES) {
      flavors.add(ProductFlavorDecl(name, isDefault))
    }
    scan = (j + 1).coerceAtLeast(m.range.last + 1)
  }
  return flavors
}

/**
 * DSL identifiers that can appear as `name { … }` inside `productFlavors { }` but are not flavors, so the
 * bare-identifier branch of the flavor scan skips them.
 */
private val NON_FLAVOR_DSL_NAMES: Set<String> =
  setOf("all", "configureEach", "matchingFallbacks", "productFlavors")

/**
 * Pure scan of an AGP `buildTypes { }` block for the declared build-type names.
 *
 * AGP *always* implies `debug` and `release` even when not explicitly declared
 * (so they're always included), plus any user-declared extra build type
 * (`create("benchmark")`, bare `staging { }`, …). Brace-matched, same shape as
 * [parseProductFlavors]. Only the first `buildTypes { }` block is scanned.
 * Returns the lowercase build-type names; never empty (always ≥ debug/release).
 */
internal fun parseBuildTypes(buildScriptText: String): List<String> {
  val implicit = listOf("debug", "release")
  val btIdx = Regex("""\bbuildTypes\s*\{""").find(buildScriptText)?.range?.last
    ?: return implicit
  var depth = 1
  var i = btIdx + 1
  val n = buildScriptText.length
  while (i < n && depth > 0) {
    when (buildScriptText[i]) {
      '{' -> depth++
      '}' -> depth--
    }
    if (depth == 0) break
    i++
  }
  val body = buildScriptText.substring(btIdx + 1, i.coerceAtMost(n))
  val names = LinkedHashSet(implicit)
  // `create("benchmark") {`, `getByName("debug") {`, or bare `staging {`.
  val declRe = Regex(
    """(?:(?:create|getByName)\s*\(\s*["']([A-Za-z][\w]*)["']\s*\)|""" +
      """(?<![\w.])([A-Za-z][\w]*))\s*\{""",
  )
  var scan = 0
  while (scan < body.length) {
    val m = declRe.find(body, scan) ?: break
    val name = m.groupValues[1].ifEmpty { m.groupValues[2] }
    val open = m.range.last
    var d = 1
    var j = open + 1
    while (j < body.length && d > 0) {
      when (body[j]) {
        '{' -> d++
        '}' -> d--
      }
      if (d == 0) break
      j++
    }
    if (name !in NON_BUILD_TYPE_DSL_NAMES) names.add(name)
    scan = (j + 1).coerceAtLeast(m.range.last + 1)
  }
  return names.toList()
}

/** DSL identifiers inside `buildTypes { }` that are not build types. */
private val NON_BUILD_TYPE_DSL_NAMES: Set<String> =
  setOf("all", "configureEach", "matchingFallbacks", "buildTypes", "initWith")

/**
 * The module's real AGP variant set as `hotReload` task suffixes
 * (`<FlavorCap><BuildTypeCap>` when flavored, else `<BuildTypeCap>`), built from
 * the parsed [flavors] × [buildTypes]. When no flavors, the variant suffix is
 * just the build type. [defaultBuildTypeCap] is unused here but kept for call
 * symmetry. Order is flavor-major, build-type-minor (deterministic).
 */
internal fun enumerateVariants(
  flavors: List<ProductFlavorDecl>,
  buildTypes: List<String>,
  @Suppress("UNUSED_PARAMETER") defaultBuildTypeCap: String,
): List<String> {
  val bts = buildTypes.ifEmpty { listOf("debug", "release") }
  return if (flavors.isEmpty()) {
    bts.map { it.replaceFirstChar { c -> c.uppercase() } }
  } else {
    flavors.flatMap { f ->
      bts.map { bt ->
        f.name.replaceFirstChar { it.uppercase() } + bt.replaceFirstChar { it.uppercase() }
      }
    }
  }
}

/**
 * Resolves the user's raw [explicit] `buildVariant` against the module's real [variants] (suffixes from
 * [enumerateVariants]) to a concrete task suffix, in priority order:
 *
 *  1. Exact case-insensitive match: that variant, case-corrected (`devrelease` → `DevRelease`).
 *  2. A flavor name, build-type name or prefix matching exactly one variant: that variant (`prod` →
 *     `ProdDebug` when only `prodDebug` exists).
 *  3. Several matches differing only by build type (`dev` → {DevDebug, DevRelease}): the Debug one, since
 *     hot reload is a debug workflow.
 *  4. A bare build type on a flavored module (`debug`): `<defaultOrSoleFlavor><BuildType>`, ambiguous
 *     when two or more flavors exist and none is `isDefault`.
 *  5. Otherwise [HotReloadTaskSuffix.Ambiguous] naming the real candidates and the Settings path, never an
 *     invalid Gradle invocation.
 */
internal fun resolveExplicitVariant(
  explicit: String,
  variants: List<String>,
  flavors: List<ProductFlavorDecl>,
  buildTypes: List<String>,
  defaultBuildTypeCap: String,
  modulePath: String,
): HotReloadTaskSuffix {
  fun ambiguous(): HotReloadTaskSuffix.Ambiguous {
    val candidates = variants.joinToString(", ") { it.replaceFirstChar { c -> c.lowercase() } }
    val example = variants.firstOrNull { it.endsWith("Debug") }?.replaceFirstChar { it.lowercase() }
      ?: variants.first().replaceFirstChar { it.lowercase() }
    return HotReloadTaskSuffix.Ambiguous(
      "build variant '$explicit' is incomplete for '$modulePath' — available " +
        "variants: $candidates. Set Settings ▸ Tools ▸ Compose HotSwan ▸ " +
        "'Build variant' to a full <flavor><BuildType> name (e.g. '$example'), " +
        "or clear it to auto-detect.",
    )
  }

  // 1. Exact (case-insensitive) match → the real, case-correct variant.
  variants.firstOrNull { it.equals(explicit, ignoreCase = true) }
    ?.let { return HotReloadTaskSuffix.Resolved(it) }

  // 4. Bare build type (debug/release/…): combine with the default/sole flavor.
  if (buildTypes.any { it.equals(explicit, ignoreCase = true) }) {
    val btCap = buildTypes.first { it.equals(explicit, ignoreCase = true) }
      .replaceFirstChar { it.uppercase() }
    if (flavors.isEmpty()) return HotReloadTaskSuffix.Resolved(btCap)
    val chosen = when {
      flavors.size == 1 -> flavors.first().name
      else -> flavors.firstOrNull { it.isDefault }?.name
    } ?: return ambiguous()
    return HotReloadTaskSuffix.Resolved(chosen.replaceFirstChar { it.uppercase() } + btCap)
  }

  // 2/3. Prefix / flavor match. The explicit string identifies a flavor (or any
  //      unambiguous prefix). Collect variants whose suffix starts with it.
  val starts = variants.filter { it.startsWith(explicit, ignoreCase = true) }
  when {
    starts.size == 1 -> return HotReloadTaskSuffix.Resolved(starts.first())
    starts.size > 1 -> {
      // Several matches → prefer the Debug build type (dev → devDebug).
      starts.firstOrNull { it.endsWith("Debug", ignoreCase = true) }
        ?.let { return HotReloadTaskSuffix.Resolved(it) }
      // Multiple non-Debug matches differing by more than build type → ambiguous.
      return ambiguous()
    }
  }

  // 5. Unresolvable: an actionable error naming the real candidates and the Settings path.
  return ambiguous()
}

/**
 * Parses the candidate task names out of Gradle's ambiguous-task failure.
 *
 * A flavored application module can declare its `productFlavors {}` only inside a precompiled convention
 * plugin, leaving no literal `productFlavors {}` text for [parseProductFlavors].
 * [resolveHotReloadTaskSuffix] then returns `Debug` and Gradle cannot disambiguate `:app:hotReloadDebug`.
 * The IDE cannot run Gradle on every keystroke to enumerate flavors, but Gradle's failure contains the
 * authoritative candidate list.
 *
 * Handles Gradle's phrasing, which varies slightly across versions:
 * ```
 * > Cannot locate tasks that match ':app:hotReloadDebug' as task
 *   'hotReloadDebug' is ambiguous in project ':app'. Candidates are:
 *   'hotReloadDemoDebug', 'hotReloadProdDebug'.
 * ```
 * Returns the bare task names (`hotReloadDemoDebug`, `hotReloadProdDebug`), de-duplicated in order, or an
 * empty list when the output is not an ambiguous-hotReload failure (never a false recovery).
 */
internal fun parseAmbiguousHotReloadCandidates(output: String): List<String> {
  // Anchor on the ambiguity sentence so we don't scoop up `hotReload`-looking
  // tokens from unrelated log lines. Tolerate the `'<name>' is ambiguous`
  // wording with or without the leading `Cannot locate tasks`.
  if (!output.contains("is ambiguous")) return emptyList()
  // Only recover for an ambiguous hotReload task, never some other ambiguous-task failure.
  val ambiguousTask = Regex("task '(hotReload[A-Za-z0-9]*)' is ambiguous")
    .find(output)?.groupValues?.get(1)
    ?: return emptyList()
  // `Candidates are: 'a', 'b', 'c'.`: capture up to the terminating period, then pull each single-quoted
  // token. The candidate list may wrap across lines.
  val listBody = Regex("Candidates are:\\s*(.+?)\\.\\s*(?:\\n|\\r|$)", RegexOption.DOT_MATCHES_ALL)
    .find(output)?.groupValues?.get(1)
    ?: return emptyList()
  val names = Regex("'(hotReload[A-Za-z0-9]+)'")
    .findAll(listBody)
    .map { it.groupValues[1] }
    .toList()
  // Defensive: keep only names that are *more specific* than the ambiguous
  // stem (they always are in real Gradle output, but never echo the stem).
  return names.filter { it != ambiguousTask }.distinct()
}

/**
 * Picks the ambiguous candidate that matches the app running on the device, by intersecting each
 * candidate's flavor words with the foreground app's `applicationId`.
 *
 * @param candidates bare task names from [parseAmbiguousHotReloadCandidates].
 * @param runningApplicationId the foreground app's package on the device (e.g.
 *   `com.example.app.demo.debug`).
 * @param desiredBuildTypeCap the build type hot reload targets, capitalized (`Debug`, or `Release` if
 *   overridden).
 * @return the single best-matching task name, or `null` when there is no unique winner with a score of at
 *   least 1; the caller then shows an actionable error rather than risk the wrong variant.
 *
 * For each candidate: strip `hotReload` (`DemoDebug`), strip a trailing build-type token (`Debug`,
 * `Release` or [desiredBuildTypeCap], which must equal [desiredBuildTypeCap]) to get the flavor portion
 * (`Demo`), and camelCase-split it (`DemoFree` → `Demo`, `Free`). The score is the number of flavor words
 * contained (case-insensitively) in [runningApplicationId].
 */
internal fun pickCandidateForRunningApp(
  candidates: List<String>,
  runningApplicationId: String,
  desiredBuildTypeCap: String,
): String? {
  if (candidates.isEmpty() || runningApplicationId.isBlank()) return null
  val appIdLower = runningApplicationId.lowercase()
  val buildTypeTokens = linkedSetOf("Debug", "Release", desiredBuildTypeCap)
    .map { it.replaceFirstChar { c -> c.uppercase() } }

  data class Scored(val task: String, val score: Int)

  val scored = candidates.mapNotNull { task ->
    val variant = task.removePrefix("hotReload")
    if (variant.isEmpty()) return@mapNotNull null
    // Strip a trailing build-type token; it must be the build type hot reload targets (never reload a
    // `Release` variant while the user is debugging).
    val matchedBt = buildTypeTokens.firstOrNull { variant.endsWith(it, ignoreCase = true) }
      ?: return@mapNotNull null
    if (!matchedBt.equals(desiredBuildTypeCap, ignoreCase = true)) return@mapNotNull null
    val flavorPortion = variant.dropLast(matchedBt.length)
    if (flavorPortion.isEmpty()) {
      // No flavor at all (e.g. plain `hotReloadDebug` shouldn't appear in an
      // ambiguous list, but be safe): nothing to match → score 0.
      return@mapNotNull Scored(task, 0)
    }
    // camelCase-split: each new word starts at an uppercase letter.
    val words = Regex("[A-Z][a-z0-9]*").findAll(flavorPortion).map { it.value }.toList()
      .ifEmpty { listOf(flavorPortion) }
    val score = words.count { appIdLower.contains(it.lowercase()) }
    Scored(task, score)
  }
  val best = scored.maxByOrNull { it.score } ?: return null
  if (best.score < 1) return null
  // Require a unique highest scorer: a tie means we cannot be sure.
  if (scored.count { it.score == best.score } != 1) return null
  return best.task
}

/**
 * One AGP output listing as `applicationId` to `variantName`, or `null` if the file does not state both
 * under a schema we recognise. AGP writes it next to every packaged variant:
 *
 * ```json
 * { "version": 3, "artifactType": { "type": "APK", "kind": "Directory" },
 *   "applicationId": "com.example.app.demo.debug",
 *   "variantName": "demoDebug", "elements": [ … ] }
 * ```
 *
 * It is ground truth AGP computed, and the pairing cannot be derived by a naming rule: one flavor may add
 * an `applicationIdSuffix` while another does not.
 *
 * Three anchored regexes rather than a JSON parser: `:plugin` ships no JSON library (kotlinx-serialization
 * clashes with the IntelliJ platform's copy), the fields are top-level scalars in a `"version": 3`
 * contract, and every failure is a `null`, a decline rather than a wrong answer. The keys cannot collide:
 * `"versionCode"` / `"versionName"` inside `elements` never match `"version"` (the closing quote is part
 * of the pattern), and `applicationId` / `variantName` appear nowhere else in the schema. Any other
 * `version` is refused, since a future schema may move or redefine these keys.
 */
internal fun parseAgpOutputListing(json: String): Pair<String, String>? {
  val version = Regex("\"version\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toIntOrNull()
  if (version != 3) return null
  fun field(key: String): String =
    Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)?.trim().orEmpty()
  val applicationId = field("applicationId")
  val variantName = field("variantName")
  if (applicationId.isBlank() || variantName.isBlank()) return null
  return applicationId to variantName
}

/**
 * The `hotReload<Variant>` suffix, known before Gradle runs, from files AGP and HotSwan already wrote plus
 * the device. When flavors are declared in a convention plugin the text scan sees none, and asking Gradle
 * for `:app:hotReloadDebug` costs a full configuration phase before it answers "ambiguous"; the right name
 * up front also lets the session's first build use the configuration cache.
 *
 *  1. M = `applicationId → variantName` over [outputListings]. An applicationId listed with different
 *     variantNames is dropped: the device cannot tell those flavors apart.
 *  2. I = [instrumentedVariants] (subdirectories of `build/hotswan-v2/interp/`).
 *  3. C = M ∩ I, so a stale listing never names a task that does not exist.
 *  4. Empty C: `null` (decline; the caller uses the text scan).
 *  5. Exactly one candidate applicationId running ([runningApplicationIds]): its variant.
 *  6. A single candidate needs no device, but only if the enumeration was complete.
 *  7. Otherwise `null`, never an early "set Build Variant" error, which a stale `build/outputs` would turn
 *     into a refused reload that would have worked.
 *
 * Step 6 requires completeness because a lost listing shrinks `|C|`: with two flavors and one listing
 * unreadable, an ungated step 6 would pick the other flavor without asking the device. Loss is an
 * unreadable or capped enumeration ([enumerationComplete]), an unparseable listing, a self-contradicting
 * applicationId, or an instrumented variant with no listing (`I ⊄ M.values`). Variants outside `interp/`
 * are not a loss. The complete single-candidate check runs before step 5: same answer, one spawn fewer.
 *
 * @param outputListings bodies of every `output-metadata.json` under the app module's `build/outputs/`
 *   (not `build/intermediates/`, where libraries write their own namespace as `applicationId`).
 * @param instrumentedVariants directory names under `build/hotswan-v2/interp/`.
 * @param enumerationComplete `false` when the caller's file list is partial; withholds step 6.
 * @param runningApplicationIds candidate applicationIds to those with a live process on the target
 *   devices; consulted at most once, and only when the answer depends on it.
 * @return the capitalized suffix (`"DemoDebug"`) as [HotReloadService.run] composes it, or `null`.
 */
internal fun resolveVariantFromDeviceAndDisk(
  outputListings: List<String>,
  instrumentedVariants: Collection<String>,
  enumerationComplete: Boolean,
  runningApplicationIds: (Set<String>) -> Set<String>,
): String? {
  // 1. M, with self-contradicting applicationIds dropped rather than arbitrated.
  var complete = enumerationComplete
  val byApplicationId = LinkedHashMap<String, String>()
  val contradicted = LinkedHashSet<String>()
  for (body in outputListings) {
    val pair = parseAgpOutputListing(body)
    if (pair == null) {
      complete = false
      continue
    }
    val (applicationId, variantName) = pair
    val previous = byApplicationId.put(applicationId, variantName)
    if (previous != null && previous != variantName) contradicted += applicationId
  }
  if (contradicted.isNotEmpty()) complete = false
  contradicted.forEach { byApplicationId.remove(it) }

  // 2 + 3. C = M ∩ I.
  val instrumented = instrumentedVariants.toSet()
  val candidates = byApplicationId.filterValues { it in instrumented }
  // An instrumented variant that no listing accounts for means a listing is missing; see the KDoc.
  if (instrumented.any { it !in byApplicationId.values }) complete = false

  // 4.
  if (candidates.isEmpty()) return null
  // 6, checked first (see the KDoc): the same answer, one spawn fewer per save, never over a partial set.
  if (complete && candidates.size == 1) return capitalizeVariantName(candidates.values.first())
  // 5.
  val running = runningApplicationIds(candidates.keys).filter { it in candidates.keys }
  if (running.size == 1) return capitalizeVariantName(candidates.getValue(running.first()))
  // 7.
  return null
}

/**
 * AGP's `variantName` (`demoDebug`) → the `hotReload` task's suffix (`DemoDebug`), i.e. exactly the
 * transform [HotReloadService.run] applies when it composes `"$modulePath:hotReload${suffix}"`.
 */
internal fun capitalizeVariantName(variantName: String): String =
  variantName.replaceFirstChar { it.uppercase() }

/**
 * The key [HotReloadService.rejectedProbeSuffixes] stores: a module path and a suffix, never either alone.
 * Suppressing the module would disable the probe there for the session, including for the answer a
 * relaunch of the other flavor would make correct; suppressing the suffix globally would disable it for a
 * sibling module that builds a variant of the same name. `\u0000` cannot occur in a Gradle path or an AGP
 * variant name, so distinct pairs never collide.
 */
internal fun rejectedProbeKey(modulePath: String, suffix: String): String = "$modulePath\u0000$suffix"

/**
 * `true` if [buildScriptText] belongs to a module using AGP-KMP's
 * `com.android.kotlin.multiplatform.library` plugin (the `androidLibrary { }` shape inside a
 * `kotlinMultiplatform` block), detected by the plugin id or the `libs.plugins.androidMultiplatformLibrary`
 * alias. [resolveHotReloadTaskSuffix] then picks `hotReloadMain` over `hotReload<Variant>`.
 *
 * Pure, over text the caller already read, so a save reads each build script once. Empty text gives
 * `false`, and the caller falls back to the classic `hotReload<Variant>` convention.
 */
internal fun scriptIsAgpKmpLibrary(buildScriptText: String): Boolean =
  buildScriptText.contains("com.android.kotlin.multiplatform.library") ||
    // A catalog key in kebab case (`android-kotlin-multiplatform-library`) becomes a dotted accessor, a camelCase one
    // stays joined; both end in the library word.
    Regex("""alias\(\s*libs\.plugins\.[\w.-]*[Mm]ultiplatform[._-]?[Ll]ibrary\b""")
      .containsMatchIn(buildScriptText)

/**
 * The disk half of the pre-Gradle probe for one module directory: the two directory reads, then
 * [resolveVariantFromDeviceAndDisk]. Takes a plain [File] and the running-app oracle, so the glob that
 * decides which files count can be tested against a real or synthetic tree without an IDE or a device;
 * [HotReloadService.probeVariantSuffix] supplies both.
 *
 * Only `build/outputs/`, never `build/intermediates/`, as a correctness boundary: every AGP library writes
 * `output-metadata.json` files under `build/intermediates/aapt_friendly_merged_manifests/<variant>/…` with
 * its own namespace as `applicationId`, valid but describing a package no device runs. A library's
 * `build/outputs/` is not necessarily empty either (assembling androidTest writes a listing with
 * `variantName` `debugAndroidTest`), but the `interp/` intersection rejects that, since HotSwan never
 * instrumented that variant.
 *
 * The completeness flag passed on is an answer input: an unreadable file or a list truncated at
 * [AGP_OUTPUT_LISTING_MAX_FILES] shrinks the candidate set just as a missing variant would (see
 * [resolveVariantFromDeviceAndDisk]), so the cap is probed at `+ 1` to make hitting it observable.
 */
internal fun probeVariantSuffixIn(
  moduleDir: File,
  runningApplicationIds: (Set<String>) -> Set<String>,
): String? {
  val outputsDir = File(moduleDir, "build/outputs")
  if (!outputsDir.isDirectory) return null
  val files = outputsDir.walkTopDown()
    .maxDepth(AGP_OUTPUT_LISTING_MAX_DEPTH)
    .filter { it.isFile && it.name == AGP_OUTPUT_LISTING_NAME }
    .take(AGP_OUTPUT_LISTING_MAX_FILES + 1)
    .toList()
  val truncated = files.size > AGP_OUTPUT_LISTING_MAX_FILES
  val bodies = files.take(AGP_OUTPUT_LISTING_MAX_FILES).map { runCatching { it.readText() }.getOrNull() }
  val listings = bodies.filterNotNull()
  if (listings.isEmpty()) return null
  val instrumented = File(moduleDir, "build/hotswan-v2/interp")
    .listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
  if (instrumented.isEmpty()) return null
  return resolveVariantFromDeviceAndDisk(
    outputListings = listings,
    instrumentedVariants = instrumented,
    enumerationComplete = !truncated && bodies.none { it == null },
    runningApplicationIds = runningApplicationIds,
  )
}

/**
 * `true` when [applicationId] has at least one live process on [serial], via
 * `adb [-s <serial>] shell pidof`: the probe's single device primitive.
 *
 * Waits before reading: reading first (as [HotReloadService.detectForegroundPackageOn] does) blocks forever
 * on a wedged adb, acceptable on a once-per-failure recovery path but not on every save. `pidof` writes a
 * few bytes, well inside the pipe buffer, so waiting first cannot deadlock.
 *
 * Requires both a zero exit and a numeric token: with `redirectErrorStream(true)`,
 * `error: device 'emulator-5554' not found` arrives on the same stream as the PIDs, and "non-empty output"
 * would read a dead device as a running app.
 */
internal fun androidProcessIsAlive(adb: String, serial: String?, applicationId: String): Boolean = try {
  val cmd = buildList {
    add(adb)
    if (serial != null) { add("-s"); add(serial) }
    add("shell"); add("pidof"); add(applicationId)
  }
  val p = ProcessBuilder(com.skydoves.compose.hotswan.device.AdbShell.quoted(cmd)).redirectErrorStream(true).start()
  if (!p.waitFor(PIDOF_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
    p.destroyForcibly()
    false
  } else {
    val out = p.inputStream.bufferedReader().readText()
    p.exitValue() == 0 && out.trim().split(Regex("\\s+")).any { it.toIntOrNull() != null }
  }
} catch (_: Exception) {
  false
}

/**
 * The Android serials in a tool-window device selection: the Desktop pseudo-device and `iossim:` UDIDs
 * removed, by the same predicate [planReloadTargets] uses for `includeAndroid`. The pre-Gradle probe asks
 * `pidof` only on devices HotSwan will push to, so an iOS UDID never becomes an `adb -s iossim:…` call.
 */
internal fun androidSerialsIn(selectedSerials: Collection<String>): List<String> =
  selectedSerials.map { it.trim() }.filter {
    it.isNotBlank() && !it.equals(DESKTOP_DEVICE_SERIAL, ignoreCase = true) && !it.startsWith(IOS_SERIAL_PREFIX)
  }

/**
 * The real Android devices a reload forwards to, in push order; only index 0 is actually reloaded. The
 * order and membership are the ones [HotReloadService.adbForward] walks (`getSelectedSerials()` ∩
 * `adb devices`), so `discoveredDevicePorts[0]` (the endpoint [primaryAndroidEndpoint] hands the push) and
 * the exported `ANDROID_SERIAL` both name this list's first element, and [singleAndroidTargetNotice] can
 * name the reloaded device by construction.
 */
internal fun androidReloadTargets(
  selectedSerials: Collection<String>,
  connectedAndroidSerials: Collection<String>,
): List<String> {
  val online = connectedAndroidSerials.mapTo(HashSet()) { it.trim() }
  return androidSerialsIn(selectedSerials).filter { it in online }.distinct()
}

/**
 * Tells the user that HotSwan reloads exactly one Android device per save. Every selected device derives
 * the same host port (`androidLocalForwardPort(devicePort, deviceSlot = 0)`; no caller passes a slot), so
 * each `adb forward` rebinds the previous one, [primaryAndroidEndpoint] uses
 * `discoveredDevicePorts.first()`, and one Gradle child runs with one `ANDROID_SERIAL`. Without this
 * notice the other devices would silently keep their installed code.
 *
 * A notice, never a refusal: reloading one device is correct, only silence would be wrong. It names the
 * device that was reloaded and those that were not, and says Desktop and iOS simulators are unaffected
 * (they all reload in the same save). `null` for zero or one Android target, which covers ordinary,
 * Desktop-only and iOS-only sessions.
 */
internal fun singleAndroidTargetNotice(androidReloadTargets: List<String>): String? {
  if (androidReloadTargets.size < 2) return null
  val reloaded = androidReloadTargets.first()
  val notReloaded = androidReloadTargets.drop(1).joinToString(", ")
  return "Android hot reload reaches ONE device per save — $reloaded gets it. NOT reloaded: " +
    "$notReloaded — each keeps running the code it was last installed with. (Desktop and every " +
    "selected iOS simulator DO reload together in the same save; only Android is single-device.) " +
    "To move the reload, un-tick the others in HotSwan's device popup, or put the one you want " +
    "FIRST in Settings → Tools → Compose HotSwan → Device Serials."
}

/**
 * Parses the foreground app package out of `adb shell dumpsys` output, for
 * [HotReloadService.detectForegroundPackage]. Both `dumpsys activity activities` and `dumpsys window`
 * embed the focused component as `<package>/<activity>`; the lines Android uses for the resumed or focused
 * app are scanned in priority order and the package before the `/` is returned, or `null`.
 *
 * Recognised line markers (any one suffices):
 *  - `topResumedActivity=` / `mResumedActivity=` / `ResumedActivity:` (activity manager)
 *  - `mCurrentFocus=` / `mFocusedApp=` (window manager)
 *
 * Component shape, e.g. `mCurrentFocus=Window{... com.example.app/com.example.app.MainActivity}`.
 */
internal fun parseForegroundPackage(dumpsysOutput: String?): String? {
  if (dumpsysOutput.isNullOrBlank()) return null
  val markers = listOf(
    "topResumedActivity=", "mResumedActivity=", "ResumedActivity:",
    "mCurrentFocus=", "mFocusedApp=",
  )
  // `<pkg>/<activity>`: pkg is a dotted Java identifier; the activity may be relative (leading dot) or
  // fully qualified.
  val component = Regex("([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)/[A-Za-z0-9_.\$]+")
  for (marker in markers) {
    for (line in dumpsysOutput.lineSequence()) {
      if (!line.contains(marker)) continue
      val after = line.substringAfter(marker)
      component.find(after)?.let { return it.groupValues[1] }
    }
  }
  return null
}

// Pure decision and parse helpers for the multi-leg reload path. [HotReloadService] keeps only the
// side-effecting shell (spawn, drain, adb, logging); every rule that can be wrong is decided here, where a
// unit test can pin it.

/**
 * The outcome markers `HotReloadTask` prints: the only contract between the Gradle side and this parser.
 * Mirrors `HotReloadTask.HotReloadMarkers` (`:plugin` cannot depend on the Gradle plugin module, so the
 * strings are duplicated and pinned by tests on both sides). All are logged at `logger.quiet`, which
 * survives the `-q` the IDE passes; a marker demoted to `warn` would become invisible. Each prefix is a
 * named constant so a Gradle-side rename is a one-line change here.
 */
internal object HotReloadOutcomeMarkers {
  /** Success: `hotReload: applied` with `reloadedCount=<N>`, one per leg or module that pushed. */
  const val APPLIED: String = "hotReload: applied — reloadedCount="

  /** The push reached the server but every class was skipped, so the edit did not take effect. */
  const val NOTHING_APPLIED: String = "hotReload: nothing-applied — "

  /** Applied, but some classes were skipped: still a success; those classes need a reinstall. */
  const val PARTIAL: String = "hotReload: partial — "

  /** Benign: this leg had no rewritten classes to push (a comment-only edit, an unrelated module). */
  const val NO_CLASSES: String = "hotReload: no-classes — "

  /** Version skew: the server answered something the task doesn't understand (exit stays 0). */
  const val UNRECOGNIZED: String = "hotReload: unrecognized server response: "

  /** Gradle's own per-task failure line, printed even under `-q`; names the leg that failed. */
  const val EXECUTION_FAILED: String = "Execution failed for task '"

  /**
   * The marker-family capability handshake, printed once per task execution at `quiet`. It is the only
   * proof that the Gradle plugin emits the whole family above, which licenses the strict "exit 0 with no
   * marker is not green" rule in [parseReloadOutcome].
   *
   * Users pin the Gradle plugin per project and update the IDE plugin separately, so a new IDE often talks
   * to an older Gradle plugin. Older plugins log their benign "nothing to push" outcome at `logger.warn`,
   * which `-q` drops (and one path prints nothing), so without this line the parser keeps the lenient
   * legacy behaviour; otherwise every comment-only save on those versions would turn red.
   *
   * The number is a capability generation, not the plugin version: a later `markers=2` is a superset and
   * still counts (see [parseReloadSignals]).
   */
  const val CAPABILITY: String = "hotReload: markers=1"

  /** Generation-agnostic prefix of [CAPABILITY], used to keep the handshake out of the user's log. */
  const val CAPABILITY_PREFIX: String = "hotReload: markers="

  // ASCII-only match anchors. Every marker above contains an em dash (U+2014); if the Gradle stdout is not
  // decoded as UTF-8, or Gradle could not encode the dash and wrote `?`, a regex on the full constant would
  // stop matching and the strict rule would turn every reload red. Detection therefore anchors on the
  // ASCII head and strips the separator afterwards with [stripMarkerSeparator]. Separate literal constants,
  // so both halves of the contract are pinned by `DesktopMarkerContractTest`.

  /** ASCII head of [APPLIED]; the count comes from the (also ASCII) `reloadedCount=<N>` tail. */
  const val APPLIED_HEAD: String = "hotReload: applied"

  /** ASCII head of [NOTHING_APPLIED]. */
  const val NOTHING_APPLIED_HEAD: String = "hotReload: nothing-applied"

  /** ASCII head of [PARTIAL]. */
  const val PARTIAL_HEAD: String = "hotReload: partial"

  /** ASCII head of [NO_CLASSES]. */
  const val NO_CLASSES_HEAD: String = "hotReload: no-classes"

  /**
   * The clause that makes a benign `no-classes` something the IDE must not summarise as "the app is
   * unchanged": the gather came out empty because classes this app process already refused were thinned
   * out, so those classes are not in the app. Duplicated from `HotReloadTask.noClassesAlreadyDelivered` (in
   * a Gradle plugin this plugin cannot depend on) and pinned on both sides against the other file.
   */
  const val NO_CLASSES_REFUSAL_PHRASE: String = "are unchanged since this app process refused them"

  /**
   * The clause a `no-classes` line carries when the build skipped Android modules Gradle configured before the module
   * HotSwan is applied to: an edit there compiled but never reaches the app. Duplicated from
   * `LateModulesNote.LATE_MODULES_PHRASE` and pinned against that file.
   */
  const val LATE_MODULES_PHRASE: String = "hot reload is OFF for"

  /**
   * The pusher refused to send classes it meant to send, named by source file: `-Dhotswan.only` filtered
   * them, their `.class` could not be parsed, or a duplicate in another push dir shadowed them. The other
   * markers describe what the app did with what it received and cannot see an edit dropped before
   * sending.
   *
   * Folded into the existing `partial` channel by [parseReloadOutcome], like a mixed `nothing-applied`:
   * `ok` stays true (classes were applied), the count is kept, and the outcome is amber. Purely additive,
   * so no capability bump: an old IDE echoes the line, and an old Gradle plugin never prints it.
   */
  const val WITHHELD: String = "hotReload: withheld — "

  /** ASCII head of [WITHHELD]. */
  const val WITHHELD_HEAD: String = "hotReload: withheld"

  /**
   * The pusher names the source files it is delivering. Informational, not a parsed outcome; it reaches
   * the user through the tool window's `startsWith("hotReload")` echo and must never affect
   * [parseReloadOutcome]. Pinned here (and by `DesktopMarkerContractTest`) so it cannot collide with
   * a real marker head.
   */
  const val DELIVERING_HEAD: String = "hotReload: delivering"

  /**
   * A note from the Gradle plugin about this reload, not an outcome (`HotReloadMarkers.NOTE`): for example a module
   * whose changes cannot reach the reload. Echoed like [DELIVERING_HEAD], amber by contract, never parsed into a
   * verdict.
   */
  const val NOTE_HEAD: String = "hotReload: note"

  /**
   * The app's composition threw while re-composing this reload, so the edit is not on screen. The other
   * markers are decided at swap time; this one comes from a second round trip after the settle and
   * reports the one case where the green above it is wrong: classes registered, reply `Ok`, and Compose
   * caught a throwable while re-composing them.
   *
   * Folded into the amber `partial` channel by [parseReloadOutcome], like [WITHHELD]: `ok` stays true (the
   * classes were applied; inverting it would misreport the reload and stop `HotSwanService` from
   * re-anchoring the literal fast path's baseline), and the message carries `partial:`.
   *
   * The unproven case (older runtime, backgrounded app, timeout) prints `hotReload: render-unconfirmed`,
   * which has no head here and so cannot change the outcome. No capability bump, as for [WITHHELD].
   */
  const val NOT_RENDERED: String = "hotReload: not-rendered — "

  /** ASCII head of [NOT_RENDERED]. */
  const val NOT_RENDERED_HEAD: String = "hotReload: not-rendered"

  /**
   * Two non-outcome heads, for rendering only and never for [parseReloadSignals]. Both lines reach the
   * tool window through the `startsWith("hotReload")` echo, and [classifyLogColor] must not guess their
   * colour from the prose: the success line ends `0 caught error(s)`, and `\berror\b` matches `error(`.
   * Their severity is known when the pusher constructs them.
   *
   * Kept out of [ReloadSignals.anyMarker] and every `messagesAfter(...)` call: `rendered` accompanies a
   * real `applied` marker and `render-unconfirmed` means unproven, so neither may change a verdict.
   */
  const val RENDERED_HEAD: String = "hotReload: rendered"

  /** See [RENDERED_HEAD]. The unproven shape: neutral, never a failure and never a success. */
  const val RENDER_UNCONFIRMED_HEAD: String = "hotReload: render-unconfirmed"
}

/**
 * Strips the separator between a marker's ASCII head and its message, whatever a charset round-trip
 * turned the em dash into. Only known spellings are removed (the em dash, an en dash or hyphen, the `?`
 * Gradle writes when its stdout charset cannot encode U+2014, the U+FFFD a UTF-8 decoder yields for a lone
 * 0x97, and the classic three-character mojibake). A blanket "trim leading punctuation" would eat message
 * content (`unrecognized server response: {"kind":…}` starts with `{"`), so the set stays explicit and
 * longest-first.
 */
internal fun stripMarkerSeparator(afterHead: String): String {
  val trimmed = afterHead.trim()
  for (separator in MARKER_SEPARATOR_SPELLINGS) {
    if (trimmed.startsWith(separator)) return trimmed.removePrefix(separator).trim()
  }
  return trimmed
}

/**
 * Longest first, so a three-character mojibake is never shortened to its first character. Also matched by
 * [rewriteLegacyGradleRefusal].
 */
internal val MARKER_SEPARATOR_SPELLINGS: List<String> = listOf(
  "â€”", // the emitted UTF-8 bytes E2 80 94 decoded as windows-1252
  "\u00e2\u0080\u0094", // the same bytes decoded as ISO-8859-1 (2 are control chars)
  "—", // the real separator (what a correct UTF-8 decode yields)
  "–", // en dash, in case the Gradle-side copy ever softens
  "\uFFFD", // the replacement char a UTF-8 decoder yields for a lone cp1252 0x97
  "-",
  "?", // what Gradle writes when its own stdout charset cannot encode U+2014
)

/** Every outcome signal found in one (possibly multi-leg) Gradle stdout. See [parseReloadSignals]. */
internal data class ReloadSignals(
  /** One entry per [HotReloadOutcomeMarkers.APPLIED] marker, in output order. */
  val appliedCounts: List<Int>,
  val nothingApplied: List<String>,
  val partial: List<String>,
  val noClasses: List<String>,
  val unrecognized: List<String>,
  /** Gradle task paths from `Execution failed for task ':a:b'`: which leg died, under `--continue`. */
  val failedTasks: List<String>,
  /**
   * The producing Gradle plugin announced [HotReloadOutcomeMarkers.CAPABILITY], i.e. it emits the full
   * marker family at `quiet`. Only then may "exit 0 and no marker" count as a failure.
   */
  val markersCapable: Boolean = false,
  /**
   * One entry per [HotReloadOutcomeMarkers.WITHHELD] line. Declared last and defaulted so existing
   * construction sites, including positional ones in tests, compile unchanged. Not part of [anyMarker]: it
   * always accompanies a real outcome marker, so counting it could only weaken the strict rule.
   */
  val withheld: List<String> = emptyList(),
  /**
   * One entry per [HotReloadOutcomeMarkers.NOT_RENDERED] line: the classes applied but the composition
   * threw while re-composing them. Defaulted and kept out of [anyMarker] for the same reasons as
   * [withheld] (it is only printed on the `applied` branch).
   */
  val notRendered: List<String> = emptyList(),
) {
  /**
   * The single number for a multi-leg reload: the maximum, never the sum. Each leg applies the same edit
   * to its own runtime, so a sum would report a 12-class edit on two legs as 24 classes.
   */
  val appliedClasses: Int get() = appliedCounts.maxOrNull() ?: 0

  /** At least one leg actually registered classes. */
  val anyApplied: Boolean get() = appliedCounts.any { it > 0 }

  /** Any outcome marker at all; its absence on a zero exit is the silent-green case (see [parseReloadOutcome]). */
  val anyMarker: Boolean
    get() = appliedCounts.isNotEmpty() || nothingApplied.isNotEmpty() || partial.isNotEmpty() ||
      noClasses.isNotEmpty() || unrecognized.isNotEmpty()
}

/**
 * Collects every occurrence of every marker, never just the first (see [parseReloadOutcome]). Matches
 * anchor on each marker's ASCII head so the parse does not depend on the stdout charset (the full
 * constants contain an em dash); the message after the head is recovered via [stripMarkerSeparator].
 */
internal fun parseReloadSignals(output: String): ReloadSignals {
  fun messagesAfter(asciiHead: String): List<String> =
    Regex(Regex.escape(asciiHead) + "([^\\n]*)").findAll(output)
      .map { stripMarkerSeparator(it.groupValues[1]) }
      .filter { it.isNotEmpty() }
      .toList()
  return ReloadSignals(
    // `hotReload: applied` … `reloadedCount=<N>`: both anchors are ASCII, so the separator is irrelevant.
    appliedCounts = Regex(
      Regex.escape(HotReloadOutcomeMarkers.APPLIED_HEAD) + """[^\n]*?reloadedCount=(\d+)""",
    ).findAll(output)
      .map { it.groupValues[1].toIntOrNull() ?: 0 }
      .toList(),
    nothingApplied = messagesAfter(HotReloadOutcomeMarkers.NOTHING_APPLIED_HEAD),
    partial = messagesAfter(HotReloadOutcomeMarkers.PARTIAL_HEAD),
    noClasses = messagesAfter(HotReloadOutcomeMarkers.NO_CLASSES_HEAD),
    unrecognized = messagesAfter(HotReloadOutcomeMarkers.UNRECOGNIZED),
    failedTasks = Regex(Regex.escape(HotReloadOutcomeMarkers.EXECUTION_FAILED) + "(:[^']+)'").findAll(output)
      .map { it.groupValues[1] }
      .distinct()
      .toList(),
    // The capability generation is a superset contract, so any generation of 1 or more licenses the
    // strict rule.
    markersCapable = Regex(Regex.escape(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) + """(\d+)""")
      .findAll(output)
      .any { (it.groupValues[1].toIntOrNull() ?: 0) >= 1 },
    // The pusher's own refusal signal, anchored on the ASCII head like every other marker.
    withheld = messagesAfter(HotReloadOutcomeMarkers.WITHHELD_HEAD),
    // The app's post-recompose verdict. Only the "threw" shape has a head; `render-unconfirmed` matches
    // nothing, so it cannot change any outcome.
    notRendered = messagesAfter(HotReloadOutcomeMarkers.NOT_RENDERED_HEAD),
  )
}

/**
 * The one place a reload's combined stdout becomes a [HotReloadService.Result]. Every occurrence of every
 * marker counts, so one leg never masks another, and applied counts take the maximum, never the sum.
 *
 *  - Non-zero exit, something applied: partial failure (`ok=false`, non-null count) naming the failed task.
 *  - Non-zero exit, nothing applied: `Result(false, null, why)`; the `null` count is what
 *    [HotReloadService.run]'s ambiguous-variant recovery keys on.
 *  - Exit 0, something applied: green with the maximum count. `partial`, a per-leg `nothing-applied`,
 *    `withheld` and `not-rendered` lines fold into the `partial:` channel: `ok` stays true (so the literal
 *    fast path re-anchors), while [ReloadOutcome.health] says `partial_reinstall` and [classifyLogColor]
 *    paints it amber.
 *  - Exit 0, only `nothing-applied`: the distinct `nothingApplied` outcome. Only `reloadedCount=0`, or only
 *    `no-classes` without a `withheld` line: green with count 0.
 *  - Exit 0, no marker at all: not green, but only when the Gradle plugin announced
 *    [HotReloadOutcomeMarkers.CAPABILITY] (`hotReload` is never up to date, so a capable plugin always
 *    prints a marker). Otherwise the legacy `Result(true, 0, "reloaded (0 class(es))")`, since older
 *    plugins log their benign outcome at `warn`, which `-q` drops.
 */
internal fun parseReloadOutcome(
  output: String,
  exit: Int,
  failureReason: String = resolveGradleFailureReason(output, exit),
): HotReloadService.Result {
  val signals = parseReloadSignals(output)
  val applied = signals.appliedClasses

  if (exit != 0) {
    if (!signals.anyApplied) return HotReloadService.Result(false, null, failureReason.trim())
    val which = if (signals.failedTasks.isEmpty()) "" else " (${signals.failedTasks.joinToString(", ")})"
    return HotReloadService.Result(
      ok = false,
      reloadedCount = applied,
      message = "partial reload — $applied class(es) applied, but a leg FAILED$which: ${failureReason.trim()}",
      partial = true,
    )
  }

  if (signals.anyApplied) {
    // Every kind of "part of your edit is not live" rides the same `partial:` channel, which the UI
    // renders as a warning (amber line, `partial_reinstall` health). The single-leg text for a server
    // `partial` message is unchanged.
    val partialNotes = buildList {
      if (signals.partial.isNotEmpty()) add(signals.partial.joinToString(" | "))
      if (signals.nothingApplied.isNotEmpty()) {
        add(
          "⚠ ${signals.nothingApplied.size} leg/module applied NOTHING (that part of the edit is NOT " +
            "live — reinstall it): " + signals.nothingApplied.joinToString(" | "),
        )
      }
      // Classes the pusher never sent: the one kind the device cannot report.
      if (signals.withheld.isNotEmpty()) {
        add("⚠ the pusher WITHHELD class(es) it meant to send: " + signals.withheld.joinToString(" | "))
      }
      // The composition threw while re-composing: a statement about the screen rather than the payload.
      // The unproven `render-unconfirmed` shape has no head and lands here empty.
      if (signals.notRendered.isNotEmpty()) {
        add(
          "⚠ the app's composition THREW while re-composing this reload, so your edit is NOT on " +
            "screen: " + signals.notRendered.joinToString(" | "),
        )
      }
    }
    val notes = if (partialNotes.isEmpty()) "" else " — partial: ${partialNotes.joinToString(" | ")}"
    return HotReloadService.Result(
      true, applied, "reloaded ($applied class(es))$notes", partial = partialNotes.isNotEmpty(),
    )
  }
  if (signals.nothingApplied.isNotEmpty()) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = 0,
      message = "nothing applied — ${signals.nothingApplied.joinToString(" | ")}",
      nothingApplied = true,
    )
  }
  if (signals.appliedCounts.isNotEmpty()) {
    val partialNote =
      if (signals.partial.isEmpty()) "" else " — partial: ${signals.partial.joinToString(" | ")}"
    return HotReloadService.Result(
      true, 0, "reloaded (0 class(es))$partialNote", partial = signals.partial.isNotEmpty(),
    )
  }
  if (signals.noClasses.isNotEmpty()) {
    // "Nothing to push" and "everything to push was withheld" share the `no-classes` marker, and the second
    // is an edit that never left the machine; when the pusher named a refusal, say so.
    if (signals.withheld.isNotEmpty()) {
      return HotReloadService.Result(
        ok = false,
        reloadedCount = 0,
        message = "nothing was pushed because the pusher WITHHELD every class it meant to send, so " +
          "your edit is NOT live: " + signals.withheld.joinToString(" | "),
        nothingApplied = true,
      )
    }
    // "The app is unchanged" is false when the gather was empty only because classes this app refused were
    // thinned out: those classes are not in the app, so the pusher's own line is surfaced instead. `ok`
    // stays true and `partial` false: nothing failed, the refusal was reported on the save that produced
    // it, and it is reported again whenever the user's own edit is the refused one.
    if (signals.noClasses.any { it.contains(HotReloadOutcomeMarkers.NO_CLASSES_REFUSAL_PHRASE) }) {
      return HotReloadService.Result(
        ok = true,
        reloadedCount = 0,
        message = "nothing to push — " + signals.noClasses.joinToString(" | ").removePrefix("— ")
          .removePrefix("nothing to do: "),
      )
    }
    // A skipped module's edit lands here too, with nothing to tell it from a comment-only edit, so the pusher's
    // note naming those modules is kept.
    val lateNote = signals.noClasses.firstNotNullOfOrNull { line ->
      line.indexOf(HotReloadOutcomeMarkers.LATE_MODULES_PHRASE).takeIf { it >= 0 }?.let { "; " + line.substring(it) }
    }.orEmpty()
    return HotReloadService.Result(
      ok = true,
      reloadedCount = 0,
      message = "no changed classes to push — nothing to reload (a comment-only edit, or this module " +
        "had no rewritten classes); the app is unchanged$lateNote",
    )
  }
  if (signals.unrecognized.isNotEmpty()) {
    return HotReloadService.Result(
      ok = false,
      reloadedCount = null,
      message = "the app answered with an UNRECOGNIZED response, so NOTHING was applied — the HotSwan " +
        "runtime in the app is probably a different version than the Gradle plugin that pushed to it: " +
        signals.unrecognized.joinToString(" | "),
    )
  }
  // No marker at all. Strict only against a plugin that promised the whole family; otherwise keep the
  // legacy green (an old Gradle plugin's benign outcomes are `warn`-level and invisible under `-q`, so
  // silence says nothing about them).
  if (!signals.markersCapable) return HotReloadService.Result(true, 0, "reloaded (0 class(es))")
  return HotReloadService.Result(
    ok = false,
    reloadedCount = null,
    message = "Gradle exited 0 but the reload printed NO outcome marker, so nothing reached the app. " +
      "The `hotReload` task always prints one, so it likely never ran (an excluded/renamed task, or a " +
      "HotSwan Gradle plugin older than this IDE plugin). Run the task in a terminal without `-q` to see " +
      "the full log.",
  )
}

/** How long a hot-reload Gradle invocation may run before it is killed. */
internal const val GRADLE_HOT_RELOAD_TIMEOUT_SECONDS: Long = 120L

/**
 * How long the fast path may block on the device's literal-patch settle. The device clamps to its own
 * `MAX_SETTLE_WAIT_MS` (12 s); this is much smaller because `0x0F` is meant to be sub-second, and a
 * literal recompose that has not settled in 2.5 s is not one a user is still waiting on. Falling short
 * costs only the "not measured" wording, never a wrong verdict.
 */
internal const val LITERAL_CONFIRM_WAIT_MS: Long = 2_500L

/**
 * One line per literal save saying where that save's milliseconds went, so a slow save can be attributed
 * at a glance instead of with `adb logcat`.
 *
 * The four segments are disjoint and sequential, so they sum to [totalMs] up to the string-building tail:
 *  - prep: `planReloadTargets`, device-port discovery and `adb forward`, frame encoding;
 *  - ios: the whole iOS simulator leg (the booted enumeration, each simulator's push or skip);
 *  - push: the `0x0F` socket round trips to Android/Desktop, excluding the confirm;
 *  - confirm: the [FRAME_TYPE_RELOAD_CONFIRM_REQUEST] settle wait, i.e. the device's own recompose. It
 *    brackets [literalSettleNote]'s `settleMs` from outside, so the gap between them is the socket. Its
 *    call site is inside the push, so it is measured there and subtracted from `push`; otherwise the
 *    recompose time would be attributed to the socket.
 *
 * Diagnostic only, and worded to stay neutral under `classifyLogColor`: no `failed`/`error`/`timed out`/
 * `skipped`/`partial` token and not the `literal hot reload` head, so it is never mistaken for the
 * verdict line that follows it.
 */
internal fun literalFastPathTimingLine(
  prepMs: Long,
  iosMs: Long,
  pushMs: Long,
  confirmMs: Long,
  totalMs: Long,
): String =
  "literal fast path: prep=${prepMs}ms ios=${iosMs}ms push=${pushMs}ms confirm=${confirmMs}ms " +
    "total=${totalMs}ms"

/**
 * The same four segments as numbers, for clients that cannot read the timing line, such as an agent
 * measuring its own edit and reload loop. Every field is a host-side wall clock
 * ([literalFastPathTimingLine] says what each covers), so all are always measured.
 *
 * [confirmMs] and [LiteralPatchEvidence.settleMs] are different measurements: this one brackets the
 * confirm socket from the host, the device's one is what its recompose took, and the gap is the socket.
 * Never compare them as if they were the same.
 */
internal data class LiteralFastPathTiming(
  val prepMs: Long,
  val iosMs: Long,
  val pushMs: Long,
  val confirmMs: Long,
  val totalMs: Long,
)

/** The timing line from the timing record, so the prose and the structured value cannot disagree. */
internal fun literalFastPathTimingLine(timing: LiteralFastPathTiming): String =
  literalFastPathTimingLine(
    timing.prepMs,
    timing.iosMs,
    timing.pushMs,
    timing.confirmMs,
    timing.totalMs,
  )

// The iOS structural reload's own timing line, the counterpart of [literalFastPathTimingLine]: without it
// the structural leg's per-stage cost could only be reconstructed from `--profile` or sampling.
//
// As on Android, a segment is measured where it happens and subtracted from its bracket (`confirmMs`
// comes out of `pushMs`). Here `gate` is the fast-path bracket minus the push and the settle, computed on
// the Gradle side where both are observable.

/**
 * What one iOS reload task said about its own stages: the parsed `hotswan-ios: stages v=1 …` line
 * (`IosOutcomeMarkers.STAGE_TIMING_PREFIX`). Every field except [startedAtUnixMs], [taskMs] and [legs] is
 * `null` when that stage did not run.
 *
 * `null` means not measured and must never be rendered as `0`: `settle=0ms` would read as "the settle is
 * free", while an absent key makes the reader ask. The Gradle side omits the key for the same reason.
 *
 * @property startedAtUnixMs when the reload task's action began, on the same host wall clock the IDE uses
 *   to stamp its `pb.start()`; their difference is [IosLegTiming.upstreamMs].
 * @property legs how many reload tasks contributed. More than 1 means a multi-module iOS reload: the
 *   stage figures are sums across those tasks and [startedAtUnixMs] is the earliest, so `upstream` still
 *   means "before any iOS task ran".
 */
internal data class IosStageTiming(
  val startedAtUnixMs: Long,
  val taskMs: Long,
  /**
   * Whether [deltaMs] is already counted inside [taskMs] (the Gradle side's `deltainline=1`). A flag, not
   * a duration, so it is not in [IOS_STAGE_KEYS] (which are summed and rendered with `ms`); aggregated with
   * any rather than a sum, since if one leg built its delta inside the task action, `task + delta`
   * double-counts. `null` when no delta ran.
   */
  val deltaInsideTask: Boolean? = null,
  /** The `konanc` wall inside `deltaMs`, summed across legs. See the Gradle side's `IosLegStages`. */
  val deltaKnMs: Long? = null,
  /** See the Gradle side's `IosLegStages.preAbsorbedMs`: the part of `pre` that is compile time. */
  val preAbsorbedMs: Long? = null,
  /** See the Gradle side's `IosLegStages.upstreamStraddle`. A count, aggregated with max, never summed. */
  val upstreamStraddle: Int? = null,
  val containerMs: Long? = null,
  val gateMs: Long? = null,
  val pushMs: Long? = null,
  val settleMs: Long? = null,
  /**
   * The iOS op-stream render confirm's own wall: the `0x1F`/`0x20` round trip asking what the composition
   * did with the push. Separate from [settleMs] because it is a different wait, and timed because its
   * cost is bimodal (near zero when the composable re-ran, the full budget when it did not). An older
   * Gradle plugin emits no `confirm=` and this stays null.
   */
  val confirmMs: Long? = null,
  val copyMs: Long? = null,
  val ackMs: Long? = null,
  /**
   * The reload-delta tier's three keys, all durations. The Gradle side also emits `deltabytes=<size>`,
   * which must never be added to [IOS_STAGE_KEYS]: [appendIosLegSegments] renders every key with an `ms`
   * suffix and [parseIosStageTiming] sums them across legs, so a byte count would print as a duration.
   * The size stays on the machine-only marker line.
   */
  val deltaMs: Long? = null,
  val deltaPushMs: Long? = null,
  val deltaAckMs: Long? = null,
  /**
   * The earliest task start of the invocation (epoch millis): an absolute stamp like [startedAtUnixMs],
   * so aggregated with min, not summed. It splits `upstream` into "before Gradle ran any task" and the
   * tasks themselves. Optional, since older Gradle plugins do not emit it.
   */
  val firstTaskAtUnixMs: Long? = null,
  val knMs: Long? = null,
  val linkMs: Long? = null,
  val upstreamOtherMs: Long? = null,
  val legs: Int = 1,
  /**
   * How the upstream `compileKotlin*` tasks behind [knMs] finished (the Gradle side's `knexec=`,
   * `kncache=`, `knutd=`). Counts, aggregated with max like [upstreamStraddle], because every leg of a
   * multi-module reload sees the same upstream compiles. `null` when none was observed (or the plugin
   * predates the keys), so a cache hit is never inferred from a missing key.
   */
  val knExecuted: Int? = null,
  val knFromCache: Int? = null,
  val knUpToDate: Int? = null,
)

/**
 * One Gradle invocation of the iOS leg, as the IDE can see it.
 *
 * @property gradleMs the process wall, the one segment the IDE measures itself and so the only one that
 *   survives an older Gradle plugin that prints no stage marker.
 * @property upstreamMs everything Gradle did before the reload task's action started: `gradlew` client
 *   launch, daemon connect, configuration and every upstream task, including the whole-module
 *   Kotlin/Native compile. Newer Gradle plugins report the split ([preMs] plus `kn`, `link` and
 *   `upstreamother`, from `TaskFinishEvent` boundaries); this composite remains for older ones. On a
 *   multi-leg save it also contains the Android and Desktop legs, which run first in the same
 *   invocation, so a large `upstream` means "everything before the iOS task", not "the compile".
 * @property stages the task's own clocks, or `null` when no marker was seen (an older Gradle plugin, a
 *   build that failed before the task ran, a graph-build failure).
 */
internal data class IosLegTiming(
  val gradleMs: Long,
  val upstreamMs: Long?,
  /**
   * `upstream` minus every task: `gradlew` client launch, daemon connect, configuration and graph
   * building. Part of it is a configuration-cache miss caused by the per-reload-unique
   * `-PhotswanIosBaseName`. Absent when the Gradle plugin predates the split.
   */
  val preMs: Long? = null,
  val stages: IosStageTiming?,
)

/**
 * Everything one iOS structural reload can say about its own milliseconds.
 *
 * @property prepMs the IDE's own pre-Gradle work: leg routing, booted-simulator enumeration, build-script
 *   scans, entry-module routing and the phase-1 pre-gate.
 * @property first the first Gradle invocation: usually the link-free `…Fast` leg, or the full
 *   warm-restart leg run directly when the pre-gate ruled out the fast leg (its `copy=`/`ack=` keys then
 *   say so).
 * @property full the phase-2 full warm-restart fallback, or `null` when it did not run: absent, never
 *   zero.
 */
internal data class IosReloadTiming(
  val prepMs: Long,
  val first: IosLegTiming,
  val full: IosLegTiming?,
  val totalMs: Long,
)

/**
 * One line per iOS structural reload saying where its milliseconds went:
 *
 * ```
 * ios reload: prep=112ms upstream=2731ms container=105ms gate=31ms push=9ms settle=213ms task=358ms gradle=3121ms total=3245ms
 * ```
 *
 *  - prep: the IDE before Gradle; total: the whole reload. Both always measured.
 *  - upstream: everything before the reload task's action (client launch, daemon, configuration, upstream
 *    tasks including the Kotlin/Native compile); replaced by its parts when the Gradle side reports the
 *    split (see [appendIosLegSegments]).
 *  - container / gate / push / settle / confirm / copy / ack: the task's own stages, absent when they did
 *    not run. `gate` excludes `push`, `settle` and `confirm`, as the Android line subtracts `confirmMs`.
 *  - task: the whole `@TaskAction`; gradle: the first invocation's process wall (it can exceed
 *    `upstream + task` after a variant-recovery re-invocation); full.*: the phase-2 fallback, when it ran.
 *
 * The device's own apply time is not here; `push` is the host-side ceiling on it. Diagnostic only, and
 * worded to stay neutral under `classifyLogColor` (no failure tokens, no `hotswan-ios:` outcome heads).
 */
internal fun iosReloadTimingLine(timing: IosReloadTiming): String = buildString {
  append("ios reload: prep=").append(timing.prepMs).append("ms")
  appendIosLegSegments(timing.first, prefix = "")
  timing.full?.let { appendIosLegSegments(it, prefix = "full.") }
  append(" total=").append(timing.totalMs).append("ms")
}

/**
 * One leg's keys, in the order the reload spends them. A key whose segment was not measured is omitted,
 * so "not measured" is never read as "free".
 */
private fun StringBuilder.appendIosLegSegments(leg: IosLegTiming, prefix: String) {
  fun key(name: String, value: Long?) {
    if (value != null) append(' ').append(prefix).append(name).append('=').append(value).append("ms")
  }
  // When the Gradle side reports the `upstream` split, print the parts instead of the composite:
  // `upstream` = pre + kn + link + upstreamother, so nothing is lost and the composite is not mistaken for
  // the iOS compile. An older Gradle plugin sends no parts and still gets `upstream=`.
  //
  // That identity holds only while `upstreamother` is present. `kn` sums upstream task walls, so
  // overlapping compiles can exceed the span they ran in; the Gradle side then omits the key rather than
  // publishing a clamped 0. Read its absence as "the upstreams overlapped, so no split is exact".
  if (leg.preMs != null && leg.stages?.knMs != null) {
    key("pre", leg.preMs)
    // Printed right after the number it corrects: `pre − preabsorbed` is the defensible upper bound on
    // real pre-task overhead; `pre` alone is not.
    key("preabsorbed", leg.stages.preAbsorbedMs)
    leg.stages.upstreamStraddle?.takeIf { it > 0 }
      ?.let { append(' ').append(prefix).append("upstreamstraddle=").append(it) }
    key("kn", leg.stages.knMs)
    // Counts, appended raw (`key()` appends `ms`): whether `kn` was a real compile, a build-cache hit or
    // up to date. Without them a cache-served `kn` would look like a fast compiler.
    leg.stages.knExecuted?.let { append(' ').append(prefix).append("knexec=").append(it) }
    leg.stages.knFromCache?.let { append(' ').append(prefix).append("kncache=").append(it) }
    leg.stages.knUpToDate?.let { append(' ').append(prefix).append("knutd=").append(it) }
    key("link", leg.stages.linkMs)
    key("upstreamother", leg.stages.upstreamOtherMs)
  } else {
    key("upstream", leg.upstreamMs)
  }
  // Ahead of `container`, in the order the reload spends them. The ordinary arm builds the delta inside
  // the reload task's action, so `delta` can be inside `task`; `deltainline=1` below tells which.
  key("delta", leg.stages?.deltaMs)
  // A flag, appended raw (`key()` appends `ms`): present means `task` already contains `delta`; absent
  // with `delta=` present means beside it.
  leg.stages?.deltaInsideTask?.takeIf { it }
    ?.let { append(' ').append(prefix).append("deltainline=1") }
  // Inside `delta`, printed beside it: whether a `delta=` number is HotSwan's work or the Kotlin/Native
  // toolchain's.
  key("deltakn", leg.stages?.deltaKnMs)
  key("container", leg.stages?.containerMs)
  key("gate", leg.stages?.gateMs)
  key("push", leg.stages?.pushMs)
  key("settle", leg.stages?.settleMs)
  key("confirm", leg.stages?.confirmMs)
  key("copy", leg.stages?.copyMs)
  key("ack", leg.stages?.ackMs)
  key("deltapush", leg.stages?.deltaPushMs)
  key("deltaack", leg.stages?.deltaAckMs)
  key("task", leg.stages?.taskMs)
  leg.stages?.legs?.takeIf { it > 1 }?.let { append(' ').append(prefix).append("legs=").append(it) }
  key("gradle", leg.gradleMs)
}

/**
 * Reads the reload task's stage markers from one Gradle invocation's stdout, or `null` when there are
 * none.
 *
 * Tolerant like every other reader on this seam: unknown keys are ignored (a newer Gradle plugin adds
 * some), an absent key stays `null` rather than `0`, and a malformed line (no `start=` or `task=`) is
 * skipped, so a partial upgrade yields no stage numbers rather than wrong ones.
 *
 * Several lines are aggregated: a multi-module iOS reload runs one reload task per module in the same
 * invocation, and picking the first would report one module's numbers as the leg's. Stages sum; `start`
 * is the earliest, so `upstream` keeps meaning "before any iOS task ran".
 */
internal fun parseIosStageTiming(output: String): IosStageTiming? {
  val lines = output.lineSequence()
    .map { it.trim() }
    .filter { it.startsWith(IosOutcomeMarkers.STAGE_TIMING_PREFIX) }
    .toList()
  if (lines.isEmpty()) return null
  var startedAtUnixMs = Long.MAX_VALUE
  var firstTaskAtUnixMs = Long.MAX_VALUE
  var taskMs = 0L
  var seen = 0
  var deltaInsideTask = false
  var straddle: Long? = null
  var knExec: Long? = null
  var knCache: Long? = null
  var knUtd: Long? = null
  val sums = LinkedHashMap<String, Long>()
  for (line in lines) {
    val keys = iosStageKeys(line)
    val start = keys["start"] ?: continue
    val task = keys["task"] ?: continue
    seen++
    startedAtUnixMs = minOf(startedAtUnixMs, start)
    // Min, never a sum: an absolute stamp, and every leg reports the same build's first task.
    keys["firsttask"]?.let { firstTaskAtUnixMs = minOf(firstTaskAtUnixMs, it) }
    taskMs += task
    // Any, never a sum (see [IosStageTiming.deltaInsideTask]); an older Gradle plugin leaves it false.
    if (keys["deltainline"] == 1L) deltaInsideTask = true
    // Max, not a sum: the same upstream tasks straddle every leg, and the question is whether any were
    // still running.
    keys["upstreamstraddle"]?.let { straddle = maxOf(straddle ?: 0L, it) }
    // Counts of how the upstream compiles finished: max, never a sum, for the same reason.
    keys["knexec"]?.let { knExec = maxOf(knExec ?: 0L, it) }
    keys["kncache"]?.let { knCache = maxOf(knCache ?: 0L, it) }
    keys["knutd"]?.let { knUtd = maxOf(knUtd ?: 0L, it) }
    for (name in IOS_STAGE_KEYS) keys[name]?.let { sums[name] = (sums[name] ?: 0L) + it }
  }
  if (seen == 0) return null
  return IosStageTiming(
    startedAtUnixMs = startedAtUnixMs,
    taskMs = taskMs,
    // Tied to `delta`'s presence: "no delta ran" and "a delta ran beside the task" are different facts.
    deltaInsideTask = deltaInsideTask.takeIf { sums["delta"] != null },
    deltaKnMs = sums["deltakn"],
    preAbsorbedMs = sums["preabsorbed"],
    upstreamStraddle = straddle?.toInt(),
    containerMs = sums["container"],
    gateMs = sums["gate"],
    pushMs = sums["push"],
    settleMs = sums["settle"],
    confirmMs = sums["confirm"],
    copyMs = sums["copy"],
    ackMs = sums["ack"],
    deltaMs = sums["delta"],
    deltaPushMs = sums["deltapush"],
    deltaAckMs = sums["deltaack"],
    firstTaskAtUnixMs = firstTaskAtUnixMs.takeIf { it != Long.MAX_VALUE },
    knMs = sums["kn"],
    linkMs = sums["link"],
    upstreamOtherMs = sums["upstreamother"],
    legs = seen,
    knExecuted = knExec?.toInt(),
    knFromCache = knCache?.toInt(),
    knUpToDate = knUtd?.toInt(),
  )
}

/**
 * The optional stage keys of the marker grammar, in emission order; `start` and `task` are mandatory.
 *
 * Durations only: every name here is summed across the invocation's marker lines ([parseIosStageTiming])
 * and rendered with an `ms` suffix ([appendIosLegSegments]). The Gradle side's `deltabytes=` is a size and
 * must stay out.
 */
private val IOS_STAGE_KEYS: List<String> =
  listOf(
    "delta", "container", "gate", "push", "settle", "confirm", "copy", "ack", "deltapush", "deltaack",
    // The `konanc` wall inside `delta`: a duration, so summing it across legs is correct. It is inside
    // `delta`, so adding the two double-counts, as with `task + delta`.
    "deltakn",
    // The part of the derived `pre` that is compile time rather than pre-task overhead: a duration, summed
    // across legs. Its companion count `upstreamstraddle` stays out of this list.
    "preabsorbed",
    // The `upstream` split, all durations. `firsttask=` must never be here: it is an absolute stamp,
    // handled by min in [parseIosStageTiming] like `start=`.
    "kn", "link", "upstreamother",
  )

/** `k=<long>` pairs of one stage line. Anything that is not a non-negative long is dropped, not zeroed. */
private fun iosStageKeys(line: String): Map<String, Long> =
  line.removePrefix(IosOutcomeMarkers.STAGE_TIMING_PREFIX)
    .split(' ')
    .mapNotNull { pair ->
      val at = pair.indexOf('=')
      if (at <= 0) return@mapNotNull null
      pair.substring(at + 1).toLongOrNull()?.takeIf { it >= 0 }?.let { pair.substring(0, at) to it }
    }
    .toMap()

/**
 * The leg record from one observation, so the derived `upstream` and the marker cannot drift.
 * [launchedAtUnixMs] is the IDE's stamp right after `pb.start()`; a marker whose `start=` predates it
 * cannot describe this invocation (a stale line, a clock change), so `upstream` is reported absent rather
 * than negative or clamped to zero.
 */
internal fun iosLegTiming(gradleMs: Long, launchedAtUnixMs: Long, stages: IosStageTiming?): IosLegTiming =
  IosLegTiming(
    gradleMs = gradleMs,
    upstreamMs = stages?.startedAtUnixMs?.minus(launchedAtUnixMs)?.takeIf { it >= 0 },
    preMs = stages?.firstTaskAtUnixMs?.minus(launchedAtUnixMs)?.takeIf { it >= 0 },
    stages = stages,
  )

/**
 * One leg's `0x0F` push: its [Result] plus the post-settle confirm, in separate fields so the aggregate
 * cannot drop the confirm ([aggregateLiteralPatchResults] rebuilds its text from `reloadedCount`, so a
 * verdict inside `Result.message` would be lost). The evidence is carried and [verdict] derived from it,
 * so the same push can answer a human and an agent.
 */
internal data class LiteralLegPush(
  val result: HotReloadService.Result,
  val confirm: LiteralPatchEvidence? = null,
  /** Whether the target's `0x10` reply said `ok`: [result] can fail a leg the target accepted ([iosLiteralStoppedLeg]). */
  val pushAccepted: Boolean = result.ok,
) {
  /** The message suffix for this leg; `""` when no confirm was asked or nothing was measured. */
  val verdict: String get() = confirm?.let(::literalVerdictText).orEmpty()
}

/**
 * One leg of one literal save, as facts. The label is the one the message uses, so both name the same
 * target.
 *
 * @property pushAccepted whether the device's `0x10` reply said `ok`: a receipt for map insertions, not a
 *   statement about the screen (the device writes it before its recompose is posted). [confirm] answers
 *   whether the composition consumed it.
 * @property keysAccepted how many keys that reply said it merged, or `null` when the leg never answered.
 */
internal data class ReloadEvidenceLeg(
  val target: String,
  val pushAccepted: Boolean,
  val keysAccepted: Int?,
  val confirm: LiteralPatchEvidence,
)

/**
 * Everything one literal save can say about itself, per leg; never an aggregate boolean, so "2 of 3
 * confirmed" reads as exactly that. A leg that was pushed to but not confirmed is present and says so
 * ([ConfirmAttribution.NOT_ASKED] / [ConfirmAttribution.NO_REPLY]); an absent leg would read as "not
 * targeted", a different and more damaging claim.
 *
 * @property tsMillis when this record was built, for the same freshness test `outcomeForRequest` applies
 *   to [ReloadOutcome]; [reloadEvidenceForRequest] is the only sanctioned way to attach this to a request.
 * @property timing the host-side segment clocks; present for every literal fast path, `null` for a reload
 *   that never took it.
 */
internal data class ReloadEvidence(
  val tsMillis: Long,
  val timing: LiteralFastPathTiming?,
  val legs: List<ReloadEvidenceLeg>,
)

/**
 * The evidence that belongs to this request, or nothing; the [ReloadOutcome] counterpart is
 * `outcomeForRequest`. A function rather than a convention, because a forgotten filter would hand an agent
 * the previous save's numbers as proof of this edit, which looks exactly like success.
 *
 * Two gates, both necessary:
 *  - fresh: recorded at or after the request began; an older record measured a different edit.
 *  - [fastPath]: only a literal fast path records evidence, so a full reload must not be given the
 *    fast-path record its own save may have written moments earlier (the watcher tries the fast path first
 *    and falls back, so both can happen in one save).
 *
 * It cannot distinguish this request's reload from a different literal save that finished during it; that
 * would need a per-request generation on the service.
 */
internal fun reloadEvidenceForRequest(
  evidence: ReloadEvidence?,
  requestStartMs: Long,
  fastPath: Boolean,
): ReloadEvidence? = evidence?.takeIf { fastPath && it.tsMillis >= requestStartMs }

/**
 * The structured reload evidence as JSON, built here so the rules travel with the value: a protocol `-1` is
 * `null`, never a number; an unmeasured fact is the string `"unknown"`, never `false`; and a record that is
 * not this reload's has no facts to emit.
 *
 * Device-authored strings ([LiteralPatchEvidence.firstErrorClass],
 * [LiteralPatchEvidence.invalidationError]) are emitted verbatim: they were captured as JSON string bodies
 * (the capture regex cannot cross an unescaped quote, so they are already valid), and re-escaping would
 * double every backslash. A `null` record gives the JSON literal `null`: "no evidence" is a real answer,
 * not an object full of defaults.
 */
internal fun reloadEvidenceJson(evidence: ReloadEvidence?): String {
  if (evidence == null) return "null"
  fun num(value: Number?): String = value?.toString() ?: "null"
  fun text(value: String?): String = value?.let { "\"$it\"" } ?: "null"
  val timing = evidence.timing?.let {
    """{"prepMs":${it.prepMs},"iosMs":${it.iosMs},"pushMs":${it.pushMs},""" +
      """"confirmMs":${it.confirmMs},"totalMs":${it.totalMs}}"""
  } ?: "null"
  val legs = evidence.legs.joinToString(",") { leg ->
    val c = leg.confirm
    """{"target":"${leg.target}","pushAccepted":${leg.pushAccepted},""" +
      """"keysAccepted":${num(leg.keysAccepted)},""" +
      """"attribution":"${c.attribution.name.lowercase()}","outcome":"${c.outcome.name.lowercase()}",""" +
      """"askedGeneration":${num(c.askedGeneration)},"answeredGeneration":${num(c.answeredGeneration)},""" +
      """"settled":"${c.settled.name.lowercase()}","recomposerIdle":"${c.recomposerIdle.name.lowercase()}",""" +
      """"settleMs":${num(c.settleMs)},"keysPatched":${num(c.keysPatched)},""" +
      """"keysObserved":${num(c.keysObserved)},"caughtCount":${num(c.caughtCount)},""" +
      """"firstErrorClass":${text(c.firstErrorClass)},"invalidationError":${text(c.invalidationError)}}"""
  }
  return """{"tsMillis":${evidence.tsMillis},"timing":$timing,"legs":[$legs]}"""
}

/**
 * Reconciles per-leg `0x0F` pushes into one [HotReloadService.Result] while keeping each leg's verdict.
 * `ok` requires every leg to be ok (one dead leg must fall back to the Gradle path rather than leave that
 * app stale), and `reloadedCount` is the minimum per-leg `patched`, because the caller requires
 * `applied >= changes.size` and a leg that patched fewer must force the fallback.
 */
internal fun aggregateLiteralPatchResults(legs: List<Pair<String, LiteralLegPush>>): HotReloadService.Result {
  val allOk = legs.all { it.second.result.ok }
  val minPatched = legs.minOfOrNull { it.second.result.reloadedCount ?: 0 } ?: 0
  val summary = legs.joinToString("; ") { (label, leg) ->
    if (leg.result.ok) {
      "$label: patched ${leg.result.reloadedCount ?: 0}${leg.verdict}"
    } else {
      "$label: FAILED (${leg.result.message})"
    }
  }
  return if (allOk) {
    HotReloadService.Result(true, minPatched, summary)
  } else {
    HotReloadService.Result(false, minPatched, "literal patch incomplete — $summary")
  }
}

/**
 * Mirrors `Protocol.FRAME_TYPE_RELOAD_CONFIRM_REQUEST` (`:protocol` is deliberately off this classpath).
 * 0x1B/0x1C belong to the iOS op-stream; the confirm frames are 0x1F/0x20. A runtime answers an unknown
 * frame type with a failure and closes, so a stale mirror would silently disable every render
 * confirmation. `ProtocolMirrorParityTest` pins every mirror in this file against `Protocol.kt`.
 */
internal const val FRAME_TYPE_RELOAD_CONFIRM_REQUEST: Byte = 0x1F

/** Mirrors `Protocol.FRAME_TYPE_RELOAD_CONFIRM_RESPONSE`. */
internal const val FRAME_TYPE_RELOAD_CONFIRM_RESPONSE: Byte = 0x20

/** Mirrors `Protocol.FRAME_TYPE_HEARTBEAT`: the "who am I talking to?" probe. */
internal const val FRAME_TYPE_HEARTBEAT: Byte = 0x03

/** A heartbeat reply is a three-field JSON object; anything larger is not one. */
internal const val HEARTBEAT_MAX_REPLY_BYTES: Int = 64 * 1024

/**
 * How long [HotReloadService.probePeerPackageName] waits to learn who holds a forwarded port. It runs only
 * before a remembered device port is used, and the budget is spent only when something accepts the
 * connection and then stays silent; a live server answers in tens of ms. Expiring means "not proven ours",
 * which costs the full port discovery.
 */
internal const val PEER_IDENTITY_PROBE_TIMEOUT_MS: Int = 1_500

/**
 * `Messages.Heartbeat.packageName` from a heartbeat reply: `""` when the runtime predates the field, `null`
 * when this is not a heartbeat body. The distinction is the contract: `""` is a runtime that cannot name
 * itself and `null` a reply that did not, and neither may be read as "yes, that is your app". Parsed with
 * regexes like the rest of this file's wire format, since `:protocol` is off the plugin's classpath.
 */
internal fun heartbeatPackageName(json: String): String? {
  if (!json.contains("\"timestamp\"") && !json.contains("\"sessionId\"") && !json.contains("\"packageName\"")) return null
  return Regex("\"packageName\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)?.groupValues?.get(1) ?: ""
}

/**
 * Whether a remembered device port may be pushed to: only when the app holding it has just named itself
 * as the package we address. Every other shape is refused:
 *  - `null`: nothing answered the heartbeat (the app is gone, or the forward is dead);
 *  - `""`: a runtime too old to report `packageName`, so the identity cannot be proven;
 *  - a different name: the memo is stale and another app is on that port (for example our app restarted
 *    onto 8602 while another HotSwan app took 8601);
 *  - a blank [expectedPackage]: nothing to compare.
 *
 * Refusing costs one `run-as cat`; admitting wrongly would silently patch another app.
 */
internal fun peerIsExpectedApp(peerPackageName: String?, expectedPackage: String): Boolean =
  expectedPackage.isNotEmpty() && peerPackageName != null && peerPackageName == expectedPackage

/**
 * Why a remembered device port was refused, for the log line (the only place a dropped memo is visible):
 * the app is gone, the runtime is too old to identify itself, or another app is on that port.
 */
internal fun peerRefusalReason(peerPackageName: String?, hostPort: Int): String = when {
  peerPackageName == null -> "nothing answered a heartbeat on 127.0.0.1:$hostPort"
  peerPackageName.isEmpty() -> "the app there does not report a package name (its HotSwan runtime is too old to identify itself)"
  else -> "'$peerPackageName' holds it now"
}

/**
 * Asks whoever holds `127.0.0.1:`[hostPort] which app it is, over the plain `0x03` heartbeat: the same frame
 * and degradation rules as the Gradle side's `probeAppIdentity` (file-level so a fake server can drive it in
 * a unit test). Outcomes:
 *  - a package name: that app is on this port right now;
 *  - `""`: something answered a heartbeat but names no app (an older runtime);
 *  - `null`: nothing answered, the connection was refused, or the reply was not a heartbeat.
 *
 * Only the first can admit a remembered port ([peerIsExpectedApp]). The heartbeat is used rather than a
 * new frame type because older runtimes already answer it, whereas an unknown frame type makes them close
 * the connection.
 */
internal fun probePeerPackageName(hostPort: Int, timeoutMs: Int = PEER_IDENTITY_PROBE_TIMEOUT_MS): String? =
  probePeerHeartbeat(hostPort, timeoutMs)?.let(::heartbeatPackageName)

/** The raw heartbeat reply from whoever holds `127.0.0.1:`[hostPort], or null when nothing answered one. */
internal fun probePeerHeartbeat(hostPort: Int, timeoutMs: Int = PEER_IDENTITY_PROBE_TIMEOUT_MS): String? = runCatching {
  java.net.Socket().use { socket ->
    socket.connect(java.net.InetSocketAddress("127.0.0.1", hostPort), timeoutMs)
    socket.soTimeout = timeoutMs
    socket.tcpNoDelay = true
    socket.getOutputStream().apply { write(byteArrayOf(FRAME_TYPE_HEARTBEAT, 0, 0, 0, 0)); flush() }
    val input = java.io.DataInputStream(socket.getInputStream())
    if (input.readByte() != FRAME_TYPE_HEARTBEAT) return@use null
    val size = input.readInt()
    if (size !in 0..HEARTBEAT_MAX_REPLY_BYTES) return@use null
    String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
  }
}.getOrNull()

/**
 * `Messages.Heartbeat.sessionId` from a heartbeat reply (the runtime makes a new one per app process), or
 * null when the reply names none (an older runtime) or is not a heartbeat.
 */
internal fun heartbeatSessionId(json: String): String? =
  Regex("\"sessionId\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

/**
 * The `generation` a runtime echoes when it has no settle record for what was asked: the default of
 * `Messages.ReloadConfirm()`, built by `HotSwanV2Server.buildReloadConfirm(null)` after `awaitSettle` runs
 * out of budget. Telling it apart from a real, different generation lets a timeout be reported while a
 * superseded verdict stays silent.
 */
internal const val NO_SETTLE_RECORD_GENERATION: Long = -1L

/**
 * What an iOS `0x10` literal reply means by "there is nothing to confirm": read from the eight bytes the
 * K/N runtime appends after `message`, or synthesised here when the payload has none (runtimes that
 * predate the render confirm). Either way the leg reports [LiteralPatchEvidence.notAsked] instead of an
 * invented verdict.
 *
 * Deliberately separate from [NO_SETTLE_RECORD_GENERATION], which shares the value but means the device
 * has no settle record for what was asked (a timeout). Merging them would turn "never asked" into "asked
 * and timed out", which have different remedies ([ConfirmAttribution]).
 */
internal const val NO_IOS_LITERAL_GENERATION: Long = -1L

/**
 * The confirm's timeout, stated explicitly. The settle normally finishes well within
 * [LITERAL_CONFIRM_WAIT_MS], so a timeout means something specific: the app did not finish, or did not
 * answer. Not a [LITERAL_VERDICT_WARNING_MARK] warning: unproven is not the same as not on screen, and the
 * amber channel is reserved for verdicts that say the edit is not live.
 */
internal fun literalConfirmTimeoutVerdict(): String =
  " — the app did not report this patch's settle within $LITERAL_CONFIRM_WAIT_MS ms, so what the " +
    "composition did with it was not measured (the patched values are in the overlay either way)"

/**
 * The token every "your edit is not live" verdict from [literalPatchVerdict] carries and no healthy one
 * does. The fast path's line is built in-process (no Gradle stdout charset hazards), so its severity is
 * known when it is built; matching this token, rather than `classifyLogColor`'s keyword guessing, keeps
 * the amber "nothing read your patch" line from rendering as the green `literal hot reload` it is a suffix
 * of.
 */
internal const val LITERAL_VERDICT_WARNING_MARK: String = "⚠ NOT on screen"

/** True when a fast-path message carries a [literalPatchVerdict] that says the edit is not live. */
internal fun literalPatchVerdictIsWarning(message: String): Boolean =
  message.contains(LITERAL_VERDICT_WARNING_MARK)

/**
 * The device's own settle duration as a suffix, from the `ReloadConfirm` reply the fast path already
 * parses (the full-reload path reports the same thing as `hotReload: rendered`). Three shapes:
 *  - `settleMs < 0`: `""`. `-1` is the protocol's "unknown" and is never rendered as a duration; an older
 *    runtime that omits the field lands here.
 *  - idle: the drain ended because every `Recomposer` reported idle, so the number is a settle time.
 *  - not idle: the drain ended at the poll cap while the recompose was still running, so the number is a
 *    floor. Worded like the full-reload path (`had not gone quiescent when the app stopped waiting`) so
 *    the two describe one state the same way.
 *
 * Carries no [LITERAL_VERDICT_WARNING_MARK] and none of `classifyLogColor`'s red keywords: a slow but
 * correct save must not paint the `literal hot reload` line amber or red.
 */
internal fun literalSettleNote(settleMs: Long, recomposerIdle: Boolean): String = when {
  settleMs < 0 -> ""
  recomposerIdle -> " (settled in ${settleMs}ms)"
  else -> " (${settleMs}ms — the composition had not gone quiescent when the app stopped waiting)"
}

// The same facts, structured, for agents that should not have to parse the verdict sentence. These types
// are the sentence's own inputs: [literalPatchVerdict] is `literalVerdictText(literalPatchEvidence(...))`,
// one parse and two renderings, so the prose and the structured surface cannot disagree.

/**
 * Whether one yes/no fact about a reload was measured, and what it said: three states, never two.
 * "`settled` is false because the app said so" and "`settled` is unknown because the confirm never
 * answered" have different remedies, so nothing on the structured surface is a `Boolean`; [UNKNOWN] is a
 * first-class answer, as `-1` is in the protocol.
 */
internal enum class EvidenceState {
  /** The device reported this fact and it is true. */
  PROVEN,

  /** The device reported this fact and it is false: a measurement, not an absence. */
  REFUTED,

  /** Nobody measured it: no reply, an older runtime that omits the field, or an unattributable one. */
  UNKNOWN,
}

/** `null` maps to [EvidenceState.UNKNOWN]; a missing measurement is never `false`. */
internal fun evidenceOf(value: Boolean?): EvidenceState = when (value) {
  true -> EvidenceState.PROVEN
  false -> EvidenceState.REFUTED
  null -> EvidenceState.UNKNOWN
}

/**
 * Whose reload the settle record we read belongs to. The device answers about the newest settle whose
 * generation is `>=` the ask, and the fast path shares the reload counter, so a second save landing during
 * this patch's drain would otherwise hand us its verdict (see [literalPatchEvidence]). Each case has a
 * different remedy: re-ask, wait, ignore, or upgrade the runtime.
 */
internal enum class ConfirmAttribution {
  /** The device answered about the generation this push asked about; every fact is this reload's. */
  THIS_RELOAD,

  /**
   * The device answered about a different, real generation (another reload's settle). Nothing is
   * attributed: every fact stays [EvidenceState.UNKNOWN] by construction, never "false".
   */
  OTHER_RELOAD,

  /**
   * `generation = -1` and not settled ([NO_SETTLE_RECORD_GENERATION]): the runtime has no settle record
   * for what was asked, because the confirm wait expired. The one not-equal shape that is about this push;
   * see [literalConfirmTimeoutVerdict].
   */
  NO_SETTLE_RECORD,

  /** A confirm was asked and nothing usable came back: dead socket, wrong frame, older runtime. */
  NO_REPLY,

  /**
   * No confirm was asked of this leg: the push failed, the batch had no consumer site on that device, or
   * the runtime named no generation (an older runtime). Distinct from [NO_REPLY], as "unsupported" is from
   * "unavailable".
   */
  NOT_ASKED,

  /**
   * The caller supplied no generation to check against (`expectedGeneration < 0`, diagnostic call sites
   * only; the fast path always passes the device's own echo). The facts were read but not proven to be
   * this reload's, and must not be presented as if they were.
   */
  NOT_CHECKED,
}

/**
 * What the running composition did with the patch: the field an agent branches on. The names say what was
 * measured, never what is on screen: a read proves the composition consumed the new value, which is more
 * than `patched` proves and less than a pixel.
 */
internal enum class LiteralPatchOutcome {
  /** A compiler-emitted wrapper read every patched key during this reload's settle. */
  ALL_KEYS_READ,

  /** Some, not all, of the patched keys were read. Ordinary: the rest are off-screen. */
  SOME_KEYS_READ,

  /** The keys are in the overlay and nothing read them: off-screen, or never wrapped by the compiler. */
  NO_KEYS_READ,

  /** HotSwan's own invalidation threw. The value is in the overlay; the screen is pre-edit. */
  HOTSWAN_RECOMPOSE_THREW,

  /** The app's composition threw while re-composing this patch. */
  COMPOSITION_THREW,

  /**
   * No recomposer is running in the app (on iOS its health reply says so), so nothing re-composes until it
   * restarts. Set by [iosLiteralStoppedLeg] over a confirm in which nothing read the patch. Its leg fails,
   * so the reload is never a fast path and no agent is served this record ([reloadEvidenceForRequest]).
   */
  COMPOSITION_STOPPED,

  /** The device has no settle record for this push: the confirm wait expired ([NO_SETTLE_RECORD]). */
  SETTLE_NOT_REPORTED,

  /** Nothing was measured; [LiteralPatchEvidence.attribution] says why. Never read as "no". */
  NOT_MEASURED,
}

/**
 * One render-confirm reply kept as facts: an [EvidenceState] for yes/no facts, `null` for a measurement
 * nobody made. The protocol's `-1` ("unknown") becomes `null` on the way in, so it is never read as a
 * duration or count.
 *
 * @property attribution whose reload these facts belong to. Anything but [ConfirmAttribution.THIS_RELOAD]
 *   or [ConfirmAttribution.NOT_CHECKED] is built by [unattributed] and carries no facts.
 * @property askedGeneration the generation this push asked about; `null` when no check was requested.
 * @property answeredGeneration the generation the device echoed, verbatim (including
 *   [NO_SETTLE_RECORD_GENERATION]).
 * @property settleMs the device's own recompose time in ms, not comparable to
 *   [LiteralFastPathTiming.confirmMs], which brackets it from the host.
 * @property recomposerIdle proven: every `Recomposer` reported idle, so [settleMs] is a settle time;
 *   refuted: the drain hit its poll cap, so [settleMs] is a floor.
 * @property keysPatched literal keys the device merged into the overlay.
 * @property keysObserved how many of those a compiler-emitted wrapper read during the settle
 *   (`Interpreter.armLiteralReadProbe`): "the map was written" versus "the screen consumed it".
 * @property caughtCount throwables Compose caught while re-composing; `0` is a measurement.
 * @property firstErrorClass / @property invalidationError the device's strings verbatim (still
 *   JSON-escaped), or `null` when blank or absent.
 */
internal data class LiteralPatchEvidence(
  val attribution: ConfirmAttribution,
  val outcome: LiteralPatchOutcome,
  val askedGeneration: Long?,
  val answeredGeneration: Long?,
  val settled: EvidenceState,
  val recomposerIdle: EvidenceState,
  val settleMs: Long?,
  val keysPatched: Int?,
  val keysObserved: Int?,
  val caughtCount: Int?,
  val firstErrorClass: String?,
  val invalidationError: String?,
) {
  companion object {
    /**
     * The only way to build an evidence record that is not this reload's, and it cannot carry a fact, so a
     * settle record from another reload can never be presented as this one's result.
     */
    fun unattributed(
      attribution: ConfirmAttribution,
      askedGeneration: Long?,
      answeredGeneration: Long?,
    ): LiteralPatchEvidence = LiteralPatchEvidence(
      attribution = attribution,
      outcome = if (attribution == ConfirmAttribution.NO_SETTLE_RECORD) {
        LiteralPatchOutcome.SETTLE_NOT_REPORTED
      } else {
        LiteralPatchOutcome.NOT_MEASURED
      },
      askedGeneration = askedGeneration,
      answeredGeneration = answeredGeneration,
      settled = EvidenceState.UNKNOWN,
      recomposerIdle = EvidenceState.UNKNOWN,
      settleMs = null,
      keysPatched = null,
      keysObserved = null,
      caughtCount = null,
      firstErrorClass = null,
      invalidationError = null,
    )

    /** A leg no confirm was asked of (a failed push, or a runtime that named no generation). */
    fun notAsked(): LiteralPatchEvidence =
      unattributed(ConfirmAttribution.NOT_ASKED, askedGeneration = null, answeredGeneration = null)
  }
}

/**
 * Turns a `ReloadConfirm` body into facts: the single parse [literalPatchVerdict]'s prose is rendered
 * from, pure so the decision table is testable without a socket.
 *
 * The generation compare comes first after the body is recognised: the device answers about the newest
 * settle whose generation is `>=` the ask, and the fast path shares the reload counter, so a second save
 * landing during this patch's drain would hand us its verdict. `Messages.kt`'s contract says a
 * confirmation is never attributed to a different push. The failing shapes are kept apart
 * ([ConfirmAttribution]): the one that is about this push (`generation = -1` and not settled, a timeout)
 * is reported by name, and every other yields a record with no facts.
 */
internal fun literalPatchEvidence(json: String, expectedGeneration: Long = -1L): LiteralPatchEvidence {
  val asked = expectedGeneration.takeIf { it >= 0 }
  if (!json.contains("\"settled\"")) {
    return LiteralPatchEvidence.unattributed(ConfirmAttribution.NO_REPLY, asked, answeredGeneration = null)
  }
  // `null` means the field is present but neither `true` nor `false`; it is not `false`.
  val settled = Regex("\"settled\"\\s*:\\s*(true|false)").find(json)?.groupValues?.get(1)?.let { it == "true" }
  val answered = Regex("\"generation\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull()
  if (asked != null && answered != asked) {
    return LiteralPatchEvidence.unattributed(
      attribution = when {
        // `generation = -1` is `buildReloadConfirm(null)`: the runtime has no settle record for what was
        // asked, i.e. the wait expired. About this push after all.
        answered == NO_SETTLE_RECORD_GENERATION && settled != true -> ConfirmAttribution.NO_SETTLE_RECORD
        // A real, different generation: another reload's verdict.
        answered != null && answered >= 0 -> ConfirmAttribution.OTHER_RELOAD
        // A confirm body that names no generation at all, or the contradictory `-1 + settled`.
        else -> ConfirmAttribution.NO_REPLY
      },
      askedGeneration = asked,
      answeredGeneration = answered,
    )
  }
  // A negative number is the protocol's "not reported" for every one of these fields; it becomes `null`
  // here, once, so nothing downstream can render it as a duration or count.
  fun int(field: String): Int? =
    Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)
      ?.toIntOrNull()?.takeIf { it >= 0 }
  fun str(field: String): String? =
    Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
      .find(json)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
  val invalidationError = str("invalidationError")
  val caught = int("caughtCount")
  val patched = int("literalKeysPatched")
  val observed = int("literalKeysObserved")
  return LiteralPatchEvidence(
    attribution = if (asked == null) ConfirmAttribution.NOT_CHECKED else ConfirmAttribution.THIS_RELOAD,
    // The decision table, in the order the prose has always used it: HotSwan's own failure outranks
    // the app's, a throw outranks the counts, and an unusable count is NOT_MEASURED rather than zero.
    outcome = when {
      invalidationError != null -> LiteralPatchOutcome.HOTSWAN_RECOMPOSE_THREW
      settled == true && (caught ?: 0) > 0 -> LiteralPatchOutcome.COMPOSITION_THREW
      settled != true || patched == null || observed == null -> LiteralPatchOutcome.NOT_MEASURED
      observed == 0 && patched > 0 -> LiteralPatchOutcome.NO_KEYS_READ
      observed < patched -> LiteralPatchOutcome.SOME_KEYS_READ
      else -> LiteralPatchOutcome.ALL_KEYS_READ
    },
    askedGeneration = asked,
    answeredGeneration = answered,
    settled = evidenceOf(settled),
    recomposerIdle = evidenceOf(
      Regex("\"recomposerIdle\"\\s*:\\s*(true|false)").find(json)?.groupValues?.get(1)?.let { it == "true" },
    ),
    settleMs = Regex("\"settleMs\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)
      ?.toLongOrNull()?.takeIf { it >= 0 },
    keysPatched = patched,
    keysObserved = observed,
    caughtCount = caught,
    firstErrorClass = str("firstErrorClass"),
    invalidationError = invalidationError,
  )
}

/**
 * An iOS literal leg whose app has no running composition, or null. Asked only when nothing read the
 * patch ([LiteralPatchOutcome.NO_KEYS_READ], or no settle reported), so a patch that was read never pays
 * for the [health] read. A coroutine that fails inside the composition (a `LaunchedEffect` the backstop
 * contained) stops the recomposer; nothing re-composes, and "off screen or never wrapped" would name the
 * wrong cause. The leg fails, so the save takes the full reload, whose warm restart starts a new
 * composition; `pushAccepted` stays true, since the app did take the patch.
 */
internal fun iosLiteralStoppedLeg(
  patched: Int,
  confirm: LiteralPatchEvidence,
  health: () -> String?,
): LiteralLegPush? {
  if (confirm.outcome != LiteralPatchOutcome.NO_KEYS_READ && confirm.outcome != LiteralPatchOutcome.SETTLE_NOT_REPORTED) {
    return null
  }
  val json = health()?.takeIf(IosReloadHealthClient::compositionStopped) ?: return null
  val key = IosReloadHealthClient.lastContainedKey(json)
  return LiteralLegPush(
    HotReloadService.Result(false, patched, "iOS: the app's composition has stopped" + key?.let { " after it contained $it" }.orEmpty()),
    confirm = confirm.copy(outcome = LiteralPatchOutcome.COMPOSITION_STOPPED),
    pushAccepted = true,
  )
}

/**
 * The verdict sentence, rendered from the facts; the only thing that produces it. A throw (HotSwan's own
 * invalidation or the composition's) and a stopped composition are reported as not on screen; "nothing read
 * the patched keys" names both possible causes (an unwrapped literal, or a screen not on display) without
 * calling it a failure; a missing settle record gives [literalConfirmTimeoutVerdict]; anything unmeasured
 * gives `""`.
 *
 * It never flips `ok`: falling back to a full reload because a literal was edited on a tab nobody is
 * looking at would defeat the fast path ([iosLiteralStoppedLeg] fails a stopped composition's leg on its
 * own). The device's settle ([literalSettleNote]) is appended to every verdict built from a real settle
 * record; an unknown `recomposerIdle` takes the conservative "had not gone quiescent" wording.
 */
internal fun literalVerdictText(evidence: LiteralPatchEvidence): String {
  val settleNote = literalSettleNote(
    settleMs = evidence.settleMs ?: -1L,
    recomposerIdle = evidence.recomposerIdle == EvidenceState.PROVEN,
  )
  return when (evidence.outcome) {
    LiteralPatchOutcome.NOT_MEASURED -> ""
    LiteralPatchOutcome.SETTLE_NOT_REPORTED -> literalConfirmTimeoutVerdict()
    LiteralPatchOutcome.HOTSWAN_RECOMPOSE_THREW ->
      " — ⚠ NOT on screen: HotSwan's own recompose THREW (${evidence.invalidationError}); the value is in the " +
        "overlay but the screen still shows the pre-edit UI$settleNote"
    LiteralPatchOutcome.COMPOSITION_THREW ->
      " — ⚠ NOT on screen: the app's composition THREW while re-composing this patch " +
        "(${evidence.firstErrorClass ?: "an exception"})$settleNote"
    LiteralPatchOutcome.COMPOSITION_STOPPED ->
      " — ⚠ NOT on screen: no recomposer is running in the app (Compose stops the composition when a coroutine " +
        "it runs fails), so nothing re-composes until the app restarts"
    // Deliberately not a warning (no [LITERAL_VERDICT_WARNING_MARK]): `observed == 0` has two causes the
    // device cannot tell apart: the compiler never wrapped those literals, or the composable is simply not
    // in the composition right now (another tab, a closed dialog, a `LazyColumn` item scrolled away). The
    // off-screen case is the common one and the edit renders once the user navigates there, so amber here
    // would be a false alarm on most literal edits. State the finding, name both causes, prescribe nothing.
    LiteralPatchOutcome.NO_KEYS_READ ->
      " — none of the ${evidence.keysPatched} patched literal(s) was read while re-composing, so this edit is " +
        "either off-screen right now or was never wrapped by the compiler (a literal inside remember{}, " +
        "or a resource whose call site is not wrapped); if the screen you are looking at did not change, " +
        "it is the latter and a rebuild is what makes it live$settleNote"
    // Worded as what was measured (a wrapper read the key during the settle), never as a pixel: a read
    // proves the composition consumed the new value, which is more than `patched` proves and less than
    // what the user sees.
    LiteralPatchOutcome.SOME_KEYS_READ ->
      " — ${evidence.keysObserved} of ${evidence.keysPatched} patched literal(s) read by the running composition$settleNote"
    LiteralPatchOutcome.ALL_KEYS_READ ->
      " — all ${evidence.keysPatched} read by the running composition$settleNote"
  }
}

internal fun literalPatchVerdict(json: String, expectedGeneration: Long = -1L): String =
  literalVerdictText(literalPatchEvidence(json, expectedGeneration))

/**
 * Charset for decoding `./gradlew`'s stdout: UTF-8, never the platform default. The outcome markers
 * ([HotReloadOutcomeMarkers]) contain an em dash (U+2014) and Gradle writes UTF-8 (`file.encoding=UTF-8`
 * since JEP 400); a non-UTF-8 default (windows-1252, MS932) would mangle that character, and with the
 * strict "no marker is not green" rule every reload would turn red. Matching is also ASCII-anchored (see
 * [parseReloadSignals]). A named constant so a test can pin it.
 */
internal val GRADLE_OUTPUT_CHARSET: java.nio.charset.Charset = Charsets.UTF_8

/** What [drainProcessBounded] saw: everything the process printed, and whether the clock ran out. */
internal class BoundedProcessOutput(val output: String, val timedOut: Boolean)

/**
 * How long [drainProcessBounded] waits for a force-killed process to be reaped. Reached only after the
 * full timeout has elapsed, so it cannot lengthen a healthy reload. `Process.destroyForcibly()` returns once
 * the signal is delivered, and `isAlive` can still be true right afterwards.
 */
private const val KILL_REAP_TIMEOUT_SECONDS: Long = 5L

/**
 * Reads a process's merged stdout under a real deadline. Reading to EOF before `waitFor` would block until
 * the child exits, so the timeout could never fire and a wedged Gradle daemon would hang the reload.
 * Draining on a daemon thread makes `waitFor` the actual bound; on a timeout the partial output is still
 * returned (the only clue about where the build hung). On a clean exit the complete output is returned:
 * the bounded `join` after `waitFor` waits for EOF, which is imminent once the process is gone (the bound
 * only keeps a grandchild that inherited the pipe from hanging the IDE).
 */
internal fun drainProcessBounded(process: Process, timeoutSeconds: Long): BoundedProcessOutput {
  val collected = StringBuffer()
  val drain = Thread(
    {
      runCatching {
        // Explicit UTF-8: the platform default mangles the markers' em dash.
        BufferedReader(InputStreamReader(process.inputStream, GRADLE_OUTPUT_CHARSET)).use { reader ->
          val buf = CharArray(8192)
          while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            collected.append(buf, 0, n)
          }
        }
      }
      Unit
    },
    "hotswan-gradle-stdout",
  )
  drain.isDaemon = true
  drain.start()
  val exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
  if (!exited) {
    // `destroyForcibly` only delivers the signal; reaping is asynchronous, so wait (bounded) for the child
    // to exit before returning, or it could still hold the pipe while the caller reports "the build was
    // killed".
    process.destroyForcibly().waitFor(KILL_REAP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
  }
  // Killing the process closes the pipe, so the drain thread ends on its own; bound the wait either way.
  drain.join(if (exited) 10_000L else 2_000L)
  return BoundedProcessOutput(collected.toString(), timedOut = !exited)
}

/**
 * The exact `./gradlew` argv of a hot reload, the one [HotReloadService] spawns (or hands to the Tooling
 * API, which derives its invocation from the same list). Pure so the flag set is unit-pinned. [multiLeg]
 * adds `--continue` and nothing else changes.
 *
 * `--continue` matters because a multi-leg reload puts every leg's tasks in one invocation, and Gradle's
 * default fail-fast would stop at the first failing task, leaving later legs stale and masking legs that
 * already applied. With it every requested leg runs and [parseReloadOutcome] reconciles the outcome. It is
 * an execution flag, so it does not split the configuration-cache entry, and it does not affect
 * ambiguous-variant recovery, whose failure happens while the task graph is built.
 *
 * @param sessionProjectId what the session argument is bound to (`Project.basePath`, canonicalised by
 *   [canonicalSessionProjectId]); see [HotSwanSessionIssuer]. Null or blank, or
 *   [HotSwanSessionIssuer.legacyTokenEnabled] off: no argument.
 * @param extraArgs extra `-P` properties (the iOS leg's UDID, base name and bundle id); empty for
 *   Android-only and Desktop-only invocations.
 * @param devicePortArgs [androidDevicePortGradleArgs]: a non-default device port for the Android leg, so
 *   the task forwards to the same port the IDE discovered instead of running its own discovery, which can
 *   diverge when the reused daemon cannot see ANDROID_SERIAL. Empty for the default port, so the common
 *   command line and configuration-cache entry stay unchanged.
 */
internal fun buildGradleHotReloadCommand(
  gradlewPath: String,
  tasks: List<String>,
  multiLeg: Boolean,
  sessionProjectId: String?,
  extraArgs: List<String> = emptyList(),
  devicePortArgs: List<String> = emptyList(),
  nowMillis: Long = System.currentTimeMillis(),
): List<String> = buildList {
  add(gradlewPath)
  addAll(tasks)
  addAll(extraArgs)
  addAll(devicePortArgs)
  if (HotSwanSessionIssuer.legacyTokenEnabled()) {
    HotSwanSessionIssuer.gradleArg(canonicalSessionProjectId(sessionProjectId), nowMillis)?.let { add(it) }
  }
  add("--daemon"); add("-q")
  // ANSI-free, line-buffered stdout so per-leg tokens stream cleanly to the live reader.
  add("--console=plain")
  if (multiLeg) add("--continue")
  // Deliberately no `-Dorg.gradle.vfs.watch=false`: Gradle keys configuration-cache entries on system
  // properties, so it would put this invocation in a different entry from Android Studio's. On
  // KSP + project-isolation + parallel configuration-cache setups, a reload from an entry that has not
  // materialised the `kspCaches/<variant>/symbols` index crashes `KspAAWorkerAction` with
  // `(No such file or directory)`. Sharing Studio's entry avoids that.
  // `--no-configure-on-demand`: the plugin registers `hotReload<Variant>` on Compose library modules from
  // a callback that fires when `:app`'s plugin is applied. With `org.gradle.configureondemand=true`,
  // invoking `:feature:home:hotReloadDebug` directly would not configure `:app`, so the task would not
  // exist. Full configuration costs about a second.
  add("--no-configure-on-demand")
}

/**
 * [projectPath] as Gradle names the root project. Gradle plugin 2.0.0 to 2.2.0 compare the session's project
 * with `rootProject.rootDir`, which Gradle canonicalises, and in practice need the two spelled identically,
 * so a project opened through a symlink (or as macOS `/tmp` for `/private/tmp`) would be refused on every
 * reload. A relative path is left alone: it names no directory to resolve, and `basePath` is absolute.
 */
internal fun canonicalSessionProjectId(projectPath: String?): String? {
  val trimmed = projectPath?.trim().orEmpty()
  if (trimmed.isEmpty() || !File(trimmed).isAbsolute) return projectPath
  return try {
    File(trimmed).canonicalPath
  } catch (e: java.io.IOException) {
    HotSwanPluginLog.warn("could not canonicalise $trimmed for the reload session; sending it as is", e)
    projectPath
  }
}

/**
 * `true` when this Gradle invocation spans more than one independent leg, which earns `--continue` and
 * partial-success reconciliation. A leg that resolved no tasks does not count: `plan.includeAndroid` can
 * be true while `moduleGradlePaths` is empty, and the desktop leg may have been skipped by the
 * reachability preflight ([decideDesktopLeg]).
 */
internal fun isMultiLegInvocation(
  androidLegHasTasks: Boolean,
  desktopLegHasTasks: Boolean,
  iosLegHasTasks: Boolean = false,
): Boolean =
  listOf(androidLegHasTasks, desktopLegHasTasks, iosLegHasTasks).count { it } > 1

/** What a latched `RESTART_REQUIRED` should actually do; see [routeRestartRequired]. */
internal enum class RestartAction {
  /** The Android leg demanded it: a real adb force-stop and LAUNCHER relaunch of that package. */
  RESTART_ANDROID_APP,

  /** The Desktop leg demanded it: there is no adb, so ask the user to restart the desktop app. */
  ASK_USER_TO_RESTART_DESKTOP,

  /**
   * A restart was demanded but no failure block attributes it to a push leg, in a session that included
   * the iOS leg (whose blocks are [ReloadLeg.UNKNOWN] by design). The user is told and nothing is
   * force-stopped: an adb relaunch would destroy Android state, and the classes that just applied, on a
   * signal that may have come from the simulator.
   */
  ASK_USER_TO_RESTART_UNATTRIBUTED,

  /** Not a restart-required failure at all. */
  NONE,
}

/** Which reload leg a Gradle task belongs to; see [legForFailedTask]. */
internal enum class ReloadLeg { ANDROID, DESKTOP, UNKNOWN }

/**
 * Attributes a failed Gradle task path to its reload leg by task name, the one platform-neutral fact both
 * emission points share:
 *  - Android leg: `hotReload<Variant>` (`:app:hotReloadDemoDebug`);
 *  - Desktop leg: `[DESKTOP_HOT_RELOAD_TASK_PREFIX]<Suffix>Main` (`:app:shared:hotswanReloadDesktopMain`).
 *
 * `hotswanReload…` is checked first: it is namespaced so it cannot be confused with JetBrains' own
 * `hotReloadJvmMain`, which a `startsWith("hotReload")` test would not separate. Anything else
 * (`compileDebugKotlin`, `verify<V>ComposableSiblingShape`, `extract…`) is [ReloadLeg.UNKNOWN]: a build
 * failure that belongs to no push leg.
 */
internal fun legForFailedTask(taskPath: String): ReloadLeg {
  val taskName = taskPath.substringAfterLast(':')
  return when {
    // The iOS leg shares the `hotswanReload…` namespace but never demands a restart (a K/N warm restart
    // absorbs schema changes), so it must not be routed to the desktop manual-restart path.
    isIosReloadTaskPath(taskPath) -> ReloadLeg.UNKNOWN
    taskName.startsWith(DESKTOP_HOT_RELOAD_TASK_PREFIX) -> ReloadLeg.DESKTOP
    taskName.startsWith("hotReload") -> ReloadLeg.ANDROID
    else -> ReloadLeg.UNKNOWN
  }
}

/**
 * `true` for an iOS simulator reload task path (`:<module>:hotswanReloadIosSimulatorArm64[Fast]`). The one
 * place this test lives, so [legForFailedTask], [routeRestartRequired] and [nonIosFailureCausesOrEmpty]
 * agree on which failing task belongs to the iOS leg. Narrow on purpose: build tasks such as
 * `:shared:compileKotlinIosSimulatorArm64` or `:shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64`
 * are ordinary build failures.
 */
internal fun isIosReloadTaskPath(taskPath: String): Boolean =
  taskPath.substringAfterLast(':').startsWith(DESKTOP_HOT_RELOAD_TASK_PREFIX + "Ios")

/**
 * Splits a (possibly `--continue`) Gradle output into one block per `Execution failed for task '<path>'`,
 * as `path to blockText`. A whole-output scan cannot say which leg produced a line (with
 * `org.gradle.parallel=true` the interleaving decides), so each block runs from its own
 * `Execution failed for task …` line to the next: the span holding that task's `> <cause>` lines.
 */
internal fun failureBlocksByTask(output: String): List<Pair<String, String>> {
  val matches = Regex(Regex.escape(HotReloadOutcomeMarkers.EXECUTION_FAILED) + "(:[^']+)'")
    .findAll(output).toList()
  return matches.mapIndexed { index, match ->
    val end = matches.getOrNull(index + 1)?.range?.first ?: output.length
    match.groupValues[1] to output.substring(match.range.first, end)
  }
}

/**
 * What a `RESTART_REQUIRED` resolves to for this invocation; see [routeRestartRequired].
 *
 * @property reason the human-readable cause, from the demanding leg's own failure block.
 * @property desktopNeedsManualRestart the desktop leg also demanded a restart, which an Android relaunch
 *   does not cover (a JVM desktop app has no adb to relaunch it with).
 */
internal data class RestartRouting(
  val action: RestartAction,
  val reason: String,
  val desktopNeedsManualRestart: Boolean,
)

/**
 * Attributes a `RESTART_REQUIRED` to the leg that demanded it. `performAppRestart` force-stops and
 * relaunches the configured Android package, while every leg can emit the same platform-neutral text, so the
 * question is asked per failure block ([failureBlocksByTask] + [legForFailedTask]) and only an
 * Android-attributed restart reaches adb. A Desktop demand in a mixed reload therefore never discards the
 * Android leg's state, and an Android demand is not lost behind a Desktop failure printed first under
 * `--continue`. [failureText] is the fallback when the output has no `Execution failed for task …` line.
 *
 * iOS task blocks are [ReloadLeg.UNKNOWN] by design (a K/N warm restart absorbs schema changes), so with an
 * iOS leg in the session an unattributable demand is reported, never acted on: a missed force-stop costs
 * one manual restart, a wrong one destroys state and applied classes.
 *
 * @param failureText [resolveGradleFailureReason]'s answer, or `null` when the build exited 0.
 * @param output the full (possibly multi-leg) Gradle stdout.
 * @param iosLegRan this invocation contained an iOS simulator leg.
 */
internal fun routeRestartRequired(
  failureText: String?,
  output: String,
  androidLegRan: Boolean,
  desktopLegRan: Boolean,
  iosLegRan: Boolean = false,
): RestartRouting {
  val noRestart = RestartRouting(RestartAction.NONE, "", desktopNeedsManualRestart = false)
  val demanding = failureBlocksByTask(output).filter { isRestartRequiredMessage(it.second) }
  val androidBlock = demanding.firstOrNull { legForFailedTask(it.first) == ReloadLeg.ANDROID }
  val desktopBlock = demanding.firstOrNull { legForFailedTask(it.first) == ReloadLeg.DESKTOP }

  // 1. Attributed to a real leg: the only case that may touch adb. An Android-attributed block proves the
  //    Android runtime demanded the relaunch, so a co-running iOS leg does not suppress it.
  if (androidBlock != null && androidLegRan) {
    return RestartRouting(
      action = RestartAction.RESTART_ANDROID_APP,
      reason = parseRestartReason(restartRequiredLineIn(androidBlock.second)),
      desktopNeedsManualRestart = desktopBlock != null,
    )
  }
  if (desktopBlock != null && desktopLegRan) {
    return RestartRouting(
      action = RestartAction.ASK_USER_TO_RESTART_DESKTOP,
      reason = parseRestartReason(restartRequiredLineIn(desktopBlock.second)),
      desktopNeedsManualRestart = true,
    )
  }

  // 2. Unattributable: no failure block names a push leg. Fall back to the text channel, so a single-leg
  //    Android reload behaves as it always has.
  val unattributed = demanding.firstOrNull()?.second?.let { restartRequiredLineIn(it) } ?: failureText
  if (!isRestartRequiredMessage(unattributed)) return noRestart
  val reason = parseRestartReason(unattributed)
  return when {
    // With an iOS leg the demand could be the iOS leg's (its blocks are UNKNOWN by design), so adb is off
    // the table; report it and never call `performAppRestart`.
    iosLegRan -> RestartRouting(
      action = RestartAction.ASK_USER_TO_RESTART_UNATTRIBUTED,
      reason = reason,
      desktopNeedsManualRestart = desktopLegRan,
    )
    androidLegRan -> RestartRouting(RestartAction.RESTART_ANDROID_APP, reason, desktopLegRan)
    desktopLegRan -> RestartRouting(RestartAction.ASK_USER_TO_RESTART_DESKTOP, reason, true)
    // Never claim a restart for a reload that ran nothing (unreachable: an invocation has at least one leg).
    else -> noRestart
  }
}

/**
 * The single `hotReload: … RESTART_REQUIRED …` line inside a failure [block], with Gradle's `> ` prefix
 * removed: the one-line shape [parseRestartReason] expects (a whole block would drag `* Try:` or
 * `BUILD FAILED` noise into the user-visible reason). Falls back to the block when no single line has it.
 */
private fun restartRequiredLineIn(block: String): String =
  block.lineSequence().firstOrNull { isRestartRequiredMessage(it) }
    ?.trim()?.removePrefix("> ")?.trim()
    ?: block

/**
 * The user-facing [HotReloadService.Result] for a [routeRestartRequired] outcome; the adb side effect stays
 * in the caller. [desktopNeedsManualRestart] means the Desktop leg also demanded a restart (decided per
 * failure block), so the Android message adds a manual-restart hint only then, and the Desktop message
 * says the Android app was not force-stopped.
 */
internal fun buildRestartResult(
  reason: String,
  action: RestartAction,
  desktopNeedsManualRestart: Boolean,
): HotReloadService.Result = when (action) {
  RestartAction.RESTART_ANDROID_APP -> HotReloadService.Result(
    false, null,
    "restart required — app relaunched (reason: $reason)" +
      if (desktopNeedsManualRestart) {
        " (the Desktop app has no adb to relaunch it — restart it manually too)"
      } else {
        ""
      },
    restartRequired = true,
  )
  RestartAction.ASK_USER_TO_RESTART_DESKTOP -> HotReloadService.Result(
    false, null,
    "restart required — restart the Desktop app manually to pick this change up (reason: $reason). " +
      "Your Android app was NOT force-stopped (the restart was demanded by the Desktop leg only).",
    restartRequired = true,
  )
  // The demand is real but no failure block names the leg that made it, and this session included iOS,
  // so nothing is force-stopped and the user is told exactly that.
  RestartAction.ASK_USER_TO_RESTART_UNATTRIBUTED -> HotReloadService.Result(
    false, null,
    "restart required — restart the app manually to pick this change up (reason: $reason). Nothing was " +
      "force-stopped: this reload included the iOS simulator leg and the Gradle output does not say " +
      "WHICH runtime demanded the restart, so relaunching the Android app could have thrown away state " +
      "it never needed to lose." +
      if (desktopNeedsManualRestart) " (a Desktop app in this reload needs a manual restart too)" else "",
    restartRequired = true,
  )
  // Defensive: never reached (the caller only builds a restart result for a real restart action).
  RestartAction.NONE -> HotReloadService.Result(false, null, "restart required (reason: $reason)", restartRequired = true)
}

/**
 * The Desktop leg's fate for one reload; see [decideDesktopLeg].
 *
 * @property emitTasks add the resolved `hotswanReload…` tasks to the Gradle invocation.
 * @property note appended (parenthesised) to the result message; `""` means nothing to say.
 * @property affectsOk this note describes a running desktop app that was not reloaded, so the reload must
 *   not be reported green. Only ever `true` for a Desktop-only plan: in a mixed reload the staleness is
 *   surfaced by the note and a loud log line instead, because inverting a reload that applied classes on
 *   Android is worse than under-reporting a stale desktop window.
 * @property logLine what to write to the tool-window log; `""` means nothing.
 */
internal data class DesktopLegDecision(
  val emitTasks: Boolean,
  val note: String,
  val affectsOk: Boolean,
  val logLine: String,
  /**
   * This note reports a target that is now stale (the warning half of [decideDesktopLeg]). It is the only
   * thing that may set [HotReloadService.Result.legSkipped] ("a requested target is stale even though the
   * legs that ran are green"), which [ReloadOutcome.health] turns into amber `partial_reinstall`.
   * Informational notes such as "nothing answers on 127.0.0.1" must not set it.
   */
  val targetStale: Boolean = false,
)

/**
 * The Desktop leg's preflight, skip and non-green rules. [serverReachable] (a direct dial of the in-process
 * desktop server) separates "stale" from "not running" and is asked first: with nothing answering (no
 * desktop app running, or one built without HotSwan, which no push can reach either) the leg is skipped
 * informationally and no task is emitted (it would fail the whole invocation and, under `--continue`, turn a
 * good Android reload partial). With the app running, dropped
 * modules or an empty `desktopModuleGradlePaths` ([HotReloadAction] with no active editor file) produce a
 * warning instead of a silent green.
 *
 * [DesktopLegDecision.affectsOk] is set only for a Desktop-only plan: turning a mixed reload red would stop
 * `HotSwanService` re-anchoring the literal fast path's baseline and make `ReloadOutcome.health` report
 * `failed`. [androidOnlyDroppedModules] (from [isAndroidOnlyModuleScript]) hold no desktop code, so their
 * note is informational; any other dropped module keeps the stale wording and the WARNING line.
 *
 * @param androidOnlyDroppedModules subset of [droppedModules] proven Android-only; empty by default, which
 *   treats every dropped module as possibly stale.
 */
internal fun decideDesktopLeg(
  plan: ReloadPlan,
  desktopTaskCount: Int,
  droppedModules: List<String>,
  serverReachable: Boolean,
  androidOnlyDroppedModules: List<String> = emptyList(),
): DesktopLegDecision {
  if (!plan.includeDesktop) return DesktopLegDecision(emitTasks = false, note = "", affectsOk = false, logLine = "")
  val dropped = droppedModules.joinToString(", ")
  // Only a dropped module we could not prove Android-only can leave the desktop app stale.
  val possiblyStale = droppedModules.filterNot { it in androidOnlyDroppedModules }
  val staleDropped = possiblyStale.joinToString(", ")
  // A reload that also ran an Android leg is never inverted to a failure by a desktop note.
  val mayAffectOk = !plan.includeAndroid
  if (!serverReachable) {
    // Nothing answers: either no desktop app is running, or the one running was built without HotSwan (the
    // Gradle plugin instruments the JVM target only when the build runs the app on its own). Neither can be
    // told apart from here, and a closed app is the common case, so this stays informational, never red.
    return DesktopLegDecision(
      emitTasks = false,
      note = "ℹ Desktop leg skipped — nothing answers on 127.0.0.1:$DESKTOP_INTERPRETER_PORT; no desktop " +
        "app is running, or it was built without HotSwan",
      affectsOk = false,
      // A closed app must not set `legSkipped` and paint every save amber.
      targetStale = false,
      logLine = "Desktop leg SKIPPED — nothing answers 127.0.0.1:$DESKTOP_INTERPRETER_PORT. Either no desktop " +
        "app is running, or the one running was built without HotSwan and does not receive saves: HotSwan " +
        "instruments the desktop app only in a build that runs it on its own (Run in the IDE, `./gradlew run` " +
        "or `jvmRun`), so an app started together with other work (such as `./gradlew build run`, tests or " +
        "packaging) or by a run task HotSwan does not recognise runs plain classes. Restart the desktop app " +
        "with Run in the IDE or `./gradlew run` on its own, then save again.",
    )
  }
  if (desktopTaskCount > 0) {
    // The desktop app is live and at least one desktop task will run. A module dropped alongside it is
    // usually legitimate (an Android-only module in the same changed-file set), so warn but do not fail a
    // reload that did push to the desktop.
    if (droppedModules.isEmpty()) return DesktopLegDecision(true, "", affectsOk = false, logLine = "")
    if (possiblyStale.isEmpty()) {
      // Every dropped module is provably Android-only: the desktop app holds none of their code.
      return DesktopLegDecision(
        emitTasks = true,
        note = "ℹ no Desktop task for: $dropped — Android-only module(s), nothing of theirs runs on the desktop",
        affectsOk = false,
        // The desktop leg ran (`emitTasks`), and the dropped modules hold no desktop code.
        targetStale = false,
        logLine = "Desktop leg: no task for $dropped — that module applies an Android (AGP) plugin and has " +
          "no jvm target, so the desktop app contains none of its code and nothing there is stale. The " +
          "other Desktop task(s) ran normally.",
      )
    }
    return DesktopLegDecision(
      emitTasks = true,
      note = "⚠ no Desktop task for: $staleDropped — no `jvm()` / `kotlin(\"jvm\")` target detected",
      affectsOk = false,
      targetStale = true,
      logLine = "WARNING — no Desktop task for $staleDropped: no `jvm()` (KMP) or `kotlin(\"jvm\")` target is " +
        "visible in the module's own build script, so nothing from that module reached the desktop app " +
        "(the other Desktop task(s) still ran). If the target comes from a convention plugin, declare it literally there.",
    )
  }
  // A live desktop app and not one task to push to it: genuinely stale, so never reported green, but only
  // a Desktop-only reload may be inverted to a failure.
  if (possiblyStale.isEmpty() && droppedModules.isNotEmpty()) {
    // The whole changed-file set is Android-only (e.g. an Android device and Desktop selected and
    // `:app/MainActivity.kt` edited): nothing on the desktop is stale. Informational; never touches `ok`.
    return DesktopLegDecision(
      emitTasks = false,
      note = "ℹ Desktop leg skipped — this edit only touches Android-only module(s) ($dropped); the " +
        "desktop app contains none of that code",
      affectsOk = false,
      // The desktop app holds none of that code: informational, never a stale target.
      targetStale = false,
      logLine = "Desktop leg SKIPPED — $dropped applies an Android (AGP) plugin and has no jvm target, so " +
        "the desktop app holds none of that code and nothing there went stale. Edit a file in your shared " +
        "/ desktop module to reload the desktop app.",
    )
  }
  return if (droppedModules.isNotEmpty()) {
    DesktopLegDecision(
      emitTasks = false,
      note = "⚠ Desktop app is RUNNING but was NOT reloaded — no `jvm()` / `kotlin(\"jvm\")` target " +
        "detected in $staleDropped",
      affectsOk = mayAffectOk,
      targetStale = true,
      logLine = "WARNING — Desktop leg SKIPPED for $staleDropped: no `jvm()` (KMP) or `kotlin(\"jvm\")` target " +
        "detected in the module's build script, so the RUNNING desktop app was NOT reloaded and now shows " +
        "stale code. If the target comes from a convention plugin, declare it literally in that module.",
    )
  } else {
    DesktopLegDecision(
      emitTasks = false,
      note = "⚠ Desktop app is RUNNING but was NOT reloaded — no desktop module resolved for this edit",
      affectsOk = mayAffectOk,
      targetStale = true,
      logLine = "WARNING — Desktop leg SKIPPED: no desktop module could be resolved for this reload (no " +
        "changed/active file mapped to a Kotlin module), so the RUNNING desktop app was NOT reloaded and " +
        "now shows stale code. Open/save a file in your desktop module, or set the Gradle module path in " +
        "Settings → Tools → Compose HotSwan.",
    )
  }
}

/**
 * Appends the per-leg notes to a reload result, and sets [HotReloadService.Result.legSkipped] only when a
 * note reports a stale target ([DesktopLegDecision.targetStale] / [iosNoteStale]), never merely because a
 * note exists. [decideDesktopLeg] splits its notes into "a target is stale" and "nothing here is stale"
 * (for example a closed desktop app), and only the first may turn a save amber.
 *
 * The `ok` inversion only applies when [DesktopLegDecision.affectsOk] is set on a plan with no Android or
 * iOS leg; every branch that can invert is a stale branch, so an inverted result also carries
 * `legSkipped = true`.
 */
internal fun applyLegNotes(
  result: HotReloadService.Result,
  plan: ReloadPlan,
  desktop: DesktopLegDecision,
  iosNote: String,
  iosNoteStale: Boolean,
): HotReloadService.Result {
  val withDesktop = if (desktop.note.isEmpty()) {
    result
  } else {
    val merged = "${result.message} (${desktop.note})"
    val stale = result.legSkipped || desktop.targetStale
    val mayInvert = desktop.affectsOk && !plan.includeAndroid && !plan.includeIos
    if (mayInvert && result.ok) {
      result.copy(ok = false, message = merged, legSkipped = stale)
    } else {
      result.copy(message = merged, legSkipped = stale)
    }
  }
  return if (iosNote.isEmpty()) {
    withDesktop
  } else {
    withDesktop.copy(
      message = withDesktop.message + iosNote,
      legSkipped = withDesktop.legSkipped || iosNoteStale,
    )
  }
}

/**
 * Whether the apps this reload targets are alive; see [HotReloadService.isAppRunningOnDevice].
 *
 * @property running drives the tool window's WATCHING vs "please run your app" split.
 * @property serial the live leg's serial ([DESKTOP_DEVICE_SERIAL] for desktop), `""` when not running;
 *   `HotSwanService` maps it to the port it polls stats on, so it must name the leg that is really up.
 * @property deadLeg the selected legs that are not up, joined with `+` (`android`, `desktop`, `ios`), or
 *   `""`.
 */
internal data class AppLivenessDecision(
  val running: Boolean,
  val serial: String,
  val deadLeg: String,
)

/**
 * Decides tool-window liveness across the selected legs. A reachable desktop server or a booted simulator
 * decides `running` only for a plan without Android; with Android in the plan the Android app decides,
 * because it is the leg that hard-fails when dead, while a dead desktop leg is skipped benignly by
 * [decideDesktopLeg]. A dead selected leg is always named in [AppLivenessDecision.deadLeg].
 *
 * @param androidRunningSerial serial where the configured Android package answered `pidof`, else `null`.
 */
internal fun decideAppLiveness(
  plan: ReloadPlan,
  desktopReachable: Boolean,
  androidRunningSerial: String?,
  // Like Desktop, iOS has no adb: a selected `iossim:<UDID>` that is still booted is the "app is up"
  // signal ([firstBootedIosUdid]), passed as the full pseudo-serial.
  iosBootedSerial: String? = null,
): AppLivenessDecision {
  val iosUp = plan.includeIos && iosBootedSerial != null
  if (!plan.includeAndroid && (plan.includeDesktop || plan.includeIos)) {
    // Desktop/iOS-only: no Android leg to mask, so running iff any selected no-adb leg is up. The serial
    // prefers a booted simulator over the desktop pseudo-device; a selected-but-down leg is named in
    // `deadLeg` either way.
    val running = (plan.includeDesktop && desktopReachable) || iosUp
    val serial = when {
      iosUp -> iosBootedSerial.orEmpty()
      plan.includeDesktop && desktopReachable -> DESKTOP_DEVICE_SERIAL
      else -> ""
    }
    val deadLeg = buildString {
      if (plan.includeDesktop && !desktopReachable) append("desktop")
      if (plan.includeIos && !iosUp) {
        if (isNotEmpty()) append("+")
        append("ios")
      }
    }
    return AppLivenessDecision(running = running, serial = serial, deadLeg = deadLeg)
  }
  // Android in the plan: the Android app decides `running`, since it is the leg that hard-fails when
  // dead, and a live desktop server or booted simulator must not mask that. Dead co-selected legs are
  // still named.
  val androidUp = androidRunningSerial != null
  val deadLeg = buildString {
    if (!androidUp) append("android")
    if (plan.includeDesktop && !desktopReachable) {
      if (isNotEmpty()) append("+")
      append("desktop")
    }
    if (plan.includeIos && !iosUp) {
      if (isNotEmpty()) append("+")
      append("ios")
    }
  }
  return AppLivenessDecision(
    running = androidUp,
    serial = androidRunningSerial.orEmpty(),
    deadLeg = deadLeg,
  )
}

/**
 * What the compiler pre-warm actually did, read from Gradle's task outcomes. The pre-warm only hides the
 * cold Kotlin/Native cost if konanc ran; when the module is already built the compile task is UP-TO-DATE
 * and nothing is warmed, which is common because sessions often start on a freshly built tree. So the
 * outcome is reported, including what it costs when nothing was warmed.
 *
 * `executed` follows Gradle's vocabulary: a task line with no outcome suffix ran; `UP-TO-DATE`,
 * `FROM-CACHE`, `NO-SOURCE` and `SKIPPED` did not.
 */
internal fun iosPrewarmOutcomeNote(secs: Double, gradleOutput: String): String {
  val compileLines = gradleOutput.lineSequence()
    .map { it.trim() }
    .filter { it.startsWith("> Task ") && it.contains("compile", ignoreCase = true) }
    .toList()
  val executed = compileLines.count { line ->
    !line.endsWith("UP-TO-DATE") && !line.endsWith("FROM-CACHE") && !line.endsWith("NO-SOURCE") &&
      !line.endsWith("SKIPPED")
  }
  return when {
    executed > 0 ->
      "iOS compiler pre-warm complete in %.1fs — compiled %d task(s), so the Kotlin/Native compiler is "
        .format(secs, executed) +
        "loaded and the first reload takes the warm path"
    // Saying "complete" here would be true and useless: nothing was warmed, and the user is about to
    // pay for that without being told why.
    compileLines.isNotEmpty() ->
      "iOS compiler pre-warm finished in %.1fs but compiled NOTHING — every compile task was already "
        .format(secs) +
        "up to date, so the Kotlin/Native compiler was never loaded and your first reload still pays " +
        "the full cold cost. This is expected when the project " +
        "was built since your last edit."
    // No task lines at all: the run said nothing this function understands. Report the gap rather than
    // guessing an outcome from a duration.
    else ->
      "iOS compiler pre-warm finished in %.1fs; Gradle reported no compile task, so whether anything "
        .format(secs) +
        "was warmed is unknown"
  }
}
