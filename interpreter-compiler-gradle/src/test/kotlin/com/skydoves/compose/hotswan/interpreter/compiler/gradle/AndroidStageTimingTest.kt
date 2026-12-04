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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The JVM reload task's own stage clock, the Android/Desktop twin of [IosStageTimingTest].
 *
 * Without a per-stage line the reload is one opaque number, and every hypothesis about where its time
 * goes is equally plausible. Four families here:
 *
 *  1. the clock: a stage that did not run has no key, and a stage that threw is still attributed;
 *  2. the line: the grammar, the omission rule, and the keys that may never appear on it;
 *  3. the safety rules: an instrument may never lose the receipt or replace the user's failure, pinned
 *     behaviourally rather than by reading the source;
 *  4. the wiring: `push()` actually uses all of it, since an instrument nothing calls prices nothing.
 */
class AndroidStageTimingTest {

  @get:Rule val temp: TemporaryFolder = TemporaryFolder()

  /** A [ReloadStageMarks] on a clock the test moves by hand, so the numbers are exact. */
  private class FakeClock {
    var nowNanos: Long = 0L
    val marks = ReloadStageMarks { nowNanos }
    fun advance(millis: Long) {
      nowNanos += millis * 1_000_000L
    }
  }

  // ── 1. the clock ─────────────────────────────────────────────────────────────────────────────

  @Test fun `a stage that never ran has NO key — never a zero`() {
    val stages = ReloadStageMarks().legStages(startedAtUnixMs = 7, taskNanos = 0L)
    assertNull("`collect` never ran", stages.collectMs)
    assertNull(stages.routeMs)
    assertNull(stages.thinMs)
    assertNull(stages.encodeMs)
    assertNull(stages.pushMs)
    assertNull(stages.settleMs)
    assertEquals(
      "a leg that measured nothing says exactly that, and invents no segment",
      "v=1 start=7 task=0",
      androidStageSegments(stages),
    )
  }

  @Test fun `entering a stage closes the one in flight, so two phases never double-count`() {
    val fake = FakeClock()
    fake.marks.enter(ReloadStage.COLLECT)
    fake.advance(120)
    fake.marks.enter(ReloadStage.ROUTE)
    fake.advance(45)
    fake.marks.enter(ReloadStage.THIN)
    fake.advance(310)
    val stages = fake.marks.legStages(startedAtUnixMs = 1_000, taskNanos = 500_000_000L)
    assertEquals(120L, stages.collectMs)
    assertEquals(45L, stages.routeMs)
    assertEquals(310L, stages.thinMs)
    assertEquals(
      "the named stages must never sum past the wall they are a split of",
      true,
      120L + 45L + 310L <= stages.taskMs,
    )
  }

  @Test fun `a leg that threw mid-phase still attributes what that phase had spent`() {
    // The failing reloads are the ones whose seconds a reader most wants attributed. `legStages` closes
    // the phase in flight, which is the `finally` guarantee the iOS bracket clock gets per bracket.
    val fake = FakeClock()
    fake.marks.enter(ReloadStage.ROUTE)
    fake.advance(30)
    fake.marks.enter(ReloadStage.PUSH)
    fake.advance(60_000)
    // ...and then the socket read timed out and `pushLeg` threw, with `push` still open.
    val stages = fake.marks.legStages(startedAtUnixMs = 1, taskNanos = 60_030_000_000L)
    assertEquals("the 60 s the push actually cost must not vanish with the throw", 60_000L, stages.pushMs)
    assertEquals(30L, stages.routeMs)
  }

  @Test fun `reading twice is idempotent — the closed phase is not re-charged`() {
    val fake = FakeClock()
    fake.marks.enter(ReloadStage.ENCODE)
    fake.advance(80)
    val first = fake.marks.legStages(startedAtUnixMs = 1, taskNanos = 0L)
    fake.advance(5_000)
    val second = fake.marks.legStages(startedAtUnixMs = 1, taskNanos = 0L)
    assertEquals(80L, first.encodeMs)
    assertEquals("a second read must report the same number, not the wall since", 80L, second.encodeMs)
  }

