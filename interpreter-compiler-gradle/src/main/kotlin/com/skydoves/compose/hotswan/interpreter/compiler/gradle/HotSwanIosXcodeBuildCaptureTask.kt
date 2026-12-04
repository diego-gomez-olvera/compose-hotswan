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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Keeps the manifests an Xcode simulator build links ([captureIosXcodeBuildManifests]), so a relaunch can re-seed the
 * instant-reload baseline from the build the simulator has installed ([iosXcodeBuildCapture]).
 *
 * A finalizer of `embedAndSignAppleFrameworkForXcode`, not an action on it: KGP skips the embed for a static
 * framework, and a skipped task runs no action while its finalizers still run. It declares no output, so it runs on
 * every Xcode build and keeps what that build links.
 *
 * Internal like [HotSwanIosDeltaWitnessTask]: only the plugin registers it.
 */
@DisableCachingByDefault(because = "Keeps the manifests the current Xcode build links; reads Xcode's environment and declares no output")
internal abstract class HotSwanIosXcodeBuildCaptureTask : DefaultTask() {

  /**
   * Every manifest the framework links: the owning module's and each dependency module's. A file collection read in the
   * action, never a provider mapped from it: the dependency modules' files name their simulator compiles as producers,
   * and Gradle refuses to read a mapped provider before its producers ran, which a device build or an archive (no
   * simulator compile in the graph) never does. A missing file is simply not kept.
   */
  @get:Internal
  abstract val manifestFiles: ConfigurableFileCollection

  @TaskAction
  fun capture() {
    val paths = manifestFiles.files.map { it.path }
    // Xcode's own variable, read at execution: only a simulator build is what the seed is ever asked about.
    val kept = captureIosXcodeBuildManifests(paths, System.getenv("PLATFORM_NAME"))
    logger.info("hotswan-ios: kept {} of {} manifest(s) this Xcode build links, for a relaunch's re-seed", kept, paths.size)
  }
}
