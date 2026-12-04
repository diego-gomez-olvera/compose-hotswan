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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `upstream` split. These pin the three properties that make the number honest rather than merely
 * present: only tasks that finished before us count, parallel work is a residual and never a sum, and an
 * unobserved build reports nothing instead of zero.
 */
class IosUpstreamSplitTest {

  private val me = ":app:shared:hotswanReloadIosSimulatorArm64"

  private fun walls(vararg e: Pair<String, Pair<Long, Long>>) =
    e.associate { (p, w) -> p to longArrayOf(w.first, w.second) }

  @Test fun `the sequential iOS chain splits into kn, link and a residual`() {
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:hotswanGenerateIosStubsIosSimulatorArm64" to (1_000L to 1_050L),
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_050L to 7_650L),
        ":app:shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64" to (7_650L to 22_620L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 22_620L,
    )
    assertEquals(1_000L, split.firstTaskAtUnixMs)
    assertEquals(6_600L, split.knMs)
    assertEquals(14_970L, split.linkMs)
    // span 21,620 − 6,600 − 14,970 = 50, the stub task. Not a sum of anything.
    assertEquals(50L, split.upstreamOtherMs)
  }

  @Test fun `a task still running beside us is not upstream of us`() {
    // The Android leg: starts first, finishes after the iOS reload task starts. It contributes nothing to the
    // iOS critical path, and counting its wall would invent ~10 s of iOS time.
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_000L to 3_000L),
        ":app:androidApp:hotReloadDebug" to (500L to 9_000L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertEquals(1_000L, split.firstTaskAtUnixMs)
    assertEquals(2_000L, split.knMs)
    assertEquals(0L, split.upstreamOtherMs)
  }

  @Test fun `THE POINT — the straddler's head start is the part of pre that is NOT pre`() {
    // Same fixture as the test above, and deliberately so: the Android leg starts at 500 and is still
    // running at 3,000, while the earliest finished task started at 1,000. `firstStart` is therefore 1,000,
    // the IDE derives `pre` as `1,000 - pb.start()`, and the 500 ms the Android leg already ran before that
    // is build time reported as client-and-configuration overhead. These keys make that visible per save.
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_000L to 3_000L),
        ":app:androidApp:hotReloadDebug" to (500L to 9_000L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertEquals(1, split.upstreamStraddle)
    assertEquals(500L, split.preAbsorbedMs)
    // The straddler is still excluded from `kn`, from `upstreamTasks` and from `firsttask` (counting its
    // wall would invent ~6 s of iOS time). The new keys report the exclusion; they do not undo it.
    assertEquals(1_000L, split.firstTaskAtUnixMs)
    assertEquals(2_000L, split.knMs)
    assertEquals(1, split.upstreamTasks)
  }

  @Test fun `nothing straddling is ABSENT, never a zero that asserts pre is clean`() {
    // A purely sequential build: every upstream task finished before this one began. `preabsorbed=0` would
    // assert "none of `pre` is compile time", which is exactly the claim that cannot be checked. Absence says
    // "nothing to correct"; a zero would say "I checked and it is zero".
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_000L to 3_000L),
        ":app:shared:hotswanGenerateIosStubsIosSimulatorArm64" to (900L to 1_000L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertNull(split.upstreamStraddle)
    assertNull(split.preAbsorbedMs)
    val line = iosLegStagesLine(split.copy(startedAtUnixMs = 9, taskMs = 41))
    assertFalse(line.contains("preabsorbed"))
    assertFalse(line.contains("upstreamstraddle"))
  }

  @Test fun `a straddler that began INSIDE the window corrects nothing, and says so`() {
    // It straddles, so it is counted, but it started after `firstStart`, so none of its head start is outside
    // the window and `pre` is not over-reporting because of it. Counted and uncorrected are different states
    // and the line has to be able to say both.
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_000L to 3_000L),
        ":app:androidApp:hotReloadDebug" to (2_000L to 9_000L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertEquals(1, split.upstreamStraddle)
    assertNull(split.preAbsorbedMs)
  }

  @Test fun `an unobserved build still says how many were running beside it`() {
    // No task had finished, so there is no split at all. An empty record would not let the reader tell
    // "nothing ran" from "everything was still running", which are opposite diagnoses for a slow save.
    val split = iosUpstreamSplit(
      walls(":app:androidApp:hotReloadDebug" to (500L to 9_000L)),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertNull(split.firstTaskAtUnixMs)
    assertNull(split.knMs)
    assertEquals(1, split.upstreamStraddle)
  }

  /**
   * The split's own coverage, and the reason it is reported.
   *
   * `firsttask` (and so the IDE's `pre`) is the earliest start among tasks that had finished before this
   * one began, because the receipt writer observes `TaskFinishEvent` only. A task still running is
   * invisible: its head start is neither task time nor anywhere else, so the launch→`firsttask` window
   * swallows it.
   *
   * That cannot be fixed without observing task starts, but the line can say how thin it is, and the count
   * must be the tasks the split actually used, not everything the build reported, or it would claim
   * coverage it did not have. This fixture has two tasks in the map and exactly one upstream.
   */
  @Test fun `the count reports the tasks the split USED, not everything the build reported`() {
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (1_000L to 3_000L),
        ":app:androidApp:hotReloadDebug" to (500L to 9_000L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 3_000L,
    )
    assertEquals("two tasks were reported and only one finished before us", 1, split.upstreamTasks)
    assertTrue(
      "…and the count must reach the line, or nobody can weigh the attribution",
      iosLegStagesLine(split.copy(startedAtUnixMs = 3_000L, taskMs = 10L)).contains(" upstreamtasks=1"),
    )
  }

  /**
   * The kill switch's witness, and why it is one-sided.
   *
   * Without a witness, an A/B whose arms report the same route cannot tell "the overlay changes nothing"
   * from "the property never reached the daemon". The witness lets the off arm prove it was off.
   *
   * It is emitted only when off, deliberately: a stage line is a contract (`IosStageTimingTest` pins it
   * byte-for-byte), so the default configuration's line should not move to carry a witness. Off is the
   * non-default and the arm that can silently fail to happen, so that is the one worth a key.
   */
  @Test fun `the overlay witness appears only on the arm that can silently fail to happen`() {
    val base = IosLegStages(startedAtUnixMs = 1L, taskMs = 2L)
    assertTrue(
      "an OFF leg must say so, or an A/B cannot tell it from a knob that never turned",
      iosLegStagesLine(base.copy(sessionOverlay = false)).contains(" sessionoverlay=0"),
    )
    assertFalse(
      "…and the shipped ON configuration's line must not move at all",
      iosLegStagesLine(base.copy(sessionOverlay = true)).contains("sessionoverlay"),
    )
    assertEquals(
      "…so ON is byte-identical to a build that predates the witness",
      iosLegStagesLine(base),
      iosLegStagesLine(base.copy(sessionOverlay = true)),
    )
  }

  @Test fun `an unobserved build reports nothing rather than zero`() {
    val split = iosUpstreamSplit(emptyMap(), thisTaskPath = me, thisTaskStartedAtUnixMs = 5_000L)
    assertNull(split.firstTaskAtUnixMs)
    assertNull(split.knMs)
    assertNull(split.upstreamOtherMs)
  }

  @Test fun `our own task never counts as our own upstream`() {
    val split = iosUpstreamSplit(
      walls(me to (0L to 100L)),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 100L,
    )
    assertNull(split.firstTaskAtUnixMs)
  }

  @Test fun `the line carries the split, and firsttask is not a duration`() {
    val line = iosLegStagesLine(
      IosLegStages(
        startedAtUnixMs = 22_620L,
        taskMs = 1_060L,
        firstTaskAtUnixMs = 1_000L,
        knMs = 6_600L,
        linkMs = 14_970L,
        upstreamOtherMs = 50L,
      ),
    )
    assertTrue(line, line.contains(" firsttask=1000"))
    assertTrue(line, line.contains(" kn=6600"))
    assertTrue(line, line.contains(" link=14970"))
    assertTrue(line, line.contains(" upstreamother=50"))
    assertTrue(line, line.contains("v=2"))
  }

  @Test fun `absent terms are omitted, never zeroed`() {
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 1L, taskMs = 2L))
    assertTrue(line, !line.contains("firsttask="))
    assertTrue(line, !line.contains("kn="))
    assertTrue(line, !line.contains("link="))
  }

  // ── the absence/zero distinction, at the split rather than the renderer ────────────────────────
  // The two tests above show the renderer honours `null` and that a wholly unobserved build reports
  // nothing. Neither covers the case on every fast route: upstream tasks did run, but none of them is a
  // `link…Framework…`. `sumOf` over an empty match set is `0L`, which would print `link=0` ("the link was
  // free") to a reader looking for where the seconds went. The Android leg applies the same rule on its own
  // side (`HotReloadTask.legStages`, `takeIf { it > 0L }`): the absence of a task is not a measurement of
  // zero.

  @Test fun `a route with no link task reports NO link, not a free one`() {
    val split = iosUpstreamSplit(
      walls(":app:shared:compileKotlinIosSimulatorArm64" to (0L to 2_400L)),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 2_400L,
    )
    assertEquals(2_400L, split.knMs) // the compile ran and is priced
    assertNull("no link task ran — 0 would assert the link was free", split.linkMs)
    assertTrue(
      "a stage that did not run must have no key at all",
      !iosLegStagesLine(split).contains("link="),
    )
  }

  @Test fun `a link task that measured zero is still a measurement`() {
    // The mirror image, and the reason the check is `isEmpty()` rather than Android's `it > 0L`: a task that
    // ran and took under a millisecond measured zero. Dropping that would lose a real observation.
    val split = iosUpstreamSplit(
      walls(
        ":app:shared:compileKotlinIosSimulatorArm64" to (0L to 100L),
        ":app:shared:linkDebugFrameworkIosSimulatorArm64" to (100L to 100L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 100L,
    )
    assertEquals(0L, split.linkMs)
    assertTrue("a measured zero must still be reported", iosLegStagesLine(split).contains(" link=0"))
  }
  // ── a clamped residual would silently break the identity the IDE publishes ─────────────────────
  // `HotReloadService.kt` tells the reader that `upstream` is "still exactly pre + kn + link +
  // upstreamother, so nothing is lost". That holds only while the upstreams are sequential. `kn` is a sum
  // of task walls, so the moment two compiles overlap, `kn + link > span` and the residual is negative; a
  // `coerceAtLeast(0L)` would publish a `0` indistinguishable from a real zero. The split cannot recover
  // the true residual here, so it reports absence.

  @Test fun `overlapping upstreams cannot yield a residual, so none is reported`() {
    val split = iosUpstreamSplit(
      walls(
        ":core:compileKotlinIosSimulatorArm64" to (0L to 900L),
        ":ui:compileKotlinIosSimulatorArm64" to (0L to 900L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 900L,
    )
    assertEquals(1_800L, split.knMs) // unchanged: kn is a sum, and the caller is told so
    assertNull(
      "kn already exceeds the 900 ms span, so no residual exists — 0 would assert the parts add up",
      split.upstreamOtherMs,
    )
    assertTrue(
      "and the key must be gone from the line, not zeroed",
      !iosLegStagesLine(split).contains("upstreamother="),
    )
  }

  @Test fun `a sequential chain still reports its residual, including a real zero`() {
    // The control. Sequential upstreams can form the identity, so the residual must survive, and a genuine 0
    // (the parts happen to account for the whole span) is a measurement, not an absence.
    val split = iosUpstreamSplit(
      walls(
        ":core:compileKotlinIosSimulatorArm64" to (0L to 400L),
        ":app:shared:linkDebugFrameworkIosSimulatorArm64" to (400L to 900L),
      ),
      thisTaskPath = me,
      thisTaskStartedAtUnixMs = 900L,
    )
    assertEquals(400L, split.knMs)
    assertEquals(500L, split.linkMs)
    assertEquals(0L, split.upstreamOtherMs)
    assertTrue(iosLegStagesLine(split).contains(" upstreamother=0"))
  }
}
