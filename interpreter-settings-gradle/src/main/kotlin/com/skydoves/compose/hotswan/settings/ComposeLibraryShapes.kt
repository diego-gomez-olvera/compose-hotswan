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
package com.skydoves.compose.hotswan.settings

import org.gradle.api.Project

/**
 * Which modules get HotSwan: the rule the compiler plugin's own hand-off (`registerPropagationTarget`) uses, kept
 * here because this artifact cannot load that class. Both are tested against the same table,
 * `testdata/compose-library-shapes.txt`, so a change to one that is not made to the other goes red.
 *
 * A Compose module of one of three library shapes: `com.android.library`, AGP-KMP's
 * `com.android.kotlin.multiplatform.library`, and a Kotlin Multiplatform module with no Android plugin (an iOS or
 * desktop UI library). The Compose gate matters: without Compose the compiler plugin would still rewrite the module
 * while skipping the runtime its rewritten code calls. The KMP shape stands down for any module Android identifies, so
 * an application module is never instrumented by this rule; the user applies HotSwan there.
 */
internal object ComposeLibraryShapes {

  private const val COMPOSE_PLUGIN_ID: String = "org.jetbrains.kotlin.plugin.compose"
  private const val ANDROID_BASE_PLUGIN_ID: String = "com.android.base"
  private const val ANDROID_LIBRARY_PLUGIN_ID: String = "com.android.library"
  private const val ANDROID_KMP_LIBRARY_PLUGIN_ID: String = "com.android.kotlin.multiplatform.library"
  private const val KOTLIN_MULTIPLATFORM_PLUGIN_ID: String = "org.jetbrains.kotlin.multiplatform"

  private val SHAPE_PLUGIN_IDS: List<String> = listOf(
    ANDROID_LIBRARY_PLUGIN_ID,
    ANDROID_KMP_LIBRARY_PLUGIN_ID,
    KOTLIN_MULTIPLATFORM_PLUGIN_ID,
  )

  /** Runs [action] when [project] turns out to be a Compose library. `withPlugin` replays, so order does not matter. */
  fun whenComposeLibrary(project: Project, action: () -> Unit) {
    SHAPE_PLUGIN_IDS.forEach { shapePluginId ->
      project.pluginManager.withPlugin(shapePluginId) {
        project.pluginManager.withPlugin(COMPOSE_PLUGIN_ID) {
          if (admits(shapePluginId, hasAndroidPlugin(project))) action()
        }
      }
    }
  }

  fun admits(shapePluginId: String, hasAndroidPlugin: Boolean): Boolean =
    shapePluginId != KOTLIN_MULTIPLATFORM_PLUGIN_ID || !hasAndroidPlugin

  private fun hasAndroidPlugin(project: Project): Boolean =
    project.pluginManager.hasPlugin(ANDROID_BASE_PLUGIN_ID) ||
      project.pluginManager.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID)
}
