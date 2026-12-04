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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The reload task's own stage clocks.
 *
 * The split has to happen inside the task rather than in the IDE: the health settle sleep
 * (`IOS_HEALTH_SETTLE_MS`), the `xcrun simctl` spawn and the socket push are not visible from outside
 * the Gradle process.
 *
 * The rule this file enforces: a stage that did not run is absent, never `0`. `settle=0ms` would read
 * as "the settle is free"; an absent key reads as "not measured here". Nothing here changes a verdict:
 * the line is machine-only, the IDE folds it into its own `ios reload: ...` line, and it is emitted from
 * `deliver()`'s `finally` so a leg that threw still reports (the slow reloads are often the ones that
 * do not end green).
 */
class IosStageTimingTest {

  // ── 1. the line ─────────────────────────────────────────────────────────────────────────────

  @Test fun `THE POINT — one line carries the stages the IDE cannot see from outside`() {
    assertEquals(
      "hotswan-ios: stages v=2 start=1760000002731 task=358 container=105 gate=31 push=9 settle=213",
      iosLegStagesLine(
        IosLegStages(
          startedAtUnixMs = 1_760_000_002_731,
          taskMs = 358,
          containerMs = 105,
          gateMs = 31,
          pushMs = 9,
          settleMs = 213,
        ),
      ),
    )
  }

