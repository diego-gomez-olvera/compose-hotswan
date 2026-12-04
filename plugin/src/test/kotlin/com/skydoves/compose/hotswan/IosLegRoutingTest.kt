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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The FULL iOS leg links from the entry module, and the iOS leg has a reachability preflight.**
 *
 * **Entry-module routing.** The two iOS legs are different machines and must not share a routing rule:
 *  - the FAST leg pushes op-streams over a socket into the live composition, so it is legitimately
 *    per-module: the changed file's module compiles, its manifest is read, its streams are pushed;
 *  - the FULL leg links a dynamic framework from the task's module (`registerIosReloadForTarget`), and
 *    the device container `dlopen`s it and calls the app's zero-argument entry inside that fresh image.
 * A framework linked from a leaf module has no entry, so the container cannot host it
 * (`FOUND class … exports: none`), while the delivery succeeds from Gradle's point of view: the user
 * gets a green and no reload.
 *
 * The Android leg makes the same kind of redirect for the same file
 * (`resolveHotReloadModuleGradlePath`'s library→app fallback: only the app module has a usable
 * `hotReload<V>`).
 *
 * **Reachability preflight.** [decideDesktopLeg] refuses to emit desktop tasks when nothing answers the
 * desktop server, because "pushing to a server that is not there just fails the whole invocation, which
 * under `--continue` would drag a perfectly good Android reload down to a partial failure". The iOS leg
 * needs the equivalent, or a selected-then-shut-down simulator turns every save into a partial.
 */
class IosLegRoutingTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private fun write(rel: String, content: String): File {
    val f = File(tmp.root, rel)
    f.parentFile.mkdirs()
    f.writeText(content)
    return f
  }

  /** A KMP build script that declares the arm64 simulator target the reload leg serves. */
  private val kmpIosScript = """
    plugins { id("org.jetbrains.kotlin.multiplatform") }
    kotlin {
      iosSimulatorArm64()
      sourceSets { }
    }
  """.trimIndent()

  /** The canonical Compose-MP iOS entry: the exact call `ComposeEntryRootWrapper` rewrites. */
  private val entrySource = """
    package com.example
    import androidx.compose.ui.window.ComposeUIViewController
    import platform.UIKit.UIViewController

    fun MainViewController(): UIViewController = ComposeUIViewController { App() }
  """.trimIndent()

  // ══════════════════════ entry modules: resolveIosEntryModulesIn over a real tree ═══════════════

  @Test fun `the entry module is found and a leaf iOS module is NOT`() {
    // A real app's shape: `:app:shared` owns the entry and `:app:ui-components` is a leaf; both declare an
    // iOS target, so the build-script scan alone cannot tell them apart: the entry is the discriminator.
    write("app/shared/build.gradle.kts", kmpIosScript)
    write("app/shared/src/iosMain/kotlin/Main_ios.kt", entrySource)
    write("app/ui-components/build.gradle.kts", kmpIosScript)
    write("app/ui-components/src/commonMain/kotlin/Chips.kt", "package com.example\nfun chip() = Unit")

    val entries = resolveIosEntryModulesIn(tmp.root)
    assertEquals(listOf(":app:shared"), entries.map { it.gradlePath })
    assertEquals("IosSimulatorArm64", entries.single().iosSuffix)
  }

  @Test fun `a module WITHOUT an iOS-simulator target is never an entry candidate`() {
    // A framework can only be linked from a module that has the target; the same filter that routes the
    // leg is therefore applied before the source scan.
    write("androidApp/build.gradle.kts", "plugins { id(\"com.android.application\") }")
    write("androidApp/src/main/kotlin/Main.kt", entrySource)
    assertTrue(resolveIosEntryModulesIn(tmp.root).isEmpty())
  }

  @Test fun `the already-swapped and manually-hosted entry spellings are recognized too`() {
    write("a/build.gradle.kts", kmpIosScript)
    write("a/src/iosMain/kotlin/E.kt", "fun x() = hotSwanComposeUIViewController { }")
    write("b/build.gradle.kts", kmpIosScript)
    write("b/src/iosMain/kotlin/E.kt", "fun y() = hotSwanReloadContainerViewController(entryFacade = \"EKt\")")
    assertEquals(listOf(":a", ":b"), resolveIosEntryModulesIn(tmp.root).map { it.gradlePath }.sorted())
  }

  @Test fun `only iOS and shared source sets are scanned — an androidMain entry does not count`() {
    write("shared/build.gradle.kts", kmpIosScript)
    write("shared/src/androidMain/kotlin/Fake.kt", entrySource)
    assertTrue(resolveIosEntryModulesIn(tmp.root).isEmpty())
  }

  @Test fun `stale build output is never scanned as source`() {
    write("shared/build.gradle.kts", kmpIosScript)
    write("shared/build/generated/whatever/build.gradle.kts", kmpIosScript)
    write("shared/build/generated/whatever/src/iosMain/kotlin/E.kt", entrySource)
    assertTrue(resolveIosEntryModulesIn(tmp.root).isEmpty())
  }

  // ══════════════════════ entry modules: the routing decision ═══════════════

  @Test fun `a leaf-module edit is REDIRECTED to the entry module`() {
    // Not `:app:ui-components:hotswanReloadIosSimulatorArm64`, whose framework has no entry.
    val routing = decideIosFullLegRouting(
      changedFileModules = listOf(":app:ui-components"),
      entryModules = listOf(":app:shared"),
    )
    assertEquals(listOf(":app:shared"), routing.modules)
    assertNull(routing.refusal)
    assertNotNull("the user must be able to see WHY the task path differs from the fast leg's", routing.note)
    assertTrue(routing.note!!.contains(":app:shared"))
  }

  @Test fun `an entry-module edit routes to itself with no note (today's behaviour, unchanged)`() {
    val routing = decideIosFullLegRouting(listOf(":shared"), entryModules = listOf(":shared"))
    assertEquals(listOf(":shared"), routing.modules)
    assertNull(routing.note)
    assertNull(routing.refusal)
  }

  @Test fun `NO detectable entry keeps today's per-module routing — never worse than before`() {
    // The scan is textual: a layout it cannot see (a Swift-hosted entry, an unusual source-set name)
    // must degrade to the status quo, not to a refusal.
    val routing = decideIosFullLegRouting(listOf(":shared"), entryModules = emptyList())
    assertEquals(listOf(":shared"), routing.modules)
    assertNull(routing.refusal)
  }

  @Test fun `several entries, and the edit is IN one of them, is NOT ambiguous`() {
    // Two sample apps in one repo: the module being edited is the app being run.
    val routing = decideIosFullLegRouting(
      changedFileModules = listOf(":sampleB"),
      entryModules = listOf(":sampleA", ":sampleB"),
    )
    assertEquals(listOf(":sampleB"), routing.modules)
    assertNull(routing.refusal)
  }

  @Test fun `several entries and an edit in NEITHER is REFUSED with a named, actionable diagnostic`() {
    // Refusing beats emitting a task that provably delivers an entry-less framework: that delivery looks
    // successful to Gradle and only the device log says it was refused, a silent no-reload.
    val routing = decideIosFullLegRouting(
      changedFileModules = listOf(":core:ui"),
      entryModules = listOf(":sampleB", ":sampleA"),
    )
    assertTrue(routing.modules.isEmpty())
    val refusal = routing.refusal
    assertNotNull(refusal)
    assertTrue("names every candidate", refusal!!.contains(":sampleA") && refusal.contains(":sampleB"))
    assertTrue("names the escape hatch", refusal.contains("iOS entry module path"))
  }

  @Test fun `the explicit setting always wins, and is trusted as typed`() {
    val routing = decideIosFullLegRouting(
      changedFileModules = listOf(":core:ui"),
      entryModules = listOf(":sampleA", ":sampleB"),
      explicitEntryModule = "  :sampleA  ",
    )
    assertEquals("trimmed and used verbatim", listOf(":sampleA"), routing.modules)
    assertNull("an explicit answer can never be ambiguous", routing.refusal)
  }

  @Test fun `an explicit setting equal to the edited module adds no note`() {
    val routing = decideIosFullLegRouting(listOf(":shared"), emptyList(), explicitEntryModule = ":shared")
    assertEquals(listOf(":shared"), routing.modules)
    assertNull(routing.note)
  }

  // ══════════════════════ the reachability preflight ══════════════════════════════

  private fun iosPlan(vararg udids: String) =
    planReloadTargets(udids.map { "$IOS_SERIAL_PREFIX$it" })

  private fun mixedPlan(udid: String) =
    planReloadTargets(listOf("emulator-5554", "$IOS_SERIAL_PREFIX$udid"))

  @Test fun `a booted selected simulator emits the tasks, with nothing to say`() {
    val d = decideIosLeg(iosPlan("UDID-1"), iosTaskCount = 1, bootedUdids = listOf("UDID-1"))
    assertTrue(d.emitTasks)
    assertEquals("", d.note)
    assertEquals("", d.logLine)
  }

  @Test fun `a NOT-booted simulator withholds the tasks instead of failing the whole invocation`() {
    // The reload task would fail (no container / no UDID) and, under `--continue`, drag a perfectly
    // green Android leg to partial on every single save.
    val d = decideIosLeg(mixedPlan("UDID-1"), iosTaskCount = 1, bootedUdids = emptyList())
    assertFalse(d.emitTasks)
    assertTrue("informational, never red — nothing on a dead sim can be stale", d.note.startsWith("ℹ"))
    assertTrue(d.logLine.contains("no selected simulator is booted"))
    assertTrue("the diagnostic names WHICH simulator", d.logLine.contains("UDID-1"))
  }

  @Test fun `another simulator being booted does not count — it must be a SELECTED one`() {
    val d = decideIosLeg(iosPlan("UDID-1"), iosTaskCount = 1, bootedUdids = listOf("UDID-OTHER"))
    assertFalse(d.emitTasks)
  }

  @Test fun `ANY selected simulator being booted is enough for a multi-sim selection`() {
    val d = decideIosLeg(iosPlan("UDID-1", "UDID-2"), iosTaskCount = 1, bootedUdids = listOf("UDID-2"))
    assertTrue(d.emitTasks)
  }

  @Test fun `an Android-only plan never asks the question (and never spawns simctl)`() {
    val d = decideIosLeg(planReloadTargets(listOf("emulator-5554")), iosTaskCount = 0, bootedUdids = emptyList())
    assertFalse(d.emitTasks)
    assertEquals("", d.note)
    assertEquals("", d.logLine)
  }

  @Test fun `zero resolved iOS tasks stays inert — the dropped-module diagnostics own that case`() {
    // Otherwise a module-routing skip and a not-booted skip would both report, contradicting each other.
    val d = decideIosLeg(iosPlan("UDID-1"), iosTaskCount = 0, bootedUdids = emptyList())
    assertEquals("", d.note)
    assertEquals("", d.logLine)
  }

  @Test fun `the preflight uses the SAME booted-sim signal as the connection indicator`() {
    // Both go through [firstBootedIosUdid]; a divergence here would show a green "WATCHING" indicator
    // while reloads silently skipped the leg (or vice-versa).
    val plan = iosPlan("UDID-1")
    val booted = listOf("UDID-1")
    assertEquals(
      firstBootedIosUdid(plan.iosUdids, booted) != null,
      decideIosLeg(plan, iosTaskCount = 1, bootedUdids = booted).emitTasks,
    )
  }
}
