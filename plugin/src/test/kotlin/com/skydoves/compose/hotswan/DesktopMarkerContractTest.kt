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
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * The producer/consumer marker contract: the bytes `HotReloadTask` prints are the only channel this
 * IDE has for deciding whether a reload worked.
 *
 *  - Every constant is asserted against a hardcoded string, em dash and trailing space included.
 *    Fixtures built from the constants under test would let a rename keep every test green while
 *    re-opening the false-green hole. The expectations use the literal U+2014 character, so a
 *    source-file re-encoding cannot quietly change them.
 *  - Every marker contains U+2014, so reading the process output with a non-UTF-8 platform default
 *    charset would unmatch every marker and, under the "no marker means not green" rule, fail every
 *    reload. The output is read as explicit UTF-8, and matching anchors on each marker's ASCII head.
 *  - `extractGradleFailureBody` takes the first failure block, so under `--continue` a second
 *    failing leg must still be named.
 */
class DesktopMarkerContractTest {

  // ── every constant against a hardcoded literal ───────────────────────────────────────

  @Test fun `the outcome markers are EXACTLY the strings the Gradle task prints`() {
    // `HotReloadTask.HotReloadMarkers` (in :interpreter-compiler-gradle, which :plugin cannot depend on)
    // emits `hotReload: applied`, `nothing-applied`, `partial` and `no-classes`, each followed by a
    // space, U+2014, a space and its payload (`reloadedCount=$n` for applied), plus
    // "hotReload: unrecognized server response: $response".
    assertEquals("hotReload: applied — reloadedCount=", HotReloadOutcomeMarkers.APPLIED)
    assertEquals("hotReload: nothing-applied — ", HotReloadOutcomeMarkers.NOTHING_APPLIED)
    assertEquals("hotReload: partial — ", HotReloadOutcomeMarkers.PARTIAL)
    assertEquals("hotReload: no-classes — ", HotReloadOutcomeMarkers.NO_CLASSES)
    assertEquals("hotReload: unrecognized server response: ", HotReloadOutcomeMarkers.UNRECOGNIZED)
    assertEquals("Execution failed for task '", HotReloadOutcomeMarkers.EXECUTION_FAILED)
  }

