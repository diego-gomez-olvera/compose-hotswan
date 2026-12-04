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

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.Consumer
import java.awt.Component
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean

// HotSwan's state where it is visible without the tool window: a status-bar widget, and a one-time hint when
// a Kotlin save lands while the session is stopped, so saves never silently do nothing.

internal const val HOTSWAN_STATUS_WIDGET_ID: String = "HotSwanStatus"

/** The status-bar text for [state], and for the last save's [lastHealth] ([ReloadOutcome.health]). Pure. */
internal fun hotSwanStatusText(state: ReloadState, lastHealth: String?): String = when (state) {
  ReloadState.IDLE -> "HotSwan: stopped"
  ReloadState.PREPARING, ReloadState.COMPILING, ReloadState.RELOADING -> "HotSwan: reloading…"
  ReloadState.ERROR -> "HotSwan: last save failed"
  ReloadState.WATCHING -> when (lastHealth) {
    "partial_reinstall" -> "HotSwan: watching (last save partial)"
    "nothing_applied", "failed", "restart_required" -> "HotSwan: watching (last save did not apply)"
    else -> "HotSwan: watching"
  }
}

/** Whether a save of [fileName] warrants the one-time "HotSwan is stopped" hint. Pure. */
internal fun shouldHintStoppedOnSave(fileName: String, state: ReloadState, alreadyHinted: Boolean): Boolean =
  !alreadyHinted && state == ReloadState.IDLE && fileName.endsWith(".kt")

internal class HotSwanStatusBarWidgetFactory : StatusBarWidgetFactory {
  override fun getId(): String = HOTSWAN_STATUS_WIDGET_ID
  override fun getDisplayName(): String = "Compose HotSwan"
  override fun isAvailable(project: Project): Boolean = true
  override fun createWidget(project: Project): StatusBarWidget = HotSwanStatusBarWidget(project)
  override fun disposeWidget(widget: StatusBarWidget) = Disposer.dispose(widget)
  override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true
}

internal class HotSwanStatusBarWidget(
  private val project: Project,
) : StatusBarWidget, StatusBarWidget.TextPresentation, HotSwanStateListener {

  @Volatile private var statusBar: StatusBar? = null

  private val service: HotSwanService get() = HotSwanService.getInstance(project)

  override fun ID(): String = HOTSWAN_STATUS_WIDGET_ID

  override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

  override fun install(statusBar: StatusBar) {
    this.statusBar = statusBar
    service.addListener(this)
  }

  override fun dispose() {
    service.removeListener(this)
    statusBar = null
  }

  override fun getText(): String = hotSwanStatusText(service.state, service.lastReloadResult?.health)

  override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

  override fun getTooltipText(): String = "Compose HotSwan: click to open the HotSwan tool window"

  override fun getClickConsumer(): Consumer<MouseEvent> = Consumer {
    ToolWindowManager.getInstance(project).getToolWindow("HotSwan")?.activate(null)
  }

  // State changes arrive on reload threads; the status bar is repainted on the EDT.
  override fun onStateChanged(state: ReloadState) {
    ApplicationManager.getApplication().invokeLater({ statusBar?.updateWidget(ID()) }, project.disposed)
  }

  override fun onLogEntry(entry: LogEntry) = Unit
}

/**
 * The one-time hint when a Kotlin save lands while HotSwan is stopped. Only for a file of a module with
 * HotSwan applied, checked off the EDT (it reads build scripts), and once per project per IDE session.
 */
internal class HotSwanIdleSaveHint(private val project: Project) : FileDocumentManagerListener {

  private val hinted = AtomicBoolean(false)

  override fun beforeDocumentSaving(document: Document) {
    if (project.isDisposed) return
    val file = FileDocumentManager.getInstance().getFile(document) ?: return
    if (!shouldHintStoppedOnSave(file.name, HotSwanService.getInstance(project).state, hinted.get())) return
    if (!ProjectFileIndex.getInstance(project).isInContent(file)) return
    ApplicationManager.getApplication().executeOnPooledThread {
      if (project.isDisposed) return@executeOnPooledThread
      val hotSwanModule = HotReloadService.getInstance(project).hotReloadModuleGradlePathOrKnown(file.path, preferOwningModule = true)
      if (hotSwanModule == null || !hinted.compareAndSet(false, true)) return@executeOnPooledThread
      NotificationGroupManager.getInstance()
        .getNotificationGroup("Compose HotSwan")
        .createNotification(
          "HotSwan is stopped, so this save was not reloaded. Start it to hot-reload your saves.",
          NotificationType.INFORMATION,
        )
        .addAction(
          NotificationAction.createSimpleExpiring("Start HotSwan") {
            HotSwanService.getInstance(project).let { if (!it.isRunning) it.toggle() }
          },
        )
        .notify(project)
    }
  }
}
