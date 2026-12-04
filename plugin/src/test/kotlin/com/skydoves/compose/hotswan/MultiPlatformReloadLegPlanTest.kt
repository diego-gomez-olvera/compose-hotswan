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

import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **Per-leg reporting for a multi-platform reload.**
 *
 * The `hotReload:` marker family is emitted by both the Android and the Desktop leg, so a hard-coded note
 * attributing it to "the connected device" can be wrong by nothing but ordering: in a real capture the
 * desktop leg pushes to 8621 ([DESKTOP_INTERPRETER_PORT]) and its `applied` marker arrives a second
 * before the Android leg even opens its connection, which then fails (ConnectException on 8640,
 * [ANDROID_LOCAL_FORWARD_BASE]).
 *
 * **Fixtures.** [threeLegStdout] is one captured three-leg reload, in stream order, with:
 *  - the IDE's `[HH:MM:SS] [INFO] ` prefix stripped (the tool window adds it; Gradle's stdout is bare);
 *  - the `[sim] …` lines omitted: they come from `IosDeviceLogTail`, not from the Gradle process, so they
 *    never reach `readGradleStdout`; the IDE-written ⚡ note is omitted for the same reason;
 *  - the two machine-only capability handshakes restored: `shouldEchoGradleLine` keeps them out of the
 *    log, so they are absent from the capture, but they are in the stream;
 *  - every long enumeration abridged (source-file lists, whose trailing
 *    `[56 class(es) with no source attribution; …]` bracket is dropped, a class list, a composable list);
 *  - a synthetic `BUILD FAILED in 14s` terminator, which the capture does not contain (the IDE does not
 *    echo it).
 *
 * The smaller stdout fixtures below are synthetic shapes, built from the marker contract, not copied.
 *
 * **Unit-proven here:** the leg plan and its sole-reporter rule, the per-leg verdict (including that an
 * unnameable leg says nothing), the rendered line and its [classifyLogColor] severity, the once-per-leg
 * latch under real cross-leg concurrency, and, over a live `PipedInputStream` on a background thread,
 * that the verdict reaches the sink while the slow leg's output does not yet exist.
 *
 * **Not covered:** nothing here drives `HotReloadService.run` (it needs a `Project`), so the shape→line
 * mapping is proven at the level of the task list, not of the reload that produces it.
 */
class MultiPlatformReloadLegPlanTest {

  // ═══════════════ fixtures: the exact invocations in the captures ═══════════════

  /** A captured invocation: Android + Desktop + the iOS FULL warm restart. */
  private val threeLegTasks = listOf(
    ":app:androidApp:hotReloadDebug",
    ":app:shared:hotswanReloadJvmMain",
    ":app:shared:hotswanReloadIosSimulatorArm64",
  )

  /** A captured invocation: Android + the iOS FULL warm restart, no desktop leg. */
  private val androidPlusIosFullTasks = listOf(
    ":app:androidApp:hotReloadDebug",
    ":app:shared:hotswanReloadIosSimulatorArm64",
  )

  /** A captured invocation: Android + the link-free iOS socket leg. */
  private val androidPlusIosFastTasks = listOf(
    ":app:androidApp:hotReloadDebug",
    ":app:shared:hotswanReloadIosSimulatorArm64Fast",
  )

