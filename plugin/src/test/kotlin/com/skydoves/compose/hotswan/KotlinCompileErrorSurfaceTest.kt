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
 * The user's own Kotlin compile error reaches the IDE.
 *
 * Keeping only lines that start with `hotReload` or contain `HotSwan` would discard
 * `e: file:///…/Foo.kt:12:34 unresolved reference: teamName`, the commonest reload failure there is,
 * and leave the user with "Execution failed for task ':app:compileDebugKotlin'. > Compilation error.
 * See log for more details": no file, no line, no message.
 *
 * Every test here drives the same pure seams the production path calls:
 * [selectGradleLinesForToolWindow] (the stdout filter),
 * [kotlinCompileErrorNoteOrEmpty] (the machine-readable half, appended to the failure reason) and
 * [buildGradleFailureLogRecord] (the durable `idea.log` block).
 *
 * The additive-only contract has its own tests below: on any output that is not a failed build
 * carrying an `e:` diagnostic, every one of these surfaces is byte-for-byte unchanged.
 */
class KotlinCompileErrorSurfaceTest {

  private val base = "/Users/dev/proj"

  /** Real KGP shape: the diagnostic is printed above the FAILURE banner, which is why the body misses it. */
  private val failedCompile = """
    > Task :app:compileDebugKotlin FAILED
    e: file:///Users/dev/proj/app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName
    w: file:///Users/dev/proj/app/src/main/kotlin/Foo.kt:4:9 parameter 'x' is never used

    FAILURE: Build failed with an exception.

    * What went wrong:
    Execution failed for task ':app:compileDebugKotlin'.
    > Compilation error. See log for more details

    * Try:
    > Run with --stacktrace option to get the stack trace.
    BUILD FAILED in 2s
  """.trimIndent()

  /** A healthy reload: markers only, exit 0. */
  private val healthy = """
    hotReload: markers=1
    hotReload → :app 7 class(es)
    hotReload: delivering — 7 class(es) from Foo.kt
    hotReload: applied — reloadedCount=7
    BUILD SUCCESSFUL in 1s
  """.trimIndent()

  // ═══ the diagnostic reaches the tool window ═══

  @Test fun `a failed compile puts the file, the line and the message on the tool window`() {
    val lines = selectGradleLinesForToolWindow(failedCompile, buildFailed = true, basePath = base)
    val diag = lines.single { it.startsWith("compile error") }
    assertEquals("compile error — app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName", diag)
  }

  @Test fun `a compile-error line renders RED without touching classifyLogColor or ballooning`() {
    val diag = selectGradleLinesForToolWindow(failedCompile, buildFailed = true, basePath = base)
      .single { it.startsWith("compile error") }
    assertEquals("the `error` word is what LogColor keys on", LogColor.ERROR, classifyLogColor(diag))
    // `log(...)` never sets isError, so nothing balloons: the same contract the FAILURE line has.
    assertFalse("a plain log entry must not be flagged isError", LogEntry(message = diag).isError)
  }

  @Test fun `the diagnostics come AFTER the markers, i-e- immediately before the failure summary`() {
    val out = "hotReload: applied — reloadedCount=1\n$failedCompile"
    val lines = selectGradleLinesForToolWindow(out, buildFailed = true, basePath = base)
    assertTrue(lines.first().startsWith("hotReload: applied"))
    assertTrue(lines.last().startsWith("compile error"))
  }

  // ═══ additive only: nothing new can appear when nothing is wrong ═══

  @Test fun `a SUCCESSFUL build is byte-for-byte the old filter output`() {
    val before = healthy.lineSequence()
      .filter { it.startsWith("hotReload") || it.contains("HotSwan") }
      .filterNot { it.trim().startsWith(HotReloadOutcomeMarkers.CAPABILITY_PREFIX) }
      .map { it.trim() }.toList()
    assertEquals(before, selectGradleLinesForToolWindow(healthy, buildFailed = false, basePath = base))
  }

  @Test fun `a FAILED build with no compile error adds nothing`() {
    val out = "hotReload: applied — reloadedCount=1\n* What went wrong:\nExecution failed for task ':a:b'."
    val lines = selectGradleLinesForToolWindow(out, buildFailed = true, basePath = base)
    assertEquals(listOf("hotReload: applied — reloadedCount=1"), lines)
  }

  @Test fun `compile output present but the build SUCCEEDED adds nothing (the anti-spam gate)`() {
    // Pathological but decisive: even with an `e:` line in the output, exit 0 stays silent.
    val lines = selectGradleLinesForToolWindow(failedCompile, buildFailed = false, basePath = base)
    assertTrue("no compile-error entry may be emitted for a green build", lines.none { it.startsWith("compile error") })
  }

