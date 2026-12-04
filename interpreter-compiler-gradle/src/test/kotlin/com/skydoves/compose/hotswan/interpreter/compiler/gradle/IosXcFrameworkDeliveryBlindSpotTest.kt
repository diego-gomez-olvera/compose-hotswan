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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosXcFrameworkDeliveryBlindSpotWarning
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `.xcframework` / SwiftPM `binaryTarget` delivery shape must not be a silent no-op.
 *
 * Some apps have no Embed & Sign phase: an Xcode build phase runs
 * `./gradlew app-shared:assembleSharedDebugXCFramework`, and a `Package.swift` consumes the result as a
 * `.binaryTarget(path: ".../shared.xcframework")`. That graph schedules no `hotswan*` task even with
 * `-PhotswanIosDynamicCache=true`, because both hooks miss:
 * `assemble<BuildType>AppleFrameworkForXcode<Target>` is not an `XCFramework` task name, and
 * `embedAndSignAppleFrameworkForXcode` (which KGP registers as a placeholder `DefaultTask` even outside
 * Xcode, so the `finalizedBy` really is attached) is never in the graph.
 *
 * On an Embed & Sign chain, by contrast, `allTasks` does contain the packaging task, because a
 * `finalizedBy` finaliser is a member of the ready graph.
 *
 * These tests pin the whole decision core plus the sentences a developer acts on.
 */
class IosXcFrameworkDeliveryBlindSpotTest {

  private val projectPath = ":app-shared"
  private val frameworkTaskPath = ":app-shared:hotswanIosDynamicFrameworkIosSimulatorArm64"
  private val packageTaskPath = ":app-shared:hotswanIosDynamicCachePackageIosSimulatorArm64"

  /** The `XCFramework`-bearing slice of a real `assembleSharedDebugXCFramework` graph. */
  private val xcFrameworkDelivery: Set<String> = setOf(
    ":app-shared:compileKotlinIosSimulatorArm64",
    ":app-shared:linkDebugFrameworkIosArm64",
    ":app-shared:linkDebugFrameworkIosSimulatorArm64",
    ":app-shared:assembleDebugIosFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugIosSimulatorFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugMacosFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugTvosFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugTvosSimulatorFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugWatchosFatFrameworkForSharedXCFramework",
    ":app-shared:assembleDebugWatchosSimulatorFatFrameworkForSharedXCFramework",
    ":app-shared:assembleSharedDebugXCFramework",
  )

  /** An `:app:shared:embedAndSignAppleFrameworkForXcode` task graph with the flag on. */
  private val embedAndSignChain: Set<String> = setOf(
    ":app:shared:hotswanGenerateIosStubsIosSimulatorArm64",
    ":app:shared:hotswanIosDynamicCacheIosSimulatorArm64",
    ":app:shared:hotswanIosDynamicFrameworkIosSimulatorArm64",
    ":app:shared:assembleDebugAppleFrameworkForXcodeIosSimulatorArm64",
    ":app:shared:symbolicLinkToAssembleDebugAppleFrameworkForXcodeIosSimulatorArm64",
    ":app:shared:validateArchitecturesForEmbedAndSignAppleFrameworkForXcode",
    ":app:shared:embedAndSignAppleFrameworkForXcode",
    ":app:shared:hotswanIosDynamicCachePackageIosSimulatorArm64",
  )

  private fun warn(
    graph: Set<String>,
    projectPath: String = this.projectPath,
    packageTaskPath: String = this.packageTaskPath,
    alreadyReported: Boolean = false,
  ): String? = iosXcFrameworkDeliveryBlindSpotWarning(
    scheduledTaskPaths = graph,
    projectPath = projectPath,
    targetName = "iosSimulatorArm64",
    frameworkTaskPath = frameworkTaskPath,
    packageTaskPath = packageTaskPath,
    alreadyReported = alreadyReported,
  )