  @Test fun `re-entering a stage ACCUMULATES, so a phase entered twice is not silently halved`() {
    val fake = FakeClock()
    fake.marks.enter(ReloadStage.THIN)
    fake.advance(100)
    fake.marks.enter(ReloadStage.PUSH)
    fake.advance(10)
    fake.marks.enter(ReloadStage.THIN)
    fake.advance(25)
    val stages = fake.marks.legStages(startedAtUnixMs = 1, taskNanos = 0L)
    assertEquals(125L, stages.thinMs)
    assertEquals(10L, stages.pushMs)
  }

  @Test fun `a stage that ran and cost under a millisecond reports 0, which is NOT absent`() {
    // The rule is about unmeasured, not about zero: `collect=0` is "it ran and it was free", which is a
    // fact; a missing key is "nobody measured it", which sends the reader somewhere else entirely.
    val fake = FakeClock()
    fake.marks.enter(ReloadStage.COLLECT)
    fake.marks.close()
    val stages = fake.marks.legStages(startedAtUnixMs = 4, taskNanos = 0L)
    assertEquals(0L, stages.collectMs)
    assertEquals("v=1 start=4 task=0 collect=0", androidStageSegments(stages))
  }

  // ── 2. the line ──────────────────────────────────────────────────────────────────────────────

  @Test fun `the line renders every stage, in the order the reload spends them`() {
    val full = AndroidLegStages(
      startedAtUnixMs = 1_756_000_000_000,
      taskMs = 2_211,
      collectMs = 40,
      routeMs = 96,
      thinMs = 305,
      encodeMs = 118,
      pushMs = 812,
      settleMs = 240,
      firstTaskAtUnixMs = 1_755_999_000_000,
      knMs = 700,
      linkMs = 90,
      upstreamOtherMs = 210,
    )
    assertEquals(
      "hotswan-android: stages v=1 start=1756000000000 task=2211 firsttask=1755999000000 " +
        "kn=700 link=90 upstreamother=210 collect=40 route=96 thin=305 encode=118 push=812 settle=240",
      ANDROID_STAGE_TIMING_HEAD + androidStageSegments(full),
    )
  }

  @Test fun `an upstream term whose matcher found no task is OMITTED, not rendered 0`() {
    // `iosUpstreamSplit` name-matches `link…Framework…`, which is a Kotlin/Native task: on this leg nothing
    // is ever named that, and `sumOf` over an empty match set is 0, not null. Rendered verbatim that is
    // `link=0` ("the link was free"), told to a reader looking for where the seconds went. The absence of a
    // task is not a measurement of zero.
    val walls = mapOf(
      ":app:compileDebugKotlin" to longArrayOf(1_000, 1_900),
      ":app:extractHotswanBytecodeDebug" to longArrayOf(1_900, 2_442),
    )
    val split = androidUpstreamSplit(walls, thisTaskPath = ":app:hotReloadDebug", thisTaskStartedAtUnixMs = 2_500)
    val stages = ReloadStageMarks().legStages(startedAtUnixMs = 2_500, taskNanos = 0L, upstream = split)
    assertNull("nothing on this leg is named `link…Framework…`", stages.linkMs)
    assertNull("…and AGP's Kotlin compile is `compile<Variant>Kotlin`, which that matcher misses too", stages.knMs)
    val line = androidStageSegments(stages)
    assertFalse("`link=0` claims the link was free; there was no link at all: $line", line.contains("link="))
    assertFalse("same for `kn=0`: $line", line.contains("kn="))
    assertEquals(
      "what IS measurable is the span before this task ran, and it is reported whole",
      "v=1 start=2500 task=0 firsttask=1000 upstreamother=1500",
      line,
    )
  }

