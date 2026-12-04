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
 * A class the pusher refused must not read as a clean reload (IDE side).
 *
 * The other honesty signals describe what the app received, so none of them can see an edit the
 * pusher dropped before sending: the output can show `applied` with `reloadedCount=7` and a complete
 * device verdict while the screen stays stale. The Gradle task prints a `hotReload: withheld` line
 * naming the source files it refused; these tests pin what the IDE does with it.
 *
 * Design constraint the tests encode: the signal rides the existing `partial` channel (the same
 * treatment as a mixed `nothing-applied`), so `ok` stays true when classes really were applied, the
 * count is preserved, and the outcome is painted amber. No new health state, no new UI path, and no
 * capability bump (an old IDE just echoes the line; a new IDE against an old plugin never sees it).
 */
class WithheldSignalTest {

  private val capability = HotReloadOutcomeMarkers.CAPABILITY

  private val withheldLine =
    "hotReload: withheld — 1 source file(s) had class(es) this push did NOT send, so those edits are " +
      "NOT live on the device: HomeScreen.kt (4 class(es) — -Dhotswan.only filtered it out)"

  private val deliveringLine =
    "hotReload: delivering — 12 class(es) from 3 source file(s): HomeScreen.kt, HomeCard.kt, " +
      "Theme.kt [57 class(es) already live in this app, not re-sent]"

  // ── parseReloadSignals ──────────────────────────────────────────────────────────────────────────

  @Test fun `the withheld marker is collected, message intact`() {
    val signals = parseReloadSignals("$capability\n$withheldLine\nhotReload: applied — reloadedCount=7\n")
    assertEquals(1, signals.withheld.size)
    assertTrue(signals.withheld[0], signals.withheld[0].startsWith("1 source file(s) had class(es)"))
    assertTrue(signals.withheld[0].contains("HomeScreen.kt (4 class(es)"))
  }

  @Test fun `both legs' refusals are collected under --continue, never only the first`() {
    val out = buildString {
      appendLine(capability)
      appendLine("hotReload: withheld — 1 source file(s) … : A.kt (1 class(es) — x)")
      appendLine("hotReload: applied — reloadedCount=2")
      appendLine("hotReload: withheld — 1 source file(s) … : B.kt (1 class(es) — y)")
      appendLine("hotReload: applied — reloadedCount=3")
    }
    assertEquals(2, parseReloadSignals(out).withheld.size)
  }

  @Test fun `no withheld line means an empty list — the default path is untouched`() {
    val out = "$capability\nhotReload: applied — reloadedCount=7\n"
    assertTrue(parseReloadSignals(out).withheld.isEmpty())
    assertEquals("reloaded (7 class(es))", parseReloadOutcome(out, 0).message)
  }

  // ── parseReloadOutcome ──────────────────────────────────────────────────────────────────────────

  @Test fun `applied WITH a refusal stays ok and keeps its count, but is painted partial`() {
    val out = "$capability\n$deliveringLine\n$withheldLine\nhotReload: applied — reloadedCount=7\n"
    val result = parseReloadOutcome(out, 0)
    assertTrue("classes really were applied — inverting ok would break the literal fast path", result.ok)
    assertEquals(7, result.reloadedCount)
    assertTrue(result.message, result.message.startsWith("reloaded (7 class(es)) — partial: "))
    assertTrue(result.message, result.message.contains("WITHHELD class(es) it meant to send"))
    assertTrue(result.message, result.message.contains("HomeScreen.kt"))
  }

  @Test fun `THE HOLE — a push that withheld EVERYTHING must not read as a benign comment-only edit`() {
    // The Gradle side emits `no-classes` for both "this leg had nothing to push" and "-Dhotswan.only
    // refused every class I had to push". The first is green by design (a comment-only edit); the
    // second is an edit that never left the machine.
    val benign = "$capability\nhotReload: no-classes — no .class files under /x\n"
    assertTrue("a genuinely empty leg must stay green", parseReloadOutcome(benign, 0).ok)

    val refused = "$capability\nhotReload: no-classes — no .class files under /x\n$withheldLine\n"
    val result = parseReloadOutcome(refused, 0)
    assertFalse("an all-withheld push is NOT a clean reload", result.ok)
    assertTrue(result.nothingApplied)
    assertEquals(0, result.reloadedCount)
    assertTrue(result.message, result.message.contains("HomeScreen.kt"))
  }

