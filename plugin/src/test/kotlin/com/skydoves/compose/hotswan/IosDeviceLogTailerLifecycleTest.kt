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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * **[IosDeviceLogTailer] lifecycle.**
 *
 * The tail owns a real `simctl spawn … log stream` child process, so its lifecycle is where the damage
 * would be: a leaked stream per Stop/Start, a hot respawn loop against a shut-down simulator, or a
 * device line rendered after the session ended. Every process here is a fake, so the suite spawns
 * nothing and is safe on a non-mac host.
 */
class IosDeviceLogTailerLifecycleTest {

  /**
   * A fake `log stream`. Emits [lines], then either ends (a shut-down simulator: `simctl spawn` exits
   * immediately) or, when [keepOpen], blocks like the real long-lived stream does until it is destroyed.
   *
   * The bulk `read` is overridden rather than inherited: the default `InputStream.read(b, off, len)`
   * loops on single-byte `read()` until it hits `-1`, so a blocking tail would never hand the buffered
   * reader the lines it had already produced.
   */
  private class FakeProcess(lines: List<String>, private val keepOpen: Boolean) : Process() {
    private val data = if (lines.isEmpty()) ByteArray(0) else (lines.joinToString("\n") + "\n").toByteArray()
    private var pos = 0

    @Volatile var destroyed = false
      private set

