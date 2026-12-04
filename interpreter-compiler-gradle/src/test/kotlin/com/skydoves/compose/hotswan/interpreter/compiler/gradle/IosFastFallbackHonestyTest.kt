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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fast leg must not promise a fall-back nobody is going to perform.
 *
 * The fall-back to the full reload is performed by the IDE, as a second Gradle invocation armed with a
 * freshly minted `-PhotswanIosBaseName`. Without that property `registerIosSimulatorReloadLeg` registers
 * nothing, so a bare CLI fast invocation has no full task in the build and must not claim one is coming.
 * These tests pin both branches of [fastFallbackReport] and the line format the IDE parses.
 */
class IosFastFallbackHonestyTest {

  /** The IDE's detector, verbatim from `HotReloadService.IOS_FAST_MISS_LINE`. */
  private val ideFastMissRegex = Regex("""hotswan-ios:[^\n]*\b(?:instant reload|fast-path) unavailable\b""")

  private val reason = "edit not instant-reloadable yet: [allDrawableResources, LocalAppTheme]"

  // == the IDE branch: the sentence the IDE already parses, kept byte-identical ========================

  @Test fun `with the full leg in this build the original sentence is kept verbatim`() {
    assertEquals(
      "hotswan-ios: instant reload unavailable ($reason) — falling back to the full reload",
      fastFallbackReport(reason, fullReloadInThisBuild = true, fullReloadTaskPath = ":app:shared:hotswanReloadIosSimulatorArm64"),
    )
  }

  // == the CLI branch: no full leg in this build =========================================================

  @Test fun `without a full leg the report says the simulator was NOT updated and names the command`() {
    val report = fastFallbackReport(
      reason,
      fullReloadInThisBuild = false,
      fullReloadTaskPath = ":app:ui-components:hotswanReloadIosSimulatorArm64",
    )
    // A CLI user must not read a green build as a reload that happened.
    assertFalse(
      "it must not claim a fall-back is under way when nothing will perform one",
      report.contains("falling back to the full reload"),
    )
    assertTrue("it must state the outcome", report.contains("the simulator was NOT updated"))
    assertTrue("it must say WHY there is no fall-back", report.contains("no full reload to fall back to"))
    // …and be actionable: the exact task, and the property without which that task does not exist.
    assertTrue(report.contains(":app:ui-components:hotswanReloadIosSimulatorArm64"))
    assertTrue(report.contains("-PhotswanIosBaseName="))
    assertTrue("the IDE remains the easy answer", report.contains("IDE's reload action"))
  }

  @Test fun `THE REMEDY IS CONDITIONAL — this branch also fires on the IDE's phase 1`() {
    // The IDE withholds `-PhotswanIosBaseName` in phase 1, so this branch is taken there too and the IDE
    // then runs the full reload itself. This task has no sound "the IDE called me" signal, so the remedy
    // must be worded conditionally rather than as an order.
    val report = fastFallbackReport(
      reason,
      fullReloadInThisBuild = false,
      fullReloadTaskPath = ":app:ui-components:hotswanReloadIosSimulatorArm64",
    )
    assertTrue(
      "the outcome must be scoped to this leg, since another invocation may still update the simulator",
      report.contains("NOT updated by this leg"),
    )
    assertTrue(
      "…and the command must be offered conditionally, not ordered",
      report.contains("If nothing else runs one"),
    )
    assertFalse(
      "an unconditional `Run …` reads as an instruction to a user whose IDE just did it",
      Regex("""[.:] Run `?\./gradlew""").containsMatchIn(report),
    )
  }

  @Test fun `an unknown full-task path still yields an actionable instruction`() {
    for (path in listOf(null, "", "   ")) {
      val report = fastFallbackReport(reason, fullReloadInThisBuild = false, fullReloadTaskPath = path)
      assertTrue("path=$path", report.contains("hotswanReload<Target>"))
      assertTrue("path=$path", report.contains("-PhotswanIosBaseName="))
      assertFalse("path=$path", report.contains("falling back to the full reload"))
    }
  }

  // == the machine contract survives both wordings ======================================================

  @Test fun `both branches keep the head the IDE keys phase 2 on`() {
    for (inBuild in listOf(true, false)) {
      val report = fastFallbackReport(reason, inBuild, ":a:b:hotswanReloadIosSimulatorArm64")
      assertTrue(
        "the IDE would read this run as silence (inBuild=$inBuild)",
        report.startsWith("hotswan-ios: instant reload unavailable ("),
      )
      // The detector is a line-scoped regex, so the report must stay one line and must match it.
      assertFalse("must be a single line (inBuild=$inBuild)", report.contains('\n'))
      assertEquals(
        "the IDE's line regex must capture the whole report (inBuild=$inBuild)",
        report,
        Regex("hotswan-ios:[^\\n]*").find("before\n$report\nafter")?.value,
      )
      assertTrue("the fast-miss detector must fire (inBuild=$inBuild)", ideFastMissRegex.containsMatchIn(report))
      // ...and never collide with the two success heads the IDE also matches by `contains`.
      assertFalse(report.contains("hotswan-ios: delivered"))
      assertFalse(report.contains("hotswan-ios: reloaded"))
    }
  }

  @Test fun `the reason is carried through unchanged so the blocking declarations stay visible`() {
    // The refusal names what blocked the fast path; that is the part users act on, and neither branch
    // may drop it.
    for (inBuild in listOf(true, false)) {
      assertTrue(
        "inBuild=$inBuild",
        fastFallbackReport(reason, inBuild, ":a:b:c").contains(reason),
      )
    }
  }

  // == the hinted base name must not walk the user into a collision ======================================
  //
  // The CLI branch is the only place HotSwan asks a human to mint a base name. Names already loaded live in
  // the running app process, which the user cannot inspect, and a reused one makes the container drop the
  // delivery unopened. The hint must therefore generate a fresh name by construction.

  @Test fun `the hinted base name is unique by construction, not by the user remembering`() {
    for (path in listOf(":app:shared:hotswanReloadIosSimulatorArm64", null)) {
      val report = fastFallbackReport(reason, fullReloadInThisBuild = false, fullReloadTaskPath = path)
      assertTrue(
        "path=$path — the hint must generate a fresh name, not ask for one",
        report.contains("-PhotswanIosBaseName=hotswanreload\$(date +%s)"),
      )
      assertFalse(
        "path=$path — the placeholder the user had to fill in themselves is the defect",
        report.contains("hotswanreload<n>"),
      )
      assertFalse(
        "path=$path — and so is the unverifiable instruction that went with it",
        report.contains("not used by an earlier"),
      )
    }
  }

  @Test fun `the hint stays a legal KN base name - all lowercase and not starting with a digit`() {
    // Kotlin/Native derives the framework's exported ObjC class prefix from the base name, so the value has
    // to be a legal identifier stem; the constant prefix is what keeps `date`'s digits off the front.
    val minted = IOS_BASE_NAME_CLI_HINT.substringAfter("=")
    assertTrue(minted.startsWith("hotswanreload"))
    assertEquals(minted.lowercase(), minted)
    // Rendered with a real `date` value, it is still all-lowercase alphanumerics.
    val rendered = minted.replace("\$(date +%s)", "1786270000")
    assertTrue(rendered, Regex("^[a-z][a-z0-9]*$").matches(rendered))
  }
}