  // ---- It fires on the shape that is actually broken ----

  @Test
  fun `a real xcframework delivery graph warns`() {
    assertNotNull(
      "zero hotswan tasks and an .xcframework being assembled — the developer must be told",
      warn(xcFrameworkDelivery),
    )
  }

  @Test
  fun `the warning names the delivery it saw, the missing packaging step and the framework relink`() {
    val message = warn(xcFrameworkDelivery)!!
    assertTrue(
      "the .xcframework assembly it detected must be named, not merely alluded to: $message",
      message.contains(":app-shared:assembleSharedDebugXCFramework"),
    )
    assertTrue(
      "the fat feeder is part of the same delivery and is named too: $message",
      message.contains(":app-shared:assembleDebugIosSimulatorFatFrameworkForSharedXCFramework"),
    )
    assertTrue("the packaging step is the missing half: $message", message.contains(packageTaskPath))
    assertTrue("the dynamic relink is named too: $message", message.contains(frameworkTaskPath))
    assertTrue(
      "the flag that armed the leg must be named so the reader can turn it off: $message",
      message.contains("hotswanIosDynamicCache=true"),
    )
  }

  @Test
  fun `the warning states the honest consequence - the app still works, only the tier is unreachable`() {
    val message = warn(xcFrameworkDelivery)!!
    assertTrue(
      "it must say the app is fine, or a reader will hunt a breakage that does not exist: $message",
      message.contains("Nothing is broken"),
    )
    assertTrue(
      "it must say what is actually shipped instead: $message",
      message.contains("STATIC framework"),
    )
    assertTrue(
      "and what a reload does instead: $message",
      message.contains("falls\n  back to the full relink leg"),
    )
  }

  @Test
  fun `the warning explains why it cannot be wired, and gives the delivery shape that works`() {
    val message = warn(xcFrameworkDelivery)!!
    assertTrue(
      "the root cause is the window, not a missing hook: $message",
      message.contains("before Xcode seals it"),
    )
    assertTrue(
      "the SwiftPM binaryTarget shape is the one without the window: $message",
      message.contains("SwiftPM binaryTarget"),
    )
    assertTrue(
      "the remedy must be the concrete Xcode change, with the task to call: $message",
      message.contains("./gradlew :app-shared:embedAndSignAppleFrameworkForXcode"),
    )
    assertTrue(
      "…and the Xcode phase that goes with it: $message",
      message.contains("Embed & Sign"),
    )
  }

  @Test
  fun `the warning states the direction it fails - shapes it cannot see stay silent`() {
    val message = warn(xcFrameworkDelivery)!!
    assertTrue(
      "an undetected delivery must be published as a LIMIT, never implied to be covered: $message",
      message.contains("stays silent"),
    )
    assertTrue(
      "the once-per-project + configuration-cache contract must be stated: $message",
      message.contains("Reported once per project") && message.contains("configuration-cache"),
    )
  }

  // ---- Silence, in every direction it must be silent ----

  @Test
  fun `a working embed-and-sign chain is silent, for BOTH of its two reasons`() {
    // Two independent reasons, and the first alone would keep this green: the chain registers no
    // `XCFramework` task, so the no-delivery guard answers before the finaliser is ever consulted. The
    // second half is therefore asserted on the same chain plus a hypothetical .xcframework delivery,
    // which is the only way this test can pin what its name says.
    assertNull(
      "reason 1: this graph carries no .xcframework delivery at all",
      warn(
        graph = embedAndSignChain,
        projectPath = ":app:shared",
        packageTaskPath = ":app:shared:hotswanIosDynamicCachePackageIosSimulatorArm64",
      ),
    )
    assertNull(
      "reason 2: a `finalizedBy` finaliser IS a member of the ready graph (allTasks lists " +
        "hotswanIosDynamicCachePackageIosSimulatorArm64 under embedAndSignAppleFrameworkForXcode), so " +
        "even a project that ALSO assembles an .xcframework must stay silent while the embed reaches it",
      warn(
        graph = embedAndSignChain + ":app:shared:assembleSharedDebugXCFramework",
        projectPath = ":app:shared",
        packageTaskPath = ":app:shared:hotswanIosDynamicCachePackageIosSimulatorArm64",
      ),
    )
  }

