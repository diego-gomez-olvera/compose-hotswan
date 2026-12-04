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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The iOS device-log tail.** Pins the parse, the render and the throttle of [IosDeviceLogTailer]'s
 * pure half.
 *
 * Every fixture line here is the real shape from a booted iOS 26.5 simulator / the host's identical
 * `log stream --style compact` formatter, not an invented one, including the two noise lines the tool
 * emits before any device output.
 */
class IosDeviceLogTailTest {

  // A real `log stream --style compact` line from a booted sim.
  private val REAL_LINE =
    "2026-08-01 09:51:43.264 Df ComposeApp[13006:5f91781] HOTSWAN reload REVERTED image=0x7f " +
      "funKey=123 cause=slot-mismatch"

  // ── The command + predicate ────────────────────────────────────────────────

  @Test fun `the tail command is a simctl-spawned log stream scoped to hotswan lines`() {
    val cmd = buildIosLogStreamCommand("A1B2C3D4-0000-4000-8000-000000000002")
    assertEquals(
      listOf(
        "xcrun", "simctl", "spawn", "A1B2C3D4-0000-4000-8000-000000000002", "log", "stream",
        "--style", "compact",
        "--predicate", "eventMessage CONTAINS \"HOTSWAN\"",
      ),
      cmd,
    )
  }

  @Test fun `the tail is scoped to the SIMULATOR, never to a pid — that is what survives a warm restart`() {
    // The iOS warm restart terminates/relaunches the app (and dlopens fresh images into it). A per-PID
    // or per-process attach would die with it and go silent exactly when the reload is happening; a
    // simulator-scoped stream keeps running and carries the new image's lines on the same channel,
    // which is the whole point of the `image=<token>` stamp.
    val cmd = buildIosLogStreamCommand("UDID-1")
    assertFalse(cmd.any { it == "--process" || it == "--pid" })
    assertFalse(IOS_DEVICE_LOG_PREDICATE.contains("processIdentifier"))
    assertFalse(IOS_DEVICE_LOG_PREDICATE.contains("processImagePath"))
    assertEquals(listOf("xcrun", "simctl", "spawn", "UDID-1"), cmd.take(4))
  }

  @Test fun `the predicate filters on the message, never on a subsystem`() {
    // Load-bearing: the runtime emits through NSLog, which carries no custom os_log subsystem, so a
    // `subsystem == "…"` predicate would match nothing at all and the tail would be silently dead.
    assertTrue(IOS_DEVICE_LOG_PREDICATE.contains("eventMessage"))
    assertFalse(IOS_DEVICE_LOG_PREDICATE.contains("subsystem"))
  }

  @Test fun `a udid carrying the iossim pseudo-serial prefix is not passed to simctl verbatim`() {
    // The tailer strips it in retarget(); this pins that the command builder is fed a bare UDID and
    // trims whitespace rather than handing `iossim:…` to simctl.
    assertEquals("UDID-1", buildIosLogStreamCommand("  UDID-1  ")[3])
  }

  // ── Noise rejection: the trap ──────────────────────────────────────────────

  @Test fun `the predicate echo is dropped even though it contains the HOTSWAN token`() {
    // `log stream` prints its own (rewritten) predicate back before any device line. It contains
    // "HOTSWAN", so a token-only filter would render the filter itself as a reload event on every
    // session start. Verbatim.
    val echo = "Filtering the log data using \"composedMessage CONTAINS \"HOTSWAN\"\""
    assertTrue(echo.contains(IOS_DEVICE_LOG_TOKEN))
    assertTrue(isIosDeviceLogNoise(echo))
    assertNull(parseIosDeviceLogLine(echo))
  }

  @Test fun `the compact-style column header is dropped`() {
    assertNull(parseIosDeviceLogLine("Timestamp               Ty Process[PID:TID]"))
  }

  @Test fun `simctl spawn's getpwuid_r chatter is dropped`() {
    assertNull(parseIosDeviceLogLine("getpwuid_r did not find a match for uid 501"))
  }

  @Test fun `blank lines and non-hotswan device lines are dropped`() {
    assertNull(parseIosDeviceLogLine(""))
    assertNull(parseIosDeviceLogLine("   "))
    assertNull(
      parseIosDeviceLogLine("2026-08-01 09:51:43.264 Df SpringBoard[91:2f1] some unrelated app line"),
    )
  }

  @Test fun `a simctl error about a shut-down device never renders as a device line`() {
    assertNull(parseIosDeviceLogLine("Invalid device: NOT-A-UDID"))
    assertNull(parseIosDeviceLogLine("An error was encountered processing the command"))
  }

