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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The IDE tries a resident save first on an iOS-only reload the user opted into, and hands anything it cannot
 * take to the instant reload. The routing is pure, and the wire words it shares with the Gradle plugin are read from
 * that plugin's source, which is published separately.
 */
class IosResidentRoutingTest {

  private fun first(
    optedIn: Boolean = true,
    unsupported: Boolean = false,
    skipsPhase1: Boolean = false,
    fast: List<String> = listOf(":app:shared:hotswanReloadIosSimulatorArm64Fast"),
    otherLegs: Boolean = false,
    latched: Boolean = false,
  ) = iosResidentFirst(optedIn, unsupported, skipsPhase1, fast, otherLegs, latched)

  @Test fun `a resident save is tried only on an opted-in, iOS-only reload whose instant leg runs`() {
    assertTrue(first())
    assertFalse("not when the user turned it off", first(optedIn = false))
    assertFalse("the plugin has no resident task this session", first(unsupported = true))
    assertFalse("the pre-gate already routed this edit to the full reload", first(skipsPhase1 = true))
    assertFalse("no instant leg to replace", first(fast = emptyList()))
    assertFalse("an Android or desktop leg in the same save", first(otherLegs = true))
    assertFalse("the app runs a delivered framework, which no delta reaches", first(latched = true))
    assertTrue("the setting defaults to on", HotSwanSettings().iosResidentSaves)
  }

  @Test fun `a named refusal or a failure hands the save back, an applied save or an instant miss stands`() {
    val refused = "hotswan-ios: markers=1\nhotswan-ios: resident reload unavailable: no source file differs from the installed build\n"
    assertEquals(
      IosResidentDecision.Fallback("no source file differs from the installed build"),
      iosResidentDecision(ok = false, fastMissed = false, output = refused),
    )
    assertEquals(
      "a refusal wins even if the invocation read as green",
      IosResidentDecision.Fallback("no source file differs from the installed build"),
      iosResidentDecision(ok = true, fastMissed = false, output = refused),
    )
    assertEquals(IosResidentDecision.Took, iosResidentDecision(ok = true, fastMissed = false, output = "hotswan-ios: reloaded"))
    assertEquals(
      "the task's own instant leg missed: the full reload follows, as it would after the Fast leg",
      IosResidentDecision.Took,
      iosResidentDecision(ok = true, fastMissed = true, output = "hotswan-ios: instant reload unavailable (…)"),
    )
    assertEquals(
      IosResidentDecision.Fallback("the resident reload did not complete"),
      iosResidentDecision(ok = false, fastMissed = false, output = "FAILURE: Build failed with an exception."),
    )
    assertEquals(
      IosResidentDecision.Unsupported,
      iosResidentDecision(
        ok = false,
        fastMissed = false,
        output = "Task 'hotswanReloadIosSimulatorArm64Resident' not found in project ':app:shared'.",
      ),
    )
  }

  @Test fun `a cancelled attempt stands, so no second build starts for a save the user stopped`() {
    for (message in listOf(GRADLE_CANCELLED_MESSAGE, GRADLE_NOT_STARTED_MESSAGE)) {
      assertEquals(message, IosResidentDecision.Took, iosResidentDecision(false, false, output = null, message = message))
    }
    assertEquals(
      "a failure that is not a cancel still hands the save back",
      IosResidentDecision.Fallback("the resident reload did not complete"),
      iosResidentDecision(false, false, output = null, message = "Gradle task timed out after 300s"),
    )
  }

  @Test fun `a delivered framework holds resident saves until the app is launched again`() {
    val latch = IosResidentLatch()
    var asked = 0
    assertFalse("nothing delivered", latch.latched { asked++; 0L })
    assertEquals("and no launch stamp is read for it", 0, asked)
    latch.record("hotswan-ios: reloaded demo instantly (1 update(s), no rebuild needed) route=instant\n", nowMs = 1_000L)
    assertFalse("an instant reload delivers no framework", latch.latched { 0L })

    latch.record("hotswan-ios: delivered demo (93 MB) to the simulator\n", nowMs = 2_000L)
    assertTrue("an unknown launch keeps it: the save still lands through the instant reload", latch.latched { 0L })
    assertTrue("a launch before the delivery is the process that runs it", latch.latched { 1_500L })
    assertFalse("a launch after it is a fresh process", latch.latched { 2_500L })
    assertFalse("and the latch is gone with it", latch.latched { 0L })
  }

