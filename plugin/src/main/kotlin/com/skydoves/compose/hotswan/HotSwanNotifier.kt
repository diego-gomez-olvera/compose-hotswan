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
import com.intellij.openapi.project.Project

object HotSwanNotifier {

  private const val GROUP_ID = "Compose HotSwan"

  /** Action button shown alongside a balloon notification. */
  data class Action(val label: String, val onClick: () -> Unit)

  fun info(project: Project, content: String) {
    notify(project, content, NotificationType.INFORMATION, emptyList())
  }

  fun info(project: Project, content: String, vararg actions: Action) {
    notify(project, content, NotificationType.INFORMATION, actions.toList())
  }

  fun warning(project: Project, content: String) {
    notify(project, content, NotificationType.WARNING, emptyList())
  }

  fun warning(project: Project, content: String, vararg actions: Action) {
    notify(project, content, NotificationType.WARNING, actions.toList())
  }

  /**
   * A red balloon, reserved for a failure the user cannot read anywhere else.
   *
   * The reload paths report failures as red lines in the log instead, since a recoverable failure shown
   * as a red banner reads as something badly wrong. The remaining caller is [HotReloadAction], whose output
   * never reaches the log (see its KDoc). Before adding another, check that the failure is not already
   * logged; if it is, log it and stop.
   */
  fun error(project: Project, content: String) {
    notify(project, content, NotificationType.ERROR, emptyList())
  }

  /**
   * The one place that knows the notification group id and survives its absence.
   *
   * There is no plugin-level balloon switch: `plugin.xml` registers the `Compose HotSwan` notification
   * group, so *Settings | Appearance & Behavior | Notifications* turns these popups off, including those
   * that call `NotificationGroupManager` directly. Do not add a suppression check here; route new balloons
   * through this funnel and let the platform decide whether they pop.
   */
  private fun notify(
    project: Project,
    content: String,
    type: NotificationType,
    actions: List<Action>,
  ) {
    // Null-guarded: a stripped IDE or a headless test fixture has no registered group, and an NPE here
    // would reach the reload coroutine's outer catch and skip its deferred-change drain.
    val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return
    val notification = group.createNotification(content, type)
    actions.forEach { action ->
      notification.addAction(NotificationAction.createSimple(action.label) { action.onClick() })
    }
    notification.notify(project)
  }
}