  // ── The parse ──────────────────────────────────────────────────────────────

  @Test fun `a real compact line yields the payload and the level`() {
    val parsed = parseIosDeviceLogLine(REAL_LINE)
    assertNotNull(parsed)
    parsed!!
    assertEquals(
      "HOTSWAN reload REVERTED image=0x7f funKey=123 cause=slot-mismatch",
      parsed.message,
    )
    assertEquals("Df", parsed.level)
  }

  @Test fun `an optional subsystem field after the pid does not break the level parse`() {
    // On a booted sim, many lines carry `[com.apple.xpc:connection]` between the pid bracket and the
    // message. The level is read positionally (3rd field), so it survives.
    val raw = "2026-08-01 10:04:33.775 Er ComposeApp[73674:5f6e3dc] [com.apple.xpc:connection] " +
      "HOTSWAN reload REVERTED funKey=5"
    val parsed = parseIosDeviceLogLine(raw)!!
    assertEquals("Er", parsed.level)
    assertEquals("HOTSWAN reload REVERTED funKey=5", parsed.message)
  }

  @Test fun `the timestamp and pid preamble never reaches the tool window`() {
    val parsed = parseIosDeviceLogLine(REAL_LINE)!!
    // The tool window stamps its own clock; the simulator's date + PID/TID would be pure noise.
    assertFalse(parsed.message.contains("2026-08-01"))
    assertFalse(parsed.message.contains("13006"))
    assertTrue(parsed.message.startsWith("HOTSWAN"))
  }

  @Test fun `an unrecognised preamble still yields the payload`() {
    // Anchoring on the token's index (not a preamble regex) means a `--style` change, a localized
    // timestamp or an extra [subsystem:category] field costs at most the process/level fields,
    // never a dropped reload diagnostic.
    val parsed = parseIosDeviceLogLine("<<weird prefix>> HOTSWAN DIAG install funKey=9")!!
    assertEquals("HOTSWAN DIAG install funKey=9", parsed.message)
    assertEquals("", parsed.level)
  }

  @Test fun `the always-on gate-revert line parses with its full shipped text`() {
    // Verbatim from HotSwanBlocks.revertToBaseline: the line this whole channel exists to surface.
    val shipped = "2026-08-01 09:51:43.264 Df ComposeApp[13006:5f91781] HOTSWAN reload REVERTED " +
      "image=0x7f funKey=123 cause=slot-mismatch — this composable is back on its COMPILED body: " +
      "the pushed update was accepted but is NOT on screen."
    val parsed = parseIosDeviceLogLine(shipped)!!
    assertTrue(parsed.message.endsWith("but is NOT on screen."))
  }

  // ── The `hotswan-ios:` contract must not be polluted ───────────────────────

  @Test fun `no rendered device line ever wears the hotswan-ios task-output prefix`() {
    // `hotswan-ios:` is the parsing contract between the Gradle task's stdout and
    // extractIosFailureReason. A device line wearing it would be indistinguishable from task output.
    val lines = listOf(
      REAL_LINE,
      "2026-08-01 09:51:43.264 Er ComposeApp[1:2] HOTSWAN interpreted body for funKey=7 threw at runtime",
      "2026-08-01 09:51:43.264 Df ComposeApp[1:2] HOTSWAN DIAG consult image=0x1 funKey=7",
    )
    for (raw in lines) {
      val entry = iosDeviceLogEntry(parseIosDeviceLogLine(raw)!!)
      assertFalse("must not look like task output: ${entry.message}", entry.message.contains("hotswan-ios:"))
      assertTrue(entry.message.startsWith(IOS_DEVICE_LOG_PREFIX))
    }
  }

  @Test fun `the source tag makes a device line visually distinct from task output`() {
    val entry = iosDeviceLogEntry(parseIosDeviceLogLine(REAL_LINE)!!)
    assertEquals(
      "[sim] HOTSWAN reload REVERTED image=0x7f funKey=123 cause=slot-mismatch",
      entry.message,
    )
  }

  // ── Render / colour ────────────────────────────────────────────────────────

  @Test fun `a gate revert renders amber, not neutral`() {
    val entry = iosDeviceLogEntry(parseIosDeviceLogLine(REAL_LINE)!!)
    assertTrue(entry.isWarning)
    assertEquals(LogColor.WARN, entry.color)
  }

