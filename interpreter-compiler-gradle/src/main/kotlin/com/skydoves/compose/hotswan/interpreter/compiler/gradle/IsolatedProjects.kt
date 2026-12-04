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

import org.gradle.api.Project
import org.gradle.api.configuration.BuildFeatures
import javax.inject.Inject

/**
 * Whether this build runs with Gradle's isolated projects (`org.gradle.unsafe.isolated-projects=true`), where a
 * project may not read or change another project's model while configuring.
 *
 * Asked through Gradle's own `BuildFeatures`, which also answers for a request made on the command line. `false`
 * on a Gradle without that API (before 8.5), which has no isolated projects to honour either.
 *
 * Also `true` in the `hotswan` CLI's discovery run of an isolated-projects build ([DISCOVERY_PROPERTY]): that run turns
 * isolation off to read every module, and must still describe the modules the real build reaches.
 */
internal object IsolatedProjects {

  /** Set only by the CLI's discovery run; must equal the CLI's `DISCOVERY_ISOLATED_PROPERTY`. */
  const val DISCOVERY_PROPERTY: String = "hotswan.cli.isolatedProjects"

  fun active(project: Project): Boolean =
    project.providers.gradleProperty(DISCOVERY_PROPERTY).orNull == "true" ||
      runCatching {
        project.objects.newInstance(FeaturesHolder::class.java).features.isolatedProjects.active.getOrElse(false)
      }.getOrDefault(false)

  internal abstract class FeaturesHolder @Inject constructor(val features: BuildFeatures)
}
