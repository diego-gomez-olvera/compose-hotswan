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

import com.skydoves.compose.hotswan.LegacySessionTokenVerifier.Verdict
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **A session refusal from Gradle plugin 2.0.0 to 2.2.0 reaches the user as the remedy.**
 *
 * Their wording names a licence and tells the user to start the reload from the IDE, which they already
 * did. The lines are built from [LegacySessionTokenVerifier], the frozen copy of what those versions print.
 */
class LegacyGradleRefusalTest {

  private val refusals = Verdict.entries.filter { it != Verdict.OK }

  private fun refusalLine(verdict: Verdict) =
    LegacySessionTokenVerifier.REFUSAL_HEAD + LegacySessionTokenVerifier.refusal(verdict)

  /** The output of a `./gradlew -q` run whose `HotReloadTask` threw the refusal. */
  private fun refusedOutput(verdict: Verdict, task: String = ":app:hotReloadDebug") = """
    |${HotReloadOutcomeMarkers.CAPABILITY}
    |
    |FAILURE: Build failed with an exception.
    |
    |* What went wrong:
    |Execution failed for task '$task'.
    |> ${refusalLine(verdict)}
    |
    |* Try:
    |> Run with --stacktrace option to get the stack trace.
    |
    |BUILD FAILED in 2s
  """.trimMargin()

  private fun assertRemedyOnly(text: String) {
    assertTrue("the remedy must be shown:\n$text", text.contains(LEGACY_GRADLE_REFUSAL_REMEDY))
    assertFalse("the refusal must not be shown:\n$text", text.contains(LegacySessionTokenVerifier.REFUSAL_HEAD))
    assertFalse("its licence wording must not be shown:\n$text", text.contains("licence"))
  }

  @Test fun `the remedy names the plugin, the first fixed version and what to do next`() {
    assertTrue(LEGACY_GRADLE_REFUSAL_REMEDY.contains("2.0.0 to 2.2.0"))
    assertTrue(LEGACY_GRADLE_REFUSAL_REMEDY.contains("`com.github.skydoves.compose.hotswan.compiler`"))
    assertTrue(LEGACY_GRADLE_REFUSAL_REMEDY.contains("to $FIRST_SESSIONLESS_GRADLE_PLUGIN_VERSION or newer"))
    assertEquals("2.3.0", FIRST_SESSIONLESS_GRADLE_PLUGIN_VERSION)
    assertTrue(LEGACY_GRADLE_REFUSAL_REMEDY.contains("sync Gradle, then run the app once"))
  }

  @Test fun `every legacy refusal becomes the remedy in the reload's failure reason`() {
    for (verdict in refusals) {
      for (ios in listOf(false, true)) {
        val reason = resolveReloadFailureReason(refusedOutput(verdict), exit = 1, iosInvolved = ios)
        assertRemedyOnly(reason)
        assertTrue("the task context stays: $reason", reason.contains("Execution failed for task ':app:hotReloadDebug'."))
      }
    }
  }

  @Test fun `a Desktop leg's refusal is rewritten too`() {
    val reason = resolveReloadFailureReason(refusedOutput(Verdict.EXPIRED, ":app:hotswanReloadJvmMain"), exit = 1)
    assertRemedyOnly(reason)
  }

  @Test fun `the live echo shows the remedy, not the refusal`() {
    // Only the ABSENT wording names HotSwan, so only it passes the echo filter.
    val echoed = mutableListOf<String>()
    readGradleStdout(
      input = ByteArrayInputStream(refusedOutput(Verdict.ABSENT).toByteArray(Charsets.UTF_8)),
      accumulate = {},
      echo = { echoed += it },
      legProgress = ReloadLegProgressReader(reloadLegPlan(listOf(":app:hotReloadDebug"))) { _, _ -> },
    )
    assertEquals(listOf("> $LEGACY_GRADLE_REFUSAL_REMEDY"), echoed)
  }

  @Test fun `the tool-window lines show the remedy, not the refusal`() {
    val lines = selectGradleLinesForToolWindow(refusedOutput(Verdict.ABSENT), buildFailed = true)
    assertEquals(listOf("> $LEGACY_GRADLE_REFUSAL_REMEDY"), lines)
  }

  @Test fun `other refusals and wire markers pass through unchanged`() {
    val versionMismatch = "> hotReload: version-mismatch: REFUSED to deliver. The app on device port 8601 was " +
      "built with HotSwan 2.2.0, and this build compiles with HotSwan 2.3.0."
    val untouched = listOf(
      "hotReload: wrong-app \u2014 REFUSED to deliver: 127.0.0.1:8640 is answered by `com.other`",
      versionMismatch,
      "hotReload: applied \u2014 reloadedCount=3 leg=android",
      "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640",
      "hotReload: dropped 2 class(es) this app process has already refused, unchanged since",
      "[HotSwan v2] reloadable adapters: 12",
      "hotswan-ios: delivered hotswanreloadm2x7q1ab1",
      "> hotReload: refused without a separator is not the line those versions print",
      "",
    )
    for (line in untouched) {
      assertEquals(line, rewriteLegacyGradleRefusal(line))
    }
    val output = """
      |* What went wrong:
      |Execution failed for task ':app:hotReloadDebug'.
      |$versionMismatch
      |
      |BUILD FAILED in 1s
    """.trimMargin()
    assertEquals(resolveGradleFailureReason(output, 1), resolveReloadFailureReason(output, 1))
  }

  /**
   * Gradle writes its stdout in the platform charset, so on a Windows code page the em dash arrives as `?`, or as
   * U+FFFD or mojibake once decoded. Only those versions print the head, so every spelling is theirs.
   */
  @Test fun `a legacy refusal whose dash was mangled in transit is rewritten too`() {
    val separators = mapOf(
      "em dash" to "\u2014",
      "question mark" to "?",
      "replacement char" to "\uFFFD",
      "windows-1252 mojibake" to "\u00e2\u20ac\u201d",
      "ISO-8859-1 mojibake" to "\u00e2\u0080\u0094",
      "en dash" to "\u2013",
      "hyphen" to "-",
    )
    for ((name, separator) in separators) {
      for (verdict in refusals) {
        val line = "> hotReload: refused $separator " + LegacySessionTokenVerifier.refusal(verdict)
        assertEquals("$name, $verdict", "> $LEGACY_GRADLE_REFUSAL_REMEDY", rewriteLegacyGradleRefusal(line))
      }
      val output = refusedOutput(Verdict.EXPIRED).replace(LegacySessionTokenVerifier.REFUSAL_HEAD, "hotReload: refused $separator ")
      val reason = resolveReloadFailureReason(output, exit = 1)
      assertTrue("$name: the remedy must be shown:\n$reason", reason.contains(LEGACY_GRADLE_REFUSAL_REMEDY))
      assertFalse("$name: the refusal must not be shown:\n$reason", reason.contains("hotReload: refused"))
    }
  }

  @Test fun `only the refusal is replaced on a line that carries more`() {
    val line = "[HotSwan] Another task in this reload ALSO failed: :app:hotReloadDebug \u2014 " +
      refusalLine(Verdict.WRONG_PROJECT)
    assertEquals(
      "[HotSwan] Another task in this reload ALSO failed: :app:hotReloadDebug \u2014 $LEGACY_GRADLE_REFUSAL_REMEDY",
      rewriteLegacyGradleRefusal(line),
    )
  }
}