  @Test fun `a contained interpreted throw renders amber`() {
    val raw = "2026-08-01 09:51:43.264 Df ComposeApp[1:2] HOTSWAN interpreted body for funKey=7 " +
      "threw at runtime (IllegalStateException) — CONTAINED: this composable reverts to its compiled baseline"
    assertTrue(iosDeviceLogEntry(parseIosDeviceLogLine(raw)!!).isWarning)
  }

  @Test fun `an Er or Fa level line renders amber even with an unrecognised message`() {
    val er = parseIosDeviceLogLine("2026-08-01 09:51:43.264 Er ComposeApp[1:2] HOTSWAN something odd")!!
    val fa = parseIosDeviceLogLine("2026-08-01 09:51:43.264 Fa ComposeApp[1:2] HOTSWAN something odd")!!
    assertTrue(iosDeviceLogEntry(er).isWarning)
    assertTrue(iosDeviceLogEntry(fa).isWarning)
  }

  @Test fun `an ordinary trace line renders neutral info`() {
    val raw = "2026-08-01 09:51:43.264 Df ComposeApp[1:2] HOTSWAN DIAG install image=0x1 funKey=7 " +
      "blocksIdentity=0xab generationAfter=2"
    val entry = iosDeviceLogEntry(parseIosDeviceLogLine(raw)!!)
    assertTrue(entry.isInfo)
    assertFalse(entry.isWarning)
    assertEquals(LogColor.NEUTRAL, entry.color)
  }

  @Test fun `no device line ever sets isError, so the balloon channel stays with the reload outcome`() {
    // isError pops a notification balloon in HotSwanToolWindow.onLogEntry. A device-log line arriving in
    // the same instant would race the reload-outcome balloon and, under HOTSWAN_DIAG=1, fire repeatedly.
    val raws = listOf(
      REAL_LINE,
      "2026-08-01 09:51:43.264 Er ComposeApp[1:2] HOTSWAN RELOAD ENTRY THREW inside the reload image",
      "2026-08-01 09:51:43.264 Fa ComposeApp[1:2] HOTSWAN app.framework ABANDONED — the reload entry threw",
      "2026-08-01 09:51:43.264 Df ComposeApp[1:2] HOTSWAN DIAG consult image=0x1 funKey=7",
    )
    for (raw in raws) {
      assertFalse(raw, iosDeviceLogEntry(parseIosDeviceLogLine(raw)!!).isError)
    }
  }

  // ── The throttle ───────────────────────────────────────────────────────────

  @Test fun `lines under the cap all pass`() {
    val throttle = IosDeviceLogThrottle(maxPerWindow = 3, windowMs = 1_000L)
    repeat(3) { i ->
      val v = throttle.admit(1_000L + i)
      assertTrue("line $i", v.admit)
      assertNull(v.suppressedNote)
    }
  }

  @Test fun `a burst past the cap is suppressed within the window`() {
    val throttle = IosDeviceLogThrottle(maxPerWindow = 2, windowMs = 1_000L)
    assertTrue(throttle.admit(1_000L).admit)
    assertTrue(throttle.admit(1_010L).admit)
    assertFalse(throttle.admit(1_020L).admit)
    assertFalse(throttle.admit(1_030L).admit)
  }

  @Test fun `suppression is reported, never silent`() {
    // The whole point of the tail is that silence is the bug. A dropped line must still be counted
    // out loud on the next window, or the tail would reintroduce the very silence it fixes.
    val throttle = IosDeviceLogThrottle(maxPerWindow = 1, windowMs = 1_000L)
    assertTrue(throttle.admit(0L).admit)
    assertFalse(throttle.admit(10L).admit)
    assertFalse(throttle.admit(20L).admit)
    val rolled = throttle.admit(1_500L)
    assertTrue(rolled.admit)
    assertEquals("[sim] … 2 more device log line(s) suppressed (rate limit 1/s)", rolled.suppressedNote)
  }

  @Test fun `a quiet window emits no suppression note`() {
    val throttle = IosDeviceLogThrottle(maxPerWindow = 5, windowMs = 1_000L)
    assertNull(throttle.admit(0L).suppressedNote)
    assertNull(throttle.admit(2_000L).suppressedNote)
  }

  @Test fun `the window resets so a later burst is admitted again`() {
    val throttle = IosDeviceLogThrottle(maxPerWindow = 1, windowMs = 1_000L)
    assertTrue(throttle.admit(0L).admit)
    assertFalse(throttle.admit(10L).admit)
    assertTrue(throttle.admit(1_001L).admit)
    assertTrue(throttle.admit(2_002L).admit)
  }
}
