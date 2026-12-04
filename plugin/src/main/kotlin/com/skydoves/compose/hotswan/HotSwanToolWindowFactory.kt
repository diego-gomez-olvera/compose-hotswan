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

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import com.skydoves.compose.hotswan.inspector.InspectorPanel
import com.skydoves.compose.hotswan.timeline.ScreenshotTimelinePanel

class HotSwanToolWindowFactory : ToolWindowFactory {

  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val contentFactory = ContentFactory.getInstance()

    val logPanel = HotSwanToolWindow(project)
    Disposer.register(toolWindow.disposable, logPanel)
    val logContent = contentFactory.createContent(logPanel.getContent(), "Console", false)
    toolWindow.contentManager.addContent(logContent)

    val timelinePanel = ScreenshotTimelinePanel(project)
    Disposer.register(toolWindow.disposable, timelinePanel)
    val timelineContent = contentFactory.createContent(timelinePanel.getContent(), "Snapshot", false)
    toolWindow.contentManager.addContent(timelineContent)

    val inspectorPanel = InspectorPanel(project)
    Disposer.register(toolWindow.disposable, inspectorPanel)
    val inspectorContent = contentFactory.createContent(inspectorPanel.getContent(), "Inspector", false)
    toolWindow.contentManager.addContent(inspectorContent)
  }

  override fun shouldBeAvailable(project: Project): Boolean = true
}
