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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The link pre-warm's task path and base name, pinned against what a real build actually uses.
 *
 * The task name is composed from a constant in this module and a naming rule in the Gradle plugin, so
 * a literal on each side can silently drift apart. The expected string below is the task a real build
 * runs.
 *
 * The base-name rule matters just as much: the Gradle side hard-refuses anything outside
 * `[a-z][a-z0-9]*` (`iosReloadBaseNameRejection`), because Kotlin/Native abbreviates the base name into
 * the framework's ObjC class prefix and a lossy collision there is a silent stale reload. A pre-warm
 * name that fails that rule would fail every session's link with a GradleException.
 */
class IosPrewarmLinkTaskTest {

  @Test
  fun `the composed task path is the one a real build runs`() {
    assertEquals(
      ":app:shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64",
      iosPrewarmLinkTaskFor(IosEntryModule(":app:shared", "IosSimulatorArm64")),
    )
  }

  @Test
  fun `a root-level entry module composes without a doubled colon`() {
    assertEquals(
      ":linkHotswanReloadDebugFrameworkIosSimulatorArm64",
      iosPrewarmLinkTaskFor(IosEntryModule(":", "IosSimulatorArm64")),
    )
  }

  @Test
  fun `the pre-warm base name satisfies the Gradle side's rejection rule`() {
    val name = iosPrewarmLinkBaseName(1_789_790_000_000L)
    assertTrue("must be lowercase-alnum starting with a letter: $name", Regex("[a-z][a-z0-9]*").matches(name))
  }

  @Test
  fun `the base name uses a stem no delivery ever mints, so its output cannot be mistaken for a reload`() {
    val name = iosPrewarmLinkBaseName(1_789_790_000_000L)
    assertTrue(name, name.startsWith("hotswanprewarm"))
    // `hotswanreload…` is the delivered stem. A pre-warm must never collide with it.
    assertTrue("must not look like a delivered reload: $name", !name.startsWith("hotswanreload"))
  }

  @Test
  fun `two pre-warms in the same session do not reuse a base name`() {
    assertTrue(iosPrewarmLinkBaseName(1L) != iosPrewarmLinkBaseName(2L))
  }
}