  /**
   * The three-leg reload's stdout, in stream order. The two `hotReload → 127.0.0.1:<port>` lines are the
   * whole problem in two lines: the arrow carries the device port the task discovered, 8601 for Android
   * and 8621 for the desktop server, and the `applied` marker that follows belongs to one of them with
   * nothing in the stream to say which; 148 is under both pushed counts.
   */
  private val threeLegStdout = listOf(
    "hotReload: markers=1",
    "hotswan-ios: markers=1",
    "hotReload → 127.0.0.1:8601  209 class(es), 0 group key(s) [app-detected], buildId=hotswan-gradle-dev",
    "hotReload: delivering — 209 class(es) from 98 source file(s): AboutEventViewModel.kt, Action.kt (+86 more)",
    "hotReload → 127.0.0.1:8621  204 class(es), 0 group key(s) [app-detected], buildId=hotswan-gradle-dev",
    "hotReload: delivering — 204 class(es) from 53 source file(s): AboutEventViewModel.kt, AppInit.kt (+41 more)",
    "hotReload: applied — reloadedCount=148",
    "hotReload: device-verdict — the app itself reports 4 structural + 12 body-only @Composable key(s) " +
      "changed, and NO remember{} slot re-initialised",
    "hotReload: rendered — the app re-composed and its composition settled in 414ms with 0 caught throwable(s)",
    "hotReload: partial — 56 class(es) could not be swapped (already resident in the install-time DEX and " +
      "not shadow-eligible) — rebuild + reinstall to apply: com/example/app/LocalNotificationId\$Type",
    "hotswan-ios: instant reload not applicable (edit not instant-reloadable yet: " +
      "[com.example.app.screens.SpaceVoid]) — doing the full reload instead.",
    "hotswan-ios: delivered hotswanreload6.framework → /…/Documents/hotswanreload6.framework " +
      "(udid=BBBBBBBB-0000-4000-8000-000000000002, bundle=com.example.app)",
    "> hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running and is " +
      "`adb forward tcp:8640 tcp:8601` active? (ConnectException: Connection refused)",
    "BUILD FAILED in 14s",
  )

  /** Index of the marker the fast half reports on; everything after it is the wait for the slow leg. */
  private val appliedIndex = threeLegStdout.indexOfFirst { it.startsWith("hotReload: applied") }

  /** A recording sink: what was reported, in order, with the pending set as seen at that moment. */
  private class FakeSink : LegVerdictSink {
    val calls = CopyOnWriteArrayList<Pair<LegVerdict, List<ReloadLegTarget>>>()
    override fun onLegReported(verdict: LegVerdict, stillPending: List<ReloadLegTarget>) {
      calls += verdict to stillPending
    }
  }

  /** Everything the tool window would gain, for a given task list and stdout. */
  private fun replay(tasks: List<String>, stdout: List<String>, iosSimulators: Int = 1): List<String> {
    val lines = mutableListOf<String>()
    val reader = ReloadLegProgressReader(reloadLegPlan(tasks, iosSimulators)) { verdict, pending ->
      legProgressLine(verdict, pending)?.let { lines += it }
    }
    stdout.forEach { reader.onLine(it) }
    return lines
  }

  // ═══════════════ the pure leg plan ═══════════════

  @Test fun `the three-leg capture names three legs, and only iOS may speak for itself`() {
    val plan = reloadLegPlan(threeLegTasks)
    assertEquals(
      listOf(ReloadLegTarget.ANDROID, ReloadLegTarget.DESKTOP, ReloadLegTarget.IOS_FULL),
      plan.map { it.target },
    )
    assertEquals(listOf(":app:androidApp:hotReloadDebug"), plan[0].tasks)
    assertEquals(listOf(":app:shared:hotswanReloadJvmMain"), plan[1].tasks)
    assertEquals(listOf(":app:shared:hotswanReloadIosSimulatorArm64"), plan[2].tasks)
    // The finding: Android and Desktop are the same `HotReloadTask`, so neither owns the marker family.
    assertFalse(plan[0].canReportIndependently)
    assertFalse(plan[1].canReportIndependently)
    assertTrue("no Android/Desktop task prints `hotswan-ios:`", plan[2].canReportIndependently)
  }

  @Test fun `without a desktop leg the Android leg owns the hotReload family outright`() {
    reloadLegPlan(androidPlusIosFullTasks).let { plan ->
      assertEquals(listOf(ReloadLegTarget.ANDROID, ReloadLegTarget.IOS_FULL), plan.map { it.target })
      assertTrue(plan.all { it.canReportIndependently })
    }
    reloadLegPlan(androidPlusIosFastTasks).let { plan ->
      assertEquals(listOf(ReloadLegTarget.ANDROID, ReloadLegTarget.IOS_FAST), plan.map { it.target })
      assertTrue(plan.all { it.canReportIndependently })
    }
  }