  @Test
  fun `a graph with no XCFramework task is silent, even with the topology absent`() {
    // The anti-noise pin: a bare `linkDebugFrameworkIosSimulatorArm64` invocation contains the link and
    // none of our tasks. A discriminator keyed on "the link runs without our relink" would fire here, on
    // a project the tier works on, for an invocation that delivers nothing to any bundle.
    assertNull(
      "a bare link is not a delivery; warning about it would nag the proven project",
      warn(
        graph = setOf(
          ":app:shared:compileKotlinIosSimulatorArm64",
          ":app:shared:linkDebugFrameworkIosSimulatorArm64",
        ),
        projectPath = ":app:shared",
        packageTaskPath = ":app:shared:hotswanIosDynamicCachePackageIosSimulatorArm64",
      ),
    )
  }

  @Test
  fun `an xcframework delivery that DOES carry the packaging step is silent`() {
    assertNull(
      "if some other build wires the topology into an .xcframework graph, there is nothing to report",
      warn(xcFrameworkDelivery + packageTaskPath),
    )
  }

  @Test
  fun `already reported is silent - the warning is once per project`() {
    assertNull(
      "the extraProperties dedup must be honoured inside the pure decision, not only at the call site",
      warn(xcFrameworkDelivery, alreadyReported = true),
    )
  }

  @Test
  fun `another module's XCFramework tasks never speak for this one`() {
    assertNull(
      "only the framework module's OWN delivery may trigger its warning",
      warn(
        graph = setOf(
          ":other:assembleSharedDebugXCFramework",
          ":other:assembleDebugIosSimulatorFatFrameworkForSharedXCFramework",
          ":app-shared:linkDebugFrameworkIosSimulatorArm64",
        ),
      ),
    )
  }

  @Test
  fun `an AppleFrameworkForXcode task is not an XCFramework delivery`() {
    // The two markers are one character apart in intent and must never be confused: KGP's Xcode
    // integration is hooked, so a graph carrying only those tasks is a build the topology reaches.
    assertNull(
      "'AppleFrameworkForXcode' must not be read as an .xcframework delivery",
      warn(
        graph = setOf(
          ":app-shared:assembleDebugAppleFrameworkForXcodeIosSimulatorArm64",
          ":app-shared:validateArchitecturesForEmbedAndSignAppleFrameworkForXcode",
        ),
      ),
    )
  }

  // ---- Path arithmetic, including the root project ----

  @Test
  fun `a root-project framework module is matched on its own single-colon task paths`() {
    val message = iosXcFrameworkDeliveryBlindSpotWarning(
      scheduledTaskPaths = setOf(":assembleSharedDebugXCFramework", ":linkDebugFrameworkIosSimulatorArm64"),
      projectPath = ":",
      targetName = "iosSimulatorArm64",
      frameworkTaskPath = ":hotswanIosDynamicFrameworkIosSimulatorArm64",
      packageTaskPath = ":hotswanIosDynamicCachePackageIosSimulatorArm64",
      alreadyReported = false,
    )
    assertNotNull("a single-module KMP build puts the framework on the root project", message)
    assertTrue(
      "and the remedy must still name a runnable task path: $message",
      message!!.contains("./gradlew ::embedAndSignAppleFrameworkForXcode") ||
        message.contains("./gradlew :embedAndSignAppleFrameworkForXcode"),
    )
  }

  @Test
  fun `an empty graph is silent`() {
    assertNull("nothing scheduled, nothing to say", warn(graph = emptySet()))
  }