  @Test fun `an upstream term that DID match a task is reported even when it is small`() {
    // The suppression above must be about "no such task", never about "a small number".
    val walls = mapOf(
      ":shared:compileKotlinJvm" to longArrayOf(1_000, 1_004),
      ":app:hotReloadDebug" to longArrayOf(1_100, 1_200),
    )
    val split = androidUpstreamSplit(walls, thisTaskPath = ":app:hotReloadDebug", thisTaskStartedAtUnixMs = 1_100)
    assertEquals(4L, split?.knMs)
    val stages = ReloadStageMarks().legStages(startedAtUnixMs = 1_100, taskNanos = 0L, upstream = split)
    assertEquals(4L, stages.knMs)
    assertTrue(androidStageSegments(stages).contains(" kn=4"))
  }

  @Test fun `an upstream split the listener could not deliver is absent, never zero`() {
    // `TaskFinishEvent` delivery is asynchronous. A missing entry is "not measured", and inventing a
    // `firsttask=0` from it would make the reader derive a 56-year `upstream`.
    assertNull(androidUpstreamSplit(emptyMap(), ":app:hotReloadDebug", 1_000))
    val stages = ReloadStageMarks().legStages(startedAtUnixMs = 1_000, taskNanos = 0L, upstream = null)
    assertEquals("v=1 start=1000 task=0", androidStageSegments(stages))
  }

  @Test fun `every key on the line is a duration or an absolute stamp, and NO byte count`() {
    // The iOS line's reader sums every key it knows and renders each with a hard-coded `ms`, so a byte count
    // in that list prints `deltabytes=108960ms` and adds a size to a duration. This line carries no byte count
    // at all (the push's size is already stated at `quiet` on the `hotReload →` line), and this test stops
    // one being added.
    val full = AndroidLegStages(
      startedAtUnixMs = 2, taskMs = 3, collectMs = 1, routeMs = 1, thinMs = 1,
      encodeMs = 1, pushMs = 1, settleMs = 1, firstTaskAtUnixMs = 1, knMs = 1, linkMs = 1,
      upstreamOtherMs = 1,
    )
    val keys = androidStageSegments(full).split(' ').map { it.substringBefore('=') }
    assertEquals(
      "a new key on this line is a wire change: durations and epoch stamps only",
      listOf(
        "v", "start", "task", "firsttask", "kn", "link", "upstreamother",
        "collect", "route", "thin", "encode", "push", "settle",
      ),
      keys,
    )
    for (key in keys) {
      assertFalse("`$key` looks like a size — see this test's rationale", key.contains("byte"))
      assertFalse("`$key` looks like a size", key.contains("size"))
    }
  }

  @Test fun `the two ABSOLUTE stamps are exactly start and firsttask`() {
    // A reader that aggregates several of these lines (a multi-module reload runs one task per module) must
    // take the min of these two and may never sum them: epoch millis added together are nonsense with an
    // `ms` glued on. Everything else on the line sums.
    val full = AndroidLegStages(startedAtUnixMs = 1_756_000_000_000, taskMs = 5, firstTaskAtUnixMs = 1_755_000_000_000)
    val stamps = androidStageSegments(full).split(' ')
      .mapNotNull { it.split('=').takeIf { p -> p.size == 2 } }
      .filter { (_, value) -> (value.toLongOrNull() ?: 0L) > 1_000_000_000_000L }
      .map { it[0] }
    assertEquals(listOf("start", "firsttask"), stamps)
  }

