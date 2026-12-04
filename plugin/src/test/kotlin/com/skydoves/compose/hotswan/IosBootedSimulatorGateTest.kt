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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * **The two session-scoped iOS side-jobs may only spend on a booted simulator.**
 *
 * With one Android device and two selected simulators that are both `Shutdown`, neither the device-log
 * tail nor the compiler pre-warm may start. A pre-warm would spend seconds of Kotlin/Native compilation
 * for a leg the reload then skips, overlapping the user's first Android reload and competing with it for
 * the one Gradle daemon; a `log stream` against a shut-down UDID dies with failure advice ("Reselect the
 * simulator") that names a row the user cannot act on.
 *
 * ### What is pinned here
 *  - [liveIosSimulatorTarget]: the one answer both jobs consult, and that it agrees with [decideIosLeg]
 *    *by construction* (it calls the same [firstBootedIosUdid]) rather than by matching wording;
 *  - [shouldPrewarmIosOnSimulator]: including both mutation directions, because an over-eager guard
 *    (never pre-warming for a user who is running a simulator) is the regression to fear;
 *  - the tail's targeting against a real [IosDeviceLogTailer] with a fake `simctl`, driven exactly as the
 *    connection poll drives it: the "no spawn at all" and the "attaches by itself on a later boot"
 *    directions both;
 *  - the wiring, by source scan: a perfect predicate called by nothing is worthless.
 */
class IosBootedSimulatorGateTest {

  /** Two selected simulators. */
  private val simA = "0F0F0F0F-0000-4000-8000-000000000001"
  private val simB = "A1B2C3D4-0000-4000-8000-000000000002"

  /** One Android device + both simulators selected. */
  private fun mixedPlan(): ReloadPlan =
    planReloadTargets(listOf("PHONE000001", "$IOS_SERIAL_PREFIX$simA", "$IOS_SERIAL_PREFIX$simB"))

  // ══ liveIosSimulatorTarget: the shared answer ════════════════════════════════════════════════

  @Test fun `a selection whose simulators are all Shutdown has no live target`() {
    // Both selected, neither booted.
    assertNull(liveIosSimulatorTarget(mixedPlan(), bootedUdids = emptyList()))
  }

  @Test fun `the first BOOTED selected simulator is the target, not simply the first selected`() {
    // simA is selected first but shut down; the live one is simB. Targeting the selection alone
    // (`plan.iosUdids.firstOrNull()`) would tail a dead simulator while a live one sat unwatched.
    assertEquals(simB, liveIosSimulatorTarget(mixedPlan(), bootedUdids = listOf(simB)))
  }

  @Test fun `an Android-only session has no iOS target (and therefore asks simctl nothing)`() {
    val android = planReloadTargets(listOf("PHONE000001"))
    assertFalse(android.includeIos)
    assertNull(liveIosSimulatorTarget(android, bootedUdids = listOf(simA, simB)))
  }

  @Test fun `an unanswerable enumeration defers instead of spending`() {
    // No Xcode, a non-mac host, or a `simctl` that failed all surface as an empty list. Reading that as
    // "none booted" is the conservative direction: it costs a warm path, never a wasted compile.
    assertNull(liveIosSimulatorTarget(mixedPlan(), bootedUdids = emptyList()))
  }

  @Test fun `the gate agrees with the reload leg BY CONSTRUCTION, over every combination`() {
    // Both call [firstBootedIosUdid]; this pins that they can never diverge, the failure mode that makes
    // two paths disagree about the same device state.
    val plan = mixedPlan()
    val worlds = listOf(emptyList(), listOf(simA), listOf(simB), listOf(simA, simB), listOf("OTHER-UDID"))
    for (booted in worlds) {
      val live = liveIosSimulatorTarget(plan, booted)
      val leg = decideIosLeg(plan, iosTaskCount = 1, bootedUdids = booted)
      assertEquals(
        "the tail/pre-warm gate and the reload leg must reach the same verdict for booted=$booted",
        leg.emitTasks,
        live != null,
      )
    }
  }

  // ══ shouldPrewarmIosOnSimulator: both mutation directions ════════════════════════════════════

  @Test fun `a BOOTED simulator must still pre-warm`() {
    // The regression to fear is an over-eager guard that never lets the pre-warm start. If this fails,
    // every iOS user pays the cold (~12-18s) Kotlin/Native path on their first reload, forever.
    val live = liveIosSimulatorTarget(mixedPlan(), bootedUdids = listOf(simA))
    assertTrue(shouldPrewarmIosOnSimulator(live, alreadyFired = false, state = ReloadState.WATCHING))
  }

  @Test fun `no booted simulator means no Kotlin-Native compile`() {
    val live = liveIosSimulatorTarget(mixedPlan(), bootedUdids = emptyList())
    assertFalse(shouldPrewarmIosOnSimulator(live, alreadyFired = false, state = ReloadState.WATCHING))
  }

  @Test fun `the one-shot still holds, so per-tick evaluation cannot compile twice`() {
    assertFalse(shouldPrewarmIosOnSimulator(simA, alreadyFired = true, state = ReloadState.WATCHING))
  }

  @Test fun `a reload in flight still wins — the pre-warm never competes with the user's save`() {
    // A pre-warm compile must not run concurrently with the user's reload. Even with a booted simulator,
    // a tick taken mid-reload must not add a second Gradle invocation.
    for (busy in listOf(ReloadState.RELOADING, ReloadState.COMPILING, ReloadState.PREPARING)) {
      assertFalse("$busy must defer", shouldPrewarmIosOnSimulator(simA, alreadyFired = false, state = busy))
    }
    // …and a session that has ended must not pre-warm at all.
    assertFalse(shouldPrewarmIosOnSimulator(simA, alreadyFired = false, state = ReloadState.IDLE))
  }

  @Test fun `LATER BOOT — the tick after the simulator boots is the one that fires, and only that one`() {
    // Drives the decision the way the 2.5s connection poll does: same plan, a booted set that changes
    // under it, and the service's own one-shot guard carried across ticks.
    val plan = mixedPlan()
    val world = listOf<List<String>>(
      emptyList(), emptyList(), emptyList(), // the user is on Android; the sims are Shutdown
      listOf(simA), listOf(simA), listOf(simA), // they boot one ten minutes in
    )
    var fired = false
    val firedOnTick = mutableListOf<Int>()
    world.forEachIndexed { tick, booted ->
      val live = liveIosSimulatorTarget(plan, booted)
      if (shouldPrewarmIosOnSimulator(live, alreadyFired = fired, state = ReloadState.WATCHING)) {
        fired = true
        firedOnTick += tick
      }
    }
    assertEquals("exactly one pre-warm, on the first tick that saw a booted simulator", listOf(3), firedOnTick)
  }

  // ══ The device-log tail, driven exactly as the poll drives it ════════════════════════════════

  /** A `log stream` that stays open until destroyed (the healthy shape) or ends at once (a dead UDID). */
  private class FakeProcess(private val keepOpen: Boolean) : Process() {
    @Volatile var destroyed = false
      private set

    private val stream = object : InputStream() {
      override fun read(): Int {
        if (!keepOpen) return -1
        while (!destroyed) Thread.sleep(5)
        return -1
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int = read()
    }

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream(): InputStream = stream
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun waitFor(): Int = 0
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
    override fun exitValue(): Int = 0
    override fun destroy() { destroyed = true }
    override fun destroyForcibly(): Process { destroyed = true; return this }
    override fun isAlive(): Boolean = !destroyed
  }

  private fun settle(check: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 3_000
    while (System.currentTimeMillis() < deadline && !check()) Thread.sleep(10)
  }

  @Test fun `a Shutdown simulator produces NO simctl spawn and NO give-up warning`() {
    // Targeting the selection alone would spawn `simctl spawn … log stream` against a shut-down UDID and
    // report its death 5s later with advice the user could not act on.
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val tailer = IosDeviceLogTailer(
      emit = { emitted.add(it) },
      spawn = { cmd -> spawns.add(cmd); FakeProcess(keepOpen = false) },
      nowMs = { 0L },
      sleep = { },
    )
    val plan = mixedPlan()
    repeat(5) { tailer.retarget(liveIosSimulatorTarget(plan, bootedUdids = emptyList())) }
    Thread.sleep(150)
    assertEquals("no simulator is booted — nothing may be spawned", emptyList<List<String>>(), spawns)
    assertEquals("…and nothing may be said about it", emptyList<String>(), emitted.map { it.message })
    tailer.stop()
  }

  @Test fun `LATER BOOT — the tail attaches by itself on the tick after the simulator boots`() {
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val tailer = IosDeviceLogTailer(
      emit = { },
      spawn = { cmd -> spawns.add(cmd); FakeProcess(keepOpen = true) },
      nowMs = { 0L },
      sleep = { },
    )
    val plan = mixedPlan()
    repeat(3) { tailer.retarget(liveIosSimulatorTarget(plan, emptyList())) }
    assertTrue("nothing while both are Shutdown", spawns.isEmpty())
    tailer.retarget(liveIosSimulatorTarget(plan, listOf(simB)))
    settle { spawns.isNotEmpty() }
    assertEquals(1, spawns.size)
    assertEquals("must attach to the BOOTED one, not the first selected", simB, spawns[0][3])
    tailer.stop()
  }

  @Test fun `a mid-session shutdown detaches, and a re-boot re-attaches (never a permanent give-up)`() {
    val processes = CopyOnWriteArrayList<FakeProcess>()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val tailer = IosDeviceLogTailer(
      emit = { },
      spawn = { cmd -> spawns.add(cmd); FakeProcess(keepOpen = true).also { processes.add(it) } },
      nowMs = { 0L },
      sleep = { },
    )
    val plan = mixedPlan()
    tailer.retarget(liveIosSimulatorTarget(plan, listOf(simA)))
    settle { processes.isNotEmpty() }
    tailer.retarget(liveIosSimulatorTarget(plan, emptyList()))
    assertNull("a shut-down simulator is no target", tailer.currentTargetOrNull())
    assertTrue("its stream must be reaped, not left to die on its own", processes[0].destroyed)
    tailer.retarget(liveIosSimulatorTarget(plan, listOf(simA)))
    settle { spawns.size >= 2 }
    assertEquals("the same simulator booted again must be tailed again", 2, spawns.size)
    tailer.stop()
  }

  @Test fun `the give-up line never sends the user to a row that does not exist`() {
    // Reachable only when a simulator dies between the poll's verdict and the spawn, and its wording must
    // still be actionable: a Shutdown simulator has no row in the popup to reselect.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val tailer = IosDeviceLogTailer(
      emit = { emitted.add(it) },
      spawn = { FakeProcess(keepOpen = false) },
      nowMs = { 0L },
      sleep = { },
    )
    tailer.retarget(simA)
    settle { emitted.any { it.message.contains("device log tail stopped") } }
    val giveUp = emitted.single { it.message.contains("device log tail stopped") }.message
    assertFalse("`Reselect the simulator` is advice with no row to act on: $giveUp", giveUp.contains("Reselect"))
    assertTrue("it must say what actually happens instead", giveUp.contains("booted again"))
    tailer.stop()
  }

  // ══ The wiring: a perfect predicate called by nothing is worthless ══════════════════════════

  @Test fun `the poll aims BOTH jobs at the one live-simulator answer`() {
    val src = serviceSource()
    assertEquals(
      "the poll must derive the live simulator once per tick",
      1,
      Regex("""val liveSimulator = runCatching \{ liveIosSimulatorTarget\(plan, bootedIosUdids\(plan\)\) }""")
        .findAll(src).count(),
    )
    assertTrue(
      "the device-log tail must be aimed at THAT answer",
      src.contains("iosLogTailer.retarget(liveSimulator)"),
    )
    assertTrue(
      "…and so must the pre-warm, or the two can disagree about the same simulator",
      src.contains("maybePrewarmIosCompiler(plan, liveSimulator)"),
    )
  }

  @Test fun `nothing targets the tail or the pre-warm from the SELECTION alone`() {
    val src = serviceSource()
    assertFalse(
      "the tail must be targeted at the live simulator, not at the selection",
      src.contains("iosLogTailer.retarget(plan.iosUdids"),
    )
    assertFalse(
      "start() must not fire the pre-warm itself — it cannot know whether a simulator is booted",
      Regex("""maybePrewarmIosCompiler\(plan\)""").containsMatchIn(src),
    )
    assertTrue(
      "start() arms it instead, before the poll that fires it",
      src.substringAfter("  fun start() {").substringBefore("\n  }").contains("armIosPrewarm()"),
    )
    assertTrue(
      "and stop() must latch it closed, or a tick mid-body can orphan a Kotlin/Native compile",
      src.substringAfter("  fun stop() {").substringBefore("\n  }").contains("disarmIosPrewarm()"),
    )
  }

  @Test fun `the enumeration feeding the gate is the same one the reload path uses`() {
    // The one input no unit test can exercise (it forks `xcrun`), and the one whose silent failure mode
    // is an always-block: drop the `removePrefix` and every UDID arrives as `iossim:<UDID>`, which
    // [firstBootedIosUdid] compares by equality against the plan's bare UDIDs and never matches; the
    // tail and the pre-warm would then be dead for everyone, with nothing said. Pinned the way this
    // codebase pins its other two-copy facts: both bodies, read off disk, must agree on the two tokens.
    val ide = memberBody(serviceSource(), "private fun bootedIosUdids(")
    val reload = memberBody(reloadServiceSource(), "private fun bootedIosUdidsCached()")
    for ((where, body) in listOf("HotSwanService" to ide, "HotReloadService" to reload)) {
      assertTrue("$where must enumerate via DeviceBridge.listBootedSimulators: $body",
        body.contains("listBootedSimulators"))
      assertTrue("$where must strip the iossim: pseudo-serial prefix: $body",
        body.contains("removePrefix(IOS_SERIAL_PREFIX)"))
    }
    // …and the IDE-side ask must stay free for a session that has no iOS leg at all.
    assertTrue("an Android-only session must not fork xcrun: $ide", ide.contains("if (!plan.includeIos)"))
  }

  @Test fun `THE OTHER HALF — a save CANCELS a pre-warm already running, not merely refuses a new one`() {
    // The predicate test above measures only the admission: a pre-warm may not start mid-reload. It says
    // nothing about a pre-warm that started first with the save arriving into it, where a long compile
    // would hold the daemon and the reload would pay for it. `runGradlePrewarm` polls `isCancelled`,
    // whose only source is the job's `isActive`, so a save must call `disarmIosPrewarm()` (not only
    // `stop()`) for that poll to fire.
    val save = memberBody(serviceSource(), "private fun onFilesChanged(")
    assertTrue(
      "the save path must cancel the in-flight pre-warm, or its isCancelled poll has no trigger: $save",
      save.contains("disarmIosPrewarm()"),
    )
    assertTrue(
      "…and BEFORE the reload job launches, or the two Gradle invocations still overlap",
      save.indexOf("disarmIosPrewarm()") in 0 until save.indexOf("reloadJob = scope.launch"),
    )
  }

  @Test fun `the pre-warm child is cancellable by SIGTERM, because the daemon is the asset being handed over`() {
    // `destroyForcibly()` is a SIGKILL on the gradlew client: the daemon force-stops after its grace
    // period and the reload we are yielding to pays a daemon start on top of the cold compile. Killing
    // the daemon in order to hand it over defeats the cancel. The link pre-warm already uses destroy();
    // this pins that the compile pre-warm agrees, so the two cannot drift apart. The loop lives in the
    // half that runs holding the build permit.
    val prewarm = memberBody(reloadServiceSource(), "private fun runGradlePrewarmHoldingPermit(")
    assertFalse(
      "a SIGKILL here leaves the next reload paying a daemon start: $prewarm",
      prewarm.contains("destroyForcibly()"),
    )
    // Through `destroyGradleClient`, which on Windows reaches the client under `cmd.exe`; still not forcibly.
    assertTrue("it must still stop the child", prewarm.contains("destroyGradleClient(process, forcibly = false)"))
  }

  @Test fun `EVERY link pre-warm decline the user can cause is a REPORTED state, never silence`() {
    // "Declined", "disabled" and "blind" must not be one indistinguishable silence, especially when what
    // is declined is a session's largest single cost (the full link).
    //
    // The oracle partitions the exits rather than counting `log(` calls: a bare count would stay green if
    // the rule-3 report were deleted and a second success announcement added. Pinning the total means a
    // sixth exit cannot be added without someone classifying it.
    val body = memberBody(serviceSource(), "private fun maybePrewarmIosLink(")
    assertEquals(
      "a new early exit must be classified as reported or silent, not merely added: $body",
      5,
      Regex("""\breturn\b""").findAll(body).count(),
    )
    assertEquals(
      "only the two exits the IDE causes may be silent, and both are already announced by the compile " +
        "pre-warm's own cancel line immediately above them: $body",
      2,
      // Line-based on purpose: `Regex(")\\s+return")` would span newlines (`\\s`), so `log(…)` followed
      // by `return` on the next line would match too and every exit would read as silent.
      body.lines().count { it.trimEnd().endsWith(") return") },
    )
    // …and the three the user can cause each name themselves and their cost, distinctly.
    assertTrue(
      "the rule-3 decline (a save during the compile pre-warm) must say what it costs",
      body.contains("COLD Kotlin/Native"),
    )
    assertTrue("the disabled state stays separate from the declined one", body.contains("linkPrewarm=false"))
    assertTrue("so does having no iOS entry module at all", body.contains("no module declares"))
  }

  /** The text from [anchor] to the first line that closes a member at 2-space indent. */
  private fun memberBody(src: String, anchor: String): String {
    val from = src.indexOf(anchor)
    assertTrue("anchor `$anchor` must still exist", from > 0)
    val rest = src.substring(from)
    return rest.substring(0, (rest.indexOf("\n  }").takeIf { it > 0 } ?: rest.length.coerceAtMost(1500)))
  }

  private fun reloadServiceSource(): String = readPluginSource("HotReloadService.kt")

  /**
   * `HotSwanService.kt` with comments removed **line-wise**. Deliberately not the shared
   * `stripComments` regex shape: that one runs a `DOT_MATCHES_ALL` block-comment regex over the raw
   * bytes, and that file carries a `res/values` resource glob inside a line comment whose slash-star
   * opens a fake span and swallows ~150 lines (documented on `ReloadVerdictWiringTest.stripComments`).
   * A scan that silently reads an empty region is a green that proves nothing.
   *
   * (The glob is not written out here: Kotlin block comments nest, so its slash-star would open a real
   * comment inside this KDoc and the parser would lose the rest of the file.)
   */
  private fun serviceSource(): String = readPluginSource("HotSwanService.kt")

  private fun readPluginSource(name: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$name").takeIf { it.isFile }
          ?.let { return stripCommentsLineWise(it.readText()) }
      }
      dir = dir.parentFile
    }
    fail("$name not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun stripCommentsLineWise(src: String): String {
    var inBlock = false
    return src.lines().joinToString("\n") { raw ->
      var line = raw
      if (inBlock) {
        val end = line.indexOf("*/")
        if (end < 0) return@joinToString ""
        line = line.substring(end + 2)
        inBlock = false
      }
      // The line comment goes first, so a slash-star living inside one can never open a span.
      line = line.substringBefore("//")
      val open = line.indexOf("/*")
      if (open >= 0) {
        val close = line.indexOf("*/", open + 2)
        line = if (close < 0) {
          inBlock = true
          line.substring(0, open)
        } else {
          line.substring(0, open) + line.substring(close + 2)
        }
      }
      line
    }
  }
}