  @Test fun `several modules of one platform are ONE leg — and it loses the right to speak`() {
    val plan = reloadLegPlan(
      listOf(":app:hotReloadDebug", ":feature:home:hotReloadDebug", ":app:shared:hotswanReloadIosSimulatorArm64"),
    )
    assertEquals(listOf(ReloadLegTarget.ANDROID, ReloadLegTarget.IOS_FULL), plan.map { it.target })
    assertEquals(listOf(":app:hotReloadDebug", ":feature:home:hotReloadDebug"), plan[0].tasks)
    // One target, but two tasks ⇒ two `applied` markers. The first would retire a leg still pushing.
    assertFalse("two emitters means the first marker is not the leg's completion", plan[0].canReportIndependently)
    assertTrue(plan[1].canReportIndependently)
  }

  @Test fun `several SIMULATORS behind one iOS task are several reporters too`() {
    // `HotReloadIosTask` splits `-PhotswanIosUdid` on `,` and prints its outcome per simulator, so a
    // 2-simulator selection can pair one sim's instant success with another's miss: the same retraction
    // that keeps `hotswan-ios: delivered` out of the trigger set.
    assertEquals(1, iosSimulatorCountFromGradleArgs(emptyList()))
    assertEquals(1, iosSimulatorCountFromGradleArgs(listOf("${IOS_UDID_GRADLE_PROPERTY_PREFIX}A-1")))
    assertEquals(
      2,
      iosSimulatorCountFromGradleArgs(
        listOf("-PhotswanIosBaseName=x", "${IOS_UDID_GRADLE_PROPERTY_PREFIX}A-1,B-2"),
      ),
    )
    assertEquals(1, iosSimulatorCountFromGradleArgs(listOf(IOS_UDID_GRADLE_PROPERTY_PREFIX)))

    val one = reloadLegPlan(androidPlusIosFastTasks, iosSimulatorCount = 1)
    val two = reloadLegPlan(androidPlusIosFastTasks, iosSimulatorCount = 2)
    assertTrue(one.first { it.target == ReloadLegTarget.IOS_FAST }.canReportIndependently)
    assertFalse(two.first { it.target == ReloadLegTarget.IOS_FAST }.canReportIndependently)
    // …and the Android leg is unaffected: the simulator count belongs to the other namespace.
    assertTrue(two.first { it.target == ReloadLegTarget.ANDROID }.canReportIndependently)
  }

  @Test fun `a task that pushes to no runtime is not a leg`() {
    val plan = reloadLegPlan(
      listOf(
        ":app:compileDebugKotlin",
        ":app:verifyDebugComposableSiblingShape",
        ":app:extractDebugInterpClasses",
        ":app:hotReloadDemoDebug",
      ),
    )
    assertEquals(listOf(ReloadLegTarget.ANDROID), plan.map { it.target })
    assertNull(reloadLegTargetForTask(":app:compileDebugKotlin"))
  }

  @Test fun `the fast and full iOS task names are split on the constant the producer appends`() {
    val full = ":app:shared:$DESKTOP_HOT_RELOAD_TASK_PREFIX$IOS_SIMULATOR_RELOAD_TASK_SUFFIX"
    assertEquals(ReloadLegTarget.IOS_FULL, reloadLegTargetForTask(full))
    assertEquals(ReloadLegTarget.IOS_FAST, reloadLegTargetForTask(full + IOS_FAST_RELOAD_TASK_NAME_SUFFIX))
    assertEquals(
      ReloadLegTarget.DESKTOP,
      reloadLegTargetForTask(":app:shared:${DESKTOP_HOT_RELOAD_TASK_PREFIX}JvmMain"),
    )
    assertEquals(ReloadLegTarget.ANDROID, reloadLegTargetForTask(":app:androidApp:hotReloadDebug"))
  }

  @Test fun `a degenerate task list yields a degenerate plan, never a throw`() {
    assertEquals(emptyList<ReloadLegSlot>(), reloadLegPlan(emptyList()))
    assertEquals(emptyList<ReloadLegSlot>(), reloadLegPlan(listOf(":app:compileDebugKotlin", "", "  ")))
    // A duplicated path is the same leg twice: two emitters, so it may not speak.
    val dup = reloadLegPlan(listOf(":app:hotReloadDebug", ":app:hotReloadDebug"))
    assertEquals(1, dup.size)
    assertFalse(dup.single().canReportIndependently)
    // A pathological simulator count cannot make a leg more nameable.
    assertTrue(reloadLegPlan(androidPlusIosFastTasks, iosSimulatorCount = 0).all { it.canReportIndependently })
  }

