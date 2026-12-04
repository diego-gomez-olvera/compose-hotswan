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
 * **The reachable iOS diagnostics toggle.**
 *
 * `HOTSWAN_DIAG` must be reachable from the host side: a user must never need to know an internal knob
 * or export `SIMCTL_CHILD_HOTSWAN_DIAG` by hand. These pin the launch argument construction the setting
 * drives.
 *
 * Note what is deliberately not done here: the tracer stays gated. `ReloadDiagTest` (`hotswan-ios`)
 * pins its silence when the flag is unset, and that contract is untouched: this adds a way to set the
 * flag, it does not un-gate anything.
 */
class IosDiagnosticsToggleTest {

  private val udid = "A1B2C3D4-0000-4000-8000-000000000002"
  private val bundleId = "com.example.app"

  // ── The launch arguments ───────────────────────────────────────────────────

  @Test fun `enabling passes the flag through simctl's SIMCTL_CHILD mechanism`() {
    // `xcrun simctl launch` forwards SIMCTL_CHILD_* to the child with the prefix stripped: the
    // documented mechanism, and the one HotSwanReloadDiag's KDoc names. Setting HOTSWAN_DIAG on the
    // IDE's own process would do nothing at all: the flag has to reach the app process.
    val plan = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = true)!!
    assertEquals(mapOf("SIMCTL_CHILD_HOTSWAN_DIAG" to "1"), plan.env)
    assertEquals("SIMCTL_CHILD_HOTSWAN_DIAG", IOS_DIAG_SIMCTL_CHILD_ENV)
    assertEquals("HOTSWAN_DIAG", IOS_DIAG_ENV_NAME)
  }

  @Test fun `the relaunch is terminate-then-launch, because the flag is read once at start`() {
    val plan = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = true)!!
    assertEquals(listOf("xcrun", "simctl", "terminate", udid, bundleId), plan.terminate)
    assertEquals(listOf("xcrun", "simctl", "launch", udid, bundleId), plan.launch)
  }

  @Test fun `disabling actively clears the variable instead of merely omitting it`() {
    // "Off" has to mean off: the launch process inherits the IDE's environment, so an IDE that was
    // itself started with SIMCTL_CHILD_HOTSWAN_DIAG exported would keep tracing forever.
    val plan = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = false)!!
    assertTrue(plan.env.isEmpty())
    assertEquals(
      setOf("SIMCTL_CHILD_HOTSWAN_DIAG", "SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS"),
      plan.clearEnv,
    )
  }

  @Test fun `enabling does not clear the variable it enabled`() {
    assertEquals(
      setOf("SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS"),
      buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = true)!!.clearEnv,
    )
  }

  // ── The reload-delta switch ──────────────────────────────────────

  @Test fun `the reload-delta tier gets its own SIMCTL_CHILD variable, through the same one launch`() {
    // The runtime's gate for the delta tier is read once per process and defaults off, and the plugin
    // owns the product's only `simctl launch`. If that launch set only the diagnostics variable, every
    // delta would be built, shipped, and refused `delta-off` on device, and the only escape would be an
    // undocumented env var and a hand-launched app.
    val plan = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = false, nativeBlocksEnabled = true)!!
    assertEquals(mapOf("SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS" to "1"), plan.env)
    assertEquals("SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS", IOS_NATIVE_BLOCKS_SIMCTL_CHILD_ENV)
    assertEquals("HOTSWAN_NATIVE_BLOCKS", IOS_NATIVE_BLOCKS_ENV_NAME)
  }

  @Test fun `one launch decides BOTH variables, so arming one cannot disarm the other`() {
    // There is exactly one `simctl launch` in the product, so a plan built from the transition that
    // triggered it would silently clear the switch nobody touched: ticking "verbose diagnostics" would
    // turn the delta tier off, and the user would then be told the app refused their delta.
    val both = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = true, nativeBlocksEnabled = true)!!
    assertEquals(
      mapOf("SIMCTL_CHILD_HOTSWAN_DIAG" to "1", "SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS" to "1"),
      both.env,
    )
    assertTrue(both.clearEnv.isEmpty())
    // …and every combination partitions the two names: each is either set or actively cleared, never
    // merely absent, which is the property "off has to mean off" rests on.
    for (d in listOf(false, true)) {
      for (n in listOf(false, true)) {
        val plan = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = d, nativeBlocksEnabled = n)!!
        assertEquals(
          "d=$d n=$n must decide both names",
          setOf("SIMCTL_CHILD_HOTSWAN_DIAG", "SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS"),
          plan.env.keys + plan.clearEnv,
        )
        assertTrue(
          "d=$d n=$n must not both set and clear a name",
          (plan.env.keys intersect plan.clearEnv).isEmpty(),
        )
      }
    }
  }

  @Test fun `the delta switch is ON by default, because arming it costs nothing measurable`() {
    // The switch is on by default. Session start arms it through `launchctl setenv`, which every later
    // launch inherits, including Xcode's, so nobody's app is killed (pinned by
    // `arming for later launches never terminates…`). And it costs nothing in a project that produces no
    // delta: every production read of HotSwanNativeBlocks.enabled is a refusal guard on a path that only
    // runs once a delta has been delivered. Turning it off still means off: the variable is actively
    // unsetenv'd, not merely omitted.
    assertTrue(HotSwanSettings().iosNativeBlocks)
    assertTrue(
      shouldArmIosSimulatorEnvAtSessionStart(diagEnabled = false, nativeBlocksEnabled = true, includeIos = true),
    )
    assertTrue(
      shouldArmIosSimulatorEnvAtSessionStart(diagEnabled = true, nativeBlocksEnabled = false, includeIos = true),
    )
    assertFalse(
      shouldArmIosSimulatorEnvAtSessionStart(diagEnabled = false, nativeBlocksEnabled = false, includeIos = true),
    )
    assertFalse(
      "an Android-only session must not relaunch anything for an iOS switch",
      shouldArmIosSimulatorEnvAtSessionStart(diagEnabled = true, nativeBlocksEnabled = true, includeIos = false),
    )
  }

  // ── Arming for later launches, without touching the running app ────────────────────────────────────

  @Test fun `arming for later launches never terminates or launches anything`() {
    // The whole point: the developer's running app survives. A terminate or launch verb appearing here
    // would silently restore the cost this path exists to remove.
    val plan = buildIosSimulatorEnvArmPlan("UDID-1", diagEnabled = true, nativeBlocksEnabled = true)!!
    for (command in plan) {
      assertFalse("must not terminate: $command", command.contains("terminate"))
      assertFalse("must not launch: $command", command.contains("launch"))
      assertEquals(listOf("xcrun", "simctl", "spawn", "UDID-1", "launchctl"), command.take(5))
    }
  }

  @Test fun `each variable is SET when on and actively CLEARED when off`() {
    // launchd's environment outlives the IDE session that wrote it, so an "off" that merely omitted the
    // unsetenv would leave a previous session's arming in place: the checkbox lying again.
    val bothOn = buildIosSimulatorEnvArmPlan("U", diagEnabled = true, nativeBlocksEnabled = true)!!
    assertEquals(listOf("setenv", "setenv"), bothOn.map { it[5] })
    assertEquals(listOf("1", "1"), bothOn.map { it.last() })

    val bothOff = buildIosSimulatorEnvArmPlan("U", diagEnabled = false, nativeBlocksEnabled = false)!!
    assertEquals(listOf("unsetenv", "unsetenv"), bothOff.map { it[5] })
    for (command in bothOff) assertFalse("an unsetenv carries no value: $command", command.contains("1"))
  }

  @Test fun `one plan decides BOTH variables, so arming one cannot disarm the other`() {
    // The same defect shape as the relaunch plan's: a plan built from one flag would silently clear the
    // other, because both variables are decided in one pass.
    val diagOnly = buildIosSimulatorEnvArmPlan("U", diagEnabled = true, nativeBlocksEnabled = false)!!
    val armed = diagOnly.single { it[5] == "setenv" }
    val cleared = diagOnly.single { it[5] == "unsetenv" }
    assertEquals(IOS_DIAG_ENV_NAME, armed[6])
    assertEquals(IOS_NATIVE_BLOCKS_ENV_NAME, cleared[6])

    val blocksOnly = buildIosSimulatorEnvArmPlan("U", diagEnabled = false, nativeBlocksEnabled = true)!!
    assertEquals(IOS_NATIVE_BLOCKS_ENV_NAME, blocksOnly.single { it[5] == "setenv" }[6])
    assertEquals(IOS_DIAG_ENV_NAME, blocksOnly.single { it[5] == "unsetenv" }[6])
  }

  @Test fun `the iossim pseudo-serial prefix and whitespace are stripped before simctl sees the udid`() {
    val plan =
      buildIosSimulatorEnvArmPlan("  ${IOS_SERIAL_PREFIX}UDID-9  ", diagEnabled = true, nativeBlocksEnabled = false)!!
    for (command in plan) assertEquals("UDID-9", command[3])
  }

  @Test fun `no udid yields no plan rather than a command aimed at nothing`() {
    assertNull(buildIosSimulatorEnvArmPlan("", diagEnabled = true, nativeBlocksEnabled = true))
    assertNull(buildIosSimulatorEnvArmPlan("   ", diagEnabled = true, nativeBlocksEnabled = true))
    assertNull(buildIosSimulatorEnvArmPlan(IOS_SERIAL_PREFIX, diagEnabled = true, nativeBlocksEnabled = true))
  }

  @Test fun `the dialog STORES both switches and relaunches once for the pair`() {
    // The half that rots: a control that tells the truth on the transition and lies for the rest of its
    // life, because nothing stores or re-reads it. A checkbox whose `apply()` does not write the field is
    // exactly that, and with two switches on one relaunch there is a second failure mode: applying one
    // from the transition rather than from the stored pair silently clears the other.
    val src = stripComments(pluginSource("HotSwanConfigurable.kt"))
    for (field in listOf("settings.iosDiagnosticsLogging = wantedDiag", "settings.iosNativeBlocks = wantedBlocks")) {
      assertTrue("apply() must STORE the checkbox: `$field` is missing", src.contains(field))
    }
    assertTrue(
      "apply() must relaunch ONCE with BOTH stored values — one switch alone would clear the other",
      src.contains("applyIosSimulatorEnvSettings(wantedDiag, wantedBlocks)"),
    )
    assertTrue(
      "reset() must re-read the stored value, or the dialog reopens showing the wrong state",
      src.contains("iosNativeBlocksCheckbox?.isSelected = settings.iosNativeBlocks"),
    )
    assertTrue(
      "isModified() must see the checkbox, or OK does nothing at all",
      src.contains("!= settings.iosNativeBlocks"),
    )
  }

  @Test fun `the delta clause is silent when off and states BOTH doors when on`() {
    assertEquals("", iosNativeBlocksNoteClause(enabled = false, relaunched = true, bundleId = bundleId))
    assertEquals("", iosNativeBlocksNoteClause(enabled = false, relaunched = false, bundleId = bundleId))
    val on = iosNativeBlocksNoteClause(enabled = true, relaunched = true, bundleId = bundleId)
    assertTrue(on.contains(bundleId))
    assertTrue(
      "the SECOND door must be named — the switch alone does nothing",
      on.contains("`hotswanIosDynamicCache=false`"),
    )
    assertTrue(on.contains("HOTSWAN_NATIVE_BLOCKS=1"))
    val pending = iosNativeBlocksNoteClause(enabled = true, relaunched = false, bundleId = bundleId)
    assertTrue("with nothing to relaunch it may not claim one", pending.contains("NEXT launch"))
    assertTrue(pending.contains("`hotswanIosDynamicCache=false`"))
  }

  @Test fun `the iossim pseudo-serial prefix is stripped before simctl sees the udid`() {
    val plan = buildIosDiagRelaunchPlan("$IOS_SERIAL_PREFIX$udid", bundleId, diagEnabled = true)!!
    assertEquals(udid, plan.launch[3])
    assertEquals(udid, plan.terminate[3])
  }

  @Test fun `whitespace around either argument is trimmed`() {
    val plan = buildIosDiagRelaunchPlan("  $udid ", "  $bundleId  ", diagEnabled = true)!!
    assertEquals(listOf("xcrun", "simctl", "launch", udid, bundleId), plan.launch)
  }

  // ── Nothing to relaunch ────────────────────────────────────────────────────

  @Test fun `an unknown simulator or bundle id yields no plan rather than a guessed target`() {
    assertNull(buildIosDiagRelaunchPlan("", bundleId, diagEnabled = true))
    assertNull(buildIosDiagRelaunchPlan(udid, "", diagEnabled = true))
    assertNull(buildIosDiagRelaunchPlan("   ", "  ", diagEnabled = true))
    assertNull(buildIosDiagRelaunchPlan(IOS_SERIAL_PREFIX, bundleId, diagEnabled = true))
  }

  // ── What the user is told ──────────────────────────────────────────────────

  @Test fun `turning it on names the cost and confirms the relaunch`() {
    val note = iosDiagToggleNote(enabled = true, relaunched = true, bundleId = bundleId)
    assertTrue(note.contains(bundleId))
    assertTrue(note.contains("HOTSWAN_DIAG=1"))
    assertTrue("must state the cost", note.contains("verbose"))
    assertTrue("must say how to undo it", note.contains("turn it off"))
  }

  @Test fun `with nothing to relaunch the note says so instead of claiming success`() {
    val note = iosDiagToggleNote(enabled = true, relaunched = false, bundleId = "")
    assertTrue(note.contains("NEXT launch"))
    assertFalse("must not claim a relaunch that did not happen", note.contains("relaunched"))
  }

  @Test fun `turning it off still promises the always-on honesty lines`() {
    // The reverts and contained throws are unconditional on the device and reach the tool window
    // through the tail regardless of this flag: the note must not imply the channel went dark.
    for (relaunched in listOf(true, false)) {
      val note = iosDiagToggleNote(enabled = false, relaunched = relaunched, bundleId = bundleId)
      assertTrue(note.contains("OFF"))
      assertTrue(note, note.contains("always-on"))
      assertTrue(note, note.contains("reverts"))
    }
  }

  @Test fun `no toggle note ever wears the hotswan-ios task-output prefix`() {
    for (enabled in listOf(true, false)) {
      for (relaunched in listOf(true, false)) {
        assertFalse(iosDiagToggleNote(enabled, relaunched, bundleId).contains("hotswan-ios:"))
      }
    }
  }

  // ── The setting itself ─────────────────────────────────────────────────────

  @Test fun `the setting is OFF by default`() {
    // The tracer ships silent and `ReloadDiagTest.emitsNothingWhenTheFlagIsUnset` pins that as the
    // shipped state; a default-on knob here would defeat it from the other side.
    assertFalse(HotSwanSettings().iosDiagnosticsLogging)
  }

  @Test fun `the setting survives a persistence round trip`() {
    val saved = HotSwanSettings().apply { iosDiagnosticsLogging = true }
    val restored = HotSwanSettings().apply { loadState(saved) }
    assertTrue(restored.iosDiagnosticsLogging)
  }

  // ── …and the stored value arms something ───────────────────────────────────
  //
  // The round-trip test above is exactly the trap `PersistedSettingsHaveReadersTest` was written about:
  // a stored value that arms nothing. The dialog's transition relaunches the simulator app, so ticking
  // the box works once; without a session-start read, restarting the IDE would leave the box reading
  // `true` over a silent tracer. Persistence is not consumption.

  @Test fun `a session start arms the tracer from the stored value`() {
    assertTrue(
      "the whole point: the value survives an IDE restart, so the arming must not depend on the dialog",
      shouldArmIosDiagnosticsAtSessionStart(enabled = true, includeIos = true),
    )
  }

  @Test fun `an off setting arms nothing — the tracer ships silent and stays that way`() {
    assertFalse(shouldArmIosDiagnosticsAtSessionStart(enabled = false, includeIos = true))
    assertFalse(shouldArmIosDiagnosticsAtSessionStart(enabled = false, includeIos = false))
  }

  @Test fun `an Android-only session never pays for an iOS setting it is not using`() {
    // Not decoration. `applyIosDiagnosticsSetting` is honest when there is nothing to relaunch: it logs
    // "takes effect on the app's NEXT launch (no booted simulator…)". Without this gate, an Android-only
    // user who ticked the box once would get that line about a leg they do not have on every Start.
    assertFalse(shouldArmIosDiagnosticsAtSessionStart(enabled = true, includeIos = false))
  }

  @Test fun `start() actually calls it, with the STORED value and the session's plan`() {
    // The wiring, which is the half that rots: the predicate above could be perfect and called by
    // nothing. Dropping either argument would revert silently; `settings.iosDiagnosticsLogging` is the
    // only production read of the field, so losing it also puts the setting back on
    // `PersistedSettingsHaveReadersTest`'s dead list.
    val src = stripComments(serviceSource())
    assertEquals(
      "start() must arm the tracer from the stored setting and the session's own reload plan",
      1,
      Regex(
        """if \(shouldArmIosSimulatorEnvAtSessionStart\(\s*settings\.iosDiagnosticsLogging,\s*""" +
          """settings\.iosNativeBlocks,\s*plan\.includeIos,\s*\)\s*\)\s*\{\s*""" +
          // The session-start arm is the `launchctl setenv` one, which does not disturb the running app;
          // `applyIosSimulatorEnvSettings` (terminate+launch) stays on the dialog transition, where the
          // user is asking the running app to change. Both stored values must still be passed: dropping
          // either is the silent revert this scan exists to catch.
          """armIosSimulatorEnvForLaterLaunches\(settings\.iosDiagnosticsLogging, settings\.iosNativeBlocks\)\s*}""",
      ).findAll(src).count(),
    )
    assertEquals(
      "session start must NOT terminate the developer's app — that is the cost this path removed",
      0,
      Regex("""\{\s*applyIosSimulatorEnvSettings\(settings\.iosDiagnosticsLogging""").findAll(src).count(),
    )
    // …and it must sit inside start(), not merely somewhere in the file. `start()` runs to the first-run
    // onboarding balloon; `maybePrewarmIosCompiler` is the first member declared after it. (start()'s
    // neighbouring iOS arming is `armIosPrewarm()`: the pre-warm fires from the connection poll, which
    // is the only place that knows whether a simulator is booted.)
    val from = src.indexOf("  fun start() {")
    val to = src.indexOf("  private fun maybePrewarmIosCompiler(")
    assertTrue("both anchors must still exist", from in 1 until to)
    assertTrue(
      "the arming must live in start(), the session boundary — the plugin owns no app launch of its own",
      src.substring(from, to).contains("shouldArmIosSimulatorEnvAtSessionStart("),
    )
    assertTrue(
      "the session-start arm must be the launchctl one, which leaves the running app alone",
      src.substring(from, to).contains("armIosSimulatorEnvForLaterLaunches("),
    )
    // Session start and the dialog deliberately use two implementations, because they answer different
    // questions: session start arms every later launch (no disruption), the dialog changes the running
    // app (only a relaunch can). What must not diverge is each path deciding both variables. Pinned
    // directly, on the plans rather than on the source text.
    for (d in listOf(false, true)) {
      for (n in listOf(false, true)) {
        val armed = buildIosSimulatorEnvArmPlan(udid, diagEnabled = d, nativeBlocksEnabled = n)!!
        assertEquals(
          "d=$d n=$n — the launchctl path must decide both names",
          setOf(IOS_DIAG_ENV_NAME, IOS_NATIVE_BLOCKS_ENV_NAME),
          armed.map { it[6] }.toSet(),
        )
        val relaunch = buildIosDiagRelaunchPlan(udid, bundleId, diagEnabled = d, nativeBlocksEnabled = n)!!
        assertEquals(
          "d=$d n=$n — the two paths must agree about which variables are ON",
          armed.filter { it[5] == "setenv" }.map { it[6] }.toSet(),
          relaunch.env.keys.map { it.removePrefix("SIMCTL_CHILD_") }.toSet(),
        )
      }
    }
  }

  private fun pluginSource(fileName: String): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        java.io.File(dir, "$prefix/com/skydoves/compose/hotswan/$fileName").takeIf { it.isFile }
          ?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    org.junit.Assert.fail("$fileName not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun serviceSource(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        java.io.File(dir, "$prefix/com/skydoves/compose/hotswan/HotSwanService.kt").takeIf { it.isFile }
          ?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    org.junit.Assert.fail("HotSwanService.kt not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** A KDoc quoting the wiring must neither satisfy nor trip the scan. */
  private fun stripComments(src: String): String =
    src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
      .lines().joinToString("\n") { it.substringBefore("//") }
}