  @Test fun `warnings are NEVER surfaced — a message that fires when nothing is wrong is worse than silence`() {
    val warnOnly = "> Task :app:compileDebugKotlin\nw: file:///Users/dev/proj/app/A.kt:4:9 unused\nBUILD FAILED"
    assertTrue(selectGradleLinesForToolWindow(warnOnly, buildFailed = true, basePath = base).isEmpty())
    assertEquals("", kotlinCompileErrorNoteOrEmpty(warnOnly, base))
    assertTrue(kotlinCompileErrors(warnOnly).isEmpty())
    assertEquals("the warning is still PARSED, just not surfaced", 1, parseKotlinDiagnostics(warnOnly).size)
  }

  // ═══ the failure reason (what MCP / the HTTP bridge / ReloadOutcome read) ═══

  @Test fun `the failure reason gains the diagnostic, and keeps the What-went-wrong body`() {
    val reason = resolveGradleFailureReason(failedCompile, 1, base)
    assertTrue(reason.startsWith("Execution failed for task ':app:compileDebugKotlin'."))
    assertTrue(reason.contains("app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName"))
    assertTrue(reason.contains("1 Kotlin compile error"))
  }

  @Test fun `a reason with no compile error is byte-for-byte unchanged (the pinned single-leg shape)`() {
    val out = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details
    """.trimIndent()
    assertEquals(
      "Execution failed for task ':app:compileDebugKotlin'.\n> Compilation error. See log for more details",
      resolveGradleFailureReason(out, 1),
    )
    assertEquals("", kotlinCompileErrorNoteOrEmpty(out))
  }

  // ═══ the parser ═══

  @Test fun `both kotlinc location shapes parse, and a location-less diagnostic survives`() {
    val out = """
      e: file:///Users/dev/proj/app/A.kt:1:2 uri form
      e: /Users/dev/proj/app/B.kt:3:4 bare path form
      e: no location at all
      e:
    """.trimIndent()
    val d = parseKotlinDiagnostics(out)
    assertEquals(3, d.size)
    assertEquals("/Users/dev/proj/app/A.kt", d[0].filePath)
    assertEquals(1, d[0].line)
    assertEquals(2, d[0].column)
    assertEquals("uri form", d[0].message)
    assertEquals("/Users/dev/proj/app/B.kt", d[1].filePath)
    assertEquals(null, d[2].filePath)
    assertEquals("no location at all", d[2].message)
    assertEquals("app/A.kt:1:2 uri form", d[0].render(base))
    assertEquals("no location at all", d[2].render(base))
  }

  @Test fun `a Windows drive letter and a percent-escaped space both survive the path match`() {
    val out = "e: file:///C:/Users/dev/My%20App/Foo.kt:9:1 boom"
    val d = parseKotlinDiagnostics(out).single()
    assertEquals("C:/Users/dev/My App/Foo.kt", d.filePath)
    assertEquals(9, d.line)
    assertEquals("boom", d.message)
  }

  @Test fun `a path outside the project keeps its absolute form`() {
    val out = "e: file:///elsewhere/Gen.kt:1:1 boom"
    assertEquals("/elsewhere/Gen.kt:1:1 boom", parseKotlinDiagnostics(out).single().render(base))
  }

  @Test fun `the tool window caps the list and says how many were dropped`() {
    val many = (1..11).joinToString("\n") { "e: file:///Users/dev/proj/a/F$it.kt:$it:1 err$it" }
    val lines = selectGradleLinesForToolWindow(many, buildFailed = true, basePath = base)
    assertEquals(9, lines.size)
    assertTrue(lines.last().contains("…and 3 more"))
    // The durable record is not capped the same way: support needs all of them.
    assertEquals(11, kotlinCompileErrors(many).size)
  }

  // ═══ the durable record ═══

  @Test fun `the idea-log record names the tasks, the exit code, every error and the stdout`() {
    val record = buildGradleFailureLogRecord(listOf(":app:hotReloadDebug"), 1, failedCompile)
    assertTrue(record.contains("exit=1"))
    assertTrue(record.contains(":app:hotReloadDebug"))
    assertTrue(record.contains("1 Kotlin compile error(s):"))
    assertTrue(record.contains("/Users/dev/proj/app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName"))
    assertTrue(record.contains("--- gradle stdout ---"))
    assertTrue(record.contains("BUILD FAILED in 2s"))
  }

  @Test fun `a runaway build cannot bloat idea-log`() {
    val huge = "x".repeat(50_000)
    val record = buildGradleFailureLogRecord(listOf(":a:b"), 1, huge, maxChars = 1000)
    assertTrue(record.length < 1400)
    assertTrue(record.contains("…"))
  }
}