  // ═══════════════ the pure per-leg verdict ═══════════════

  @Test fun `the 148-class marker is UNATTRIBUTABLE when Android and Desktop both run, so nothing is said`() {
    // The heart of the rule. 148 is under both legs' pushed counts (209 / 204), under `-q` Gradle tags no
    // task, and the one leg-tagged line (`Execution failed for task …`) is not echoed to the tool window
    // at all. Naming one of the two would be wrong; silence is right.
    assertNull(perLegVerdict("hotReload: applied — reloadedCount=148", reloadLegPlan(threeLegTasks)))
  }

  @Test fun `the same marker IS the Android leg once the desktop leg is not in the invocation`() {
    val v = perLegVerdict("hotReload: applied — reloadedCount=148", reloadLegPlan(androidPlusIosFullTasks))!!
    assertEquals(ReloadLegTarget.ANDROID, v.leg)
    assertEquals("applied 148 class(es)", v.summary)
  }

  @Test fun `canReportIndependently is what production obeys, not a field only tests read`() {
    // Flip the plan's soundness field by hand: the marker, the line and the leg are all unchanged, and
    // the verdict must vanish. This is the assertion that fails if the rule is ever re-derived inline.
    val nameable = reloadLegPlan(androidPlusIosFullTasks)
    val muted = nameable.map { it.copy(canReportIndependently = false) }
    assertEquals(
      ReloadLegTarget.ANDROID,
      perLegVerdict("hotReload: applied — reloadedCount=1", nameable)?.leg,
    )
    assertNull(perLegVerdict("hotReload: applied — reloadedCount=1", muted))
  }

  @Test fun `a marker whose namespace has no leg in this invocation is inert`() {
    val androidOnly = reloadLegPlan(listOf(":app:hotReloadDebug"))
    val iosOnly = reloadLegPlan(listOf(":app:shared:hotswanReloadIosSimulatorArm64Fast"))
    assertNull(perLegVerdict("hotswan-ios: reloaded x instantly (3 update(s), no rebuild needed)", androidOnly))
    assertNull(perLegVerdict("hotReload: applied — reloadedCount=7", iosOnly))
  }

  @Test fun `the socket instant success reports, and its ZERO-update twin never does`() {
    val plan = reloadLegPlan(androidPlusIosFastTasks)
    val ok = perLegVerdict(
      "hotswan-ios: reloaded hotswanreload3 instantly (3 update(s), no rebuild needed) in 1.2s", plan,
    )!!
    assertEquals(ReloadLegTarget.IOS_FAST, ok.leg)
    assertEquals("reloaded instantly (3 update(s))", ok.summary)
    // An accepted push that installed nothing means that half of the edit did not reach the simulator,
    // not a leg the user can stop waiting on; a ⚡ there would be a green lie.
    assertNull(
      perLegVerdict("hotswan-ios: reloaded hotswanreload3 instantly (0 update(s), no rebuild needed)", plan),
    )
  }

  @Test fun `a zero-class Android apply DOES report, because the aggregate keeps that shape a green`() {
    // Deliberately asymmetric with the iOS zero above, and for a stated reason: `parseReloadOutcome`
    // renders a zero-count applied marker as a plain green, while a 0-update instant reload is folded in
    // as the amber `IOS_ZERO_UPDATE_NOTE` ("did NOT reach the simulator"). The note follows the
    // aggregate, not a taste; both halves asserted here so the claim cannot rot.
    val v = perLegVerdict("hotReload: applied — reloadedCount=0", reloadLegPlan(androidPlusIosFullTasks))!!
    assertEquals("applied 0 class(es)", v.summary)
    assertTrue(parseReloadOutcome("hotReload: markers=1\nhotReload: applied — reloadedCount=0", exit = 0).ok)
    val mixedZeroUpdate = composeMixedLegReloadResult(
      "hotReload: markers=1\nhotswan-ios: markers=1\nhotReload: applied — reloadedCount=4\n" +
        "hotswan-ios: reloaded b instantly (0 update(s), no rebuild needed)",
      exit = 0,
      why = "",
    )
    assertTrue(mixedZeroUpdate.message.contains(IOS_ZERO_UPDATE_NOTE))
  }

