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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reload whose iOS leg needs the full reload either names the task that runs it, or refuses with the remedy; it
 * never reports phase 1's green over a simulator nothing reached.
 */
class IosFullLegTaskTest {

  private fun task(
    module: String = ":shared",
    fast: List<String> = listOf(":feature:home:hotswanReloadIosSimulatorArm64"),
    script: String = CONVENTION_SHARED_SCRIPT,
    explicit: Boolean = false,
    entry: Boolean = true,
    probe: Boolean? = null,
  ) = iosFullLegTask(module, fast, script, explicit, entry, probe)

  @Test fun `a convention-plugin entry is silent to the text scan, so the scan alone cannot find it`() {
    assertNull(resolveIosReloadTaskSuffix(CONVENTION_SHARED_SCRIPT))
    assertFalse(declaresIosX64SimulatorOnly(CONVENTION_SHARED_SCRIPT))
  }

  @Test fun `a detected entry whose script is silent is probed, not dropped`() {
    assertEquals(IosFullLegTask(":shared:hotswanReloadIosSimulatorArm64", probed = true), task())
  }

  @Test fun `Gradle's answer this session decides the probe`() {
    assertEquals(IosFullLegTask(":shared:hotswanReloadIosSimulatorArm64", probed = false), task(probe = true))
    assertNull("Gradle said the task does not exist", task(probe = false))
  }

  @Test fun `a module that is not a detected entry is left to the fast leg's own verdict`() {
    assertNull(task(entry = false))
  }

  @Test fun `the fast leg's task, the script's target and the configured entry outrank the probe`() {
    assertEquals(
      IosFullLegTask(":shared:hotswanReloadIosSimulatorArm64", probed = false),
      task(fast = listOf(":shared:hotswanReloadIosSimulatorArm64")),
    )
    assertEquals(
      IosFullLegTask(":shared:hotswanReloadIosSimulatorArm64", probed = false),
      task(script = "kotlin {\n  iosSimulatorArm64()\n}"),
    )
    assertEquals(
      IosFullLegTask(":shared:hotswanReloadIosSimulatorArm64", probed = false),
      task(explicit = true, entry = false, probe = false),
    )
  }

  @Test fun `a pure-iOS reload with no full task is refused, named, with the remedy`() {
    val why = iosFullLegCannotRunReason(IosFullLegRouting(listOf(":shared"), refusal = null, note = null), instantTried = true)
    val phase1 = HotReloadService.Result(true, 0, "reloaded (0 class(es))", iosFastMissed = true)
    val r = iosOutcomeWithoutFullLeg(phase1, why)
    assertFalse("nothing reached the simulator", r.ok)
    assertTrue(r.nothingApplied)
    assertEquals("the task graph built, so the ambiguous-variant recovery must not fire", 0, r.reloadedCount)
    assertEquals(why, r.message)
    assertTrue(why, why.startsWith("the iOS instant reload did not apply, and the full reload has no task to run"))
    assertTrue(why, why.contains(":shared") && why.contains("'iOS entry module path'"))
  }

  @Test fun `a mixed reload keeps the classes Android applied and says the simulator did not get them`() {
    val why = iosFullLegCannotRunReason(IosFullLegRouting(listOf(":shared"), refusal = null, note = null), instantTried = false)
    val r = iosOutcomeWithoutFullLeg(HotReloadService.Result(true, 3, "reloaded (3 class(es))"), why)
    assertFalse(r.ok)
    assertTrue(r.partial)
    assertFalse("classes did land", r.nothingApplied)
    assertEquals(3, r.reloadedCount)
    assertEquals("partial reload — 3 class(es) applied, but the iOS full reload FAILED: $why", r.message)
    assertTrue(why, why.startsWith("the iOS instant reload cannot carry this edit"))
  }

  @Test fun `a routing refusal is not said twice, since the leg note carries it with its remedy`() {
    val routing = IosFullLegRouting(emptyList(), refusal = "could not decide WHICH module owns the entry", note = null)
    assertEquals(
      "the iOS instant reload did not apply, and the full reload was not run",
      iosFullLegCannotRunReason(routing, instantTried = true),
    )
  }

  @Test fun `the reload flow names the task, records Gradle's answer, and refuses when it has none`() {
    // `HotReloadService.run` needs a project and a Gradle; its wiring is pinned from the source, as the save
    // watchdog's is.
    val src = serviceSource()
    val phase2 = src.substring(src.indexOf("if (phase1.iosFastMissed && iosFullTasks.isNotEmpty()) {"))
      .let { it.take(it.indexOf("return mergeIosFallback(phase1, iosFull)")) }
    assertTrue("phase 2 announces an entry probe", phase2.contains("iosFullProbedModules.forEach { log(iosEntryProbeAttemptLine(it)) }"))
    assertTrue("…and records Gradle's answer to it", phase2.contains("recordIosArm64ProbeOutcomes(iosFullProbedModules, iosFull, log)"))
    assertTrue(
      "a phase 2 with no task is refused",
      src.contains("return iosOutcomeWithoutFullLeg(phase1, iosFullLegCannotRunReason(iosFullRouting, instantTried = true))"),
    )
    assertTrue(
      "…and so is a withheld instant reload beside another leg",
      src.contains("return iosOutcomeWithoutFullLeg(phase1, iosFullLegCannotRunReason(iosFullRouting, instantTried = false))"),
    )
    assertTrue(
      "…and a pure-iOS save with nothing to run says why",
      src.contains("false, 0, iosFullLegCannotRunReason(iosFullRouting, instantTried = false),"),
    )
  }

  private fun serviceSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    val relative = "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt"
    while (dir != null) {
      java.io.File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }

  @Test fun `the probe announces itself and what a wrong guess costs`() {
    val line = iosEntryProbeAttemptLine(":shared")
    assertTrue(line, line.startsWith("hotswan-ios: :shared holds the app's iOS entry"))
    assertTrue(line, line.contains(IOS_HOT_RELOAD_TASK) && line.contains("rest of the session"))
  }

  private companion object {
    /**
     * A shared module whose iOS targets come from convention plugins. The script still mentions iOS, but only
     * through source-set accessors, target-name strings and a comment, none of which declares a target.
     */
    val CONVENTION_SHARED_SCRIPT = """
      plugins {
          id("example.kmp.library")
          id("example.kmp.ios")
          id("example.kmp.compose")
      }
      kotlin {
          sourceSets {
              // The Intel simulator (iosX64) is not built for this module.
              val appleMain = iosMain.get()
              iosArm64Main.get().dependsOn(appleMain)
              iosSimulatorArm64Main.get().dependsOn(appleMain)
          }
          targets.withType<KotlinNativeTarget>().configureEach {
              val simulator = name == "iosSimulatorArm64" || name == "iosX64"
              binaries.framework {
                  baseName = "Shared"
                  isStatic = !simulator
              }
          }
      }
    """.trimIndent()
  }
}