  @Test fun `the head names the LEG, from the same discriminator the receipt leg is chosen with`() {
    // One task serves both legs. A leg-anonymous line would let an Android+Desktop reload in one invocation
    // credit one leg's numbers to the other, and the reader this grammar mirrors sums every line under one
    // head.
    assertEquals(ANDROID_STAGE_TIMING_HEAD, reloadStageTimingHead(useAdbForwarding = true))
    assertEquals(DESKTOP_STAGE_TIMING_HEAD, reloadStageTimingHead(useAdbForwarding = false))
    assertFalse("the two legs must not share a head", ANDROID_STAGE_TIMING_HEAD == DESKTOP_STAGE_TIMING_HEAD)
    for (head in listOf(ANDROID_STAGE_TIMING_HEAD, DESKTOP_STAGE_TIMING_HEAD)) {
      assertFalse(
        "a purely diagnostic line must not sit in the family the IDE's outcome parser scrapes",
        head.startsWith("hotReload"),
      )
      assertTrue("heads are pure ASCII — a charset round trip has un-matched a marker before", head.all { it.code < 128 })
      assertTrue("…and end in a separator, so the segments append cleanly", head.endsWith(" "))
    }
  }

  // ── 3. the two safety rules ──────────────────────────────────────────────────────────────────
  //
  // Both are behavioural: the `finally` they guard must still run
  // `receiptRecorder.get().record(receipt.build())` whatever the instrument beside it does.

  @Test fun `SAFETY — a throwing diagnostic can neither skip the receipt nor reach the caller`() {
    // A throw in the upstream split would abort the `finally` before `record(...)`, leaving the leg absent
    // from the receipt, which is indistinguishable from `receiptLegsToPublish`'s zero-legs degrade, so a
    // healthy reload would read as `receipt-legless`. Unwinding from the `catch`, the same throw would also
    // replace the user's real failure with the diagnostic's.
    val order = ArrayList<String>()
    completeReloadLeg(
      diagnose = {
        order += "diagnose"
        error("the upstream split threw")
      },
      record = { order += "record" },
      emit = { order += "emit" },
    )
    assertEquals("the receipt is recorded whatever the instrument did", listOf("diagnose", "record", "emit"), order)
  }

  @Test fun `SAFETY — not even an Error from the instrument may cost the leg its receipt`() {
    var recorded = false
    completeReloadLeg(
      diagnose = { throw StackOverflowError("an instrument may never change an outcome") },
      record = { recorded = true },
      emit = { throw OutOfMemoryError("nor may the print") },
    )
    assertTrue("`runCatching` catches Throwable, and that is the point of using it here", recorded)
  }

  @Test fun `SAFETY — the receipt is recorded BEFORE the line is emitted, and a throwing emit cannot unrecord it`() {
    val order = ArrayList<String>()
    completeReloadLeg(
      diagnose = { order += "diagnose" },
      record = { order += "record" },
      emit = {
        order += "emit"
        error("stdout is gone")
      },
    )
    assertEquals(listOf("diagnose", "record", "emit"), order)
    assertTrue("the record must precede the emit", order.indexOf("record") < order.indexOf("emit"))
  }

  @Test fun `SAFETY — a failing record still propagates, because THAT is not instrumentation`() {
    // The insulation is for the instrument only. Swallowing a recorder failure too would make the
    // wrapper the thing that hides a real defect, which is the opposite of the rule.
    var reached = false
    val thrown = runCatching {
      completeReloadLeg(diagnose = {}, record = { error("the recorder is broken") }, emit = { reached = true })
    }.exceptionOrNull()
    assertTrue("a broken recorder is a real failure, not a diagnostic", thrown is IllegalStateException)
    assertFalse(reached)
  }

  // ── 4. the wiring ────────────────────────────────────────────────────────────────────────────

  @Test fun `WIRING — push() closes its leg through completeReloadLeg, from the finally`() {
    val body = memberBody("internal fun push()")
    val completeAt = body.indexOf("completeReloadLeg(")
    val finallyAt = body.indexOf("} finally {")
    val throwAt = body.indexOf("throw failure")
    val recordAt = body.indexOf("receiptRecorder.get().record(receipt.build())")
    assertTrue("push() must close its leg through the guarded helper", completeAt > 0)
    assertTrue("…from the `finally`, so a benign `no-classes` return reports too", completeAt > finallyAt)
    assertTrue("…which is after the rethrow, i.e. it covers the failing leg as well", completeAt > throwAt)
    assertTrue(
      "the recorder call must be INSIDE the helper — a bare `record(...)` beside a diagnostic is the " +
        "exact shape this instrument had to replace",
      recordAt > completeAt,
    )
    assertTrue("…as its `record` argument", body.contains("record = { receiptRecorder.get().record(receipt.build()) }"))
  }