  @Test fun `the service asks the latch and feeds it every observed iOS output`() {
    val service = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
      .replace(Regex("""\s+"""), " ")
    assertTrue(service.contains("deltaTierLatched = settings.iosResidentSaves && iosResidentLatch.latched {"))
    assertTrue("phase 1, the resident attempt included", service.contains("iosResidentLatch.record(observed, System.currentTimeMillis())"))
    assertTrue("the full reload", service.contains("iosResidentLatch.record(it, System.currentTimeMillis())"))
    assertTrue(
      "the decision sees the attempt's message, which is where a cancel is",
      service.contains("iosResidentDecision(attempt.ok, attempt.iosFastMissed, residentOutput, attempt.message)"),
    )
  }

  @Test fun `the resident task is the instant leg's target, not the full reload's`() {
    assertEquals(ReloadLegTarget.IOS_FAST, reloadLegTargetForTask(":app:shared:hotswanReloadIosSimulatorArm64Resident"))
    assertTrue(isIosReloadTaskPath(":app:shared:hotswanReloadIosSimulatorArm64Resident"))
  }

  @Test fun `the wire words are the Gradle plugin's own`() {
    val task = repoFile("$GRADLE_SRC/HotReloadIosTask.kt").readText()
    assertTrue(task.contains("internal const val IOS_RESIDENT_UNAVAILABLE_HEAD: String = \"$IOS_RESIDENT_UNAVAILABLE_HEAD\""))
    val plugin = repoFile("$GRADLE_SRC/InterpreterCompilerGradlePlugin.kt").readText()
    assertTrue(plugin.contains("internal const val PROP_IOS_RESIDENT: String = \"hotswanIosResident\""))
    assertEquals("-PhotswanIosResident=true", IOS_RESIDENT_GRADLE_PROPERTY)
    assertTrue(plugin.contains("iosReloadTaskName(targetName) + \"$IOS_RESIDENT_RELOAD_TASK_NAME_SUFFIX\""))
  }

  @Test fun `the resident warm-up is the task beside the module's iOS compile`() {
    assertEquals(
      ":app:shared:hotswanIosResidentWarmupIosSimulatorArm64",
      iosResidentWarmupTaskFor(":app:shared:compileKotlinIosSimulatorArm64"),
    )
    assertEquals(":hotswanIosResidentWarmupIosSimulatorArm64", iosResidentWarmupTaskFor("compileKotlinIosSimulatorArm64"))
    assertEquals(null, iosResidentWarmupTaskFor(":app:shared:assemble"))
    assertEquals(null, iosResidentWarmupTaskFor(":app:shared:compileKotlin"))
  }

  @Test fun `the warm-up's outcome is read from its steps' own lines, and a missing one is said`() {
    val unit = "> Task :app:shared:x\n${IOS_RESIDENT_WARMED_HEAD}2345 ms (Hello.kt)\n"
    assertEquals(
      "iOS delta compiler warmed: a unit compile in 2345 ms (Hello.kt), a delta build in 1500 ms: the first save starts it warm",
      iosResidentWarmupNote(4.2, "$unit${IOS_RESIDENT_DELTA_WARMED_HEAD}1500 ms\n"),
    )
    val deltaSkipped = iosResidentWarmupNote(3.1, "$unit${IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD}no worker\n")
    assertTrue(deltaSkipped, deltaSkipped.startsWith("iOS delta compiler warmed: a unit compile in 2345 ms (Hello.kt), no delta build (no worker)"))
    assertTrue("an older Gradle plugin, which has no delta step", iosResidentWarmupNote(3.1, unit).contains("no delta step reported"))
    assertTrue(iosResidentWarmupNote(1.0, "${IOS_RESIDENT_WARMUP_SKIPPED_HEAD}no snapshot yet\n").contains("(no snapshot yet)"))
    assertTrue(iosResidentWarmupNote(1.0, "BUILD SUCCESSFUL\n").contains("reported nothing"))
  }

