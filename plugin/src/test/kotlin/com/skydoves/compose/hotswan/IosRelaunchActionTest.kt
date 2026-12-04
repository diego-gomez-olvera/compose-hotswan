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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The relaunch remedy the product names, backed by an action.
 *
 * `iosContainmentPressureSuffix` ends *"relaunch to reset it"*; a relaunch is also the only thing that
 * re-arms the delta tier after a full leg latches `delta-superseded` for the process's life. A settings
 * checkbox is not where someone reading a log line goes, so the relaunch needs its own action.
 *
 * These pin the message (every arm names what happened and where to go next) and the two wiring facts no
 * unit test can see: that the action is registered, and that the relaunch carries the user's current
 * toggles rather than defaults.
 */
class IosRelaunchActionTest {

  @Test
  fun `nothing selected is named as nothing selected, not as a failure`() {
    val note = iosRelaunchActionNote(udid = null, bundleId = "", relaunched = false)
    assertTrue("must say there is no iOS target; got: $note", note.contains("no iOS simulator is selected"))
    assertFalse("…and must not read as a broken relaunch; got: $note", note.contains("did not succeed"))
  }

  @Test
  fun `an unresolvable bundle id sends the user to Settings, not to the simulator`() {
    val note = iosRelaunchActionNote(udid = UDID, bundleId = "", relaunched = false)
    assertTrue("names the udid; got: $note", note.contains(UDID))
    assertTrue("names the remedy that actually helps; got: $note", note.contains("Settings"))
  }

  @Test
  fun `a successful relaunch says what it bought`() {
    // The whole reason a user clicks this: not "an app restarted" but "the delta tier is available
    // again". A note that omits it leaves the button looking cosmetic.
    val note = iosRelaunchActionNote(UDID, "com.example.app", relaunched = true)
    assertTrue("names the app; got: $note", note.contains("com.example.app"))
    assertTrue("names the delta re-arm; got: $note", note.contains("delta-superseded"))
    assertTrue("…and the containment budget reset; got: $note", note.contains("containment budget"))
  }

  @Test
  fun `a failed launch is distinguished from having nothing to launch`() {
    val note = iosRelaunchActionNote(UDID, "com.example.app", relaunched = false)
    assertTrue("names the failing step; got: $note", note.contains("simctl launch"))
    assertFalse(
      "must NOT be confused with the nothing-selected arm — they send the user to opposite places",
      note.contains("no iOS simulator is selected"),
    )
  }

  @Test
  fun `the action is registered, or it exists and nobody can reach it`() {
    val xml = sourceOf("src/main/resources/META-INF/plugin.xml")
    assertTrue("the action class must be registered", xml.contains("com.skydoves.compose.hotswan.IosRelaunchAction"))
    assertTrue("…and placed in a menu the user can actually find", xml.contains("""group-id="ToolsMenu""""))
  }

  @Test
  fun `the relaunch carries the user's CURRENT toggles, never defaults`() {
    // The plan builder sets DIAG and native-blocks as launch environment, so a "relaunch" that passed
    // literals would silently turn off diagnostics the user had switched on: a button that changes
    // settings nobody touched. No unit test can see the argument list, so it is pinned at the source.
    val code = sourceOf("src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt")
    val at = code.indexOf("fun relaunchIosApp()")
    assertTrue("relaunchIosApp was not found", at > 0)
    val body = code.substring(at, minOf(code.length, at + 1400))
    assertTrue(
      "the plan must be built from the stored settings:\n$body",
      body.contains("settings.iosDiagnosticsLogging") && body.contains("settings.iosNativeBlocks"),
    )
    assertEquals(
      "…and never from literals — `false, false` here silently disables the user's diagnostics",
      0,
      Regex("""buildIosDiagRelaunchPlan\([^)]*\b(true|false)\b""").findAll(body).count(),
    )
  }

  @Test
  fun `the Boot arms distinguish already-booted from a failed boot`() {
    assertTrue(iosBootActionNote(null, wasBooted = false, booted = false).contains("no iOS simulator is selected"))
    assertTrue(
      "an already-booted device needs no action, and must not read as a failure",
      iosBootActionNote(UDID, wasBooted = true, booted = true).contains("already booted"),
    )
    assertTrue(iosBootActionNote(UDID, wasBooted = false, booted = true).contains("Booted iOS simulator"))
    val failed = iosBootActionNote(UDID, wasBooted = false, booted = false)
    assertTrue("a real failure must name where the reason lives; got: $failed", failed.contains("Xcode"))
    assertFalse("…and must not claim it booted; got: $failed", failed.contains("Booted iOS simulator $UDID."))
  }

  @Test
  fun `the boot verdict is read back, never taken from the exit code`() {
    // `simctl boot` on an already-booted device exits non-zero ("Unable to boot device in current state:
    // Booted"), so an exit-code verdict reports a failure for the one case needing no action at all.
    val code = sourceOf("src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt")
    val at = code.indexOf("fun bootIosSimulator()")
    assertTrue("bootIosSimulator was not found", at > 0)
    val body = code.substring(at, minOf(code.length, at + 900))
    // Pinned on the verdict argument, not on the file merely mentioning `listBootedSimulators`: the
    // helper's own definition keeps that string present even if the call stops reading the list back,
    // so a pin on the mention could never go red.
    val call = body.substringAfter("iosBootActionNote(", "")
    assertTrue("the note call was not found:\n$body", call.isNotEmpty())
    assertTrue(
      "the `booted` verdict must be READ BACK from the booted list, not inferred:\n$call",
      // A fixed window, not `substringBefore(")")`: the first `)` belongs to `isBooted()` itself, so
      // paren-matching would cut the very token being looked for.
      call.take(200).contains("isBooted()"),
    )
    assertTrue("the Boot action must be registered", sourceOf("src/main/resources/META-INF/plugin.xml").contains("IosBootAction"))
  }

  private fun sourceOf(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var f: File? = null
    while (dir != null && f == null) {
      f = File(dir, relative).takeIf { it.isFile } ?: File(dir, "plugin/$relative").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertTrue("source must be readable: $relative", f != null)
    return f!!.readText()
  }

  private companion object {
    const val UDID: String = "1234ABCD-0000-1111-2222-333344445555"
  }
}