  @Test fun `a stage that did not run is omitted, never emitted as zero`() {
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 7, taskMs = 142))
    assertEquals("hotswan-ios: stages v=2 start=7 task=142", line)
    for (absent in listOf("container", "gate", "push", "settle", "copy", "ack", "delta", "deltabytes")) {
      assertFalse("`$absent` never ran and must not appear: $line", line.contains("$absent="))
      assertFalse("…and above all not as a zero: $line", line.contains("$absent=0"))
    }
  }

  @Test fun `the FULL warm-restart leg's own stages ride the same line`() {
    // The full leg: a link, a framework copy and a warm restart that destroys composition state. Its
    // copy and its ack must be attributable too, or the delta tier's "this is cheaper" cannot be checked
    // against anything.
    assertEquals(
      "hotswan-ios: stages v=2 start=9 task=1204 container=104 gate=44 copy=61 ack=118",
      iosLegStagesLine(
        IosLegStages(
          startedAtUnixMs = 9,
          taskMs = 1204,
          containerMs = 104,
          gateMs = 44,
          copyMs = 61,
          ackMs = 118,
        ),
      ),
    )
  }

  // ── 1b. the delta tier's own cost, on the same line ─────────────────────────────────────────

  @Test fun `the delta's seconds are attributed, not lost in upstream`() {
    // Without this key the delta build's cost lands inside the one segment the IDE reports as a composite
    // it cannot split (`upstream` = everything Gradle did before the reload task ran). A tier whose claim
    // is "cheaper than the relink" may not be the one stage the instrument cannot see.
    //
    // The delta is usually built lazily inside `deliver()` (`IosLazyDeltaBuild`), so `delta` is inside
    // `task`. This row is the upstream arm and carries no `deltainline` key; the pair below pins that the
    // two arms cannot print the same line.
    assertEquals(
      "hotswan-ios: stages v=2 start=9 task=41 delta=2413 deltabytes=108960 gate=37",
      iosLegStagesLine(
        IosLegStages(
          startedAtUnixMs = 9,
          taskMs = 41,
          deltaMs = 2413,
          deltaBytes = 108_960,
          gateMs = 37,
        ),
      ),
    )
  }

  @Test fun `an inline delta and an upstream delta may not print the same line`() {
    // Both provenances must render differently, or a reader of the line has no way to know whether
    // `task + delta` double-counts the lazy build running inside the action.
    val base = IosLegStages(startedAtUnixMs = 9, taskMs = 4112, deltaMs = 3022, deltaBytes = 108_960)
    val upstream = iosLegStagesLine(base)
    val inline = iosLegStagesLine(base.copy(deltaInsideTask = true))
    assertNotEquals(upstream, inline)
    // And the direction is fixed, not merely different: the key marks the arm where `task` already
    // contains `delta`, so an unmarked line keeps its meaning.
    assertEquals("hotswan-ios: stages v=2 start=9 task=4112 delta=3022 deltabytes=108960", upstream)
    assertEquals(
      "hotswan-ios: stages v=2 start=9 task=4112 delta=3022 deltainline=1 deltabytes=108960",
      inline,
    )
    // `false` is not `true`'s mirror on the wire: the upstream arm stays byte-identical to a build that
    // never knew about this field, which is what keeps every pinned line in this file valid.
    assertEquals(upstream, iosLegStagesLine(base.copy(deltaInsideTask = false)))
  }

  @Test fun `THE POINT — the delta's konanc split is on the line, because -q dropped the only other copy`() {
    // Without `deltakn`, `delta=` is one opaque number. The IDE runs Gradle with `-q`, which drops
    // `logger.info`, so the driver's konanc split has to travel on this line. It is what says whether a
    // `delta=` is our work or the toolchain's.
    assertEquals(
      "hotswan-ios: stages v=2 start=9 task=4112 delta=3022 deltainline=1 deltakn=2874 " +
        "deltabytes=164536",
      iosLegStagesLine(
        IosLegStages(
          startedAtUnixMs = 9,
          taskMs = 4112,
          deltaMs = 3022,
          deltaInsideTask = true,
          deltaKnMs = 2874,
          deltaBytes = 164_536,
        ),
      ),
    )
  }

  @Test fun `an unmeasured konanc split is ABSENT, never a zero that reads as free`() {
    // The upstream-task recorder cannot observe the split, so its records carry null. A `deltakn=0` there
    // would assert "konanc was free" on the one route where konanc dominates the step, the same false
    // zero as `link=0`.
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 9, taskMs = 4112, deltaMs = 3022))
    assertEquals("hotswan-ios: stages v=2 start=9 task=4112 delta=3022", line)
    assertFalse(line.contains("deltakn"))
  }

  @Test fun `a delta that ran and built NOTHING says so, and cannot read as a build`() {
    // The refusal case: no declarations named, which is every reload until routing picks one. It still
    // costs a task execution and that cost is reported; but `delta=3` alone would read as "a delta was
    // built in 3 ms", the single most misleading thing this line could say. The bytes key is what
    // separates the two, and it is absent, never zero.
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 9, taskMs = 41, deltaMs = 3))
    assertEquals("hotswan-ios: stages v=2 start=9 task=41 delta=3", line)
    assertFalse("nothing was produced — no size may appear: $line", line.contains("deltabytes"))
  }

  @Test fun `OFF — no dynamic-cache flag means no delta task, so the line is byte-identical`() {
    // Flag off changes nothing: with `-PhotswanIosDynamicCache` unset nothing registers a delta task,
    // `deltaStageKey` stays unset, `takeIosReloadDeltaStage(null)` reads nothing, and this line carries
    // no delta keys.
    assertNull(takeIosReloadDeltaStage(null))
    val fake = FakeClock()
    fake.clock.time(IosStage.CONTAINER) { fake.advance(105) }
    fake.clock.time(IosStage.FASTPATH) {
      fake.advance(31)
      fake.clock.time(IosStage.PUSH) { fake.advance(9) }
      fake.clock.time(IosStage.SETTLE) { fake.advance(213) }
    }
    assertEquals(
      "hotswan-ios: stages v=2 start=1760000002731 task=358 container=105 gate=31 push=9 settle=213",
      iosLegStagesLine(fake.clock.legStages(1_760_000_002_731, 358_000_000L)),
    )
  }

  @Test fun `the delta is NOT subtracted out of task — it never ran inside this action`() {
    // `gate` is a residual because push/settle happen inside the fast-path bracket. The delta does not:
    // it ran in an upstream task, before this action's wall clock started. Treating it like push/settle
    // would make `task` go negative on every real delta build.
    val fake = FakeClock()
    fake.clock.add(IosStage.DELTA, 2413)
    val stages = fake.clock.legStages(startedAtUnixMs = 1, taskNanos = 41_000_000L, deltaBytes = 91_400)
    assertEquals(2413L, stages.deltaMs)
    assertEquals(41L, stages.taskMs)
    assertEquals(91_400L, stages.deltaBytes)
    assertNull("the delta is not a fast-path bracket and produces no residual", stages.gateMs)
  }

  @Test fun `the recorded cost is CONSUMED, so the next reload cannot re-report it`() {
    // The daemon outlives the build. A record left behind would be re-printed by the next reload,
    // one that may have built no delta at all.
    resetHotReloadDaemonStateForTesting()
    val key = ":app:shared:hotswanIosReloadDeltaIosSimulatorArm64"
    recordIosReloadDeltaStage(key, 2413, 108_960)
    assertEquals(IosDeltaStageRecord(2413, 108_960), takeIosReloadDeltaStage(key))
    assertNull("the second read must find nothing", takeIosReloadDeltaStage(key))
  }

  @Test fun `the cost is keyed per task, so parallel modules cannot cross-attribute`() {
    // `org.gradle.parallel=true` with a multi-module KMP app runs two reload legs at once. A single
    // shared slot would hand one module's delta cost to the other module's line.
    resetHotReloadDaemonStateForTesting()
    recordIosReloadDeltaStage(":app:shared:hotswanIosReloadDeltaIosSimulatorArm64", 2413, 108_960)
    recordIosReloadDeltaStage(":core:hotswanIosReloadDeltaIosSimulatorArm64", 91, null)
    assertEquals(91L, takeIosReloadDeltaStage(":core:hotswanIosReloadDeltaIosSimulatorArm64")?.millis)
    assertEquals(
      108_960L,
      takeIosReloadDeltaStage(":app:shared:hotswanIosReloadDeltaIosSimulatorArm64")?.producedBytes,
    )
    assertNull("a key nobody recorded reads nothing", takeIosReloadDeltaStage(":nope:x"))
    assertNull("and a blank key is not a key", takeIosReloadDeltaStage(""))
  }

  @Test fun `what the delta tier SPENDS on the device is on the same line`() {
    // Beyond the delta's build, shipping it costs two more things the reader needs to judge whether the
    // tier paid off: writing the image into the app's Documents, and waiting for the container to say
    // what it did with it. Both are inside this action's wall (unlike `delta=`), and neither is
    // subtracted out of `gate`: the fast-path bracket has already closed by the time the routing
    // decision is taken.
    val fake = FakeClock()
    fake.clock.time(IosStage.FASTPATH) { fake.advance(37) }
    fake.clock.time(IosStage.DELTAPUSH) { fake.advance(4) }
    fake.clock.time(IosStage.DELTAACK) { fake.advance(1013) }
    fake.clock.add(IosStage.DELTA, 2413)
    assertEquals(
      "hotswan-ios: stages v=2 start=9 task=1060 delta=2413 deltabytes=108960 gate=37 " +
        "deltapush=4 deltaack=1013",
      iosLegStagesLine(fake.clock.legStages(9, 1_060_000_000L, deltaBytes = 108_960)),
    )
  }

  @Test fun `a reload that never reached the delta tier has neither key`() {
    // Absent, never zero: the rule the whole instrument rests on. `deltapush=0ms` would say "shipping
    // the delta is free" about a reload that never shipped one.
    val line = iosLegStagesLine(IosLegStages(startedAtUnixMs = 9, taskMs = 41, gateMs = 37))
    assertFalse("the tier did not run: $line", line.contains("deltapush"))
    assertFalse(line.contains("deltaack"))
  }

  @Test fun `the head is ASCII, stable, and not an outcome head`() {
    // A charset round-trip can un-match a head in this family (`note` with a dash), and the IDE keys
    // real decisions off `hotswan-ios: reloaded` / `delivered` / `delivery NOT consumed`.
    assertEquals("hotswan-ios: stages ", IOS_STAGE_TIMING_HEAD)
    assertTrue(IOS_STAGE_TIMING_HEAD.all { it.code in 32..126 })
    val line = iosLegStagesLine(IosLegStages(1, 2))
    for (outcome in listOf(
      "hotswan-ios: delivered",
      "hotswan-ios: reloaded",
      "hotswan-ios: delivery NOT consumed",
      "instant reload unavailable",
    )) {
      assertFalse("the stage line must not read as an outcome: $line", line.contains(outcome))
    }
  }

  // ── 2. the clock ────────────────────────────────────────────────────────────────────────────

  /** A clock driven by a hand-cranked nanosecond source, so the assertions are exact. */
  private class FakeClock {
    var nanos = 0L
    val clock = IosStageClock { nanos }
    fun advance(ms: Long) { nanos += ms * 1_000_000L }
  }

  @Test fun `a stage nobody entered has no number, not a zero`() {
    val fake = FakeClock()
    fake.clock.time(IosStage.CONTAINER) { fake.advance(105) }
    assertEquals(105L, fake.clock.millis(IosStage.CONTAINER))
    assertNull("the fast leg copies nothing — that is absent, not zero", fake.clock.millis(IosStage.COPY))
    assertNull(fake.clock.millis(IosStage.SETTLE))
  }

  @Test fun `stages SUM across simulators, because the line is per task`() {
    // `deliverToSimulator` runs once per selected UDID and the marker is emitted once per task, so a
    // two-simulator reload's `container=` is two spawns: the true number for what the task spent, and
    // the one that makes "we removed the spawn" checkable.
    val fake = FakeClock()
    repeat(2) { fake.clock.time(IosStage.CONTAINER) { fake.advance(105) } }
    assertEquals(210L, fake.clock.millis(IosStage.CONTAINER))
  }

  @Test fun `a stage that THREW is still attributed`() {
    // An unmeasured failure path is how a budget grows a hole nobody can see, and a failing leg is
    // exactly the reload whose cost the reader wants.
    val fake = FakeClock()
    runCatching {
      fake.clock.time(IosStage.PUSH) {
        fake.advance(9)
        error("socket closed")
      }
    }
    assertEquals(9L, fake.clock.millis(IosStage.PUSH))
  }

  // ── 3. the residual, which is where a timing line goes wrong ────────────────────────────────

  @Test fun `push and settle are subtracted OUT of the fast-path bracket`() {
    // A wait inside a call site gets attributed to that call site. Here the settle is most of the
    // bracket, so a `gate` that swallowed it would name the gate as the cost centre and send
    // optimisation to the wrong place.
    val fake = FakeClock()
    fake.clock.time(IosStage.FASTPATH) {
      fake.advance(31)
      fake.clock.time(IosStage.PUSH) { fake.advance(9) }
      fake.clock.time(IosStage.SETTLE) { fake.advance(213) }
    }
    val stages = fake.clock.legStages(startedAtUnixMs = 1_000, taskNanos = 358_000_000L)
    assertEquals("the residual, not the bracket", 31L, stages.gateMs)
    assertEquals(9L, stages.pushMs)
    assertEquals(213L, stages.settleMs)
    assertEquals(358L, stages.taskMs)
    assertEquals(1_000L, stages.startedAtUnixMs)
  }

  /**
   * The render confirm is a term of its own, and `gate` stays a residual.
   *
   * The confirm's cost is bimodal: near-zero when the composition already re-ran the push, the full
   * `IOS_RENDER_CONFIRM_WAIT_MS` when it did not, which is exactly the off-screen edit the developer is
   * already confused by. Two things must be true of a term like that, and both are asserted here: it has
   * a key of its own on the line, and it is subtracted out of `gate` (which is a residual of the same
   * fast-path bracket) so it cannot be re-attributed to the gate's own work.
   */
  @Test fun `the render confirm is its own key and comes out of the gate residual`() {
    val fake = FakeClock()
    fake.clock.time(IosStage.FASTPATH) {
      fake.advance(31)
      fake.clock.time(IosStage.PUSH) { fake.advance(9) }
      fake.clock.time(IosStage.SETTLE) { fake.advance(213) }
      fake.clock.time(IosStage.CONFIRM) { fake.advance(1_500) } // the off-screen edit's whole budget
    }
    val stages = fake.clock.legStages(startedAtUnixMs = 1, taskNanos = 1_760_000_000L)
    assertEquals(1_500L, stages.confirmMs)
    assertEquals("the confirm may not inflate the gate residual", 31L, stages.gateMs)
    assertEquals(213L, stages.settleMs)
    assertEquals(
      "hotswan-ios: stages v=2 start=1 task=1760 gate=31 push=9 settle=213 confirm=1500",
      iosLegStagesLine(stages),
    )
  }

  @Test fun `a reload that asked no confirm has no confirm key at all`() {
    // A push that failed, a device revert, and every runtime older than the frame ask none. `confirm=0`
    // would read as "the confirm is free", which is the one thing this instrument must never say.
    val fake = FakeClock()
    fake.clock.time(IosStage.FASTPATH) {
      fake.advance(31)
      fake.clock.time(IosStage.PUSH) { fake.advance(9) }
    }
    val stages = fake.clock.legStages(startedAtUnixMs = 1, taskNanos = 40_000_000L)
    assertNull(stages.confirmMs)
    assertEquals("hotswan-ios: stages v=2 start=1 task=40 gate=31 push=9", iosLegStagesLine(stages))
  }

  @Test fun `a fast path that returned before pushing reports the whole bracket as gate`() {
    // No changed reloadable declaration, or a refusal: nothing was pushed and nothing settled, and
    // saying `push=0 settle=0` would claim two round trips that never happened.
    val fake = FakeClock()
    fake.clock.time(IosStage.FASTPATH) { fake.advance(37) }
    val stages = fake.clock.legStages(startedAtUnixMs = 1, taskNanos = 142_000_000L)
    assertEquals(37L, stages.gateMs)
    assertNull(stages.pushMs)
    assertNull(stages.settleMs)
    assertEquals(
      "hotswan-ios: stages v=2 start=1 task=142 gate=37",
      iosLegStagesLine(stages),
    )
  }

  @Test fun `a leg that never reached the fast path reports no gate at all`() {
    val stages = IosStageClock().legStages(startedAtUnixMs = 1, taskNanos = 0L)
    assertNull("`gate` is a residual of a bracket that did not run", stages.gateMs)
    assertNull(stages.containerMs)
    assertEquals("hotswan-ios: stages v=2 start=1 task=0", iosLegStagesLine(stages))
  }

  // ── 4. the wiring ───────────────────────────────────────────────────────────────────────────

  @Test fun `the line is emitted from the finally, so a leg that threw still reports`() {
    // The whole point of "both outcomes": an iOS reload that fails is the one whose seconds the reader
    // most wants attributed. Emitting after `deliverLegs` returns would print only for the green half.
    val body = memberBody("internal fun deliver()")
    val emitAt = body.indexOf("logger.quiet(iosLegStagesLine(")
    val finallyAt = body.indexOf("} finally {")
    val throwAt = body.indexOf("throw failure")
    assertTrue("the stage line must be emitted from deliver()", emitAt > 0)
    assertTrue("…from the `finally`, not from the success path", emitAt > finallyAt)
    assertTrue("…which is after the rethrow, i.e. it covers the failing leg too", emitAt > throwAt)
  }

  @Test fun `the READER is wired to the key the producer was given, not to a constant`() {
    // The producer side is pinned elsewhere (one `iosDeltaReloadGraphEdge` feeds both `deltaStageKey` and
    // the recorded path), as are `recordIosReloadDeltaStage` / `takeIosReloadDeltaStage`. This pins the
    // join: cutting the reader to `takeIosReloadDeltaStage(null)` would mean `delta=` never appears on
    // any leg.
    val body = memberBody("internal fun deliver()")
    assertTrue(
      "the reader must read the property the wiring set, not a literal",
      body.contains("takeIosReloadDeltaStage(deltaStageKey.orNull)"),
    )
    assertEquals(
      "and exactly once — a second read would consume the record the first one took",
      1,
      Regex(Regex.escape("takeIosReloadDeltaStage(")).findAll(codeOf(iosTaskSource())).count(),
    )
    assertTrue(
      "…and what it read has to reach the clock, or the value is fetched and dropped",
      body.contains("stages.add(IosStage.DELTA,"),
    )
  }

  @Test fun `WIRING — the capability handshake is still the literal first statement`() {
    // `HotReloadIosSignalContractTest` owns this rule; restated here because the stage instrument is the
    // most recent thing to add a statement to this action, and it must never have moved in front.
    val body = memberBody("internal fun deliver()")
    assertTrue(
      "the handshake must precede every clock read",
      body.indexOf("logger.quiet(HotReloadIosMarkers.CAPABILITY)") <
        body.indexOf("val startedAtUnixMs = System.currentTimeMillis()"),
    )
  }

  @Test fun `WIRING — the three stages that matter are each bracketed at their own call site`() {
    val code = codeOf(iosTaskSource())
    assertTrue(
      "the `xcrun simctl get_app_container` spawn — 105 ms of the 348 ms delivery segment",
      code.contains("stages.time(IosStage.CONTAINER) {"),
    )
    assertTrue(
      "the socket push — the host-side bracket around the device's own install",
      code.contains("stages.time(IosStage.PUSH) {"),
    )
    assertTrue(
      "the settle — `IOS_HEALTH_SETTLE_MS` plus the ledger round trip, 200 ms of the same segment",
      code.contains("stages.time(IosStage.SETTLE) {"),
    )
    assertTrue("…and the whole fast-path bracket they are subtracted out of", code.contains("stages.time(IosStage.FASTPATH) {"))
    assertTrue("the FULL leg's framework copy", code.contains("stages.time(IosStage.COPY) {"))
    assertTrue("…and its delivery-ack wait", code.contains("stages.time(IosStage.ACK) {"))
  }

  @Test fun `WIRING — the settle bracket wraps the health read and nothing else`() {
    // If the bracket slipped over `iosHealthVerdict` as well, `settle` would quietly grow the verdict's
    // own cost and the settle sleep would stop being isolable.
    val code = codeOf(iosTaskSource()).replace(Regex("""\s+"""), " ")
    assertTrue(
      "the health read is the settle, on its own line, before the verdict",
      code.contains("val health = runCatching { stages.time(IosStage.SETTLE) { reloadHealth(port, ledgerSettleMs) } }.getOrNull()"),
    )
    assertTrue(
      "…and the verdict reads the already-measured value",
      code.contains("val healthVerdict = iosHealthVerdict(health, sentAtUnixMs)"),
    )
    // ...and nothing but a ledger read may be inside one. The render confirm is a second post-push
    // round trip on this leg, and wrapping it in this stage would grow `settle` by the confirm's own
    // cost. Two brackets exist (the socket arm's and the delta arm's) and both must be the same read.
    val bracketed = Regex("""stages\.time\(IosStage\.SETTLE\) \{ ([^}]*) \}""")
      .findAll(code).map { it.groupValues[1].trim() }.toList()
    assertEquals("both arms bracket their ledger read", 2, bracketed.size)
    // The socket arm's read carries the wait the render confirm left it; the confirm itself is timed as `confirm`.
    assertEquals(
      "only a ledger read may be a `settle`",
      setOf("reloadHealth(port)", "reloadHealth(port, ledgerSettleMs)"),
      bracketed.toSet(),
    )
  }

  /**
   * The render confirm is timed, under its own key, and subtracted out of `gate`.
   *
   * Its cost is bimodal: ~0 when the composition already re-ran the push, and up to
   * `IOS_RENDER_CONFIRM_WAIT_MS` when it did not, which is the off-screen edit. An untimed term with that
   * shape makes `task=` understate the save. The Android line times its confirm the same way
   * (`HotReloadService`'s `confirmMs`, subtracted out of `pushMs`).
   */
  @Test fun `WIRING — the render confirm has its own stage key and is not inside gate`() {
    val code = codeOf(iosTaskSource()).replace(Regex("""\s+"""), " ")
    assertTrue(
      "the confirm must be timed — an untimed 1.5s worst case is invisible in every reported number",
      code.contains("stages.time(IosStage.CONFIRM) { renderConfirm(port, IOS_HEALTH_SETTLE_MS) }") &&
        code.contains("stages.time(IosStage.CONFIRM) { renderConfirm(port, IOS_RENDER_CONFIRM_WAIT_MS) }"),
    )
    assertTrue(
      "…under its own key, never `settle`",
      code.contains("const val CONFIRM: String = \"confirm\""),
    )
    assertTrue(
      "…emitted on the marker line, or the number reaches no reader",
      code.contains("stages.confirmMs?.let { append(\" confirm=\").append(it) }"),
    )
    assertTrue(
      "…and subtracted out of `gate`, which is a residual of the same bracket",
      code.contains("gateMs = fastPath?.let {"),
    )
    assertTrue(
      // It is not enough that confirm is subtracted: it must be the in-bracket confirm. The delta tier
      // writes the same key from outside the bracket, and subtracting the grand total would drive the
      // residual negative into a clamped `gate=0`.
      "…and specifically the part of it that ran INSIDE that bracket, never the key's grand total",
      code.contains("(nestedMillis(IosStage.FASTPATH, IosStage.CONFIRM) ?: 0L)"),
    )
  }

  @Test fun `WIRING — instrumenting the push cannot substitute a value for its answer`() {
    // Structural, in the same spirit as the literal path's `.also` rule: `time` returns the block's own
    // value, so an instrumented push cannot report something the socket did not say.
    val fake = FakeClock()
    val answer = fake.clock.time(IosStage.PUSH) { "the socket's own answer" }
    assertEquals("the socket's own answer", answer)
  }

  @Test fun `WIRING — the push helper's stage clock defaults to a throwaway, so no caller changes`() {
    val code = codeOf(iosTaskSource()).replace(Regex("""\s+"""), " ")
    assertTrue(
      "a fresh clock per call: nothing accumulates across pushes and every existing test is unaffected",
      code.contains("stages: IosStageClock = IosStageClock()"),
    )
  }

  // ── helpers (mirror HotReloadIosSignalContractTest) ─────────────────────────────────────────

  private fun memberBody(signature: String): String {
    val code = codeOf(iosTaskSource())
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    private const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"

    fun iosTaskSource(): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, TASK_SOURCE_REL).takeIf { it.isFile }?.let { return it }
        File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      fail("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }

    /** The file's code, comments removed, so a doc-comment quoting a stage name can't false-positive. */
    fun codeOf(file: File): String = buildString {
      for (raw in file.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        val line = if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw
        append(line).append('\n')
      }
    }
  }
  // ── `gate` subtracts only time that ran inside the bracket it is a residual of ─────────────────
  // `gate` is FASTPATH minus push/settle/confirm. On a delta route, `iosDeltaLedgerVerdict` records into
  // the same `IosStage.SETTLE` the socket arm uses, but the delta tier is consulted after the fast-path
  // bracket has closed (which is why DELTAPUSH and DELTAACK are separate keys). Subtracting the grand
  // total would take seconds from a bracket they never ran in, go negative, and `coerceAtLeast(0L)`
  // would turn that into `gate=0` with no signal.

  @Test fun `DELTA's gate is the bracket minus what ran INSIDE it, not minus the key's grand total`() {
    var now = 0L
    val clock = IosStageClock { now }
    clock.time(IosStage.FASTPATH) {
      now += 700_000_000L // the gate's own work
      clock.time(IosStage.PUSH) { now += 100_000_000L }
      clock.time(IosStage.SETTLE) { now += 200_000_000L }
    }
    // The delta tier, after the bracket closed, on the same settle key.
    clock.time(IosStage.SETTLE) { now += 1_700_000_000L }

    val stages = clock.legStages(startedAtUnixMs = 1L, taskNanos = 3_000_000_000L)
    assertEquals("the whole settle is still reported", 1_900L, stages.settleMs)
    assertEquals("but only the in-bracket 200 ms may be subtracted", 700L, stages.gateMs)
  }

  @Test fun `a fast path with no delta tier is unchanged by the bracket accounting`() {
    // The control: when nothing runs outside the bracket, in-bracket and grand total agree, so this
    // arm must report the same as a plain residual.
    var now = 0L
    val clock = IosStageClock { now }
    clock.time(IosStage.FASTPATH) {
      now += 31_000_000L
      clock.time(IosStage.PUSH) { now += 9_000_000L }
      clock.time(IosStage.SETTLE) { now += 213_000_000L }
    }
    val stages = clock.legStages(startedAtUnixMs = 1_760_000_002_731, taskNanos = 358_000_000L)
    assertEquals(31L, stages.gateMs)
    assertEquals(9L, stages.pushMs)
    assertEquals(213L, stages.settleMs)
  }
}
