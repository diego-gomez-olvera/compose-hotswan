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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for [resolveGradleFailureReason] + its helpers ([extractGradleFailureBody],
 * [gradleProcessTail]): the "why did `./gradlew <hotReload…>` exit non-zero" contract the
 * IDE surfaces as `hot reload failed: <reason>`.
 *
 * A `./gradlew` that dies before the build runs (JVM-launch failure / daemon crash) prints no
 * `* What went wrong:` block, so the three structured extractors miss; the tail fallback must
 * surface the actual output instead of a bare `exit 1`. The `failed to talk` /
 * `What went wrong` / `Execution failed` priorities must not be disturbed by that fallback.
 */
class GradleFailureReasonTest {

  // ── block-less JVM-launch failure must surface the real error ──

  @Test fun `JVM-launch failure with no What-went-wrong block surfaces the raw error, not a bare exit code`() {
    // The exact shape `./gradlew` prints when the wrapper can't launch a JVM (reproduced with
    // a bogus JAVA_HOME). No `FAILURE:` / `* What went wrong:` / `Execution failed` anywhere.
    val output = """
      ERROR: JAVA_HOME is set to an invalid directory: /nonexistent/jdk

      Please set the JAVA_HOME variable in your environment to match the
      location of your Java installation.
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue("must surface the JAVA_HOME error", reason.contains("JAVA_HOME is set to an invalid directory"))
    assertTrue("must keep the exit code prefix", reason.startsWith("exit 1 — "))
    // The reason must not be exactly "exit 1" with the output discarded.
    assertTrue("must not collapse to a bare exit code", reason != "exit 1")
  }

  @Test fun `daemon startup crash without a Gradle failure block still surfaces output`() {
    val output = """
      To honour the JVM settings for this build a single-use Daemon process will be forked.
      FAILURE
      Could not create parent directory ... Read-only file system
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 137)
    assertTrue(reason.startsWith("exit 137 — "))
    assertTrue(reason.contains("Read-only file system"))
  }

  @Test fun `genuinely empty output yields an explicit failed-to-start hint, never a naked code`() {
    val reason = resolveGradleFailureReason("", 1)
    assertTrue(reason.startsWith("exit 1 — "))
    assertTrue(reason.contains("produced no output"))
    assertTrue(reason.contains("JAVA_HOME"))
  }

  // ── ordinary failures keep their more specific reason ──

  @Test fun `hotReload server 'failed to talk' takes top priority`() {
    val output = """
      hotReload → 127.0.0.1:8601  1 class(es)
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:hotReloadDebug'.
      > hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8601 — is the app running?

      * Try:
      > Run with --stacktrace option to get the stack trace.
      BUILD FAILED in 3s
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue("server message wins over the block body", reason.startsWith("hotReload: failed to talk"))
  }

  @Test fun `RESTART_REQUIRED server reply is surfaced verbatim for the restart detector`() {
    val output = """
      * What went wrong:
      Execution failed for task ':app:hotReloadDebug'.
      > hotReload: server replied RESTART_REQUIRED — relaunch the app. reason: superclass changed
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotReload: server replied RESTART_REQUIRED"))
    // Contract with the restart path in HotReloadService.
    assertTrue(isRestartRequiredMessage(reason))
  }

  @Test fun `a compile error surfaces the What-went-wrong body, not the tail`() {
    val output = """
      > Task :app:compileDebugKotlin FAILED
      e: file:///app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName

      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > A failure occurred while executing ...
      > Compilation error. See log for more details

      * Try:
      > Run with --stacktrace option to get the stack trace.
      BUILD FAILED in 2s
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(reason.contains("Execution failed for task ':app:compileDebugKotlin'."))
    assertTrue(reason.contains("Compilation error"))
    // The block body, not the raw tail (which would start with "exit 1").
    assertTrue(!reason.startsWith("exit 1"))
  }

  @Test fun `verify-gate assertion failure surfaces via the What-went-wrong block`() {
    val output = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:verifyDebugComposableSiblingShape'.
      > @Composable sibling-copy verification: 1 assertion(s) failed. See .../report.txt.

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(reason.contains("@Composable sibling-copy verification: 1 assertion(s) failed"))
  }

  // ── gradleProcessTail unit behaviour ──

  @Test fun `gradleProcessTail returns null for blank output`() {
    assertNull(gradleProcessTail(""))
    assertNull(gradleProcessTail("   \n  \n\n"))
  }

  @Test fun `gradleProcessTail keeps only the last non-blank lines`() {
    val out = (1..50).joinToString("\n") { "line$it" }
    val tail = gradleProcessTail(out, maxLines = 3)!!
    assertEquals("line48\nline49\nline50", tail)
  }

  @Test fun `gradleProcessTail caps length with an ellipsis`() {
    val out = "x".repeat(5000)
    val tail = gradleProcessTail(out, maxChars = 100)!!
    assertTrue(tail.startsWith("…"))
    assertTrue(tail.length <= 101)
  }

  // ── JDK-mismatch remedy hint ──

  @Test fun `block-less JAVA_HOME failure appends the JDK-mismatch remedy hint`() {
    val output = "ERROR: JAVA_HOME is set to an invalid directory: /nonexistent/jdk"
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue("still surfaces the raw error", reason.contains("JAVA_HOME is set to an invalid directory"))
    assertTrue("appends the remedy", reason.contains("[HotSwan] This looks like a JDK mismatch"))
    assertTrue("names the Settings knob", reason.contains("Environment Variables"))
    assertTrue("names the gradle.properties knob", reason.contains("org.gradle.java.home"))
  }

  @Test fun `Metro-style JVM-version requirement (inside a What-went-wrong block) also gets the remedy`() {
    // A JDK mismatch that does have a `* What went wrong:` block, so the body is
    // surfaced by extractGradleFailureBody; the remedy must still be appended.
    val output = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Could not determine the dependencies of task ':app:hotReloadDevDebug'.
      > Could not resolve dev.zacsweers.metro:gradle-plugin:1.1.1.
         > Dependency requires at least JVM runtime version 21. This build uses a Java 17 JVM.

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(reason.contains("requires at least JVM runtime version 21"))
    assertTrue(reason.contains("[HotSwan] This looks like a JDK mismatch"))
  }

  @Test fun `an ordinary compile error does NOT get the JDK remedy`() {
    val output = """
      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details
    """.trimIndent()
    val reason = resolveGradleFailureReason(output, 1)
    assertTrue(!reason.contains("[HotSwan] This looks like a JDK mismatch"))
  }

  @Test fun `jdkMismatchRemedyOrEmpty is empty without a JDK signature and non-empty with one`() {
    assertEquals("", jdkMismatchRemedyOrEmpty("just some unrelated build output\nBUILD FAILED"))
    assertTrue(jdkMismatchRemedyOrEmpty("Unable to locate a Java Runtime").isNotEmpty())
    assertTrue(jdkMismatchRemedyOrEmpty("Unsupported class file major version 65").isNotEmpty())
  }
}
