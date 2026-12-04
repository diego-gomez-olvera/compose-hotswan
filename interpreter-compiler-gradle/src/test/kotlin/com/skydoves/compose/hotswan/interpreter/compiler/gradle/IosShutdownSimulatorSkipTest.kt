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
import java.io.File

/**
 * A shut-down simulator in the device selection must be skipped, not fail the whole reload.
 *
 * The persisted selection deliberately keeps targets that are not currently visible
 * (`HotSwanToolWindow.reconcileDeviceSelection`), so it can carry a shut-down simulator's UDID next to a
 * booted one. `simctl` then fails the container lookup with `Unable to lookup in current state: Shutdown`,
 * which must not undo a delivery that already succeeded on the booted simulator.
 *
 * Pinned here:
 *  1. the state parse: `simctl`'s own answer, including the rows that break a naive line regex;
 *  2. the decision: not booted means skip, `Booted` keeps the original hard error, and an undetermined
 *     state also keeps it (an unanswerable question may never become a diagnosis);
 *  3. the per-simulator skip note and the all-unreachable failure, against the IDE's head contracts, so a
 *     note never reads as a failure reason and a failure never reads as a note.
 */
class IosShutdownSimulatorSkipTest {

  private companion object {
    /** Verbatim `xcrun simctl list devices <udid>` output for a shut-down simulator. */
    const val SHUTDOWN_LISTING: String = """== Devices ==
-- iOS 18.2 --
-- iOS 18.3 --
-- iOS 26.5 --
    iPhone16-iOS265 (A1B2C3D4-0000-4000-8000-000000000002) (Shutdown)
"""

    /** Verbatim listing for the booted one. */
    const val BOOTED_LISTING: String = """== Devices ==
-- iOS 18.3 --
    iPhone 16 Pro (BBBBBBBB-0000-4000-8000-000000000002) (Booted)
"""

    const val SHUTDOWN_UDID: String = "A1B2C3D4-0000-4000-8000-000000000002"
    const val BOOTED_UDID: String = "BBBBBBBB-0000-4000-8000-000000000002"
  }

  // ── 1. the state parse ────────────────────────────────────────────────────────────────────────

  @Test fun `the state of each simulator is read from simctl's own listing`() {
    assertEquals("Shutdown", parseSimulatorState(SHUTDOWN_LISTING, SHUTDOWN_UDID))
    assertEquals("Booted", parseSimulatorState(BOOTED_LISTING, BOOTED_UDID))
  }

  @Test fun `a UDID simctl does not list is absent, not a state`() {
    // `simctl list devices <unknown>` exits 0 and prints only the runtime headers. The empty result is a
    // fact ("no such simulator"), which is why the caller maps it to Absent rather than to Undetermined.
    assertNull(parseSimulatorState(SHUTDOWN_LISTING, "DEAD-BEEF-0000"))
    assertNull(parseSimulatorState("== Devices ==\n-- iOS 18.3 --\n", SHUTDOWN_UDID))
    assertNull(parseSimulatorState("", SHUTDOWN_UDID))
  }

  @Test fun `the state is the first group AFTER the udid, so a parenthesised NAME cannot be mistaken for it`() {
    // A simulator may legitimately be named `iPhone 16 (work)`. Anchoring on the line shape would read
    // `work` as the state and skip a perfectly live simulator; anchoring on the UDID cannot.
    val listing = "    iPhone 16 (work) ($BOOTED_UDID) (Booted) \n"
    assertEquals("Booted", parseSimulatorState(listing, BOOTED_UDID))
  }

  @Test fun `an unavailable runtime's trailing note is not read as the state`() {
    val listing = "    iPhone 8 ($SHUTDOWN_UDID) (Shutdown) (unavailable, runtime profile not found)\n"
    assertEquals("Shutdown", parseSimulatorState(listing, SHUTDOWN_UDID))
  }

