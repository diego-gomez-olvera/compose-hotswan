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

import androidx.compose.runtime.snapshots.SnapshotStateObserver
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * `handleLiteralPatch`'s invalidation, end to end: what it does, on which thread, and what it does not do.
 *
 * `SnapshotLiteralInvalidationTest` covers that the seam subscribes and invalidates. This file pins three
 * properties of the server:
 *
 *  1. The literal path runs no whole-tree pass, not even as a "just in case" second mechanism, which would
 *     reintroduce per-instance staleness and block the main thread for most of the settle.
 *  2. The bump is main-thread-confined. The map merge happens on the server's socket thread; the snapshot write
 *     must not. Pinned with an executor that defers instead of running inline, so "did it happen before the hop?"
 *     is directly observable; a plain inline executor (which every other literal test uses) cannot tell the two
 *     threads apart and would pass either way.
 *  3. Reload is untouched by this seam. A class-bytes push changes bodies and has its own, the code tokens
 *     ([CodeInvalidationSignal], routed in [CodeTokenReloadRoutingTest]), with the whole-tree force kept for every
 *     shape they cannot reach.
 */
class LiteralPatchInvalidationSeamTest {

  /**
   * Queues instead of running, so a test can inspect the world at the exact moment `handleLiteralPatch` returns its
   * reply to the socket, i.e. before the main thread has run anything. [drain] then plays the queue as the main
   * thread would.
   */
  private class DeferringMainThread : MainThreadExecutor {
    val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) {
      queue.addLast(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      queue.addLast(action)
    }

    /** Runs only what is queued now (the drain poll re-posts itself, which would never terminate). */
    fun drain(rounds: Int = 1) {
      repeat(rounds) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
      }
    }

    /**
     * Runs rounds until nothing re-posts. Deliberately not a round count: the drain poll's own bound is the
     * runtime's business, and a test that hard-codes "10 rounds is the whole drain" would silently go red (as a
     * missing settle, which reads like a broken confirm) the moment that bound changes.
     */
    fun drainUntilQuiet(maxRounds: Int = 500) {
      var rounds = 0
      while (queue.isNotEmpty() && rounds++ < maxRounds) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
      }
    }
  }

  private lateinit var main: DeferringMainThread
  private lateinit var observer: SnapshotStateObserver
  private val notified = mutableListOf<Any>()
  private val logLines = mutableListOf<String>()
  private val originalSink = HotLog.sink

  @Before fun setUp() {
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
    notified.clear()
    logLines.clear()
    main = DeferringMainThread()
    observer = SnapshotStateObserver { it() }
    observer.start()
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> logLines += msg }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    observer.stop()
    observer.clear()
    Interpreter.invalidateLiteralOverlayForTesting()
    Interpreter.takeLiteralReadProbe()
  }

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  private fun server() = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = freePort(),
    mainThread = main,
  )

  private fun patchPayload(patches: Map<String, String>, types: Map<String, String>): ByteArray =
    Protocol.encodeLiteralPatch(Messages.LiteralPatchData(patches = patches, types = types))
      .let { frame -> frame.copyOfRange(5, frame.size) }

  private fun observeLiteral(scope: String, key: String) =
    observer.observeReads(scope, { s -> notified += s }) { Interpreter.literalInt(key, 0) }

  @Test
  fun `THE PIN — a literal patch invalidates via the snapshot seam and runs NO whole-tree pass`() {
    val key = "MainNavigationBar.kt:2762"
    observeLiteral("navBar", key)
    val s = server()
    val reply = s.handleLiteralPatch(patchPayload(mapOf(key to "56"), mapOf(key to "int")))
    assertTrue(reply.ok)
    main.drain()

    assertEquals("the reader — and only the reader — recomposes", listOf<Any>("navBar"), notified)
    assertTrue(
      "the fast path must report the snapshot mechanism: $logLines",
      logLines.any { it.startsWith("literal-patch recompose: snapshot-observed") },
    )
    // The legacy line is emitted by, and only by, the whole-tree branch. Restoring that branch, even as a booster
    // next to the bump, turns this assertion red.
    assertFalse(
      "no whole-tree scope/composition pass may run for a literal-only patch: $logLines",
      logLines.any { it.startsWith("literal-patch recompose: ") && it.contains("composition(s)") },
    )
    assertFalse(
      "the snapshot seam is live here, so the fallback must not be announced: $logLines",
      logLines.any { it.contains("snapshot invalidation unavailable") },
    )
  }

  @Test
  fun `THREAD CONFINEMENT — the socket thread merges the map, only the main-thread hop bumps`() {
    val key = "Home.kt:412"
    observeLiteral("screen", key)
    val s = server()

    // `handleLiteralPatch` runs on the server's socket thread. When it returns, the overlay must already carry the
    // new value (the reply says `patched=1`, and that has to be true) and nothing may have been invalidated yet: a
    // snapshot write from this thread is a silent wrong answer.
    val reply = s.handleLiteralPatch(patchPayload(mapOf(key to "7"), mapOf(key to "int")))
    assertEquals(1, reply.patched)
    assertEquals(7, Interpreter.literalInt(key, 0))
    assertEquals(
      "the bump must not happen on the socket thread — it belongs to the main-thread hop",
      emptyList<Any>(),
      notified,
    )

    main.drain()
    assertEquals("…and it must happen once the hop runs", listOf<Any>("screen"), notified)
  }

  @Test
  fun `the confirm frame still answers — the settle records a real read, not a timeout`() {
    // `literalPatchVerdict` waits a bounded time for this record, and a whole-tree settle can outlast that wait.
    // The record itself is produced by the same settle path either way; what this pins is that the literal path
    // still produces the evidence the confirm reads.
    val key = "Home.kt:412"
    val s = server()
    val reply = s.handleLiteralPatch(patchPayload(mapOf(key to "7"), mapOf(key to "int")))
    assertTrue(reply.reloadGeneration >= 0)
    // The wrapper read happens inside the armed window, as a real recomposition's does.
    Interpreter.literalInt(key, 0)
    main.drainUntilQuiet() // recompose post + the self-reposting drain poll, through to the settle
    val confirm = s.buildReloadConfirm(s.awaitSettle(reply.reloadGeneration, 0))
    assertEquals(1, confirm.literalKeysPatched)
    assertEquals("the key was read by a wrapper, and the confirm must say so", 1, confirm.literalKeysObserved)
  }

  @Test
  fun `a patch nothing reads still invalidates nobody — and is still reported honestly`() {
    val s = server()
    val reply = s.handleLiteralPatch(
      patchPayload(mapOf("res:string:title" to "hi"), mapOf("res:string:title" to "string")),
    )
    main.drain()
    assertEquals(1, reply.patched)
    assertEquals("no wrapper read anything, so no scope may recompose", emptyList<Any>(), notified)
  }
}