  @Test fun `the pre-warm chain puts first what the session's first save needs most`() {
    assertEquals(
      "resident saves: the first save compiles and builds its delta in the worker",
      listOf(IosPrewarmStep.WORKER, IosPrewarmStep.COMPILE, IosPrewarmStep.LINK),
      iosPrewarmChain(residentSaves = true),
    )
    assertEquals(
      "Fast saves: the module compile runs in the daemon's own compiler, only the delta build in the worker",
      listOf(IosPrewarmStep.COMPILE, IosPrewarmStep.WORKER, IosPrewarmStep.LINK),
      iosPrewarmChain(residentSaves = false),
    )
  }

  @Test fun `the warm-up's words and task are the Gradle plugin's own, and the pre-warm runs the chain in order`() {
    val gradle = repoFile("$GRADLE_SRC/IosResidentCompile.kt").readText()
    assertTrue(gradle.contains("internal const val IOS_RESIDENT_WARMED_HEAD: String = \"$IOS_RESIDENT_WARMED_HEAD\""))
    assertTrue(gradle.contains("internal const val IOS_RESIDENT_WARMUP_SKIPPED_HEAD: String = \"$IOS_RESIDENT_WARMUP_SKIPPED_HEAD\""))
    assertTrue(gradle.contains("internal const val IOS_RESIDENT_DELTA_WARMED_HEAD: String = \"$IOS_RESIDENT_DELTA_WARMED_HEAD\""))
    assertTrue(
      gradle.contains("internal const val IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD: String = \"$IOS_RESIDENT_DELTA_WARMUP_SKIPPED_HEAD\""),
    )
    val plugin = repoFile("$GRADLE_SRC/InterpreterCompilerGradlePlugin.kt").readText()
    assertTrue(plugin.contains("\"$IOS_RESIDENT_WARMUP_TASK_PREFIX\" + targetName.replaceFirstChar"))
    val service = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt").readText()
    val chain = service.substringAfter("for (step in iosPrewarmChain(HotSwanSettings.getInstance(project).iosResidentSaves)) {")
      .substringBefore("\n        }\n")
    assertTrue("the service walks the chain in its order: $chain", chain.contains("when (step) {"))
    assertTrue(chain.contains("IosPrewarmStep.WORKER -> maybePrewarmIosWorker(hotReload, task, epoch) { !isActive }"))
    assertTrue(chain.contains("IosPrewarmStep.COMPILE -> {") && chain.contains("hotReload.runGradlePrewarm(task, isCancelled = { !isActive })"))
    assertTrue(chain.contains("IosPrewarmStep.LINK -> maybePrewarmIosLink(hotReload, epoch) { !isActive }"))
    val body = service.substringAfter("private fun maybePrewarmIosWorker(").substringBefore("\n  }\n")
    assertFalse("whatever the resident setting: a Fast save's delta builds in the worker too", body.contains("iosResidentSaves"))
    assertTrue("and never replacing the seed's snapshot", body.contains("snapshotManifests = false"))
    assertTrue("the open file is the one it warms first", body.contains("extraArgs = iosWarmupSourceArgs(open)"))
    val reload = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    assertTrue(
      "the extra arguments reach the Gradle command",
      reload.contains("\"--daemon\", \"--console=plain\", \"--no-configure-on-demand\",\n    ) + extraArgs"),
    )
  }

  @Test fun `the warm-up is told the open file only when it is Kotlin, by the Gradle plugin's own property`() {
    assertEquals(listOf("-PhotswanIosWarmupSource=/p/app/Screen.kt"), iosWarmupSourceArgs("/p/app/Screen.kt"))
    assertEquals(emptyList<String>(), iosWarmupSourceArgs(null))
    assertEquals(emptyList<String>(), iosWarmupSourceArgs("/p/app/build.gradle.kts"))
    assertEquals(emptyList<String>(), iosWarmupSourceArgs("/p/app/strings.xml"))
    val plugin = repoFile("$GRADLE_SRC/InterpreterCompilerGradlePlugin.kt").readText()
    assertTrue(plugin.contains("project.providers.gradleProperty(\"$IOS_WARMUP_SOURCE_PROPERTY\")"))
    assertTrue("the unit step is the one given it", plugin.contains("task.preferredSource.set(source)"))
    val gradle = repoFile("$GRADLE_SRC/IosResidentCompile.kt").readText()
    assertTrue("and its action hands it to the warm-up", gradle.contains("preferredSource = preferredSource.orNull,"))
  }

  private companion object {
    const val GRADLE_SRC = "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle"

    fun repoFile(relative: String): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, relative).takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }
  }
}