  @Test fun `udid casing is not a contract between the IDE and simctl`() {
    assertEquals("Shutdown", parseSimulatorState(SHUTDOWN_LISTING, SHUTDOWN_UDID.lowercase()))
  }

  @Test fun `every non-Booted state is reported verbatim, so a transient one is not mislabelled`() {
    for (state in listOf("Shutdown", "Booting", "Shutting Down", "Creating")) {
      assertEquals(state, parseSimulatorState("  Sim ($BOOTED_UDID) ($state) \n", BOOTED_UDID))
    }
  }

  // ── 2. the decision ───────────────────────────────────────────────────────────────────────────

  @Test fun `a booted simulator is reachable, so its delivery failure stays a genuine error`() {
    // Guards against skipping every failing simulator, which would silently swallow "the app is not
    // installed", the failure a developer must see.
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Known("Booted")))
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Known("booted")))
  }

  @Test fun `a simulator that is not booted is skippable and names the state it is in`() {
    assertEquals(
      "it is Shutdown, not Booted",
      iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutdown"))?.reason,
    )
    assertEquals(
      "it is Shutting Down, not Booted",
      iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutting Down"))?.reason,
    )
  }

  @Test fun `a deleted simulator is skippable and is NOT told to boot itself`() {
    // A UDID that names no simulator cannot be booted, so the remedy travels with the reason instead of
    // being one fixed suggestion.
    val unreachable = requireNotNull(iosSimulatorUnreachable("DEAD-BEEF", IosSimStatus.Absent))
    assertEquals(
      "no simulator with this UDID exists any more (deleted, or a stale selection)",
      unreachable.reason,
    )
    assertFalse("booting a deleted simulator is not a remedy", unreachable.remedy.contains("simctl boot"))
    assertTrue(unreachable.remedy.contains("device popup"))
  }

  @Test fun `an UNANSWERABLE state question keeps the original hard failure`() {
    // `simctl` itself failing (no Xcode, a timeout) must not be upgraded into "your simulator is off":
    // that would hide a real error behind a remedy for a problem the user does not have.
    assertNull(iosSimulatorUnreachable(BOOTED_UDID, IosSimStatus.Undetermined))
  }

  // ── 3. the messages ───────────────────────────────────────────────────────────────────────────

  private fun shutdownNote(): String =
    iosSimulatorSkipNote(
      SHUTDOWN_UDID,
      requireNotNull(iosSimulatorUnreachable(SHUTDOWN_UDID, IosSimStatus.Known("Shutdown"))),
    )

  @Test fun `the skip note names the simulator, the state and the way to include it`() {
    val note = shutdownNote()
    assertTrue("the note must name the simulator", note.contains(SHUTDOWN_UDID))
    assertTrue("the note must name the state", note.contains("it is Shutdown, not Booted"))
    assertTrue("the note must name the remedy", note.contains("xcrun simctl boot $SHUTDOWN_UDID"))
    assertFalse("a note is a single line — the IDE's extraction is line-scoped", note.contains('\n'))
  }

  @Test fun `the skip note never claims the reload ran somewhere else`() {
    // The same note is emitted when every simulator is skipped (the loop reports per simulator and only
    // then decides), so any claim about the other simulators would be false in exactly the failing run.
    val note = shutdownNote()
    assertFalse("it must not assert what happened elsewhere: $note", note.contains("The reload ran on"))
    assertFalse(note.contains("booted simulator(s) you selected"))
  }

  @Test fun `the skip note rides the diagnostic-note channel and can never be picked as a failure reason`() {
    // The task emits `IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(...)`; `resolveIosGradleFailureReason`
    // excludes every line containing `hotswan-ios: note` and picks the first remaining line, so a skip note
    // without the head would displace the real cause of a `--continue` sibling leg.
    val line = IOS_DIAGNOSTIC_NOTE_HEAD + shutdownNote()
    assertTrue(line.startsWith("hotswan-ios: note "))
    for (head in listOf(
      "hotswan-ios: delivered",
      "hotswan-ios: reloaded",
      "hotswan-ios: delivery NOT consumed",
      "hotswan-ios: instant reload unavailable",
    )) {
      assertFalse("the skip note must not carry the `$head` machine head", line.contains(head))
    }
  }

  @Test fun `all simulators unreachable is a FAILURE that names each one and the state it is in`() {
    val message = iosNoReachableSimulatorMessage(
      linkedMapOf(
        SHUTDOWN_UDID to "it is Shutdown, not Booted",
        "DEAD-BEEF" to "no simulator with this UDID exists any more (deleted, or a stale selection)",
      ),
      "com.example.app.ios",
    )
    assertTrue(message.startsWith("hotswan-ios: "))
    assertTrue("both simulators must be named", message.contains(SHUTDOWN_UDID) && message.contains("DEAD-BEEF"))
    assertTrue("each state must be named", message.contains("it is Shutdown, not Booted"))
    assertTrue("the count must be stated", message.contains("2 selected simulator(s)"))
    assertTrue("the bundle id points at WHICH app to launch", message.contains("com.example.app.ios"))
    assertTrue("the remedy must be a runnable command", message.contains("xcrun simctl boot <udid>"))
    assertFalse("must be a single line", message.contains('\n'))
  }

  @Test fun `the all-unreachable failure is pickable as THE failure reason`() {
    // Unlike the skip note, this is the real failure and must not be excluded. It must also not collide
    // with any success or fallback head, or the IDE would fold a total failure into a green.
    val message = iosNoReachableSimulatorMessage(
      linkedMapOf(SHUTDOWN_UDID to "it is Shutdown, not Booted"),
      "com.x.app",
    )
    for (excluded in listOf(
      "hotswan-ios: note",
      "hotswan-ios: delivered",
      "hotswan-ios: reloaded",
      "hotswan-ios: delivery NOT consumed",
      "hotswan-ios: instant reload unavailable",
      "hotswan-ios: instant reload rejected",
      "hotswan-ios: instant reload not applicable",
      "hotswan-ios: the app declined",
      "hotswan-ios: markers=",
    )) {
      assertFalse(
        "the all-unreachable failure must not match `$excluded` — it would be excluded from failure-reason " +
          "picking (or folded into a success) and the user would see a bare Gradle stack trace instead",
        message.contains(excluded),
      )
    }
  }

  // ── 4. the loop contract, pinned structurally against the task source ─────────────────────────

  @Test fun `the delivery loop skips rather than throws, and fails only when nothing was reached`() {
    val code = taskSource().readText()
    // The one call that turns per-simulator skips into the leg's verdict: a reload that already succeeded
    // elsewhere must not be undone by a simulator that was never running.
    assertTrue(
      "the loop must count REACHED simulators and fail only when the count is zero",
      code.contains("if (reached == 0) {") && code.contains("iosNoReachableSimulatorMessage(unavailable, bundleValue)"),
    )
    assertTrue(
      "the skip note must be emitted at `logger.quiet` — the only level that survives the IDE's `-q`",
      code.contains("logger.quiet(IOS_DIAGNOSTIC_NOTE_HEAD + iosSimulatorSkipNote(sim, skipped))"),
    )
    // The state query must stay on the failure path: asking `simctl list` before every delivery would add a
    // process spawn to every reload, for a question that only matters once a lookup has failed.
    val deliverAt = code.indexOf("private fun deliverToSimulator(")
    val guardAt = code.indexOf("iosSimulatorUnreachable(udidValue, simulatorStatus(udidValue))", deliverAt)
    val lookupAt = code.indexOf("\"get_app_container\"", deliverAt)
    assertTrue("the unreachable check must exist inside deliverToSimulator", guardAt > deliverAt)
    assertTrue(
      "the state must be queried only AFTER a container lookup has already failed",
      lookupAt in (deliverAt + 1) until guardAt,
    )
  }

  /** The task source, found by walking up from `user.dir`, as in `HotReloadIosSignalContractTest`. */
  private fun taskSource(): File {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