  @Test
  fun `the warning never claims the build failed or will fail`() {
    val message = warn(xcFrameworkDelivery)!!
    assertFalse(
      "this is an advisory; wording it as a failure would send readers chasing a broken build: $message",
      message.contains("BUILD FAILED") || message.contains("cannot build") || message.contains("will fail"),
    )
  }

  // ── CocoaPods: a recognisable delivery shape, so it is named rather than left silent ──────────────
  //
  // Every unsupported shape must be refused by name: a CocoaPods delivery would otherwise leave the user
  // with a dynamic-cache flag that quietly does nothing, and no sentence anywhere saying why.

  @Test fun `a CocoaPods syncFramework delivery is named, not silent`() {
    val warning = iosXcFrameworkDeliveryBlindSpotWarning(
      scheduledTaskPaths = setOf(":shared:syncFramework", ":shared:compileKotlinIosSimulatorArm64"),
      projectPath = ":shared",
      targetName = "iosSimulatorArm64",
      frameworkTaskPath = ":shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64",
      packageTaskPath = ":shared:hotswanPackageIosDynamicCacheIosSimulatorArm64",
      alreadyReported = false,
    )
    assertNotNull("a CocoaPods delivery must be reported", warning)
    assertTrue(warning!!, warning.contains(":shared:syncFramework"))
  }

  @Test fun `both recognisable deliveries in one graph are both named`() {
    val warning = iosXcFrameworkDeliveryBlindSpotWarning(
      scheduledTaskPaths = setOf(":shared:syncFramework", ":shared:assembleSharedXCFramework"),
      projectPath = ":shared",
      targetName = "iosSimulatorArm64",
      frameworkTaskPath = ":shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64",
      packageTaskPath = ":shared:hotswanPackageIosDynamicCacheIosSimulatorArm64",
      alreadyReported = false,
    )
    assertNotNull(warning)
    assertTrue(warning!!, warning.contains("syncFramework") && warning.contains("XCFramework"))
  }

  @Test fun `the message does not claim CocoaPods is invisible, and still admits what is`() {
    val warning = iosXcFrameworkDeliveryBlindSpotWarning(
      scheduledTaskPaths = setOf(":shared:syncFramework"),
      projectPath = ":shared",
      targetName = "iosSimulatorArm64",
      frameworkTaskPath = ":shared:link",
      packageTaskPath = ":shared:package",
      alreadyReported = false,
    )!!
    assertTrue("the retired claim must be gone", !warning.contains("a CocoaPods or hand-rolled"))
    // A hand-rolled `cp` leaves no task in the graph, so it genuinely cannot be recognised. Saying so is
    // the difference between a stated limit and a pretence of coverage.
    assertTrue(warning, warning.contains("HAND-ROLLED"))
  }

  @Test fun `a wired Embed and Sign graph is still silent — this must not warn on the supported shape`() {
    assertNull(
      iosXcFrameworkDeliveryBlindSpotWarning(
        scheduledTaskPaths = setOf(
          ":shared:embedAndSignAppleFrameworkForXcode",
          ":shared:hotswanPackageIosDynamicCacheIosSimulatorArm64",
        ),
        projectPath = ":shared",
        targetName = "iosSimulatorArm64",
        frameworkTaskPath = ":shared:link",
        packageTaskPath = ":shared:hotswanPackageIosDynamicCacheIosSimulatorArm64",
        alreadyReported = false,
      ),
    )
  }

  @Test fun `another module's CocoaPods delivery does not speak for this one`() {
    assertNull(
      iosXcFrameworkDeliveryBlindSpotWarning(
        scheduledTaskPaths = setOf(":other:syncFramework"),
        projectPath = ":shared",
        targetName = "iosSimulatorArm64",
        frameworkTaskPath = ":shared:link",
        packageTaskPath = ":shared:package",
        alreadyReported = false,
      ),
    )
  }
}
