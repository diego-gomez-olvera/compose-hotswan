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
 * Pins `--continue` on a fused multi-leg invocation, and a real deadline on the Gradle process.
 *
 * Android + Desktop tasks go into one `./gradlew` call. Without `--continue`, Gradle's default
 * fail-fast aborts at the first failing task, so the leg listed after it never runs (silently stale)
 * and the non-zero exit masks the leg that already applied.
 *
 * `readText()` blocks until the child's stdout closes, roughly at process exit, so a
 * `waitFor(120, SECONDS)` after it would always see an already-dead process: the timeout branch could
 * never fire and a wedged daemon would hang the reload forever.
 */
class DesktopGradleInvocationTest {

  // ── leg counting ───────────────────────────────────────────────────────────────────────────────

  @Test fun `one leg is not multi-leg (single-leg command must stay byte-identical)`() {
    assertFalse(isMultiLegInvocation(androidLegHasTasks = true, desktopLegHasTasks = false))
    assertFalse(isMultiLegInvocation(androidLegHasTasks = false, desktopLegHasTasks = true))
  }

  @Test fun `no leg at all is not multi-leg`() {
    assertFalse(isMultiLegInvocation(androidLegHasTasks = false, desktopLegHasTasks = false))
  }

  @Test fun `android + desktop together IS multi-leg`() {
    assertTrue(isMultiLegInvocation(androidLegHasTasks = true, desktopLegHasTasks = true))
  }

  // ── the flag set ───────────────────────────────────────────────────────────────────────────────

  @Test fun `single-leg argv is exactly the plain single-task command line`() {
    assertEquals(
      listOf(
        "/p/gradlew",
        ":app:hotReloadDebug",
        "--daemon",
        "-q",
        "--console=plain",
        "--no-configure-on-demand",
      ),
      buildGradleHotReloadCommand("/p/gradlew", listOf(":app:hotReloadDebug"), multiLeg = false, sessionProjectId = null),
    )
  }

  @Test fun `a multi-leg invocation adds --continue and nothing else`() {
    val tasks = listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadDesktopMain")
    val single = buildGradleHotReloadCommand("/p/gradlew", tasks, multiLeg = false, sessionProjectId = null)
    val multi = buildGradleHotReloadCommand("/p/gradlew", tasks, multiLeg = true, sessionProjectId = null)
    assertFalse("fail-fast must stay the single-leg default", single.contains("--continue"))
    assertTrue("without this, one leg's failure aborts the other leg entirely", multi.contains("--continue"))
    assertEquals("--continue is the ONLY difference", single, multi.filter { it != "--continue" })
  }

  @Test fun `tasks keep their order right after the wrapper, before any flag`() {
    val tasks = listOf(":a:hotReloadDebug", ":b:hotswanReloadMain")
    val cmd = buildGradleHotReloadCommand("/p/gradlew", tasks, multiLeg = true, sessionProjectId = null)
    assertEquals("/p/gradlew", cmd[0])
    assertEquals(tasks, cmd.subList(1, 3))
    assertTrue(cmd.indexOf("--daemon") > cmd.indexOf(":b:hotswanReloadMain"))
    // The configuration-cache-critical flag survives (propagateToSubprojects needs it; see kdoc).
    assertTrue(cmd.contains("--no-configure-on-demand"))
  }

  // ── the deadline is real ───────────────────────────────────────────────────────────────────────

  // Fixtures stay ASCII on purpose: these two tests are about the deadline. The stream is read as
  // explicit UTF-8; `DesktopMarkerContractTest` covers the decoding end-to-end.
  @Test fun `a normal process is drained COMPLETELY and is not reported as timed out`() {
    assumeFalse(isWindows())
    val process = ProcessBuilder("/bin/sh", "-c", "printf 'BUILD SUCCESSFUL in 1s\\n'")
      .redirectErrorStream(true)
      .start()
    val drained = drainProcessBounded(process, timeoutSeconds = 30L)
    assertFalse(drained.timedOut)
    assertEquals("BUILD SUCCESSFUL in 1s\n", drained.output)
    assertEquals(0, process.exitValue())
  }

  @Test fun `a wedged process IS killed at the deadline and its partial output is kept`() {
    assumeFalse(isWindows())
    // Prints, then hangs: the shape of a Gradle daemon that wedged mid-build. An unbounded
    // `readText()` would block here until the sleep finished, taking ~20s and reporting timedOut=false.
    val process = ProcessBuilder("/bin/sh", "-c", "printf 'hotReload: pushing\\n'; sleep 20")
      .redirectErrorStream(true)
      .start()
    val startedAt = System.currentTimeMillis()
    val drained = drainProcessBounded(process, timeoutSeconds = 1L)
    val elapsedMs = System.currentTimeMillis() - startedAt
    assertTrue("the deadline must actually fire", drained.timedOut)
    assertTrue("it must not wait for the wedged process ($elapsedMs ms)", elapsedMs < 15_000L)
    assertFalse("the killed process must not be left running", process.isAlive)
    assertTrue("whatever it printed is the only clue about WHERE it hung", drained.output.contains("pushing"))
  }

  @Test fun `the timeout constant is the tuned 120s`() {
    assertEquals(120L, GRADLE_HOT_RELOAD_TIMEOUT_SECONDS)
  }

  private fun isWindows(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")
}