  @Test fun `a refusal alongside a server-side partial keeps BOTH notes`() {
    val out = buildString {
      appendLine(capability)
      appendLine("hotReload: partial — reinstall for: a/R\$string")
      appendLine(withheldLine)
      appendLine("hotReload: applied — reloadedCount=4")
    }
    val message = parseReloadOutcome(out, 0).message
    assertTrue(message, message.contains("reinstall for: a/R\$string"))
    assertTrue(message, message.contains("WITHHELD class(es)"))
  }

  // ── the informational `delivering` line ─────────────────────────────────────────────────────────

  @Test fun `the delivering line is NEUTRAL — it changes no outcome, on any shape`() {
    // It is the client-side complement of `device-verdict`: informational, echoed to the tool window
    // by the `startsWith("hotReload")` filter, and deliberately unparsed. If it ever perturbed an
    // outcome it would be a new false signal on every single push.
    val shapes = listOf(
      "$capability\nhotReload: applied — reloadedCount=7\n",
      "$capability\nhotReload: no-classes — nothing here\n",
      "$capability\nhotReload: nothing-applied — reinstall for: A\n",
      "$capability\nhotReload: partial — reinstall for: A\nhotReload: applied — reloadedCount=2\n",
    )
    for (out in shapes) {
      val without = parseReloadOutcome(out, 0)
      val with = parseReloadOutcome(out.replace(capability, "$capability\n$deliveringLine"), 0)
      assertEquals("delivering must not change ok for:\n$out", without.ok, with.ok)
      assertEquals("delivering must not change the count for:\n$out", without.reloadedCount, with.reloadedCount)
      assertEquals("delivering must not change the message for:\n$out", without.message, with.message)
    }
  }

  @Test fun `neither new line is mistaken for a marker head, and neither counts as one`() {
    val heads = listOf(
      HotReloadOutcomeMarkers.APPLIED_HEAD,
      HotReloadOutcomeMarkers.NOTHING_APPLIED_HEAD,
      HotReloadOutcomeMarkers.PARTIAL_HEAD,
      HotReloadOutcomeMarkers.NO_CLASSES_HEAD,
      HotReloadOutcomeMarkers.UNRECOGNIZED,
      HotReloadOutcomeMarkers.CAPABILITY_PREFIX,
    )
    for (line in listOf(deliveringLine, withheldLine)) {
      for (head in heads) {
        assertFalse("`$line` must not contain the parsed head `$head`", line.contains(head))
      }
    }
    // …and a `withheld` line alone must not satisfy the strict "exit 0 + no marker" rule: if it did,
    // a push whose only output was a refusal would be reported green with 0 classes.
    val signals = parseReloadSignals("$capability\n$deliveringLine\n$withheldLine\n")
    assertFalse("neither new line is an outcome marker", signals.anyMarker)
    assertFalse(parseReloadOutcome("$capability\n$deliveringLine\n$withheldLine\n", 0).ok)
  }

  @Test fun `the ASCII head anchoring survives a mangled em-dash, like every other marker`() {
    // If the Gradle JVM cannot encode U+2014 it writes `?`. The refusal must still be found, or a
    // charset accident would silently hide it.
    val mangled = withheldLine.replace("—", "?")
    val signals = parseReloadSignals("$capability\n$mangled\nhotReload: applied — reloadedCount=7\n")
    assertEquals(1, signals.withheld.size)
    assertTrue(signals.withheld[0], signals.withheld[0].contains("HomeScreen.kt"))
  }
}
