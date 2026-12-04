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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **Where an iOS structural reload's seconds go.**
 *
 * Without per-stage timing, every claim about the iOS leg ("this saved 305 ms", "the delta tier
 * applied") has to be reconstructed with `--profile`, sampling and hand-rolled logs. Android's
 * `literal fast path: prep=… ios=… push=… confirm=… total=…` line ([LiteralFastPathTimingTest]) made
 * those claims checkable; this is its iOS half.
 *
 * ### What is pinned here
 *  - **1.** [iosReloadTimingLine]: the exact line, and the rule that makes it worth reading: a stage
 *    that was not measured is **absent, never `0`**. `settle=0ms` would read as "the settle is free",
 *    which may be the precise opposite of the truth.
 *  - **2.** [parseIosStageTiming]: the Gradle-side marker's grammar, its skew tolerance in both
 *    directions, and multi-module aggregation.
 *  - **3.** [iosLegTiming]: `upstream` as a derived segment, and the case where it must be absent
 *    rather than negative.
 *  - **4.** the wiring inside `HotReloadService.run`: the marks in order, and the line on **both**
 *    outcomes (the instant success and the phase-2 warm-restart fallback, which is the slow case).
 *  - **5.** the marker's contract with the rest of the parser: machine-only, never a failure reason.
 */
class IosReloadTimingTest {

  // ══ 1. the line ═══════════════════════════════════════════════════════════════════════════════

  /** A representative warm fast reload. */
  private fun fastLeg() = IosLegTiming(
    gradleMs = 3121,
    upstreamMs = 2731,
    stages = IosStageTiming(
      startedAtUnixMs = 1_760_000_002_731,
      taskMs = 358,
      containerMs = 105,
      gateMs = 31,
      pushMs = 9,
      settleMs = 213,
    ),
  )

  @Test fun `THE POINT — one line attributes an iOS reload to its segments`() {
    assertEquals(
      "ios reload: prep=112ms upstream=2731ms container=105ms gate=31ms push=9ms settle=213ms " +
        "task=358ms gradle=3121ms total=3245ms",
      iosReloadTimingLine(IosReloadTiming(prepMs = 112, first = fastLeg(), full = null, totalMs = 3245)),
    )
  }

  /**
   * **Half of this is real production output; the other half is reconstructed, and the difference
   * matters.**
   *
   *  - **Real production output**, quoted verbatim from a device run's stdout: the `hotswan-ios: stages …`
   *    marker, and therefore `container` / `gate` / `push` / `settle` / `task`. The shipped Gradle task
   *    wrote those. `container + gate + push + settle == task` holds, which is why they can be trusted.
   *  - **Reconstructed**: `prep`, `gradle`, `total`, and the `upstream` derived from them. The IDE plugin
   *    cannot be driven headlessly, so a harness stamped the same boundaries with the same clock.
   *
   * The marker half is checkable against a real run; the host half is a faithful model of one, and is
   * labelled as such.
   */
  private fun deviceLine(marker: String, launchedAtUnixMs: Long, prepMs: Long, gradleMs: Long, totalMs: Long) =
    iosReloadTimingLine(
      IosReloadTiming(
        prepMs = prepMs,
        first = iosLegTiming(gradleMs, launchedAtUnixMs, parseIosStageTiming(marker)),
        full = null,
        totalMs = totalMs,
      ),
    )

  @Test fun `DEVICE — a real cross-module push, and the 305 ms step 2 removes, in one line`() {
    // A reload that pushed one update over the socket into the live composition, same PID, state
    // preserved. Of 923 ms, `settle=204` is `IOS_HEALTH_SETTLE_MS`'s `Thread.sleep(200)` and
    // `container=104` is one `xcrun simctl` spawn: a third of the reload, and neither of them work.
    assertEquals(
      "ios reload: prep=20ms upstream=502ms container=104ms gate=23ms push=1ms settle=204ms " +
        "task=332ms gradle=903ms total=923ms",
      deviceLine(
        marker = "hotswan-ios: stages v=1 start=1786620228491 task=332 container=104 gate=23 push=1 settle=204",
        launchedAtUnixMs = 1_786_620_227_989,
        prepMs = 20,
        gradleMs = 903,
        totalMs = 923,
      ),
    )
  }

  @Test fun `DEVICE — a no-change reload names the two stages it did NOT spend`() {
    // The same task with nothing to push. `push` and `settle` are absent, and that is the whole
    // difference between this reload and the one above, which is exactly what an instrument has to be
    // able to say. A pair of zeros here would have hidden the 205 ms difference between the two lines.
    val line = deviceLine(
      marker = "hotswan-ios: stages v=1 start=1786620220616 task=160 container=126 gate=34",
      launchedAtUnixMs = 1_786_620_219_084,
      prepMs = 18,
      gradleMs = 1742,
      totalMs = 1760,
    )
    assertEquals(
      "ios reload: prep=18ms upstream=1532ms container=126ms gate=34ms task=160ms gradle=1742ms total=1760ms",
      line,
    )
    assertFalse("nothing was pushed, so there is no push segment", line.contains("push="))
    assertFalse("…and nothing settled", line.contains("settle="))
  }

  @Test fun `a stage that was not measured is ABSENT, never zero`() {
    // The defect this guards is a one-character change: `containerMs ?: 0`. A rendered `settle=0ms`
    // says "the settle costs nothing", and an instrument that lies in that direction is worse than no
    // instrument.
    val blind = IosLegTiming(gradleMs = 689, upstreamMs = null, stages = null)
    val line = iosReloadTimingLine(IosReloadTiming(prepMs = 40, first = blind, full = null, totalMs = 780))
    assertEquals("ios reload: prep=40ms gradle=689ms total=780ms", line)
    for (absent in listOf(
      "upstream", "container", "gate", "push", "settle", "confirm", "copy", "ack", "task",
      "delta", "deltapush", "deltaack",
    )) {
      assertFalse("`$absent` was never measured and must not appear at all: $line", line.contains("$absent="))
      assertFalse("…and above all not as a zero: $line", line.contains("$absent=0ms"))
    }
  }

  @Test fun `a stage the record carries but the line drops is caught structurally`() {
    // Not an eyeball check of one string: every `…Ms` field of the record must reach the line as its own
    // key. This fails both ways (a key deleted from the renderer, and a field added to the record with
    // no key), which is the only way a segment can go quietly missing.
    val everything = IosStageTiming(
      startedAtUnixMs = 1_000,
      taskMs = 358,
      containerMs = 105,
      gateMs = 31,
      pushMs = 9,
      settleMs = 213,
      // The op-stream render confirm's own wall: its own key, never folded into `settle`.
      confirmMs = 17,
      copyMs = 61,
      ackMs = 118,
      deltaMs = 2437,
      // The konanc wall inside `deltaMs`. In the fixture because this scan reads the record's
      // `toString()`, where a null field still shows up as `deltaKnMs=null` and so joins the population
      // it then demands be rendered. That is the gate working: it refused the field until a fixture
      // exercised it.
      deltaKnMs = 2874,
      deltaPushMs = 4,
      deltaAckMs = 1013,
      // The `upstream` split. `firstTaskAtUnix` is excluded from the scan below (it is an absolute
      // stamp), but the three durations it accompanies are stages like any other and must reach the
      // line, so the fixture has to exercise the split branch: the renderer prints the parts only when
      // the Gradle side sent them, and a fixture without `preMs` would silently test the legacy
      // `upstream=` path while claiming to cover the record.
      firstTaskAtUnixMs = 900,
      // How much of the derived `pre` is compile time a straddling task ran before the window opened.
      // In the fixture because this scan reads the record's `toString()`, where a null still joins the
      // population it demands be rendered.
      preAbsorbedMs = 420,
      knMs = 6600,
      linkMs = 14970,
      upstreamOtherMs = 50,
    )
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 1,
        first = IosLegTiming(gradleMs = 2, upstreamMs = 3, preMs = 100, stages = everything),
        full = null,
        totalMs = 4,
      ),
    )
    val fields = Regex("""(\w+)Ms=""").findAll(everything.toString())
      .map { it.groupValues[1] }
      // Both are absolute epoch stamps, not stages: `startedAtUnix` is the reference the IDE derives
      // `upstream` from, and `firstTaskAtUnix` the one it derives `pre` from. Neither is rendered on its
      // own (rendering an epoch millisecond with an `ms` suffix is the `deltabytes` trap). What is
      // rendered is what they derive, and `preMs` is a field of IosLegTiming rather than of the stage
      // record, so it is not in this scan's population.
      .filterNot { it == "startedAtUnix" || it == "firstTaskAtUnix" }
      .toList()
    assertTrue("the record must still carry every stage: $fields", fields.size >= 10)
    for (field in fields) {
      // Case-insensitively: the wire keys are lower-case (`deltapush=`), the record's fields are camel
      // (`deltaPushMs`), and the rule being pinned is "every measured stage reaches the line", not the
      // spelling. Comparing case-sensitively would have forced an un-Kotlin field name for no gain.
      assertTrue(
        "`$field` is measured but never rendered: $line",
        line.lowercase().contains("${field.lowercase()}="),
      )
    }
    // The trap, pinned rather than left to a KDoc. The Gradle marker also carries `deltabytes=<size>`,
    // the one key on that line that is not a duration. Every key this renderer knows gets a hard-coded
    // `ms` suffix and is summed across legs, so admitting it would print `deltabytes=108960ms` and add a
    // byte count to a duration on a multi-module reload.
    assertFalse("deltabytes is a SIZE and must never be rendered as a duration: $line", line.contains("deltabytes"))
  }

  @Test fun `IOS_STAGE_KEYS admits DURATIONS only, so a size can never be rendered as ms`() {
    // The same trap, pinned structurally because the two halves that spring it are in different
    // functions and neither is wrong on its own: `parseIosStageTiming` sums every name in this list
    // across the invocation's marker lines, and `appendIosLegSegments` renders every key it knows with a
    // hard-coded `ms`. `deltabytes` is the one key on the Gradle marker that is a size, so admitting it
    // would print `deltabytes=108960ms` and add a byte count to a duration on a multi-module reload. A
    // behavioural test cannot catch the first half alone (adding the name is inert until a field also
    // reads it), which is exactly why this one reads the source.
    val src = pluginSource("HotReloadService.kt")
    val list = src.substringAfter("private val IOS_STAGE_KEYS: List<String> =").substringBefore(")")
    assertTrue("the key list must still be a literal this test can read: $list", list.contains("listOf("))
    assertFalse("a byte count may never be summed and suffixed with ms: $list", list.contains("bytes"))
    assertFalse(
      "…and the renderer may not learn it by another route either",
      memberBody("private fun StringBuilder.appendIosLegSegments(").contains("deltabytes"),
    )
  }

  @Test fun `the delta tier's keys survive the trip through Gradle stdout, and its BYTES do not`() {
    // The producer emits `delta=`/`deltabytes=` between `task=` and `container=`, and `deltapush=`/
    // `deltaack=` at the end. The IDE reads keys by name, so a key the parser does not know is silently
    // dropped: it reaches the marker and never the user-visible line.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=1 start=1000 task=358 delta=2437 deltabytes=108960 container=0 gate=31 " +
        "deltapush=4 deltaack=1013",
    )
    assertEquals(2437L, stages?.deltaMs)
    assertEquals(4L, stages?.deltaPushMs)
    assertEquals(1013L, stages?.deltaAckMs)
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 90,
        first = IosLegTiming(gradleMs = 3800, upstreamMs = 300, stages = stages),
        full = null,
        totalMs = 3900,
      ),
    )
    assertEquals(
      "ios reload: prep=90ms upstream=300ms delta=2437ms container=0ms gate=31ms deltapush=4ms " +
        "deltaack=1013ms task=358ms gradle=3800ms total=3900ms",
      line,
    )
  }

  @Test fun `deltainline survives the trip, so a reader cannot double-count task plus delta`() {
    // Without `deltainline` both lines below would be the same string, and a reader could not tell that
    // `delta` is the lazy build running inside the action and already counted in `task`. Registration is
    // not reachability: the Gradle side emitting the key is worth nothing unless it reaches this line,
    // which is what the corpus is harvested from.
    fun lineFor(marker: String): String = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 28,
        first = IosLegTiming(gradleMs = 12050, upstreamMs = 7260, stages = parseIosStageTiming(marker)),
        full = null,
        totalMs = 12111,
      ),
    )
    val base = "hotswan-ios: stages v=2 start=1000 task=4112 delta=3022 container=120 deltaack=521"
    val inline = lineFor("$base deltainline=1")
    val upstream = lineFor(base)
    assertNotEquals(upstream, inline)
    assertEquals(
      "ios reload: prep=28ms upstream=7260ms delta=3022ms deltainline=1 container=120ms " +
        "deltaack=521ms task=4112ms gradle=12050ms total=12111ms",
      inline,
    )
    // The other arm renders exactly as a build that never knew about the key, so no existing line is
    // reinterpreted and every other pinned line in this file stays valid.
    assertEquals(
      "ios reload: prep=28ms upstream=7260ms delta=3022ms container=120ms " +
        "deltaack=521ms task=4112ms gradle=12050ms total=12111ms",
      upstream,
    )
    // It is a flag and must never be summed: it is not in IOS_STAGE_KEYS, so it renders without `ms`.
    assertFalse(inline.contains("deltainline=1ms"))
    // Any across legs, not a sum: one inline leg is enough to make `task + delta` wrong for the whole
    // invocation, and a sum of two flags would render `deltainline=2`.
    val twoLegs = parseIosStageTiming(
      "$base deltainline=1\nhotswan-ios: stages v=2 start=1000 task=200 delta=50",
    )
    assertEquals(true, twoLegs?.deltaInsideTask)
    // And with no delta at all the flag is absent, never a bare `false`: "no delta ran" and "a delta ran
    // beside the task" are different facts.
    assertNull(parseIosStageTiming("hotswan-ios: stages v=2 start=1000 task=200")?.deltaInsideTask)
  }

  @Test fun `THE POINT — deltakn survives the trip and is summed, so the delta split reaches the corpus`() {
    // `deltakn` must be in IOS_STAGE_KEYS, or the Gradle side could emit it and the IDE would drop it
    // silently, reaching the marker and never the user-visible line. The corpus is harvested from this line.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=4112 delta=3022 deltainline=1 deltakn=2874 container=120",
    )
    assertEquals(2874L, stages?.deltaKnMs)
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 28,
        first = IosLegTiming(gradleMs = 12050, upstreamMs = 7260, stages = stages),
        full = null,
        totalMs = 12111,
      ),
    )
    assertEquals(
      "ios reload: prep=28ms upstream=7260ms delta=3022ms deltainline=1 deltakn=2874ms " +
        "container=120ms task=4112ms gradle=12050ms total=12111ms",
      line,
    )
    // A duration, so unlike `deltainline` it renders with `ms` and is summed across a multi-module
    // reload; the two keys sit beside each other and must not be treated the same way.
    val twoLegs = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=100 delta=3000 deltakn=2800\n" +
        "hotswan-ios: stages v=2 start=1000 task=50 delta=500 deltakn=400",
    )
    assertEquals(3200L, twoLegs?.deltaKnMs)
    // Absent stays absent: a marker from a plugin that does not emit it must not yield 0.
    assertNull(parseIosStageTiming("hotswan-ios: stages v=2 start=1000 task=100 delta=3000")?.deltaKnMs)
  }

  @Test fun `THE POINT — preabsorbed is printed beside the number it corrects, not three keys away`() {
    // Without these keys `pre` reads as client-and-configuration overhead even when part of it is compile
    // time from a straddling task. A correction that lands three keys away from the number it corrects
    // is a correction nobody applies, so it is emitted immediately after `pre`.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=358 firsttask=900 kn=6600 preabsorbed=420 " +
        "upstreamstraddle=2 container=105",
    )
    assertEquals(420L, stages?.preAbsorbedMs)
    assertEquals(2, stages?.upstreamStraddle)
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 1,
        first = IosLegTiming(gradleMs = 9000, upstreamMs = 3, preMs = 1862, stages = stages),
        full = null,
        totalMs = 9001,
      ),
    )
    assertEquals(
      "ios reload: prep=1ms pre=1862ms preabsorbed=420ms upstreamstraddle=2 kn=6600ms " +
        "container=105ms task=358ms gradle=9000ms total=9001ms",
      line,
    )
    // The count renders without `ms`; the duration renders with it. They sit next to each other, so the
    // one rule that separates them is worth pinning rather than trusting.
    assertFalse(line.contains("upstreamstraddle=2ms"))
  }

  @Test fun `preabsorbed sums across legs while the straddle count takes the MAX`() {
    // On a multi-module reload the same upstream tasks straddle every leg, so summing the count would
    // report one Android compile three times. The absorbed milliseconds are per-leg and do sum.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=100 preabsorbed=300 upstreamstraddle=2\n" +
        "hotswan-ios: stages v=2 start=1000 task=50 preabsorbed=120 upstreamstraddle=2",
    )
    assertEquals(420L, stages?.preAbsorbedMs)
    assertEquals(2, stages?.upstreamStraddle)
    // And a build where nothing straddled carries neither, rather than a pair of zeros that would
    // assert "I checked and `pre` is clean".
    val clean = parseIosStageTiming("hotswan-ios: stages v=2 start=1000 task=100 kn=50")
    assertNull(clean?.preAbsorbedMs)
    assertNull(clean?.upstreamStraddle)
  }

  @Test fun `the phase-2 fallback is prefixed, and absent — not zero — when it did not run`() {
    // The fallback is several seconds of link plus a warm restart that destroys composition state; it
    // must be visible as its own leg, and a reload that took the fast path did not spend 0 ms on a
    // fallback: it had none.
    val full = IosLegTiming(
      gradleMs = 14903,
      upstreamMs = 12903,
      stages = IosStageTiming(startedAtUnixMs = 9, taskMs = 1204, containerMs = 104, copyMs = 61, ackMs = 118),
    )
    val line = iosReloadTimingLine(
      IosReloadTiming(prepMs = 112, first = fastLeg(), full = full, totalMs = 18244),
    )
    assertEquals(
      "ios reload: prep=112ms upstream=2731ms container=105ms gate=31ms push=9ms settle=213ms " +
        "task=358ms gradle=3121ms full.upstream=12903ms full.container=104ms full.copy=61ms " +
        "full.ack=118ms full.task=1204ms full.gradle=14903ms total=18244ms",
      line,
    )
    assertFalse(
      "a reload with no fallback must not claim a zero-length one",
      iosReloadTimingLine(IosReloadTiming(112, fastLeg(), null, 3245)).contains("full."),
    )
  }

  @Test fun `a multi-module iOS reload says how many legs the stages are summed over`() {
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 5,
        first = IosLegTiming(
          gradleMs = 5860,
          upstreamMs = 5400,
          stages = IosStageTiming(startedAtUnixMs = 1, taskMs = 708, containerMs = 210, legs = 2),
        ),
        full = null,
        totalMs = 5900,
      ),
    )
    assertTrue("two reload tasks contributed and the reader must be told: $line", line.contains(" legs=2"))
    assertFalse(
      "…and a single-task reload must not grow a key that says nothing",
      iosReloadTimingLine(IosReloadTiming(112, fastLeg(), null, 3245)).contains("legs="),
    )
  }

  @Test fun `the timing line is neutral and cannot be mistaken for the verdict beside it`() {
    val line = iosReloadTimingLine(IosReloadTiming(112, fastLeg(), null, 3245))
    assertEquals("a diagnostic must not recolour the log", LogColor.NEUTRAL, classifyLogColor(line))
    for (head in IosOutcomeMarkers.NEVER_A_FAILURE_REASON + IosOutcomeMarkers.OUTCOME_HEADS) {
      assertFalse("the IDE's own line must not wear a Gradle marker head: $line", line.contains(head))
    }
    for (word in listOf("failed", "error", "timed out", "not found", "skipped", "partial", "incomplete")) {
      assertFalse("`$word` would recolour a healthy reload's diagnostics: $line", line.lowercase().contains(word))
    }
  }

  // ══ 2. the Gradle-side marker ═════════════════════════════════════════════════════════════════

  /** The marker exactly as `HotReloadIosTask.deliver()`'s `finally` prints it. */
  private fun marker(
    start: Long = 1_760_000_002_731,
    task: Long = 358,
    tail: String = "container=105 gate=31 push=9 settle=213",
  ) = "hotswan-ios: stages v=1 start=$start task=$task $tail"

  @Test fun `THE POINT — the task's own stages survive the trip through Gradle stdout`() {
    val stages = parseIosStageTiming(
      """
      hotswan-ios: markers=1
      hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed) (udid=X, bundle=Y)
      ${marker()}
      BUILD SUCCESSFUL in 3s
      """.trimIndent(),
    )
    assertNotNull(stages)
    assertEquals(1_760_000_002_731L, stages!!.startedAtUnixMs)
    assertEquals(358L, stages.taskMs)
    assertEquals(105L, stages.containerMs)
    assertEquals(31L, stages.gateMs)
    assertEquals(9L, stages.pushMs)
    assertEquals(213L, stages.settleMs)
    assertEquals(1, stages.legs)
  }

  @Test fun `a key the run did not emit stays null and is never defaulted to zero`() {
    // Skew in the direction that actually happens: the Gradle plugin is project-pinned while the IDE
    // updates independently, so a reload that never copied a framework emits no `copy=` at all.
    val stages = parseIosStageTiming(marker(tail = "container=105"))!!
    assertNull("the fast leg copies nothing — `copy` is not zero, it did not happen", stages.copyMs)
    assertNull(stages.ackMs)
    assertNull(stages.gateMs)
    assertNull(stages.pushMs)
    assertNull(stages.settleMs)
    assertEquals(105L, stages.containerMs)
  }

  @Test fun `an older Gradle plugin that prints no marker yields no stages, never invented ones`() {
    assertNull(
      parseIosStageTiming(
        """
        hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed)
        BUILD SUCCESSFUL in 3s
        """.trimIndent(),
      ),
    )
    assertNull("an empty build says nothing about stages", parseIosStageTiming(""))
  }

  @Test fun `a newer plugin's unknown keys are ignored rather than failing the parse`() {
    val stages = parseIosStageTiming(marker(tail = "container=105 dlopen=20 relocate=44 settle=213"))!!
    assertEquals(105L, stages.containerMs)
    assertEquals(213L, stages.settleMs)
    assertEquals(358L, stages.taskMs)
  }

  @Test fun `the iOS render confirm's own key is read and summed like every other duration`() {
    // The Gradle side emits `confirm=` for the op-stream render confirm. It is a duration, so it belongs
    // in `IOS_STAGE_KEYS` and is summed across a multi-module reload's marker lines, and it must reach
    // the rendered line, because a term that is ~0 on the happy path and the full budget on the
    // off-screen one is exactly the shape that goes unnoticed when it is not printed.
    val stages = parseIosStageTiming(marker(tail = "container=105 push=9 settle=213 confirm=1500"))!!
    assertEquals(1_500L, stages.confirmMs)

    val summed = parseIosStageTiming(
      marker(tail = "push=9 confirm=1500") + "\n" + marker(tail = "push=4 confirm=12"),
    )!!
    assertEquals("two reload tasks in one invocation add up", 1_512L, summed.confirmMs)

    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 1,
        first = IosLegTiming(gradleMs = 2, upstreamMs = 3, stages = stages),
        full = null,
        totalMs = 4,
      ),
    )
    assertTrue("the confirm must be visible, not just parsed: $line", line.contains("confirm=1500ms"))
  }

  @Test fun `a malformed marker is skipped, not read as zeros`() {
    // Both mandatory halves must be readable, or the line is not a stage line. A `start=` that is not a
    // number must not arrive as `0`, which would turn `upstream` into the age of the epoch.
    assertNull(parseIosStageTiming("hotswan-ios: stages v=1 task=358 container=105"))
    assertNull(parseIosStageTiming("hotswan-ios: stages v=1 start=abc task=358"))
    assertNull(parseIosStageTiming("hotswan-ios: stages v=1 start=1000"))
    // …and a negative is not a duration.
    assertNull(parseIosStageTiming(marker(tail = "container=-5")).let { it!!.containerMs })
  }

  @Test fun `several reload tasks in one invocation aggregate instead of one silently winning`() {
    // A multi-module iOS reload runs one reload task per module in the same Gradle invocation. Picking
    // the first would report one module's numbers as the leg's: a wrong number wearing a right name.
    val stages = parseIosStageTiming(
      marker(start = 2_000, task = 300, tail = "container=105 push=9") + "\n" +
        marker(start = 1_500, task = 408, tail = "container=105 push=11 settle=213"),
    )!!
    assertEquals("upstream must still mean `before any iOS task ran`", 1_500L, stages.startedAtUnixMs)
    assertEquals("the leg spent both task walls", 708L, stages.taskMs)
    assertEquals(210L, stages.containerMs)
    assertEquals(20L, stages.pushMs)
    assertEquals("a stage only one task ran is that one task's", 213L, stages.settleMs)
    assertEquals(2, stages.legs)
  }

  // ══ 3. `upstream`, the one derived segment ════════════════════════════════════════════════════

  @Test fun `upstream is the gap between the IDE's launch stamp and the task's own start`() {
    // Everything Gradle did before the reload task ran: `gradlew` launch, daemon connect, configuration
    // and every upstream task including the whole-module Kotlin/Native compile. One honest composite
    // (see the KDoc for why those four cannot be split from either side).
    val leg = iosLegTiming(
      gradleMs = 3121,
      launchedAtUnixMs = 1_760_000_000_000,
      stages = IosStageTiming(startedAtUnixMs = 1_760_000_002_731, taskMs = 358),
    )
    assertEquals(2731L, leg.upstreamMs)
  }

  @Test fun `a start that predates the launch is absent, never negative or clamped`() {
    // A clamped `upstream=0ms` is a fiction with the shape of a fact; the honest answer to "these two
    // stamps cannot be compared" is to say nothing.
    val leg = iosLegTiming(
      gradleMs = 3121,
      launchedAtUnixMs = 1_760_000_002_731,
      stages = IosStageTiming(startedAtUnixMs = 1_760_000_000_000, taskMs = 358),
    )
    assertNull(leg.upstreamMs)
    assertFalse(
      "…and it must not surface as a zero segment either",
      iosReloadTimingLine(IosReloadTiming(1, leg, null, 2)).contains("upstream="),
    )
    assertEquals("the stages themselves are still perfectly good", 358L, leg.stages?.taskMs)
  }

  @Test fun `no marker means no upstream, because there is nothing to measure it against`() {
    assertNull(iosLegTiming(gradleMs = 689, launchedAtUnixMs = 1_760_000_000_000, stages = null).upstreamMs)
  }

  // ══ 4. the wiring inside `run` ════════════════════════════════════════════════════════════════

  @Test fun `WIRING — the marks exist inside run, in order`() {
    val body = runBody()
    var at = -1
    for (mark in listOf(
      "val tReloadStart = System.nanoTime()",
      "val tPrep = System.nanoTime()",
      "val firstGradleMs = (System.nanoTime() - tPrep)",
    )) {
      val next = body.indexOf(mark)
      assertTrue("`$mark` must exist in run", next > 0)
      assertTrue("`$mark` is out of order — the segments would be negative or overlapping", next > at)
      at = next
    }
  }

  @Test fun `WIRING - the clock starts before the reload plan it measures`() {
    // `prepMs` is `tPrep - tReloadStart`; a start read after the plan and the device lookups behind it
    // would leave that work out of the iOS timing line.
    val body = runBody()
    val start = body.indexOf("val tReloadStart = System.nanoTime()")
    val plan = body.indexOf("val plan = planReloadTargets(liveSerials)")
    assertTrue("`val tReloadStart = System.nanoTime()` must exist in run", start > 0)
    assertTrue("the reload plan must still be computed in run", plan > 0)
    assertTrue("the clock must start before the reload plan", start < plan)
  }

  @Test fun `the line is logged on BOTH outcomes, including the fallback`() {
    // The slow reloads are precisely the ones that fall back to the warm-restart leg, so a line printed
    // only where phase 1 succeeded would miss exactly the reloads that matter. Both iOS exits of `run`
    // must emit before returning.
    val body = runBody()
    val fallbackReturn = body.indexOf("return mergeIosFallback(phase1, iosFull).withLegNotes()")
    val plainReturn = body.indexOf("return phase1.withLegNotes()")
    assertTrue("the phase-2 fallback return must still exist", fallbackReturn > 0)
    assertTrue("the phase-1 return must still exist", plainReturn > 0)
    // Matched on the call, never on a bare `logIosReloadTiming(`: the helper's own declaration sits
    // above both returns, so a scan for the name alone is satisfied by the declaration and passes with
    // the fallback's emission deleted.
    val declaration = body.indexOf("fun logIosReloadTiming(fullLeg: IosLegTiming?)")
    assertTrue("the one builder must still exist", declaration > 0)
    val fallbackEmit = body.indexOf("logIosReloadTiming( iosLegTiming((System.nanoTime() - tFullStart)")
    val plainEmit = body.indexOf("logIosReloadTiming(null)")
    assertTrue("the FALLBACK path must emit its own leg's timing", fallbackEmit > 0)
    assertTrue("…before it returns", fallbackEmit < fallbackReturn)
    assertTrue("…and after the phase-2 invocation it is measuring", fallbackEmit > declaration)
    assertTrue("the fast/instant path must emit too", plainEmit in 1 until plainReturn)
    assertTrue("neither emission may be the declaration itself", fallbackEmit != declaration && plainEmit != declaration)
    // The phase-2 wall has to be taken around the phase-2 invocation, not inherited from phase 1.
    val phase2Invoke = body.indexOf("val iosFull = invokeGradleHotReload(")
    assertTrue("the phase-2 invocation must still exist", phase2Invoke > 0)
    assertTrue("the fallback's timing must be emitted after the leg it describes", fallbackEmit > phase2Invoke)
  }

  @Test fun `the emission is built from ONE record, so the log cannot drift from it`() {
    val body = runBody()
    assertTrue(
      "one builder, one renderer — the rule `literalFastPathTimingLine` follows",
      body.contains("log( iosReloadTimingLine( IosReloadTiming("),
    )
    // The fallback's wall is measured at its own call site, exactly as the literal path measures the
    // confirm at its own: folding it into the first leg's `gradle=` is the misattribution that would
    // make the line useless.
    assertTrue(
      "the phase-2 wall must be taken around the phase-2 invocation",
      body.contains("val tFullStart = System.nanoTime()"),
    )
  }

  @Test fun `an Android-only or Desktop-only reload gains no line at all`() {
    // The instrument must be invisible where it has nothing to say. An `ios reload: prep=… gradle=…`
    // on every Android save would be pure noise and a claim about a leg that never ran, and it would
    // land in the same log the Android literal path already writes its own timing line to.
    val body = runBody()
    val declaration = body.indexOf("fun logIosReloadTiming(fullLeg: IosLegTiming?)")
    assertTrue(declaration > 0)
    val guard = body.indexOf("if (!iosInvolved) return", declaration)
    assertTrue("the emission must be gated on the iOS leg having run", guard > declaration)
    assertTrue(
      "…as the FIRST thing it does, before any clock is read",
      guard < body.indexOf("log( iosReloadTimingLine(", declaration),
    )
  }

  @Test fun `WIRING — an observation cannot fail a reload that worked`() {
    val body = memberBody("private fun invokeGradleHotReload(")
    assertTrue(
      "instrumentation is the one thing allowed to be swallowed — it decides nothing",
      body.contains("runCatching { observeIosRun(gradleLaunchedAtMs, output) }"),
    )
    assertTrue(
      "…and it defaults to a no-op, so the Android-only command line is untouched",
      body.contains("observeIosRun: (launchedAtUnixMs: Long, output: String) -> Unit = { _, _ -> }"),
    )
  }

  // ══ 5. the marker's contract with the rest of the parser ══════════════════════════════════════

  @Test fun `the stage marker is machine-only and never reaches the tool window`() {
    // The IDE renders these numbers itself; echoing the raw marker would put two spellings of one
    // measurement in front of the user and invite them to diverge, the same rule both capability
    // handshakes follow.
    assertFalse(shouldEchoGradleLine(marker()))
    assertTrue("…while the outcome line beside it still streams live", shouldEchoGradleLine("hotswan-ios: reloaded x"))
  }

  @Test fun `the stage marker can never be picked as a build's failure reason`() {
    // It is printed from the task's `finally`, so it is present in the output of every iOS failure:
    // the same displacement profile that made the capability handshake hide real causes.
    assertTrue(IosOutcomeMarkers.STAGE_TIMING_PREFIX in IosOutcomeMarkers.NEVER_A_FAILURE_REASON)
    val reason = resolveIosGradleFailureReason(
      """
      hotswan-ios: markers=1
      ${marker()}
      FAILURE: Build failed with an exception.
      * What went wrong:
      Execution failed for task ':app:shared:hotswanReloadIosSimulatorArm64'.
      > hotswan-ios: linked framework not found at /x — did `linkHotswanReloadDebugFramework` run?
      """.trimIndent(),
      1,
    )
    assertTrue("the real cause must win, not the timing line: $reason", reason.startsWith("hotswan-ios: linked framework"))
  }

  @Test fun `the marker head is ASCII and stable`() {
    // A charset round-trip has un-matched a non-ASCII head in this family before.
    val head = IosOutcomeMarkers.STAGE_TIMING_PREFIX
    assertEquals("hotswan-ios: stages ", head)
    assertTrue("pure ASCII by construction: $head", head.all { it.code in 32..126 })
    assertTrue("…and it must not be an outcome head", IosOutcomeMarkers.OUTCOME_HEADS.none { it.startsWith(head) })
  }

  // ── plumbing ─────────────────────────────────────────────────────────────────────────────────

  private fun runBody(): String = memberBody("fun run(")

  /**
   * The source of one member of `HotReloadService`, comments stripped line-wise and whitespace
   * collapsed: the same idiom (and the same reason) as [LiteralFastPathTimingTest]. A KDoc quoting a
   * defect must neither satisfy nor trip a scan, and a multi-line expression must be matchable as one
   * string.
   */
  private fun memberBody(signature: String): String {
    val src = pluginSource("HotReloadService.kt")
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(src, from + signature.length)?.range?.first ?: src.length
    return src.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        "src/main/kotlin/com/skydoves/compose/hotswan/$relative",
        "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative",
      )) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  @Test fun `THE POINT - how the compiles behind kn finished reaches the line, as counts beside kn`() {
    // A Gradle build-cache hit makes `kn` look like a fast compiler. The Gradle side counts the upstream
    // compiles by outcome, and the counts render raw (no `ms`) right after `kn`.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=358 firsttask=900 kn=320 knexec=0 kncache=1 knutd=0 " +
        "container=105",
    )
    assertEquals(0, stages?.knExecuted)
    assertEquals(1, stages?.knFromCache)
    assertEquals(0, stages?.knUpToDate)
    val line = iosReloadTimingLine(
      IosReloadTiming(
        prepMs = 1,
        first = IosLegTiming(gradleMs = 9000, upstreamMs = 3, preMs = 1862, stages = stages),
        full = null,
        totalMs = 9001,
      ),
    )
    assertEquals(
      "ios reload: prep=1ms pre=1862ms kn=320ms knexec=0 kncache=1 knutd=0 container=105ms task=358ms " +
        "gradle=9000ms total=9001ms",
      line,
    )
    assertFalse(line, line.contains("kncache=1ms"))
  }

  @Test fun `kn outcome counts take the MAX across legs and stay absent when never sent`() {
    // Every leg of a multi-module reload sees the same upstream compiles, so summing would report one
    // cache hit twice.
    val stages = parseIosStageTiming(
      "hotswan-ios: stages v=2 start=1000 task=100 kn=50 knexec=1 kncache=0 knutd=0\n" +
        "hotswan-ios: stages v=2 start=1000 task=50 kn=50 knexec=1 kncache=1 knutd=0",
    )
    assertEquals(1, stages?.knExecuted)
    assertEquals(1, stages?.knFromCache)
    // An older Gradle plugin sends none: absent, never a zero that would read as "nothing was cached".
    val old = parseIosStageTiming("hotswan-ios: stages v=2 start=1000 task=100 kn=50")
    assertNull(old?.knExecuted)
    assertNull(old?.knFromCache)
    assertNull(old?.knUpToDate)
  }
}
