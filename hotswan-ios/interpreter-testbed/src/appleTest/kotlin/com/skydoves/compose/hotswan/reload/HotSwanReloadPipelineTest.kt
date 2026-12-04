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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The full device receive path on the simulator (`iosSimulatorArm64Test`).
 *
 * [HotSwanIosSocketServerTest] covers a frame flowing over a real loopback socket into an injected
 * installer without a composition; [OpStreamReloadHandlerTest] covers the install driving a live
 * composition deterministically (no socket). This test joins them: a socket-pushed op-stream is
 * installed over the real posix pipe and drives a real `@Composable` exit on a live composition, with
 * state preserved, on the actual Kotlin/Native target.
 *
 * ## Why this is deadlock-free
 * The composition runs on the test thread; `advance()` brings it to a settled, idle baseline before the
 * push. Then [hotSwanLoopbackRequest] (test thread) blocks on `recv` while the socket server's
 * background worker runs [HotSwanBlocks.install] inline (`runOnComposeThread = { it() }`). Because the
 * composition is idle between advances, the worker reading the settled slot-table shape inside
 * `install` ([SlotKeyDiffer.capture], the gate arm) is race-free. After the `Ok` response, the test
 * thread nudges (`interpreterGeneration++`) and calls `advance()` so the reloadable composable
 * recomposes and the installed op-stream drives the exit. In production the install hops to the main
 * thread with `dispatch_sync(dispatch_get_main_queue())`, because a concurrent main thread mutates the
 * slot table; here the inline runner satisfies the same synchronous contract (the installed count is
 * read right after the block returns), so the `Ok(installedCount = 1)` reply shows the hop ran
 * synchronously.
 */
class HotSwanReloadPipelineTest {

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  /** A reload stream that exits into the real @Composable [Label] with [text] as its arg (outer counter kept). */
  private fun labelStream(text: String): OpStream =
    OpStream(
      intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
      arrayOf("World", text),
    )

  /**
   * A deliberately mis-shaped stream (remembers twice where the baseline remembers once), the same
   * misalignment [InstallGateTest] uses. It runs without error but lands an extra slot in the restart
   * group, so its slot structure diverges from the compiled baseline's and the install-time gate must
   * catch it.
   */
  private val misalignedExtraStateStream: OpStream =
    OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

  /** Build a full `0x1B` reload-request frame carrying [stream] for [GREETINGV3_KEY] (1 value param = `Sink`). */
  private fun reloadFrame(stream: OpStream): ByteArray =
    OpStreamTestEncoder.encodeRequest(
      OpStreamReloadRequest(
        buildId = "p3",
        pluginVersion = "2.0.0",
        streams = mapOf(GREETINGV3_KEY to stream),
        valueParamCounts = mapOf(GREETINGV3_KEY to 1),
      ),
    )

  @Test
  fun socketPushInstallsAndDrivesRealExitOnLiveCompositionPreservingState() = runComposition {
    // Register LABEL_ID into the cross-module exit registry so the socket-driven reload's
    // OP_INVOKE_COMPOSABLE takes the production registry path (not just the single-module bridge fallback).
    HotSwanExitRegistrar.registerAll()

    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text, "settled compiled baseline (state = 5) BEFORE any push")

    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      assertTrue(port in 8601 until 8621, "server bound a port in the scan range, got $port")

      // ── Push 1 over the real loopback socket ───────────────────────────────────────────────────────
      // The test thread blocks in recv while the server's worker runs HotSwanBlocks.install inline. The
      // composition is idle (settled at "Hello 5"), so the worker's gate-arm slot-table read is race-free.
      val response1 =
        OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, reloadFrame(labelViaComposableOpStream)))
      assertTrue(response1 is OpStreamReloadResponse.Ok, "socket push #1 → Ok, was $response1")
      // installedCount == 1 shows the synchronous-hop contract held (install ran and returned before the reply).
      assertEquals(1, response1.installedCount, "exactly one stream installed over the wire")

      // Nudge and settle: GreetingV3 recomposes and the socket-installed op-stream drives the real exit.
      Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
      advance()

      // (1) The outer interpreter counter survived the socket-driven reload (slot fidelity through the exit body).
      assertEquals("World 5", sink.text, "outer counter preserved across the socket-driven reload")
      // (2) The socket-pushed op-stream drove the real compiled @Composable Label (its own remember ran; a
      //     non-null token is only possible with a genuine composer threaded through the reloaded body).
      assertEquals(
        "Hi from Label",
        LabelRecorder.lastText,
        "the socket-pushed op-stream drove the REAL @Composable Label EXIT",
      )
      val token1 = LabelRecorder.rememberToken
      val invocations1 = LabelRecorder.invocations
      assertNotNull(token1, "Label did its OWN remember (a real composer threaded through the socket-driven reload)")
      assertTrue(invocations1 >= 1, "Label executed")

      // ── Push 2: a different-arg Label stream over the same server ──────────────────────────────────
      // Label's input changed, so it re-executes; its remember slot must persist across the socket-driven
      // block swap (same GREETINGV3_KEY group), giving the same token.
      val response2 =
        OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, reloadFrame(labelStream("Hi again"))))
      assertTrue(
        response2 is OpStreamReloadResponse.Ok && response2.installedCount == 1,
        "socket push #2 → Ok(1), was $response2",
      )

      Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
      advance()

      assertEquals("World 5", sink.text, "outer counter STILL preserved across the second socket-driven reload")
      assertEquals("Hi again", LabelRecorder.lastText, "Label re-executed with the new arg (input changed)")
      assertTrue(LabelRecorder.invocations > invocations1, "Label re-executed on the second push")
      assertSame(
        token1,
        LabelRecorder.rememberToken,
        "Label's remember slot PERSISTED across the socket-driven reload — the interpreter threaded a REAL " +
          "composer into a stable group (a one-shot would re-remember a fresh token)",
      )
    } finally {
      server.stop()
    }
  }

  @Test
  fun socketPushOfMisShapedStreamIsRevertedByTheGate() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
    advance()
    assertEquals("Hello 7", sink.text, "settled compiled baseline (state = 7) BEFORE the push")

    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    try {
      assertTrue(port in 8601 until 8621, "server bound a port in the scan range, got $port")

      // Socket-push a mis-shaped stream (extra remember slot). It is well-formed, so install accepts it and
      // arms the gate against the baseline shape it captures on the worker (composition idle, race-free).
      val response =
        OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(port, reloadFrame(misalignedExtraStateStream)))
      assertTrue(
        response is OpStreamReloadResponse.Ok && response.installedCount == 1,
        "a well-formed (but mis-shaped) stream installs over the socket → Ok(1), was $response",
      )

      Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
      advance()
      // The corrupt reload rendered: the extra fresh state read 0, silently dropping the preserved 7.
      assertEquals("World 0", sink.text, "mis-shaped reload renders (silently corrupt) before the gate runs")

      // The post-settle gate, driven on the test thread as InstallGateTest does: the reloaded slot
      // structure (2 remembers) diverges from the baseline (1), so it rejects and reverts.
      val kept = HotSwanBlocks.finishReloadGate(GREETINGV3_KEY)
      assertFalse(kept, "the mis-shaped reload delivered over the socket must be REJECTED by the install-time gate")

      advance()
      assertEquals(
        "Hello 7",
        sink.text,
        "gate REVERTED to the compiled baseline (state preserved), NOT the socket-pushed corrupt reload",
      )
    } finally {
      server.stop()
    }
  }
}