  @Test fun `WIRING — the capability handshake is still the literal first statement, ahead of the clock`() {
    // `HotReloadMarkerContractTest` owns this rule; restated here because the stage clock adds statements to
    // this action and must never move in front of it.
    val body = memberBody("internal fun push()")
    assertTrue(
      "the handshake must precede every clock read",
      body.indexOf("logger.quiet(HotReloadMarkers.CAPABILITY)") < body.indexOf("val startedAtUnixMs = System.currentTimeMillis()"),
    )
    assertTrue(
      "…and the receipt draft must precede it too, so the clock cannot outlive a leg with no draft",
      body.indexOf("ReloadReceiptLegDraft(") < body.indexOf("val marks = ReloadStageMarks()"),
    )
  }

  @Test fun `WIRING — all six stages are marked at their own call site in pushLeg`() {
    val code = codeOf(hotReloadTaskSource())
    for (stage in listOf("COLLECT", "ROUTE", "THIN", "ENCODE", "PUSH", "SETTLE")) {
      assertTrue(
        "`ReloadStage.$stage` is declared but never entered — a stage nothing marks is a stage the " +
          "line can never report",
        code.contains("marks.enter(ReloadStage.$stage)"),
      )
    }
    assertTrue("the clock must reach the reload itself", code.contains("pushLeg(receipt, marks)"))
  }

  @Test fun `WIRING — the line is emitted at quiet, which is the only level every caller sees`() {
    // The IDE passes `-q` (dropping WARN and LIFECYCLE) and command-line callers usually pass no level flag
    // (dropping INFO), so only quiet reaches every caller.
    val body = memberBody("internal fun push()")
    assertTrue(
      "the stage line must be emitted at `logger.quiet`",
      body.contains("logger.quiet(reloadStageTimingHead("),
    )
    for (level in listOf("logger.info(reloadStageTimingHead", "logger.lifecycle(reloadStageTimingHead", "logger.warn(reloadStageTimingHead")) {
      assertFalse("`$level` would be dropped by at least one of the three callers", body.contains(level))
    }
  }

  @Test fun `WIRING — the extractor's own stage clock is emitted at quiet too`() {
    // The extractor's per-stage clock must be visible to callers of a hot reload, and none of them see
    // `info`.
    val code = codeOf(extractorSource()).replace(Regex("""\s+"""), " ")
    assertTrue(
      "the extract clock must survive the IDE's `-q`",
      code.contains("logger.quiet( \"hotswan-extract: read={}ms"),
    )
    assertFalse(
      "…and must not be re-lowered to a level no caller passes",
      code.contains("logger.info( \"hotswan-extract:"),
    )
  }

  // ── 5. the receipt ───────────────────────────────────────────────────────────────────────────

  @Test fun `the receipt carries the SAME segments the line does, and a blank one becomes null`() {
    val draft = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    val stages = AndroidLegStages(startedAtUnixMs = 9, taskMs = 11, pushMs = 4)
    draft.stages = androidStageSegments(stages)
    assertEquals("v=1 start=9 task=11 push=4", draft.build().stages)

    val blank = ReloadReceiptLegDraft(ReceiptLegKind.ANDROID, ":app:hotReloadDebug")
    blank.stages = "   "
    assertNull("a blank instrument result must read as absent, exactly as `failure` does", blank.build().stages)
    assertNull("…and a leg that never set one carries null", ReloadReceiptLegDraft(ReceiptLegKind.DESKTOP, ":x").build().stages)
  }

