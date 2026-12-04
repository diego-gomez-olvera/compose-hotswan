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

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import org.jetbrains.plugins.gradle.service.project.GradleProjectResolverUtil
import java.io.File

/**
 * Gradle project paths from the model the IDE imported at Gradle sync. The only file that names the IDE's Gradle
 * plugin API, an optional dependency (`hotswan-gradle-tooling.xml`): without it, loading this object fails and the
 * caller reads `settings.gradle` instead.
 *
 * Exact where the settings scan can only guess: a helper that computes a module's name and `projectDir`
 * (`includeModule("feature/a")` registering `:feature-a`, #29) is evaluated by Gradle, not by a regex.
 */
internal object GradleModelPaths {

  /**
   * The Gradle path (`:feature-a`) of the synced project whose directory is [moduleDir], or `null` when no synced
   * module lives there or it belongs to an included build. A project imports as several modules with the project's
   * directory (a holder plus one per source set); `getGradleIdentityPathOrNull` drops the source set of a module typed
   * `sourceSet`, and the shortest path wins in case an IDE types them otherwise. An included build's path drops its
   * build name (`:sub`, not `:incl:sub`), which the root build cannot run, so those are left to the caller.
   */
  fun gradlePathFor(project: Project, moduleDir: File): String? {
    // String comparisons, no file system call: routing runs this several times per save, on the EDT too.
    val target = normalized(moduleDir.path)
    val root = project.basePath?.let(::normalized) ?: return null
    return runReadAction {
      ModuleManager.getInstance(project).modules.asSequence()
        .filter { module ->
          val dir = ExternalSystemApiUtil.getExternalProjectPath(module)
          val rootDir = ExternalSystemApiUtil.getExternalRootProjectPath(module)
          dir != null && rootDir != null &&
            FileUtil.pathsEqual(normalized(dir), target) && FileUtil.pathsEqual(normalized(rootDir), root)
        }
        .mapNotNull { GradleProjectResolverUtil.getGradleIdentityPathOrNull(it)?.takeIf { p -> p.startsWith(":") && p != ":" } }
        .minByOrNull { it.length }
    }
  }

  /**
   * The directory of the synced project whose Gradle path is [gradlePath], the inverse of [gradlePathFor], or `null`
   * when no synced module has it. A project whose directory is not its path spelled with `/` (`include(":lib")` with
   * `project(":lib").projectDir = file("libs/lib")`, #29) is found here and nowhere else.
   */
  fun dirFor(project: Project, gradlePath: String): File? {
    val root = project.basePath?.let(::normalized) ?: return null
    return runReadAction {
      ModuleManager.getInstance(project).modules.asSequence()
        .filter { module ->
          val rootDir = ExternalSystemApiUtil.getExternalRootProjectPath(module)
          rootDir != null && FileUtil.pathsEqual(normalized(rootDir), root) &&
            GradleProjectResolverUtil.getGradleIdentityPathOrNull(module) == gradlePath
        }
        .mapNotNull { ExternalSystemApiUtil.getExternalProjectPath(it)?.let(::File) }
        .firstOrNull()
    }
  }

  private fun normalized(path: String): String = FileUtil.toSystemIndependentName(File(path).absoluteFile.normalize().path)
}
