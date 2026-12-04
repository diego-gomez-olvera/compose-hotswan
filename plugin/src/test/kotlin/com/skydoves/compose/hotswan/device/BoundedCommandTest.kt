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
package com.skydoves.compose.hotswan.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A blocking defect can only be disproved by a test that would hang without the fix.
 *
 * The naive spawn shape is:
 *
 * ```
 * val p = ProcessBuilder("xcrun", "simctl", …).start()
 * val out = p.inputStream.bufferedReader().readText()   // returns only at EOF
 * if (!p.waitFor(15, SECONDS)) p.destroyForcibly()      // unreachable while the read blocks
 * ```
 *
 * A child's stdout reaches end-of-stream only when the child exits or closes it, so a wedged
 * CoreSimulator (a real and recurring macOS state) parks the calling thread forever: the timeout is
 * measured against a process that has already exited by the time control gets there, and the
 * `destroyForcibly()` that would close the pipe is never reached. The threads that ask are ones the
 * user cannot get back: the tool-window device poll, the connection poll, the reload coroutine, and
 * the bridge's fixed 4-thread HTTP executor.
 *
 * The first test is the proof. Its child writes a line and then never exits, and the assertion is on
 * elapsed time, so draining ahead of the wait makes it fail (30 s) rather than hang.
 *
 * These drive real children, with no simulator, no Xcode and no adb.
 */
class BoundedCommandTest {

  @get:Rule val tmp = TemporaryFolder()

  @Before fun posixOnly() {
    // The children below are `/bin/sh` and `cat`; production spawns `xcrun`/`adb`, which behave
    // identically with respect to pipes. Skipping here loses no coverage on the tested platforms.
    assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
  }

  /** A file of [bytes] printable bytes, bigger than a pipe buffer when asked to be. */
  private fun payload(name: String, bytes: Int): java.io.File =
    tmp.newFile(name).apply { writeBytes(ByteArray(bytes) { 'x'.code.toByte() }) }

  // ── the bound ─────────────────────────────────────────────────────────────────────────────────

  @Test fun `THE HANG — a child that writes and then never closes its stream is cut off at the deadline`() {
    // `printf` then `sleep`: stdout stays open while the shell sleeps, so `readText()` never returns.
    // This is the shape of a wedged `simctl`: it answered something, and then stopped being a process
    // that will ever finish.
    val builder = ProcessBuilder("/bin/sh", "-c", "printf 'partial answer\\n'; sleep 30")
    val startedAt = System.currentTimeMillis()
    val result = runCommandBounded(builder, timeoutMs = 1_500L)
    val elapsed = System.currentTimeMillis() - startedAt

    assertTrue("the deadline must be reported, not swallowed", result.timedOut)
    assertNull("a command that could not finish must yield NOTHING, never a partial answer", result.outputOrNull())
    assertTrue(
      "the read was not bounded: ${elapsed}ms for a 1500ms deadline (an unbounded read takes ~30000ms " +
        "here, and forever in production)",
      elapsed < 10_000L,
    )
  }

  @Test fun `a child that never writes anything at all is bounded too`() {
    val startedAt = System.currentTimeMillis()
    val result = runCommandBounded(ProcessBuilder("/bin/sh", "-c", "sleep 30"), timeoutMs = 1_000L)
    assertTrue(result.timedOut)
    assertTrue(System.currentTimeMillis() - startedAt < 10_000L)
  }

  @Test fun `a stderr flood on a builder that neither merges nor reads it cannot wedge the child`() {
    // With `redirectErrorStream(false)` and nobody reading stderr, a chatty child filling the ~64 KiB
    // stderr pipe blocks writing while the caller blocks reading stdout. 200 KB is far past any pipe
    // buffer.
    val noisy = payload("stderr.txt", 200_000)
    val builder = ProcessBuilder("/bin/sh", "-c", "cat '${noisy.absolutePath}' >&2; printf 'ok'")
    // Explicitly not merged, and nothing here will read it.
    builder.redirectErrorStream(false)

    val startedAt = System.currentTimeMillis()
    val result = runCommandBounded(builder, timeoutMs = 5_000L)

    assertTrue(
      "the child blocked writing stderr: ${System.currentTimeMillis() - startedAt}ms, timedOut=${result.timedOut}",
      result.succeeded,
    )
    assertEquals("ok", result.output)
  }

  // ── the happy path, byte for byte ─────────────────────────────────────────────────────────────

  @Test fun `output larger than a pipe buffer comes back complete`() {
    // The counterpart hazard: "wait first, then read" would deadlock here, because the child cannot
    // exit until someone empties the pipe. `simctl listapps` prints every system app and is exactly
    // this shape, which is why the drain cannot simply move after the wait.
    val big = payload("stdout.txt", 300_000)
    val result = runCommandBounded(ProcessBuilder("cat", big.absolutePath), timeoutMs = 10_000L)

    assertTrue(result.succeeded)
    assertEquals(300_000, result.output.length)
  }

  @Test fun `a non-zero exit is reported, and its output is withheld from outputOrNull`() {
    val result = runCommandBounded(
      ProcessBuilder("/bin/sh", "-c", "printf 'half an answer'; exit 3"),
      timeoutMs = 10_000L,
    )
    assertEquals(3, result.exitCode)
    assertFalse(result.succeeded)
    assertEquals("half an answer", result.output)
    assertNull("a failed command must not hand its output to a caller asking for a good one", result.outputOrNull())
  }

  @Test fun `a command that does not exist fails fast instead of throwing out`() {
    val result = runCommandBounded(
      ProcessBuilder("hotswan-no-such-binary-${System.nanoTime()}"),
      timeoutMs = 1_000L,
    )
    assertEquals(COMMAND_NOT_SPAWNED, result.exitCode)
    assertFalse(result.succeeded)
    assertFalse("a spawn failure is not a timeout", result.timedOut)
    assertNull(result.outputOrNull())
  }

  @Test fun `merged stderr is still delivered when the caller asked for it`() {
    val result = runCommandBounded(
      ProcessBuilder("/bin/sh", "-c", "printf 'to-err' >&2").redirectErrorStream(true),
      timeoutMs = 10_000L,
    )
    assertEquals("to-err", result.output)
  }
}