  @Test fun `every other head is deliberately silent`() {
    val plan = reloadLegPlan(androidPlusIosFullTasks)
    listOf(
      // `partial` can only follow `applied` (it is emitted inside the applied branch), and alone it
      // carries no reloaded count, so it is not a trigger of its own.
      "hotReload: partial — 56 class(es) could not be swapped",
      "hotReload: nothing-applied — no class was reloaded",
      "hotReload: no-classes — nothing to do",
      "hotReload: delivering — 209 class(es) from 98 source file(s)",
      "hotReload: rendered — the app re-composed and its composition settled in 414ms",
      "hotReload: device-verdict — the app itself reports 4 structural",
      "hotReload: withheld — 2 source file(s) had class(es) this push did NOT send",
      "hotReload: applied — reloadedCount=",
      "hotReload: markers=1",
      "hotswan-ios: markers=1",
      // The FULL leg's success: excluded because one simulator's `delivered` can be followed by
      // another's `delivery NOT consumed`. Load-bearing, not redundant: the `still running` list of an
      // unnameable Android/Desktop pair never empties, so a trigger here would print.
      "hotswan-ios: delivered hotswanreload6.framework → /tmp/x (udid=U, bundle=b)",
      "hotswan-ios: delivery NOT consumed — hotswanreload1.framework was delivered to simulator U",
      "hotswan-ios: instant reload unavailable — falling back",
      "> hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640",
      "BUILD FAILED in 14s",
      "> ",
      "",
    ).forEach { assertNull("must not report: $it", perLegVerdict(it, plan)) }
  }

