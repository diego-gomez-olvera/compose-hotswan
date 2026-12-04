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

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task

/**
 * "Hot Reload" action: the on-demand form (toolbar / Ctrl+Shift+F11) of the reload that
 * [HotSwanService] runs on save.
 *
 * Runs the Gradle plugin's `hotReload<Variant>` task on the module of the current file (recompile,
 * extract `build/hotswan-v2/interp{,-coroutine}/<variant>/`, socket-push to the running app's
 * `HotSwanV2Server` on port 8601), with no JVMTI redefine and no `Activity.recreate()`. See
 * [HotReloadService].
 *
 * The auto-save path reports failures as red log rows (`isError` entries). This standalone path reports
 * them with balloons instead, for two reasons:
 *
 *  1. Its output never reaches the tool-window log. [HotReloadService.run] reports through `onLog`, and
 *     here that is `{ indicator.text2 = it }`, which disappears when the task ends. Without the balloons
 *     a failed Ctrl+Shift+F11 would be silent.
 *  2. It balloons on success, so silence must not come to mean success.
 *
 * While a HotSwan session runs, a press on a project Kotlin file goes through the session instead and
 * reports in its log like a save.
 *
 * `nothingApplied` is a warning with a way forward; only a genuine failure is red.
 * All balloons go through [HotSwanNotifier], so the `Compose HotSwan` notification group can be switched
 * off in the IDE's Notifications settings. If this path is ever wired into the tool-window log, revisit
 * reason 1; reason 2 stands on its own.
 */
class HotReloadAction : AnAction(), com.intellij.openapi.project.DumbAware {

  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabledAndVisible = e.project != null
    e.presentation.text = "Hot Reload"
    e.presentation.description =
      "Recompile + push the changed module's interpreter bytecode to the running app (no JVMTI redefine)"
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    val service = HotReloadService.getInstance(project)
    val settings = HotSwanSettings.getInstance(project)

    val activeFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
    val activeFilePath = activeFile?.path
    // With a session running, a Kotlin file of this project goes through it (its queue, literal and iOS
    // routes, log). Anything else builds on its own and waits at the build permit for any build in flight,
    // so the two never share the incremental caches.
    val session = HotSwanService.getInstance(project)
    val sessionFile = activeFile?.takeIf { !it.isDirectory }?.path
    if (sessionFile != null && manualReloadRoute(session.isRunning, sessionFile, project.basePath) == ManualReloadRoute.SESSION) {
      session.triggerManualReload(sessionFile)
      return
    }
    val module = settings.v2GradleModulePath.trim().ifEmpty {
      activeFilePath?.let { service.hotReloadModuleGradlePathForFile(it) }
    }
    // Desktop KMP: `hotswanReloadJvmMain` lives on the file's own `jvm()` module (e.g. `:app:shared`), not
    // the Android-redirected `module` above, so a simultaneous Android+Desktop reload routes each leg to
    // the right module.
    val desktopModule = activeFilePath?.let { service.hotReloadModuleGradlePathForFile(it, preferOwningModule = true) }
    // iOS-simulator KMP: likewise, `hotswanReloadIosSimulatorArm64` lives on the module declaring the target.
    val iosModule = activeFilePath?.let { service.hotReloadModuleGradlePathForFile(it, preferOwningModule = true) }
    if (module == null) {
      if (activeFilePath == null) {
        notifyNoModule(project)
        return
      }
      if (!service.beginManualReload()) {
        HotSwanNotifier.warning(project, "HotSwan: a manual hot reload is already running.")
        return
      }
      // The build scripts did not say; Gradle may (a convention plugin, HotSwan by propagation), and asking it is a
      // build, so off the EDT.
      ProgressManager.getInstance().run(
        object : Task.Backgroundable(project, "HotSwan: finding the module to reload", true) {
          private var queued = false

          override fun run(indicator: ProgressIndicator) {
            val log: (String) -> Unit = { indicator.text2 = it }
            val routed = service.routeFileForManualReload(activeFilePath, preferOwningModule = false, log)
            if (routed == null) {
              notifyNoModule(project)
              return
            }
            val owning = service.routeFileForManualReload(activeFilePath, preferOwningModule = true, log)
            queueManualReload(project, service, routed, owning, owning, activeFilePath)
            queued = true
          }

          // The reload task queued above owns the guard from here; only a press that queued nothing releases it.
          override fun onFinished() {
            if (!queued) service.endManualReload()
          }
        },
      )
      return
    }

