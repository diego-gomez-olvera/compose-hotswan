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
 * **A reload whose composition threw must not read as a clean green.**
 *
 * The device's `Ok` is written before its recompose is even posted to the main thread, so the applied
 * marker's `reloadedCount=N` reports the ClassTable, never the screen. The one case where that gap is an
 * outright lie is a composition that threw while re-composing the swapped classes: Compose catches it
 * (its live-edit boundary), drops the composition, and leaves the pre-reload UI on screen, with only a
 * `ComposeInternal` line in logcat as a trace.
 *
 * The Gradle task makes a second, post-settle round-trip and prints one of three lines. These tests pin
 * what the IDE does with each, and the asymmetry is the whole design:
 *
 *  - `not-rendered` ⇒ amber via the existing `partial:` channel, `ok` stays **true** (the classes
 *    really were applied, and flipping `ok` would also stop `HotSwanService` re-anchoring the
 *    literal fast path's baseline);
 *  - `rendered` ⇒ informational, changes nothing;
 *  - `render-unconfirmed` ⇒ informational, changes nothing. **This is the plus-only guarantee**: an old
 *    runtime, a backgrounded app, or a timeout produces this line, and it must leave the reload's
 *    outcome exactly as it would be without this feature.
 */
class NotRenderedSignalTest {

  private val capability = HotReloadOutcomeMarkers.CAPABILITY

  private val notRenderedLine =
    "hotReload: not-rendered — the class(es) were applied but the app's composition THREW while " +
      "re-composing them: java.lang.ClassCastException — Fn1 cannot be cast. Your edit did NOT reach " +
      "the screen; the app is showing the pre-reload UI (or a blank one). Check " +
      "`adb logcat -s ComposeInternal:E`."

  private val renderedLine =
    "hotReload: rendered — the app re-composed and its composition settled in 232ms with 0 caught error(s)"

  private val unconfirmedLine =
    "hotReload: render-unconfirmed — the app did not report what its composition did with this " +
      "reload (an older HotSwan runtime, a backgrounded or frozen app, or a newer reload overtook " +
      "this one), so whether your edit reached the screen is UNKNOWN"

  // ── parseReloadSignals ────────────────────────────────────────────────────────────────────

  @Test fun `the not-rendered marker is collected, cause intact`() {
    val signals = parseReloadSignals("$capability\nhotReload: applied — reloadedCount=9\n$notRenderedLine\n")
    assertEquals(1, signals.notRendered.size)
    assertTrue(signals.notRendered[0], signals.notRendered[0].contains("java.lang.ClassCastException"))
    assertTrue(signals.notRendered[0], signals.notRendered[0].contains("did NOT reach the screen"))
  }

  @Test fun `both legs' composition failures are collected under --continue`() {
    val out = buildString {
      appendLine(capability)
      appendLine("hotReload: applied — reloadedCount=2")
      appendLine("hotReload: not-rendered — … THREW …: java.lang.IllegalStateException — A.")
      appendLine("hotReload: applied — reloadedCount=3")
      appendLine("hotReload: not-rendered — … THREW …: java.lang.NullPointerException — B.")
    }
    assertEquals(2, parseReloadSignals(out).notRendered.size)
  }

  @Test fun `the CLEAN and UNPROVEN lines are NOT parsed as not-rendered`() {
    for (line in listOf(renderedLine, unconfirmedLine)) {
      val signals = parseReloadSignals("$capability\nhotReload: applied — reloadedCount=9\n$line\n")
      assertTrue("`$line` must not register as a composition failure", signals.notRendered.isEmpty())
    }
  }

  @Test fun `not-rendered is NOT an outcome marker on its own — it never weakens the strict rule`() {
    // `anyMarker` licenses the "exit 0 + no marker ⇒ not green" rule. `not-rendered` is only ever
    // printed on the applied branch, so counting it could only ever mask a genuinely silent push.
    val signals = parseReloadSignals("$capability\n$notRenderedLine\n")
    assertFalse("a lone not-rendered must not satisfy anyMarker", signals.anyMarker)
  }

  // ── parseReloadOutcome ────────────────────────────────────────────────────────────────────

  @Test fun `applied WITH a thrown composition stays ok and keeps its count, but is painted partial`() {
    val out = "$capability\nhotReload: applied — reloadedCount=9\n$notRenderedLine\n"
    val result = parseReloadOutcome(out, 0)
    assertTrue("the classes really were applied — flipping ok would misreport it", result.ok)
    assertEquals(9, result.reloadedCount)
    assertTrue(result.message, result.message.startsWith("reloaded (9 class(es)) — partial: "))
    assertTrue(result.message, result.message.contains("composition THREW"))
    assertTrue(result.message, result.message.contains("NOT on screen"))
    assertTrue(result.message, result.message.contains("java.lang.ClassCastException"))
    // The amber path: `ReloadOutcome.health` keys on "partial" being in the message.
    assertTrue("must classify as partial_reinstall (amber), not green", result.message.contains("partial"))
  }

  @Test fun `THE POINT — the same reload reads GREEN today and AMBER once the app answers`() {
    // One variable: whether the post-settle round-trip found a caught throwable. Without it, every
    // success would be a receipt for "I wrote the map".
    val applied = "$capability\nhotReload: applied — reloadedCount=9\n"
    val silent = parseReloadOutcome(applied, 0)
    val threw = parseReloadOutcome(applied + notRenderedLine + "\n", 0)
    assertEquals("reloaded (9 class(es))", silent.message)
    assertTrue(silent.ok)
    assertTrue(threw.ok)
    assertFalse("the composition failure must change what the user is told", threw.message == silent.message)
    assertTrue(threw.message.contains("NOT on screen"))
  }

  @Test fun `a composition failure alongside a server-side partial and a refusal keeps ALL notes`() {
    val out = buildString {
      appendLine(capability)
      appendLine("hotReload: partial — reinstall for: a/R\$string")
      appendLine("hotReload: withheld — 1 source file(s) … : A.kt (1 class(es) — x)")
      appendLine("hotReload: applied — reloadedCount=4")
      appendLine(notRenderedLine)
    }
    val message = parseReloadOutcome(out, 0).message
    assertTrue(message, message.contains("reinstall for: a/R\$string"))
    assertTrue(message, message.contains("WITHHELD class(es)"))
    assertTrue(message, message.contains("composition THREW"))
  }

  // ── the plus-only guarantee ───────────────────────────────────────────────────────────────

  @Test fun `the RENDERED and UNCONFIRMED lines are NEUTRAL — they change no outcome, on any shape`() {
    // The plus-only argument, made executable. An app that cannot answer (an older runtime, a
    // backgrounded process, a timeout) prints `render-unconfirmed`, and a healthy app prints `rendered`;
    // neither may move ok, the count, or the message on any outcome shape, or this feature would
    // introduce a false red on the exact projects it cannot see into.
    val shapes = listOf(
      "$capability\nhotReload: applied — reloadedCount=7\n",
      "$capability\nhotReload: applied — reloadedCount=0\n",
      "$capability\nhotReload: no-classes — nothing here\n",
      "$capability\nhotReload: nothing-applied — reinstall for: A\n",
      "$capability\nhotReload: partial — reinstall for: A\nhotReload: applied — reloadedCount=2\n",
      "$capability\nhotReload: unrecognized server response: {\"x\":1}\n",
      "$capability\n",
    )
    for (extra in listOf(renderedLine, unconfirmedLine)) {
      for (out in shapes) {
        val without = parseReloadOutcome(out, 0)
        val with = parseReloadOutcome(out + extra + "\n", 0)
        assertEquals("`$extra` must not change ok for:\n$out", without.ok, with.ok)
        assertEquals("`$extra` must not change the count for:\n$out", without.reloadedCount, with.reloadedCount)
        assertEquals("`$extra` must not change the message for:\n$out", without.message, with.message)
      }
      // …including on a failed build, where the reason text is derived from the output.
      val failed = "$capability\nExecution failed for task ':app:hotReloadDebug'\n"
      assertEquals(
        "`$extra` must not change a failure's message",
        parseReloadOutcome(failed, 1).message,
        parseReloadOutcome(failed + extra + "\n", 1).message,
      )
    }
  }

  @Test fun `an old Gradle plugin that never prints the line behaves exactly as before`() {
    // A newer IDE with an older Gradle plugin is the common skew (the Gradle plugin is project-pinned).
    // No capability bump was taken for this marker precisely so that path is untouched.
    val legacy = "hotReload: applied — reloadedCount=7\n"
    val result = parseReloadOutcome(legacy, 0)
    assertTrue(result.ok)
    assertEquals(7, result.reloadedCount)
    assertEquals("reloaded (7 class(es))", result.message)
    assertTrue(parseReloadSignals(legacy).notRendered.isEmpty())
  }

  @Test fun `the marker head survives a mangled em-dash separator`() {
    // The IDE anchors on the ASCII head because Gradle's stdout charset can mangle U+2014.
    // Every spelling the parser knows must still recover the message.
    for (sep in listOf("—", "-", "?", "�", "â€”")) {
      val line = "hotReload: not-rendered $sep the app's composition THREW: java.lang.Error."
      val signals = parseReloadSignals("$capability\nhotReload: applied — reloadedCount=1\n$line\n")
      assertEquals("separator `$sep` must still parse", 1, signals.notRendered.size)
      assertTrue(
        signals.notRendered[0],
        signals.notRendered[0].startsWith("the app's composition THREW"),
      )
    }
  }

  @Test fun `the head is distinct from every other marker head`() {
    // `nothing-applied` and `not-rendered` share a prefix up to `not`; a head that was a prefix of
    // another would silently double-count.
    val heads = listOf(
      HotReloadOutcomeMarkers.APPLIED_HEAD,
      HotReloadOutcomeMarkers.NOTHING_APPLIED_HEAD,
      HotReloadOutcomeMarkers.PARTIAL_HEAD,
      HotReloadOutcomeMarkers.NO_CLASSES_HEAD,
      HotReloadOutcomeMarkers.WITHHELD_HEAD,
      HotReloadOutcomeMarkers.DELIVERING_HEAD,
      HotReloadOutcomeMarkers.NOT_RENDERED_HEAD,
      HotReloadOutcomeMarkers.NOTE_HEAD,
    )
    assertEquals("marker heads must be unique", heads.size, heads.toSet().size)
    for (a in heads) {
      for (b in heads) {
        if (a === b) continue
        assertFalse("`$a` must not be a prefix of `$b`", b.startsWith(a))
      }
    }
    assertEquals("hotReload: not-rendered", HotReloadOutcomeMarkers.NOT_RENDERED_HEAD)
    assertTrue(HotReloadOutcomeMarkers.NOT_RENDERED.startsWith(HotReloadOutcomeMarkers.NOT_RENDERED_HEAD))
  }

  /**
   * The Gradle plugin's note line (a module whose changes cannot reach the reload) is shown, amber, and never a
   * verdict: an applied reload stays applied, and a note alone is no outcome.
   */
  @Test fun `a note line is echoed in amber and never changes the verdict`() {
    val note = "hotReload: note — some modules' changes cannot reach a reload through :app:hotswanApplicationIds, " +
      "so edits in them may not appear: Could not resolve project :lib."
    assertEquals("hotReload: note", HotReloadOutcomeMarkers.NOTE_HEAD)
    assertTrue(shouldEchoGradleLine(note))
    assertEquals(LogColor.WARN, classifyLogColor(note))
    val capability = HotReloadOutcomeMarkers.CAPABILITY
    val applied = parseReloadSignals("$capability\n$note\nhotReload: applied — reloadedCount=1\n")
    val alone = parseReloadSignals("$capability\n$note\n")
    assertEquals(parseReloadSignals("$capability\nhotReload: applied — reloadedCount=1\n"), applied)
    assertEquals(parseReloadSignals("$capability\n"), alone)
  }
}