  @Test fun `Gradle's leading marks do not hide a marker`() {
    val plan = reloadLegPlan(androidPlusIosFullTasks)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("  hotReload: applied — reloadedCount=3", plan)?.leg)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("> hotReload: applied — reloadedCount=3", plan)?.leg)
    // ASCII-head anchored exactly like `parseReloadSignals`: a mangled em-dash cannot unmatch it.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("hotReload: applied ? reloadedCount=3", plan)?.leg)
  }

  // ═══════════════ the rendered line ═══════════════

  @Test fun `the line the user sees, for each shape that can produce one`() {
    val android = perLegVerdict("hotReload: applied — reloadedCount=148", reloadLegPlan(androidPlusIosFullTasks))!!
    assertEquals(
      "⚡ Android applied 148 class(es) — still running: iOS simulator…",
      legProgressLine(android, listOf(ReloadLegTarget.IOS_FULL)),
    )
    val ios = perLegVerdict(
      "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)",
      reloadLegPlan(threeLegTasks),
    )!!
    assertEquals(
      "⚡ iOS simulator reloaded instantly (3 update(s)) — still running: Android, Desktop…",
      legProgressLine(ios, listOf(ReloadLegTarget.ANDROID, ReloadLegTarget.DESKTOP)),
    )
  }

  @Test fun `nobody left to wait for means nothing to say`() {
    val v = perLegVerdict("hotReload: applied — reloadedCount=7", reloadLegPlan(androidPlusIosFullTasks))!!
    assertNull(legProgressLine(v, emptyList()))
  }

  @Test fun `a progress note is never mistaken for a verdict by the log colouring`() {
    // `classifyLogColor` reads prose; `failed`/`error`/`partial`/`skipped`/`nothing applied` in this
    // line would repaint a progress note as an outcome. Driven through the real producers so a reworded
    // line is re-checked automatically rather than pinned as a literal.
    val cases = listOf(
      "hotReload: applied — reloadedCount=148" to androidPlusIosFullTasks,
      "hotReload: applied — reloadedCount=0" to androidPlusIosFullTasks,
      "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)" to androidPlusIosFastTasks,
      "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)" to threeLegTasks,
      "hotReload: applied — reloadedCount=9" to listOf(
        ":app:shared:hotswanReloadJvmMain",
        ":app:shared:hotswanReloadIosSimulatorArm64",
      ),
    )
    for ((marker, tasks) in cases) {
      val plan = reloadLegPlan(tasks)
      val verdict = perLegVerdict(marker, plan)!!
      val pending = plan.map { it.target }.filterNot { it == verdict.leg }
      val line = legProgressLine(verdict, pending)!!
      assertEquals(line, LogColor.NEUTRAL, classifyLogColor(line))
    }
  }

  // ═══════════════ the reader: what the user's own reloads now produce ═══════════════

  @Test fun `the three-leg reload says nothing rather than crediting the leg that failed`() {
    // In the capture the note would fire a second before the Android leg even opened its socket, and
    // that leg then failed (ConnectException on 8640; `:app:androidApp:hotReloadDebug` among the failed
    // tasks). The user still sees the `applied` marker at +3 s (the reader echoes it live); what must not
    // appear is a sentence that names the wrong runtime.
    assertEquals(emptyList<String>(), replay(threeLegTasks, threeLegStdout))
  }

  @Test fun `drop the desktop leg from that task list and the Android leg IS named, mid-stream`() {
    // A two-leg task list replayed against the three-leg stdout. The real two-leg reload never printed
    // `hotReload: applied` at all (its Android leg died), so under this rule it would emit nothing. What
    // is pinned here is the two-leg shape, not that reload.
    val sink = FakeSink()
    val reader = ReloadLegProgressReader(reloadLegPlan(androidPlusIosFullTasks), sink)
    threeLegStdout.forEachIndexed { index, line ->
      val before = sink.calls.size
      reader.onLine(line)
      if (index == appliedIndex) {
        assertEquals("the verdict must be delivered ON the marker line", before + 1, sink.calls.size)
      } else {
        assertEquals("no other line may report", before, sink.calls.size)
      }
    }
    val firstIosOutcome = threeLegStdout.indexOfFirst { it.startsWith("hotswan-ios: delivered") }
    assertTrue("reporting before the slow leg has finished is the whole point of ④", appliedIndex < firstIosOutcome)
    assertEquals(ReloadLegTarget.ANDROID, sink.calls.single().first.leg)
    assertEquals(listOf(ReloadLegTarget.IOS_FULL), sink.calls.single().second)
    assertEquals(
      listOf("⚡ Android applied 148 class(es) — still running: iOS simulator…"),
      replay(androidPlusIosFullTasks, threeLegStdout),
    )
  }

  @Test fun `a single-leg invocation is as silent as it was before this existed`() {
    // Android-only, desktop-only, and the phase-2 iOS fallback (its own invocation, iOS task only).
    assertEquals(emptyList<String>(), replay(listOf(":app:hotReloadDebug"), threeLegStdout))
    assertEquals(emptyList<String>(), replay(listOf(":app:shared:hotswanReloadJvmMain"), threeLegStdout))
    assertEquals(
      emptyList<String>(),
      replay(listOf(":app:shared:hotswanReloadIosSimulatorArm64"), threeLegStdout),
    )
  }

  @Test fun `Android plus Desktop alone say nothing — neither can be named`() {
    assertEquals(
      emptyList<String>(),
      replay(listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadJvmMain"), threeLegStdout),
    )
  }

  @Test fun `when the socket leg wins the race it is iOS that reports, and Android stays quiet`() {
    // The mirror image: a note fired on the `hotReload:` marker must not claim "the iOS update is still
    // building…" when the socket leg has already reported.
    val stdout = listOf(
      "hotReload: markers=1",
      "hotswan-ios: markers=1",
      "hotswan-ios: reloaded hotswanreload3 instantly (12 update(s), no rebuild needed) in 1.1s",
      "hotReload → 127.0.0.1:8601  209 class(es), 0 group key(s) [app-detected]",
      "hotReload: applied — reloadedCount=148",
      "BUILD SUCCESSFUL in 4s",
    )
    assertEquals(
      listOf("⚡ iOS simulator reloaded instantly (12 update(s)) — still running: Android…"),
      replay(androidPlusIosFastTasks, stdout),
    )
    // …and with a desktop leg alongside, the un-nameable pair correctly stays pending rather than being
    // silently marked done by the iOS report.
    assertEquals(
      listOf("⚡ iOS simulator reloaded instantly (12 update(s)) — still running: Android, Desktop…"),
      replay(
        listOf(
          ":app:androidApp:hotReloadDebug",
          ":app:shared:hotswanReloadJvmMain",
          ":app:shared:hotswanReloadIosSimulatorArm64Fast",
        ),
        stdout,
      ),
    )
    // …and with two simulators behind that one iOS task the iOS report is withheld: this sim's success
    // does not mean the leg is done, and the count is one sim's, not the leg's. The Android leg is a
    // single task and is unaffected, so it reports instead, with the iOS leg correctly still pending.
    assertEquals(
      listOf("⚡ Android applied 148 class(es) — still running: iOS simulator…"),
      replay(androidPlusIosFastTasks, stdout, iosSimulators = 2),
    )
  }

  @Test fun `a leg reports at most once, however many markers it emits`() {
    val stdout = listOf(
      "hotswan-ios: reloaded b instantly (2 update(s), no rebuild needed)",
      "hotswan-ios: reloaded b instantly (2 update(s), no rebuild needed)",
      "hotReload: applied — reloadedCount=12",
    )
    assertEquals(
      listOf("⚡ iOS simulator reloaded instantly (2 update(s)) — still running: Android…"),
      replay(androidPlusIosFastTasks, stdout),
    )
  }

  @Test fun `the claim-then-look-around is atomic — concurrent legs cannot lose the note`() {
    // Not a timing test in the assertion, but it is a probabilistic detector: the barrier makes both legs
    // publish at once, and without the lock the interleaving "A claims, B claims, A looks around and sees
    // B, B looks around and sees A" makes both conclude nobody is left and emits zero lines. 200 reps
    // make that interleaving very likely to be hit at least once; a single serialised run would pass.
    repeat(200) {
      val lines = CopyOnWriteArrayList<String>()
      val reader = ReloadLegProgressReader(reloadLegPlan(androidPlusIosFastTasks)) { verdict, pending ->
        legProgressLine(verdict, pending)?.let { lines += it }
      }
      val markers = listOf(
        "hotReload: applied — reloadedCount=148",
        "hotswan-ios: reloaded b instantly (4 update(s), no rebuild needed)",
      )
      val barrier = CyclicBarrier(markers.size)
      val pool = Executors.newFixedThreadPool(markers.size)
      try {
        pool.invokeAll(
          markers.map { marker ->
            Callable {
              barrier.await(10, TimeUnit.SECONDS)
              reader.onLine(marker)
            }
          },
        ).forEach { it.get(10, TimeUnit.SECONDS) }
      } finally {
        pool.shutdownNow()
      }
      assertEquals("exactly one leg is the last one", 1, lines.size)
    }
  }

  // ═══════════════ the reader thread, over a real stream ═══════════════

  @Test fun `the extracted reader still accumulates and echoes exactly what it did`() {
    val stdout = threeLegStdout.joinToString("\n") + "\n"
    val accumulated = StringBuilder()
    val echoed = mutableListOf<String>()
    val sink = FakeSink()
    readGradleStdout(
      input = ByteArrayInputStream(stdout.toByteArray(Charsets.UTF_8)),
      accumulate = { accumulated.append(it).append('\n') },
      echo = { echoed += it },
      legProgress = ReloadLegProgressReader(reloadLegPlan(androidPlusIosFullTasks), sink),
    )
    // (1) the aggregate outcome parse at EOF must see the stream exactly as written.
    assertEquals(stdout, accumulated.toString())
    // (2) the live echo is still exactly what it was: every `hotReload`/`hotswan-ios`/`HotSwan` line
    // except the two machine-only capability handshakes, trimmed, in stream order. Spelled out rather
    // than re-derived from `shouldEchoGradleLine`, so inverting that rule fails here.
    assertEquals(threeLegStdout.size - 3, echoed.size)
    assertTrue(echoed.none { it.startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) })
    assertTrue(echoed.none { it.startsWith(IosOutcomeMarkers.CAPABILITY_PREFIX) })
    assertFalse("a non-marker Gradle line is not echoed", echoed.contains("BUILD FAILED in 14s"))
    assertEquals(threeLegStdout[2], echoed.first())
    assertEquals(threeLegStdout[appliedIndex], echoed[4])
    assertTrue(echoed.last().startsWith("> hotReload: failed to talk"))
    // (3) …and the per-leg report rode along.
    assertEquals(1, sink.calls.size)
  }

  @Test fun `accumulate gets the RAW line and echo gets the trimmed one — not the same string`() {
    // Every line of the capture fixture is already trimmed, so the assertions above would survive
    // production being changed to store the trimmed line (which would make the EOF aggregate parse see
    // different bytes) or to echo the raw one. This is the fixture that can tell them apart.
    val raw = "   hotReload: applied — reloadedCount=5   \n\thotswan-ios: markers=1\n"
    val accumulated = StringBuilder()
    val echoed = mutableListOf<String>()
    readGradleStdout(
      input = ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)),
      accumulate = { accumulated.append(it).append('\n') },
      echo = { echoed += it },
      legProgress = ReloadLegProgressReader(reloadLegPlan(androidPlusIosFullTasks)) { _, _ -> },
    )
    assertEquals("stored verbatim, whitespace and all", raw, accumulated.toString())
    // …while the echo (and, below, the marker match) see the trimmed form.
    assertEquals(listOf("hotReload: applied — reloadedCount=5"), echoed)
  }

  @Test fun `the summary wording stays clear of the SUCCESS regex that would repaint it green`() {
    // `classifyLogColor` matches `reloaded \(?\d+ class`. Phrasing the iOS summary as
    // "reloaded (3 class(es))", or the Android one as "reloaded 148 class(es)", would silently turn a
    // progress note into a green success line. Asserted against the regex itself, not against a colour.
    val successShape = Regex("""reloaded \(?\d+ class""")
    val plan = reloadLegPlan(androidPlusIosFastTasks)
    listOf(
      "hotReload: applied — reloadedCount=148",
      "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)",
    ).forEach { marker ->
      val summary = perLegVerdict(marker, plan)!!.summary
      assertFalse(summary, successShape.containsMatchIn(summary.lowercase()))
    }
  }

  @Test fun `the verdict reaches the sink while the slow leg's output does not yet exist`() {
    // The +3 s claim, structurally: the fast half is written, the pipe is held open, and the sink has
    // already fired, with the iOS half not yet in the stream at all. The wait is an event latch, never
    // a sleep, and the failure mode is a bounded timeout rather than a flake.
    val pipeIn = PipedInputStream(1 shl 16)
    val pipeOut = PipedOutputStream(pipeIn)
    val reported = CountDownLatch(1)
    val sink = FakeSink()
    val echoed = CopyOnWriteArrayList<String>()
    val finished = CountDownLatch(1)
    val reader = Thread {
      readGradleStdout(
        input = pipeIn,
        accumulate = {},
        echo = { echoed += it },
        legProgress = ReloadLegProgressReader(reloadLegPlan(androidPlusIosFullTasks)) { verdict, pending ->
          sink.onLegReported(verdict, pending)
          reported.countDown()
        },
      )
      finished.countDown()
    }.apply { isDaemon = true; start() }

    val fastHalf = threeLegStdout.take(appliedIndex + 1)
    val slowHalf = threeLegStdout.drop(appliedIndex + 1)
    pipeOut.write((fastHalf.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
    pipeOut.flush()

    assertTrue("the fast leg's verdict must not wait for the process to exit", reported.await(10, TimeUnit.SECONDS))
    assertEquals(listOf(ReloadLegTarget.IOS_FULL), sink.calls.single().second)
    assertTrue("the stream is still open — the slow leg has not printed a thing", reader.isAlive)
    assertTrue(echoed.none { it.startsWith("hotswan-ios: delivered") })

    pipeOut.write((slowHalf.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
    pipeOut.close()
    assertTrue(finished.await(10, TimeUnit.SECONDS))
    assertEquals("…and the whole stream still produces exactly one report", 1, sink.calls.size)
    assertTrue(echoed.any { it.startsWith("hotswan-ios: delivered") })
  }
}