  @Test fun `the capability token is exactly the line the task prints once per execution`() {
    // The capability contract. A drift here silently returns the parser to "old plugin" mode for
    // every project, re-opening the false-green hole.
    assertEquals("hotReload: markers=1", HotReloadOutcomeMarkers.CAPABILITY)
    assertEquals("hotReload: markers=", HotReloadOutcomeMarkers.CAPABILITY_PREFIX)
    assertTrue(HotReloadOutcomeMarkers.CAPABILITY.startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX))
  }

  @Test fun `each ASCII head is the em-dash-free prefix of its full marker`() {
    assertEquals("hotReload: applied", HotReloadOutcomeMarkers.APPLIED_HEAD)
    assertEquals("hotReload: nothing-applied", HotReloadOutcomeMarkers.NOTHING_APPLIED_HEAD)
    assertEquals("hotReload: partial", HotReloadOutcomeMarkers.PARTIAL_HEAD)
    assertEquals("hotReload: no-classes", HotReloadOutcomeMarkers.NO_CLASSES_HEAD)
    for ((head, full) in listOf(
      HotReloadOutcomeMarkers.APPLIED_HEAD to HotReloadOutcomeMarkers.APPLIED,
      HotReloadOutcomeMarkers.NOTHING_APPLIED_HEAD to HotReloadOutcomeMarkers.NOTHING_APPLIED,
      HotReloadOutcomeMarkers.PARTIAL_HEAD to HotReloadOutcomeMarkers.PARTIAL,
      HotReloadOutcomeMarkers.NO_CLASSES_HEAD to HotReloadOutcomeMarkers.NO_CLASSES,
    )) {
      assertTrue("$head must prefix $full", full.startsWith(head))
      assertTrue("a head must be pure ASCII to survive any charset", head.all { it.code < 128 })
    }
  }

  // ── the markers parse even when the em dash did not survive ───────────────────────────

  @Test fun `a mangled em-dash must not unmatch every marker`() {
    // What a non-UTF-8 read (or a Gradle JVM that cannot encode U+2014) leaves behind. Matching on
    // the full constants would read each of these as "no marker at all", a hard red.
    val separators = listOf(
      "—", // the real em-dash (UTF-8, correctly decoded)
      "?", // Gradle's substitution for an un-encodable character
      "�", // a UTF-8 decoder's replacement char for a lone cp1252 0x97
      "â€”", // the UTF-8 bytes of U+2014 read as windows-1252
      "-", // a plain hyphen, if the Gradle-side copy is ever softened
    )
    for (separator in separators) {
      val out = "hotReload: applied $separator reloadedCount=7\n" + HotReloadOutcomeMarkers.CAPABILITY
      val result = parseReloadOutcome(out, 0)
      assertTrue("separator [$separator] must still be a green reload", result.ok)
      assertEquals("separator [$separator] must still yield the count", 7, result.reloadedCount)
    }
  }

  @Test fun `a mangled separator keeps the message text intact (minus the separator)`() {
    for (separator in listOf("—", "?", "�")) {
      val signals = parseReloadSignals("hotReload: nothing-applied $separator reinstall the APK for com.x.R")
      assertEquals(listOf("reinstall the APK for com.x.R"), signals.nothingApplied)
    }
  }

  @Test fun `stripMarkerSeparator never eats message content`() {
    // The `unrecognized` message legitimately starts with punctuation, so a blanket "trim leading
    // punctuation" would corrupt it.
    assertEquals("{\"kind\":\"???\"}", stripMarkerSeparator(" {\"kind\":\"???\"}"))
    assertEquals("/p/build/hotswan-v2", stripMarkerSeparator("  — /p/build/hotswan-v2"))
    assertEquals("", stripMarkerSeparator("   "))
    assertEquals("no class was reloaded", stripMarkerSeparator(" — no class was reloaded"))
  }

  @Test fun `the unrecognized marker's payload survives verbatim`() {
    val signals = parseReloadSignals("hotReload: unrecognized server response: {\"kind\":\"???\"}")
    assertEquals(listOf("{\"kind\":\"???\"}"), signals.unrecognized)
  }

  @Test fun `the gradle output charset is pinned to UTF-8, never the platform default`() {
    // The other half of the charset contract. Falling back to `InputStreamReader(stream)` cannot be
    // caught by a unit test on a UTF-8-default JVM, so the constant itself is the tripwire.
    assertEquals("UTF-8", GRADLE_OUTPUT_CHARSET.name())
  }

  @Test fun `a real process's UTF-8 em-dash decodes end-to-end`() {
    assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
    // Raw UTF-8 bytes for U+2014 (E2 80 94), exactly what Gradle writes.
    val process = ProcessBuilder(
      "/bin/sh", "-c",
      "printf 'hotReload: applied \\342\\200\\224 reloadedCount=4\\nhotReload: markers=1\\n'",
    ).redirectErrorStream(true).start()
    val drained = drainProcessBounded(process, timeoutSeconds = 30L)
    assertFalse(drained.timedOut)
    assertTrue("the em-dash must decode, not mojibake", drained.output.contains("—"))
    assertEquals(4, parseReloadOutcome(drained.output, 0).reloadedCount)
  }

  // ── the second `--continue` failure block is at least named ───────────────────────────

  @Test fun `a second failing leg is named even though only the first block is parsed`() {
    val output = """
      FAILURE: Build completed with 2 failures.

      1: Task failed with an exception.
      -----------
      * What went wrong:
      Execution failed for task ':app:androidApp:hotReloadDebug'.
      > Compilation error. See log for more details
      ==============================================================================

      2: Task failed with an exception.
      -----------
      * What went wrong:
      Execution failed for task ':app:shared:hotswanReloadDesktopMain'.
      > Could not resolve all files for configuration ':app:shared:jvmRuntimeClasspath'.
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue("the first block's cause is still the headline", reason.contains("Compilation error"))
    assertTrue(
      "the second leg's failure must be named too",
      reason.contains(":app:shared:hotswanReloadDesktopMain"),
    )
    assertTrue(reason.contains("more task(s) FAILED"))
  }

  @Test fun `when a server message outranks the blocks, BOTH failing legs are still named`() {
    // `hotReload: failed to talk …` has top priority in resolveGradleFailureReason, so the surfaced
    // headline names no task at all, the case where the note is the only leg information left.
    val output = """
      FAILURE: Build completed with 2 failures.

      * What went wrong:
      Execution failed for task ':app:androidApp:hotReloadDebug'.
      > Compilation error. See log for more details
      ==============================================================================
      * What went wrong:
      Execution failed for task ':app:shared:hotswanReloadDesktopMain'.
      > hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8621 — is the desktop app running?
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotReload: failed to talk"))
    assertTrue(reason.contains(":app:androidApp:hotReloadDebug"))
    assertTrue(reason.contains(":app:shared:hotswanReloadDesktopMain"))
  }

  @Test fun `a single failing leg's reason is byte-for-byte unchanged (no note)`() {
    val output = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details
    """.trimIndent()
    assertEquals(
      "Execution failed for task ':app:compileDebugKotlin'.\n> Compilation error. See log for more details",
      resolveGradleFailureReason(output, 1),
    )
    assertEquals("", otherFailedLegsNoteOrEmpty(output, resolveGradleFailureReason(output, 1)))
  }

  @Test fun `a task already named in the surfaced body is not repeated`() {
    val output = """
      * What went wrong:
      Execution failed for task ':a:hotReloadDebug'.
      > boom
      ==============================================================================
      * What went wrong:
      Execution failed for task ':a:hotReloadDebug'.
      > boom
    """.trimIndent()
    // Same task twice ⇒ `failedTasks` is distinct ⇒ one entry ⇒ no note at all.
    assertEquals("", otherFailedLegsNoteOrEmpty(output, resolveGradleFailureReason(output, 1)))
  }
}
