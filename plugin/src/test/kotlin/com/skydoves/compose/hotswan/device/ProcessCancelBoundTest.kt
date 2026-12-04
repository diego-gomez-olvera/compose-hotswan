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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * **Cancel must cancel, not merely re-arm.**
 *
 * A reload that waits in `process.waitFor(300, SECONDS)`, a blocking Java call with no suspension point,
 * cannot be interrupted by `Job.cancel()`. Cancelling the coroutine and publishing `WATCHING` would leave
 * the Gradle / Kotlin/Native link running for up to five more minutes behind a UI that says WATCHING,
 * and the re-armed gate would then admit the next save onto the same Kotlin incremental-compile caches.
 *
 * These drive real children with no Gradle. The first test is the proof: with the poll replaced by a
 * plain `process.waitFor(timeoutMs)` it takes the full 30 s and leaves the child running, so it fails on
 * elapsed time rather than hanging.
 *
 * The escalation tests pin the other half of the judgement: the child is asked politely first.
 * `SIGTERM` on a `gradlew` client is a *build cancel*: its shutdown hook tells the daemon to stop,
 * exactly as Ctrl-C does, and the daemon returns to idle healthy and reusable. `SIGKILL` would leave the
 * daemon to discover an abruptly vanished client instead, so it is held back for the grace period.
 */
class ProcessCancelBoundTest {

  @get:Rule val tmp = TemporaryFolder()

  private val spawned = mutableListOf<Process>()

  @Before fun posixOnly() {
    assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
  }

  @After fun reap() {
    spawned.forEach { runCatching { it.destroyForcibly() } }
  }

  /**
   * Start `/bin/sh <script>`, where the script is written to a file so trap quoting stays readable.
   *
   * `sleep N & wait` rather than a bare `sleep N`: a POSIX shell only runs a trap once the foreground
   * command it is waiting on finishes, so a trap around a foreground `sleep` would not fire until the
   * sleep was over; the idiom exists precisely so the handler runs at signal time.
   */
  private fun sh(name: String, script: String): Process {
    val file = File(tmp.root, name).apply { writeText(script) }
    return ProcessBuilder("/bin/sh", file.absolutePath)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .redirectError(ProcessBuilder.Redirect.DISCARD)
      .start()
      .also { spawned += it }
  }

  /** A cancel that arms [afterMs] from now: the user reaching for the Cancel button mid-build. */
  private fun cancelAfter(afterMs: Long): () -> Boolean {
    val armAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(afterMs)
    return { System.nanoTime() >= armAt }
  }

  // ── the bound ─────────────────────────────────────────────────────────────────────────────────

  @Test fun `THE UNCANCELLABLE WAIT — a cancel mid-wait stops the child instead of being ignored`() {
    val process = sh("long.sh", "sleep 30 & wait\n")
    val startedAt = System.currentTimeMillis()

    val outcome = awaitProcessOrCancel(
      process,
      timeoutMs = 30_000L,
      isCancelRequested = cancelAfter(300L),
    )
    val elapsed = System.currentTimeMillis() - startedAt

    assertEquals(ProcessWaitOutcome.CANCELLED, outcome)
    assertFalse("a cancelled build must be GONE, not merely unwatched", process.isAlive)
    assertTrue(
      "the wait ignored the cancel: ${elapsed}ms of a 30000ms ceiling (an ignored cancel waits the full " +
        "30000ms here, and in production the full 300s — with the UI already saying WATCHING)",
      elapsed < 10_000L,
    )
  }

  @Test fun `GRACEFUL FIRST — the child is asked with SIGTERM, not killed outright`() {
    // The marker is written by the TERM handler, so its presence proves `destroy()` was what arrived.
    // A `destroyForcibly()` first would be a SIGKILL, which no handler can observe: the file would be
    // empty and this test would read the judgement call as reverted.
    val marker = File(tmp.root, "termed.txt")
    val process = sh(
      "graceful.sh",
      "trap 'printf TERMED > \"${marker.absolutePath}\"; exit 0' TERM\nsleep 30 & wait\n",
    )
    val startedAt = System.currentTimeMillis()

    val outcome = awaitProcessOrCancel(
      process,
      timeoutMs = 30_000L,
      isCancelRequested = { true },
      pollMs = 100L,
      graceMs = 5_000L,
    )
    val elapsed = System.currentTimeMillis() - startedAt

    assertEquals(ProcessWaitOutcome.CANCELLED, outcome)
    assertFalse(process.isAlive)
    assertEquals("the child was SIGKILLed without being asked first", "TERMED", marker.readText())
    assertTrue(
      "the graceful path took ${elapsed}ms, i.e. it waited out the 5000ms grace instead of letting the " +
        "child honour SIGTERM",
      elapsed < 5_000L,
    )
  }