  @Test fun `the stages field is ADDITIVE — the document differs by that key and nothing else`() {
    // The compatibility claim, made against the bytes rather than asserted. The IDE reader is lenient
    // field-lookup and already parses a receipt whose schema is `SCHEMA + 7`, so an unknown key costs an
    // older IDE nothing, which is why the schema is not bumped for it.
    val leg = ReceiptLeg(
      leg = ReceiptLegKind.ANDROID,
      outcome = ReceiptLegOutcome.APPLIED,
      module = ":app",
      task = ":app:hotReloadDebug",
      acceptedClasses = 3,
    )
    val without = renderReloadReceipt("inv", 1, 2, listOf(leg))
    val with = renderReloadReceipt("inv", 1, 2, listOf(leg.copy(stages = "v=1 start=9 task=11")))
    assertEquals(
      "adding `stages` may not perturb one existing byte of the document",
      without.lines().filterNot { it.contains("\"stages\"") },
      with.lines().filterNot { it.contains("\"stages\"") },
    )
    assertEquals(1, without.lines().count { it.contains("\"stages\"") })
    assertEquals(
      "the schema is not spent on a purely additive optional field",
      1,
      ReloadReceiptWriterContract.SCHEMA,
    )
  }

  @Test fun `an older reader — field lookup that has never heard of stages — still reads every key it knows`() {
    val legWith = ReceiptLeg(
      leg = ReceiptLegKind.ANDROID,
      outcome = ReceiptLegOutcome.APPLIED,
      module = ":app",
      task = ":app:hotReloadDebug",
      pushedClasses = 12,
      acceptedClasses = 12,
      reachedScreen = true,
      stages = "v=1 start=1756000000000 task=2211 collect=40 push=812",
    )
    val json = renderReloadReceipt("inv-9", 1_000, 2_000, listOf(legWith))
    val root = objectOf(json)
    val one = legsOf(root).single()
    // Every field the IDE reader parses, unchanged with the new one alongside it.
    assertEquals(1L, (root["schema"] as Number).toLong())
    assertEquals("android", one["leg"])
    assertEquals("APPLIED", one["outcome"])
    assertEquals(":app", one["module"])
    assertEquals(":app:hotReloadDebug", one["task"])
    assertEquals(12L, (one["pushedClasses"] as Number).toLong())
    assertEquals(12L, (one["acceptedClasses"] as Number).toLong())
    assertEquals(true, one["reachedScreen"])
    assertNull(one["failure"])
    // ...and the new key is a plain string a reader may ignore, never a nested shape it must understand.
    assertEquals("v=1 start=1756000000000 task=2211 collect=40 push=812", one["stages"])
  }

  // ── 6. the whole thing, executed ─────────────────────────────────────────────────────────────

