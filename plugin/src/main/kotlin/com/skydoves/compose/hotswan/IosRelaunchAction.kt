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
import com.intellij.openapi.project.DumbAware

/**
 * Relaunches the selected iOS simulator's app.
 *
 * The product names this remedy in its own messages: the crash-containment pressure note ends "relaunch
 * to reset it", and a relaunch is the only thing that re-arms the delta tier once a full leg has
 * warm-restarted the app onto a delivered framework (which latches `delta-superseded` for the rest of that
 * process's life).
 *
 * The work is [HotSwanService.relaunchIosApp]; this class is only the menu entry. Enabled only when an iOS
 * simulator is among the selected reload targets.
 */
class IosRelaunchAction : AnAction(), DumbAware {

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    HotSwanService.getInstance(project).relaunchIosApp()
  }

  override fun update(e: AnActionEvent) {
    val project = e.project
    e.presentation.isEnabled = project != null && iosIsSelected(project)
  }

  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  /** iOS among the selected reload targets. Total: a settings or plan failure disables rather than throws. */
  private fun iosIsSelected(project: com.intellij.openapi.project.Project): Boolean = runCatching {
    planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()).includeIos
  }.getOrDefault(false)
}
