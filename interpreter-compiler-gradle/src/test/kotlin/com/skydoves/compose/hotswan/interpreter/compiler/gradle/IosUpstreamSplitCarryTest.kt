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

import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **Every upstream term the split computes must reach the stage line.**
 *
 * A hand-written `copy(...)` at the reload task's call site can silently drop fields the split computed
 * (`upstreamTasks`, `preAbsorbedMs`, `upstreamStraddle`) while the IDE side's parsing of them stays
 * tested. These tests cover the seam between the split and the line.
 */
class IosUpstreamSplitCarryTest {

  private val me = ":app:shared:hotswanReloadIosSimulatorArm64Fast"
  private val sharedCompile = ":app:shared:compileKotlinIosSimulatorArm64"
  private val leafCompile = ":app:ui-components:compileKotlinIosSimulatorArm64"
  private val link = ":app:shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64"
  private val androidStraddler = ":app:androidApp:compileDebugKotlinAndroid"

  /**
   * A build in which every term the split knows how to compute is non-null: two sequential compiles (one
   * from the build cache), a link, and an Android compile that began before the first finished task and
   * was still running when this task started (so `preabsorbed` and the straddle count exist).
   */
  private fun richSplit(): IosLegStages = iosUpstreamSplit(
    taskWalls = mapOf(
      leafCompile to longArrayOf(1_000L, 2_000L),
      sharedCompile to longArrayOf(2_000L, 7_000L),
      link to longArrayOf(7_000L, 9_500L),
      androidStraddler to longArrayOf(500L, 12_000L),
    ),
    thisTaskPath = me,
    thisTaskStartedAtUnixMs = 10_000L,
    taskOutcomes = mapOf(
      leafCompile to IosTaskOutcome.FROM_CACHE,
      sharedCompile to IosTaskOutcome.EXECUTED,
      link to IosTaskOutcome.EXECUTED,
    ),
  )

  @Test fun `withUpstreamFrom carries every term the split computed`() {
    val split = richSplit()
    val carried = IosLegStages(startedAtUnixMs = 42L, taskMs = 7L).withUpstreamFrom(split)
    val getters = IosLegStages::class.java.methods.filter {
      it.parameterCount == 0 && it.name.startsWith("get") && it.name != "getClass"
    }
    val setBySplit = getters.filter {
      it.name != "getStartedAtUnixMs" && it.name != "getTaskMs" && it.invoke(split) != null
    }
    // Positive control: if the fixture stops exercising a term, this test stops proving anything about it.
    assertEquals(
      "the fixture must make every upstream term non-null: ${setBySplit.map { it.name }}",
      10,
      setBySplit.size,
    )
    for (getter in setBySplit) {
      assertEquals("${getter.name} was computed by the split and dropped", getter.invoke(split), getter.invoke(carried))
    }
    // The task's own clocks are the task's, never the split's.
    assertEquals(42L, carried.startedAtUnixMs)
    assertEquals(7L, carried.taskMs)
  }

  @Test fun `preabsorbed and the straddle count reach the line`() {
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 10_000L, taskMs = 300L).withUpstreamFrom(richSplit()))
    assertTrue(line, line.contains(" preabsorbed=500"))
    assertTrue(line, line.contains(" upstreamstraddle=1"))
    assertTrue(line, line.contains(" upstreamtasks=3"))
  }

  @Test fun `WIRING - the reload task's action copies through withUpstreamFrom, not by hand`() {
    val code = iosTaskCode()
    assertTrue("the action must carry the split structurally", code.contains(".withUpstreamFrom(split)"))
    // Exactly one place may copy upstream fields: [withUpstreamFrom]. A second hand-written copy is how
    // fields get dropped.
    assertEquals(
      "upstream fields must be copied in exactly one place",
      1,
      code.split("preAbsorbedMs = split.preAbsorbedMs").size - 1,
    )
    assertEquals(1, code.split("knMs = split.knMs").size - 1)
    assertTrue("the outcomes must reach the split", code.contains("taskOutcomes = receiptRecorder.get().taskOutcomesSnapshot()"))
  }

  @Test fun `the compiles behind kn are counted by how they finished`() {
    val split = richSplit()
    assertEquals(1, split.knExecuted)
    assertEquals(1, split.knFromCache)
    assertEquals(0, split.knUpToDate)
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 10_000L, taskMs = 300L).withUpstreamFrom(split))
    assertTrue(line, line.contains(" knexec=1 kncache=1 knutd=0"))
  }

  @Test fun `no observed outcome is absent, never counted as executed`() {
    val split = iosUpstreamSplit(
      taskWalls = mapOf(sharedCompile to longArrayOf(1_000L, 6_000L)),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 6_000L,
    )
    assertEquals(5_000L, split.knMs)
    assertNull(split.knExecuted)
    assertNull(split.knFromCache)
    assertNull(split.knUpToDate)
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 6_000L, taskMs = 10L).withUpstreamFrom(split))
    assertFalse(line, line.contains("knexec="))
    assertFalse(line, line.contains("kncache="))
  }

  @Test fun `an outcome for a non-compile task never counts toward kn`() {
    val split = iosUpstreamSplit(
      taskWalls = mapOf(link to longArrayOf(1_000L, 2_000L)),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 2_000L,
      taskOutcomes = mapOf(link to IosTaskOutcome.FROM_CACHE),
    )
    assertNull(split.knMs)
    assertNull("a cached LINK is not a cached compile", split.knFromCache)
  }

  @Test fun `a cache hit is classified before up-to-date, because Gradle reports it as both`() {
    assertEquals(IosTaskOutcome.FROM_CACHE, iosTaskOutcomeOf(success(upToDate = true, fromCache = true)))
    assertEquals(IosTaskOutcome.UP_TO_DATE, iosTaskOutcomeOf(success(upToDate = true, fromCache = false)))
    assertEquals(IosTaskOutcome.EXECUTED, iosTaskOutcomeOf(success(upToDate = false, fromCache = false)))
    assertEquals(IosTaskOutcome.SKIPPED, iosTaskOutcomeOf(skipped()))
    assertNull("an unknown result type stays unknown", iosTaskOutcomeOf(Any()))
    assertNull(iosTaskOutcomeOf(null))
  }

  private fun success(upToDate: Boolean, fromCache: Boolean): TaskSuccessResult = object : TaskSuccessResult {
    override fun isUpToDate(): Boolean = upToDate
    override fun isFromCache(): Boolean = fromCache
    override fun getStartTime(): Long = 0L
    override fun getEndTime(): Long = 0L
    override fun isIncremental(): Boolean = false
    override fun getExecutionReasons(): List<String>? = null
  }

  private fun skipped(): TaskSkippedResult = object : TaskSkippedResult {
    override fun getSkipMessage(): String = "SKIPPED"
    override fun getStartTime(): Long = 0L
    override fun getEndTime(): Long = 0L
  }

  /** `HotReloadIosTask.kt` with comment lines removed, so a KDoc quoting the call cannot false-positive. */
  private fun iosTaskCode(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(rel, "interpreter-compiler-gradle/$rel")) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readLines()
            .filterNot {
              val t = it.trimStart()
              t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")
        }
      }
      dir = dir.parentFile
    }
    fail("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