    private val stream = object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos < data.size) {
          val n = minOf(len, data.size - pos)
          System.arraycopy(data, pos, b, off, n)
          pos += n
          return n
        }
        if (!keepOpen) return -1
        while (!destroyed) Thread.sleep(5)
        return -1
      }

      override fun available(): Int = data.size - pos
    }

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream(): InputStream = stream
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun waitFor(): Int = 0
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
    override fun exitValue(): Int = 0
    override fun destroy() { destroyed = true }
    override fun destroyForcibly(): Process { destroyed = true; return this }
    override fun isAlive(): Boolean = !destroyed
  }

  /**
   * The tailer's reader runs on a daemon thread, so [emitted] / [spawns] are written there while the
   * test body reads them (in [settle] predicates and the trailing assertions). Synchronized writes are
   * not enough when the reads are not: an `ArrayList` throws an intermittent
   * `ConcurrentModificationException` mid-iteration. Every call site passes a `CopyOnWriteArrayList`
   * (the same choice [processes] makes), so iteration snapshots instead of racing.
   */
  private fun tailer(
    emitted: MutableList<LogEntry>,
    spawns: MutableList<List<String>>,
    lines: List<String> = emptyList(),
    keepOpen: Boolean = true,
    spawnCount: AtomicInteger = AtomicInteger(),
    processes: MutableList<FakeProcess> = CopyOnWriteArrayList(),
  ) = IosDeviceLogTailer(
    emit = { synchronized(emitted) { emitted.add(it) } },
    spawn = { cmd ->
      spawnCount.incrementAndGet()
      synchronized(spawns) { spawns.add(cmd) }
      FakeProcess(lines, keepOpen).also { processes.add(it) }
    },
    nowMs = { 0L },
    // Never really sleep: the backoff path would otherwise make this suite take seconds.
    sleep = { },
  )

  /** Give the daemon reader thread a bounded moment to drain the fake stream. */
  private fun settle(check: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 3_000
    while (System.currentTimeMillis() < deadline && !check()) Thread.sleep(10)
  }

  // ── Targeting ──────────────────────────────────────────────────────────────

  @Test fun `retarget spawns one stream for the selected simulator`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("UDID-A")
    settle { spawns.isNotEmpty() }
    assertEquals(1, spawns.size)
    assertEquals("UDID-A", spawns[0][3])
    t.stop()
  }

  @Test fun `retarget is idempotent, so the 2_5s connection poll costs no respawn`() {
    // This is what makes it safe to call from the existing poll every tick.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("UDID-A")
    settle { spawns.isNotEmpty() }
    repeat(20) { t.retarget("UDID-A") }
    assertEquals(1, spawns.size)
    t.stop()
  }

  @Test fun `the iossim pseudo-serial prefix is stripped before it reaches simctl`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("${IOS_SERIAL_PREFIX}UDID-A")
    settle { spawns.isNotEmpty() }
    assertEquals("UDID-A", spawns[0][3])
    // …and the same target expressed both ways must not double-spawn.
    t.retarget("UDID-A")
    assertEquals(1, spawns.size)
    t.stop()
  }

  @Test fun `switching simulators moves the stream and destroys the old process`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val processes = CopyOnWriteArrayList<FakeProcess>()
    // A never-ending stream, so the first process is still attached when we switch.
    val t = tailer(emitted, spawns, processes = processes)
    t.retarget("UDID-A")
    settle { processes.isNotEmpty() }
    t.retarget("UDID-B")
    settle { spawns.size >= 2 }
    assertEquals("UDID-A", spawns[0][3])
    assertEquals("UDID-B", spawns[1][3])
    assertTrue("the old stream must be destroyed, not leaked", processes[0].destroyed)
    t.stop()
  }

  @Test fun `a null target stops the tail and leaves it stopped`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("UDID-A")
    settle { spawns.isNotEmpty() }
    t.retarget(null)
    assertNull(t.currentTargetOrNull())
    repeat(5) { t.retarget(null) }
    assertEquals(1, spawns.size)
  }

  @Test fun `a retarget racing in after stop cannot orphan a stream`() {
    // The poll that drives retarget is a coroutine; `cancel()` only lands at its next suspension point,
    // so a tick already inside the loop body can call retarget after stop() destroyed the stream. Without
    // the latch that spawns a `log stream` child nothing will ever reap.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("UDID-A")
    settle { spawns.isNotEmpty() }
    t.stop()
    t.retarget("UDID-B")
    t.retarget("UDID-A")
    assertEquals("a stopped tail must refuse late retargets", 1, spawns.size)
    assertNull(t.currentTargetOrNull())
  }

  @Test fun `arm re-enables the tail for the next session`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("UDID-A")
    settle { spawns.isNotEmpty() }
    t.stop()
    t.retarget("UDID-A")
    assertEquals(1, spawns.size)
    // A Stop/Start cycle must tail again: the latch is per-session, not permanent.
    t.arm()
    t.retarget("UDID-A")
    settle { spawns.size >= 2 }
    assertEquals(2, spawns.size)
    t.stop()
  }

  @Test fun `a blank udid is treated as no target`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns)
    t.retarget("   ")
    t.retarget(IOS_SERIAL_PREFIX)
    assertNull(t.currentTargetOrNull())
    assertTrue(spawns.isEmpty())
  }

  // ── Not leaking, not spamming ──────────────────────────────────────────────

  @Test fun `stop destroys the child process`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val processes = CopyOnWriteArrayList<FakeProcess>()
    val t = tailer(emitted, spawns, processes = processes)
    t.retarget("UDID-A")
    settle { processes.isNotEmpty() }
    t.stop()
    assertTrue(processes[0].destroyed)
    assertNull(t.currentTargetOrNull())
  }

  @Test fun `a stream that dies instantly is retried a bounded number of times, never a hot loop`() {
    // This is the "no simulator booted" path: `simctl spawn` against a shut-down UDID exits at once.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val count = AtomicInteger()
    val t = tailer(emitted, spawns, lines = emptyList(), keepOpen = false, spawnCount = count)
    t.retarget("UDID-DEAD")
    settle { count.get() >= 3 }
    Thread.sleep(150)
    assertTrue("bounded, got ${count.get()}", count.get() in 1..4)
    t.stop()
  }

  @Test fun `giving up says so once, and says it is not an error`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns, lines = emptyList(), keepOpen = false)
    t.retarget("UDID-DEAD")
    settle { emitted.any { it.message.contains("device log tail stopped") } }
    val giveUps = emitted.filter { it.message.contains("device log tail stopped") }
    assertEquals(1, giveUps.size)
    assertTrue(giveUps[0].message.startsWith(IOS_DEVICE_LOG_PREFIX))
    assertFalse("must not balloon", giveUps[0].isError)
    t.stop()
  }

  @Test fun `a spawn that throws (no xcrun on a non-mac host) is silent`() {
    // An Android-only user on Linux must never see an iOS complaint in their tool window.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val t = IosDeviceLogTailer(
      emit = { synchronized(emitted) { emitted.add(it) } },
      spawn = { throw java.io.IOException("Cannot run program \"xcrun\"") },
      nowMs = { 0L },
      sleep = { },
    )
    t.retarget("UDID-A")
    Thread.sleep(200)
    assertTrue("expected silence, got ${emitted.map { it.message }}", emitted.isEmpty())
    t.stop()
  }

  // ── What actually reaches the tool window ──────────────────────────────────

  @Test fun `device lines reach the log, noise does not`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(
      emitted, spawns,
      lines = listOf(
        "getpwuid_r did not find a match for uid 501",
        "Filtering the log data using \"composedMessage CONTAINS \"HOTSWAN\"\"",
        "Timestamp               Ty Process[PID:TID]",
        "2026-08-01 09:51:43.264 Df ComposeApp[1:2] HOTSWAN reload REVERTED funKey=1 cause=slot-mismatch",
        "2026-08-01 09:51:43.300 Df SpringBoard[9:1] unrelated chatter",
      ),
    )
    t.retarget("UDID-A")
    settle { emitted.any { it.message.contains("reload REVERTED") } }
    val device = emitted.filter { it.message.contains("HOTSWAN") }
    assertEquals("only the real device line, got ${device.map { it.message }}", 1, device.size)
    assertEquals("[sim] HOTSWAN reload REVERTED funKey=1 cause=slot-mismatch", device[0].message)
    t.stop()
  }

  @Test fun `the session announces the tail once so an empty stream is not mistaken for a dead one`() {
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val t = tailer(emitted, spawns, lines = listOf("2026-08-01 09:51:43.264 Df A[1:2] HOTSWAN DIAG x"))
    t.retarget("UDID-ABCDEFGH")
    settle { emitted.any { it.message.contains("tailing hotswan device log") } }
    val banners = emitted.filter { it.message.contains("tailing hotswan device log") }
    assertEquals(1, banners.size)
    assertTrue(banners[0].message.startsWith(IOS_DEVICE_LOG_PREFIX))
    t.stop()
  }

  @Test fun `an immediately repeated identical line is collapsed`() {
    // NSLog repeats across recompositions; only immediate repeats collapse, so a genuine second revert
    // of the same key still shows.
    val emitted: MutableList<LogEntry> = CopyOnWriteArrayList()
    val spawns: MutableList<List<String>> = CopyOnWriteArrayList()
    val revert = "2026-08-01 09:51:43.264 Df A[1:2] HOTSWAN reload REVERTED funKey=1"
    val other = "2026-08-01 09:51:43.264 Df A[1:2] HOTSWAN DIAG consult funKey=2"
    val t = tailer(emitted, spawns, lines = listOf(revert, revert, revert, other, revert))
    t.retarget("UDID-A")
    settle { emitted.count { it.message.contains("HOTSWAN") } >= 3 }
    Thread.sleep(100)
    val reverts = emitted.count { it.message.contains("reload REVERTED funKey=1") }
    assertEquals("3 consecutive collapse to 1, then the 5th re-appears", 2, reverts)
    t.stop()
  }
}
