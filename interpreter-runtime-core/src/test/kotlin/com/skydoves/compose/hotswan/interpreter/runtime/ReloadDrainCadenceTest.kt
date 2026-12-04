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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * **The reload drain's cadence and cap.** Polls run every 24 ms (the literal path's cadence); the cap is
 * 2,520 ms of wall time since the trigger, what 21 polls of 120 ms cost on a free main thread, with the
 * same "not quiescent" reports.
 *
 * Compose is not on this classpath, so the recomposer never proves quiescence and every drain runs to
 * its cap: exactly the shape whose budget must not change. Whether a fine poll can see a reload's work
 * as drained too early is `ReloadSettleTimingTest`'s question, against a real `Recomposer`.
 */
class ReloadDrainCadenceTest {

  /** Queues instead of running inline, and records every delay it is asked for. */
  private class RecordingMainThread(private val turnMs: Long = 0) : MainThreadExecutor {
    val queue = ArrayDeque<() -> Unit>()
    val delays = mutableListOf<Long>()
    override fun post(action: () -> Unit) {
      queue.addLast(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      delays += delayMs
      queue.addLast(action)
    }
    fun drainUntilQuiet(maxRounds: Int = 1_000) {
      var rounds = 0
      while (queue.isNotEmpty() && rounds++ < maxRounds) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
        // A main thread busy for this long between polls (frames, the app's own work).
        if (turnMs > 0) Thread.sleep(turnMs)
      }
    }
  }

  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink

  @Before fun setUp() {
    logLines.clear()
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(logLines) { logLines += msg } }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    System.clearProperty("hotswan.fineDrain")
  }

  private fun reloadOnce(main: RecordingMainThread, start: Boolean) {
    val s = HotSwanV2Server(
      InterpreterDispatcher(ClassTable(), StubArtBridge()),
      javaClass.classLoader!!,
      basePort = ServerSocket(0).use { it.localPort },
      mainThread = main,
    )
    if (start) s.start()
    try {
      val reply = s.handleReload(
        Messages.InterpreterReloadRequest(buildId = "b1", compilerPluginVersion = "test", interpClasses = emptyMap()),
      )
      val gen = (reply as Messages.InterpreterReloadResponse.Ok).reloadGeneration
      main.drainUntilQuiet()
      assertNotNull("the drain must end in a published settle", s.awaitSettle(gen, 0))
    } finally {
      if (start) s.stop()
    }
  }

  private fun notQuiescentAt(): List<Int> = synchronized(logLines) {
    logLines.mapNotNull { Regex("^settle: not quiescent after (\\d+) ms").find(it)?.groupValues?.get(1)?.toInt() }
  }

  @Test
  fun `the drain polls every 24 ms within the 2,520 ms budget it had at 120 ms`() {
    val main = RecordingMainThread()
    reloadOnce(main, start = false)
    assertEquals("every drain poll waits the literal path's 24 ms", setOf(24L), main.delays.toSet())
    assertEquals("a drain that never proves quiescence pays the same budget", 2_520L, main.delays.sum())
    assertEquals("what holds it is reported at the same moments", listOf(600, 1_560, 2_520), notQuiescentAt())
  }

  @Test
  fun `switched off, the drain is the 120 ms cadence it replaced`() {
    System.setProperty("hotswan.fineDrain", "false")
    val main = RecordingMainThread()
    reloadOnce(main, start = true)
    assertEquals(setOf(120L), main.delays.toSet())
    assertEquals(2_520L, main.delays.sum())
    assertEquals(listOf(600, 1_560, 2_520), notQuiescentAt())
    assertTrue("$logLines", logLines.any { it == "reload: settle drain polls every 120 ms" })
  }

  @Test
  fun `behind long main-thread turns the cap is wall time, not 105 polls`() {
    // 50 ms turns: a poll count would hold the settle for 105 x 50 ms, twice the cap.
    val main = RecordingMainThread(turnMs = 50)
    val t0 = System.nanoTime()
    reloadOnce(main, start = false)
    val tookMs = (System.nanoTime() - t0) / 1_000_000
    assertTrue("ended by the deadline, not the poll count: ${main.delays.size} polls", main.delays.size < 105)
    assertTrue("and not before it: $tookMs ms", tookMs >= 2_520)
    val cap = synchronized(logLines) { logLines.last { it.startsWith("settle: not quiescent after") } }
    val sinceTrigger = Regex("\\((\\d+) ms since the trigger\\)").find(cap)!!.groupValues[1].toLong()
    assertTrue(cap, sinceTrigger >= 2_520)
  }

  @Test
  fun `the fine drain is on by default on a desktop JVM too, and false switches it off`() {
    assertEquals(true, HotSwanV2Server.fineDrainEnabled())
    System.setProperty("hotswan.fineDrain", "false")
    assertEquals(false, HotSwanV2Server.fineDrainEnabled())
  }
}
