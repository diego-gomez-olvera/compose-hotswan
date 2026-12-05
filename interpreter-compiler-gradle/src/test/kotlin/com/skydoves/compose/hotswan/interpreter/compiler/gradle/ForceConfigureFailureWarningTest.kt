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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.forceConfigureFailureWarning
import org.gradle.api.ProjectConfigurationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The warning for a module `propagateToSubprojects` could not force-configure must say what Gradle does next.
 *
 * Measured on 2.4.1 with a module whose build script throws: without configure-on-demand the build failed right after
 * the warning said "This is non-fatal" (issue #62); with configure-on-demand it passed when no requested task needed
 * the module and failed when one did.
 */
class ForceConfigureFailureWarningTest {

  private val moduleFailure = ProjectConfigurationException(
    "A problem occurred configuring project ':shared:model'.",
    IllegalStateException("boom"),
  )

  @Test fun `a module's own failure without configure-on-demand says the build fails`() {
    val warning = forceConfigureFailureWarning(":shared:model", moduleFailure, configureOnDemand = false)
    assertTrue(warning, warning.startsWith("[HotSwan v2] Could not force-configure :shared:model "))
    assertTrue(warning, warning.contains("ProjectConfigurationException"))
    assertTrue(warning, warning.endsWith("so the build fails with that error."))
    assertFalse(warning, warning.contains("non-fatal"))
  }

  @Test fun `a module's own failure under configure-on-demand says when the build fails`() {
    val warning = forceConfigureFailureWarning(":shared:model", moduleFailure, configureOnDemand = true)
    assertTrue(warning, warning.endsWith("the build fails too if a task it runs needs that module."))
    assertFalse(warning, warning.contains("non-fatal"))
  }

  @Test fun `any other error makes no claim about the build`() {
    for (configureOnDemand in listOf(false, true)) {
      val warning = forceConfigureFailureWarning(":lib", IllegalStateException("busy"), configureOnDemand)
      assertTrue(warning, warning.endsWith("until it is configured by another task."))
      assertFalse(warning, warning.contains("non-fatal"))
      assertFalse(warning, warning.contains("build fails"))
    }
  }
}