  /**
   * Runs the real `@TaskAction`: drives [HotReloadTask.push] (the entry point Gradle invokes) against a
   * loopback server that speaks the wire protocol, then reads the numbers back off the receipt the run
   * wrote to disk. An instrument the action never reaches would pass every other test in this file.
   *
   * It runs the desktop leg (`useAdbForwarding = false`), which has no harness of its own and rides this
   * task unchanged, so this is also the only place the desktop half is exercised.
   */
  @Test fun `FUNCTIONAL — a real push records the stages it actually spent, on the desktop leg`() {
    val server = FakeStageServer("sess-stage")
    try {
      val projectDir = temp.newFolder("project")
      val classDir = temp.newFolder("classes")
      File(classDir, "a/AKt.class").also { it.parentFile.mkdirs() }.writeBytes(classBytes("a/AKt"))

      val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
      val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
      task.classDirs.from(classDir)
      task.host.set("127.0.0.1")
      task.port.set(server.port)
      task.useAdbForwarding.set(false)
      task.buildId.set("test-build")
      task.compilerPluginVersion.set("test")
      task.readTimeoutMs.set(5_000)

      task.push()

      val file = File(projectDir, ReloadReceiptWriterContract.RELATIVE_PATH)
      assertTrue("the leg must have been recorded at ${file.path}", file.isFile)
      val leg = legsOf(objectOf(file.readText())).single()
      assertEquals("desktop", leg["leg"])
      assertEquals("APPLIED", leg["outcome"])

      val segments = leg["stages"] as? String ?: fail("the receipt carried no stages").let { error("x") }
      val keys = segments.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
      assertEquals("v=1", "v=" + keys["v"])
      // The stages this push really walks, each of them measured rather than asserted equal to a number no
      // clock produced. `settle` is deliberately absent: the reply carries no `reloadGeneration`, so
      // `confirmRender` is never called (the omission rule, end to end).
      for (stage in listOf("start", "task", "collect", "route", "thin", "encode", "push")) {
        val value = keys[stage] ?: fail("`$stage` is missing from `$segments`").let { error("x") }
        assertTrue("`$stage=$value` must be a non-negative number", (value.toLongOrNull() ?: -1L) >= 0L)
      }
      assertFalse(
        "nothing settled — a runtime that reports no generation is never asked, and a `settle=0` " +
          "would claim a round trip that did not happen: $segments",
        keys.containsKey("settle"),
      )
      assertTrue("the wall must cover the stages it is a split of", keys["task"]!!.toLong() >= 0L)
    } finally {
      server.close()
    }
  }

  /** Speaks exactly what [HotReloadTask] speaks: a heartbeat probe, then an `ok` reload reply. */
  private class FakeStageServer(private val sessionId: String) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = socket.localPort

    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val client: Socket = socket.accept()
          client.use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            input.readFully(ByteArray(size))
            when (type) {
              FRAME_TYPE_HEARTBEAT -> it.getOutputStream().write(
                frame(FRAME_TYPE_HEARTBEAT, """{"kind":"heartbeat","sessionId":"$sessionId"}"""),
              )
              0x11.toByte() -> it.getOutputStream().write(
                frame(
                  0x12,
                  """{"kind":"ok","reloadedCount":1,"skippedRClasses":[],""" +
                    """"structuralKeyCount":0,"bodyChangedKeyCount":1,"rememberReinitCount":0,""" +
                    """"processSessionId":"$sessionId"}""",
                ),
              )
            }
            it.getOutputStream().flush()
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    override fun close() {
      runCatching { socket.close() }
      thread.interrupt()
    }

    private fun frame(type: Byte, json: String): ByteArray {
      val p = json.toByteArray(Charsets.UTF_8)
      return byteArrayOf(
        type,
        (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte(),
      ) + p
    }
  }

  private fun classBytes(name: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource("A.kt", null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  // ── helpers (mirror IosStageTimingTest) ──────────────────────────────────────────────────────

  /** The receipt as a map, parsed independently of the writer, exactly as the IDE reader does. */
  @Suppress("UNCHECKED_CAST")
  private fun objectOf(json: String): Map<String, Any?> =
    MiniJson.parse(json) as? Map<String, Any?> ?: error("the writer emitted invalid JSON:\n$json")

  @Suppress("UNCHECKED_CAST")
  private fun legsOf(root: Map<String, Any?>): List<Map<String, Any?>> =
    root["legs"] as List<Map<String, Any?>>

  private fun memberBody(signature: String): String {
    val code = codeOf(hotReloadTaskSource())
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    private const val SRC_DIR = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle"

    fun hotReloadTaskSource(): File = sourceNamed("HotReloadTask.kt")

    fun extractorSource(): File = sourceNamed("BytecodeExtractorTask.kt")

    private fun sourceNamed(name: String): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, "$SRC_DIR/$name").takeIf { it.isFile }?.let { return it }
        File(dir, "interpreter-compiler-gradle/$SRC_DIR/$name").takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      fail("$name not found from user.dir=${System.getProperty("user.dir")}")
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
}