    // Claimed after the module resolution, which can throw, and released if the task is never queued: a
    // leaked guard would refuse every later press.
    if (!service.beginManualReload()) {
      HotSwanNotifier.warning(project, "HotSwan: a manual hot reload is already running.")
      return
    }
    try {
      queueManualReload(project, service, module, desktopModule, iosModule, activeFilePath)
    } catch (t: Throwable) {
      service.endManualReload()
      throw t
    }
  }

  private fun notifyNoModule(project: com.intellij.openapi.project.Project) {
    HotSwanNotifier.error(
      project,
      "HotSwan: couldn't determine a hot-reload-enabled Gradle module for the active file. " +
        "Set it in Settings → Tools → Compose HotSwan → 'Gradle module path' (e.g. ':feature:home').",
    )
  }

  private fun queueManualReload(
    project: com.intellij.openapi.project.Project,
    service: HotReloadService,
    module: String,
    desktopModule: String?,
    iosModule: String?,
    activeFilePath: String?,
  ) {
    ProgressManager.getInstance().run(
      object : Task.Backgroundable(project, "HotSwan: $module hot reload", true) {
        override fun run(indicator: ProgressIndicator) {
          val result = service.run(
            listOf(module),
            // The Desktop leg resolves its own task per module and skips modules without a `jvm()`
            // target, so pass the file's owning module (or nothing), never `module`, which may be the
            // Android app module.
            desktopModuleGradlePaths = listOfNotNull(desktopModule),
            // Same for the iOS leg and modules without an iOS-simulator target.
            iosModuleGradlePaths = listOfNotNull(iosModule),
            // The active file is the manual trigger's changed-file set; feeds the iOS phase-1 pre-gate.
            changedFiles = listOfNotNull(activeFilePath),
          ) { indicator.text2 = it }
          when {
            result.ok ->
              HotSwanNotifier.info(project, "HotSwan: ${result.message} — $module")
            // The progress bar's own cancel reaches the build; nothing failed.
            reloadWasCancelled(result.message) ->
              HotSwanNotifier.info(project, "HotSwan: $module hot reload cancelled")
            // Build and push succeeded but the edit could not apply in-process: a warning with the
            // reinstall remedy, not a red error.
            result.nothingApplied ->
              HotSwanNotifier.warning(project, "HotSwan: $module — ${result.message}")
            else ->
              HotSwanNotifier.error(project, "HotSwan: $module failed — ${result.message}")
          }
        }

        // Called after `run` returns or the task is cancelled, so the guard cannot leak.
        override fun onFinished() = service.endManualReload()
      },
    )
  }
}

/** Where a manual Hot Reload press goes. */
internal enum class ManualReloadRoute { SESSION, STANDALONE }

/**
 * A Kotlin file the session watches goes through the session, as its save would. Everything else
 * (no session, no file, a directory, a resource, a test or generated source, a file outside the project)
 * builds on its own, kept off any build in flight by the build permit. Pure; [activeFilePath] is a regular
 * file, never a directory.
 */
internal fun manualReloadRoute(sessionRunning: Boolean, activeFilePath: String?, basePath: String?): ManualReloadRoute =
  when {
    sessionRunning && activeFilePath != null && activeFilePath.endsWith(".kt") && basePath != null &&
      com.skydoves.compose.hotswan.watcher.FileChangeWatcher.isWatchableProjectSource(activeFilePath, basePath) ->
      ManualReloadRoute.SESSION
    else -> ManualReloadRoute.STANDALONE
  }