  @Test fun `ESCALATION — a child that ignores SIGTERM is killed after the grace, not left running`() {
    val process = sh("stubborn.sh", "trap '' TERM\nsleep 30 & wait\n")
    val startedAt = System.currentTimeMillis()

    val outcome = awaitProcessOrCancel(
      process,
      timeoutMs = 30_000L,
      isCancelRequested = { true },
      pollMs = 100L,
      graceMs = 700L,
    )
    val elapsed = System.currentTimeMillis() - startedAt

    assertEquals(ProcessWaitOutcome.CANCELLED, outcome)
    assertFalse("SIGTERM was ignored, so SIGKILL had to finish the job", process.isAlive)
    assertTrue("the grace period was not honoured (${elapsed}ms)", elapsed >= 700L)
    assertTrue("the escalation never fired (${elapsed}ms)", elapsed < 10_000L)
  }

  @Test fun `a child killed by ANOTHER thread still reports CANCELLED, never a build failure`() {
    // The tool window's Cancel button runs on the EDT and sends the SIGTERM itself, so the child can be
    // gone before the reload thread's next poll tick. Reporting that as EXITED would show the user a
    // Gradle error for a build they stopped on purpose.
    val process = sh("edt.sh", "sleep 30 & wait\n")
    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    Thread {
      Thread.sleep(200L)
      cancelled.set(true)
      process.destroy()
    }.apply { isDaemon = true }.start()

    val outcome = awaitProcessOrCancel(process, timeoutMs = 30_000L, isCancelRequested = { cancelled.get() })

    assertEquals(ProcessWaitOutcome.CANCELLED, outcome)
    assertFalse(process.isAlive)
  }


  @Test fun `on Windows' shape a cancel ends the client under the wrapper, not only the wrapper`() {
    // `gradlew.bat` runs in `cmd.exe` and the Gradle client is its child: ending `cmd.exe` alone would leave the
    // client building beside the next build. Modelled with a shell wrapper around a shell client, one that even
    // ignores the polite signal, so the wrapper's exit is what must bring the forced end.
    val client = File(tmp.root, "client.sh").apply { writeText("trap '' TERM\nsleep 30 & wait\n") }
    val wrapper = sh("wrapper.sh", "/bin/sh '${client.absolutePath}' & wait\n")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (wrapper.toHandle().children().count() == 0L && System.nanoTime() < deadline) Thread.sleep(20)
    val clientHandle = wrapper.toHandle().children().toList().single()
    val below = clientHandle.children().toList()
    try {
      val outcome = awaitProcessOrCancel(
        wrapper,
        timeoutMs = 30_000L,
        isCancelRequested = { true },
        pollMs = 100L,
        graceMs = 2_000L,
        clientIsChild = true,
      )
      assertEquals(ProcessWaitOutcome.CANCELLED, outcome)
      clientHandle.onExit().get(5, TimeUnit.SECONDS)
      assertFalse("the client kept building after its wrapper was stopped", clientHandle.isAlive)
    } finally {
      below.forEach { it.destroyForcibly() } // the client's own child stands in for a daemon, which is left alone
    }
  }

  // ── what must not change ──────────────────────────────────────────────────────────────────────

  @Test fun `a child that finishes on its own is EXITED, and nothing was signalled`() {
    val process = sh("quick.sh", "exit 0\n")
    assertEquals(
      ProcessWaitOutcome.EXITED,
      awaitProcessOrCancel(process, timeoutMs = 10_000L, isCancelRequested = { false }),
    )
    assertEquals(0, process.exitValue())
  }

  @Test fun `a build that finished before a late cancel was acted on is EXITED, not cancelled`() {
    // A Cancel landing between a successful exit and the next poll must not report the reload cancelled, since its
    // classes were pushed. The long poll makes the order certain: the child exits inside the first wait, and the
    // cancel is already requested when the loop asks.
    val process = sh("done.sh", "exit 0\n")
    val outcome = awaitProcessOrCancel(process, timeoutMs = 30_000L, isCancelRequested = { true }, pollMs = 10_000L)
    assertEquals(ProcessWaitOutcome.EXITED, outcome)
  }

  @Test fun `the deadline still expires as TIMED_OUT, and the kill stays the caller's decision`() {
    // The reload path wants to print the wedged build's partial output before killing it, which it can
    // only do if this helper has not already torn the process down.
    val process = sh("wedged.sh", "sleep 30 & wait\n")
    val outcome = awaitProcessOrCancel(
      process,
      timeoutMs = 800L,
      isCancelRequested = { false },
      pollMs = 100L,
    )
    assertEquals(ProcessWaitOutcome.TIMED_OUT, outcome)
    assertTrue("a timeout is not a cancel — the caller kills, and it must still have something to kill", process.isAlive)
  }
}
