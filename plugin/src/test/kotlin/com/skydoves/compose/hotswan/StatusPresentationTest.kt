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

/**
 * Pins [statusPresentation], the tool window's top-bar status label.
 *
 * A red bold `"ERROR"` for failures that are routine and recoverable (for example
 * `hotReload: connected to 127.0.0.1:8641 but the app closed the connection without replying`) reads
 * as *something is badly wrong* when the honest reading is *your app isn't up right now*. The failure
 * keeps its red line in the log; the status label must not shout.
 */
class StatusPresentationTest {

  private fun textFor(state: ReloadState, warming: Boolean = false, connected: Boolean = true) =
    statusPresentation(state, isWarmingUp = warming, isDeviceConnected = connected).text

  /**
   * ERROR must be indistinguishable from WATCHING, in text and in tone, across every combination of
   * the other two inputs. Asserting only `!= "ERROR"` would pass for a renamed banner.
   */
  @Test fun `ERROR is rendered exactly as WATCHING, for every input combination`() {
    for (warming in listOf(false, true)) {
      for (connected in listOf(false, true)) {
        val error = statusPresentation(ReloadState.ERROR, warming, connected)
        val watching = statusPresentation(ReloadState.WATCHING, warming, connected)
        assertEquals("warming=$warming connected=$connected", watching, error)
      }
    }
  }

  /** No status line, in any state, may carry the word. */
  @Test fun `no state produces an ERROR banner`() {
    for (state in ReloadState.entries) {
      for (warming in listOf(false, true)) {
        for (connected in listOf(false, true)) {
          val p = statusPresentation(state, warming, connected)
          assertFalse(
            "state=$state warming=$warming connected=$connected produced '${p.text}'",
            p.text.contains("ERROR", ignoreCase = true) || p.text.contains("FAIL", ignoreCase = true),
          )
        }
      }
    }
  }

  /**
   * The common failure: the app is not running, so the reload fails and the state goes ERROR. The
   * label must then state the remedy, not a diagnosis.
   */
  @Test fun `a failure with the app not running tells the user to run the app`() {
    assertEquals("READY, Please run your app", textFor(ReloadState.ERROR, connected = false))
  }

  /** With the app up, a failed reload leaves the label on the ordinary watching line. */
  @Test fun `a failure with the app running stays on WATCHING`() {
    assertEquals("WATCHING", textFor(ReloadState.ERROR, connected = true))
    assertEquals(StatusTone.WATCHING, statusPresentation(ReloadState.ERROR, false, true).tone)
  }

  /** Warming wins over both, in ERROR exactly as in WATCHING. */
  @Test fun `warming up is reported while warming, error or not`() {
    assertEquals("WARMING UP...", textFor(ReloadState.ERROR, warming = true, connected = true))
    assertEquals("WARMING UP...", textFor(ReloadState.WATCHING, warming = true, connected = false))
  }

  /**
   * The progress states keep their own words. They tell the user what they are waiting on, and
   * `PREPARING` / `COMPILING` stay distinct on purpose: they are the two slowest steps of a first
   * reload.
   */
  @Test fun `the progress states keep their own words and colours`() {
    assertEquals("IDLE", textFor(ReloadState.IDLE))
    assertEquals("PREPARING...", textFor(ReloadState.PREPARING))
    assertEquals("COMPILING...", textFor(ReloadState.COMPILING))
    assertEquals("HOT RELOADING...", textFor(ReloadState.RELOADING))
    assertEquals(StatusTone.IDLE, statusPresentation(ReloadState.IDLE, false, true).tone)
    assertEquals(StatusTone.PREPARING, statusPresentation(ReloadState.PREPARING, false, true).tone)
    assertEquals(StatusTone.RELOADING, statusPresentation(ReloadState.RELOADING, false, true).tone)
  }

  /**
   * A progress state must not be reachable from the watching family, or the label would claim work is
   * happening when none is. Guards the shared-branch merge from being widened by accident.
   */
  @Test fun `the watching family never claims a reload is in progress`() {
    for (state in listOf(ReloadState.WATCHING, ReloadState.ERROR)) {
      for (connected in listOf(false, true)) {
        val tone = statusPresentation(state, false, connected).tone
        assertTrue(
          "state=$state connected=$connected leaked tone=$tone",
          tone == StatusTone.WATCHING || tone == StatusTone.PENDING,
        )
      }
    }
  }

  /**
   * The wiring, not the function. Every `ReloadState` must route through [statusPresentation]; a
   * second `when (state)` building a label somewhere else in the tool window would silently reintroduce
   * the banner. Reads the source because the label itself is Swing and not constructible here.
   */
  @Test fun `the tool window derives its status label only from statusPresentation`() {
    val source = toolWindowSource()
    assertTrue(
      "statusPresentation is not the source of the label any more",
      source.contains("statusPresentation(state,"),
    )
    val banner = Regex("""ReloadState\.ERROR\s*->\s*"[^"]*"""").find(source)
    assertEquals("a state->text branch for ERROR came back: ${banner?.value}", null, banner)
  }

  private fun toolWindowSource(): String {
    val file = sequenceOf(
      "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanToolWindow.kt",
      "src/main/kotlin/com/skydoves/compose/hotswan/HotSwanToolWindow.kt",
    ).map { java.io.File(it) }.firstOrNull { it.isFile }
    // Guard the guard: a scan that read nothing must fail loudly, not pass vacuously.
    requireNotNull(file) { "HotSwanToolWindow.kt not found from ${java.io.File(".").absolutePath}" }
    return file.readText()
  }
}
