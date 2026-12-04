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
 * Boots the selected iOS simulator, the remedy HotSwan names when it reports a simulator "is not booted".
 * The work is [HotSwanService.bootIosSimulator]; this class is only the menu entry, enabled only while an
 * iOS simulator is among the selected reload targets.
 */
class IosBootAction : AnAction(), DumbAware {

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: return
    HotSwanService.getInstance(project).bootIosSimulator()
  }

  override fun update(e: AnActionEvent) {
    val project = e.project
    e.presentation.isEnabled = project != null && runCatching {
      planReloadTargets(HotSwanSettings.getInstance(project).getSelectedSerials()).includeIos
    }.getOrDefault(false)
  }

  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}
