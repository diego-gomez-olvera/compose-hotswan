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
import kotlin.test.assertTrue

/**
 * Deterministic tests (no sockets, no threads) for [OpStreamReloadHandler], which takes the raw bytes
 * of a reload-request frame, decodes it, installs each op-stream into the live composition, and
 * returns the response bytes. This covers the producer, wire bytes, decode, install, preserved state
 * and response, minus the posix pipe (covered by its own `appleTest`). The frame is built by
 * [OpStreamTestEncoder] (the Kotlin/Native mirror of the JVM host encoder), pinned to the shipping
 * decoder by [roundTripEncoderPinsShippingDecoder].
 */
class OpStreamReloadHandlerTest {

  @AfterTest
  fun tearDown() = HotSwanBlocks.clear()

  private fun greetingV4ReloadRequest(): OpStreamReloadRequest =
    OpStreamReloadRequest(
      buildId = "t3-build",
      pluginVersion = "2.0.0",
      streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
      valueParamCounts = mapOf(GREETINGV4_KEY to 1),
    )

  @Test
  fun handleFrameReloadsViaWireBytesPreservingState() = runComposition {
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text, "baseline compiled body")

    // Producer op-stream → wire frame → the handler (as the socket server would call it).
    val frame = OpStreamTestEncoder.encodeRequest(greetingV4ReloadRequest())
    val responseBytes = OpStreamReloadHandler.handleFrame(frame, HotSwanBlocks::install)
    advance()

    // #5 = remember counter preserved across the wire reload; "World#" = the installed op-stream body ran.
    assertEquals("World#5", sink.text, "reload applied from decoded frame, state preserved")

    val response = OpStreamTestEncoder.decodeResponse(responseBytes)
    assertTrue(response is OpStreamReloadResponse.Ok, "response is Ok, was $response")
    assertEquals(1, response.installedCount, "exactly one stream installed")
  }

  @Test
  fun roundTripEncoderPinsShippingDecoder() {
    // The test encoder must be the exact inverse of the shipping decoder, so every frame a test sends
    // is well-formed against the one spec (endianness, UTF-8, const tags, valueParamCount).
    val request = greetingV4ReloadRequest()
    val decoded = OpStreamReloadCodec.decodeRequest(OpStreamTestEncoder.encodeRequest(request))
    assertTrue(decoded != null, "encoded frame decodes")
    assertEquals(request.buildId, decoded.buildId)
    assertEquals(request.pluginVersion, decoded.pluginVersion)
    assertEquals(request.streams.keys, decoded.streams.keys)
    val original = request.streams.getValue(GREETINGV4_KEY)
    val roundTripped = decoded.streams.getValue(GREETINGV4_KEY)
    assertTrue(original.ops.contentEquals(roundTripped.ops), "ops survive round-trip")
    assertTrue(original.consts.contentEquals(roundTripped.consts), "consts survive round-trip")
    assertEquals(1, decoded.valueParamCounts[GREETINGV4_KEY], "vpc survives round-trip")
  }

  @Test
  fun handleFrameRejectsCorruptFrameWithFailedResponse() = runComposition {
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
    advance()
    assertEquals("Hello 7", sink.text)

    // A truncated or garbage frame must decode to null: Failed response, baseline untouched, no crash.
    val response = OpStreamReloadHandler.handleFrame(byteArrayOf(0x1B, 0, 0, 0, 99, 1, 2, 3), HotSwanBlocks::install)
    advance()
    assertEquals("Hello 7", sink.text, "corrupt frame kept baseline (fail-safe)")
    val decoded = OpStreamTestEncoder.decodeResponse(response)
    assertTrue(decoded is OpStreamReloadResponse.Failed, "corrupt frame → Failed, was $decoded")
  }

  @Test
  fun handleFrameRejectsAbsurdElementCountsWithoutAllocating() {
    // A tiny but well-typed frame declaring opsCount = Int.MAX_VALUE must be rejected by the codec's
    // count bound (checked against the bytes remaining) before it attempts a multi-GB IntArray
    // allocation, so the reply is Failed, never an OutOfMemoryError. Layout: buildId="" pluginVersion=""
    // mapSize=1 funKey=0 opsCount=0x7FFFFFFF (payload = 20 bytes).
    val absurd = byteArrayOf(
      0x1B, 0, 0, 0, 0x14,
      0, 0, 0, 0,
      0, 0, 0, 0,
      0, 0, 0, 1,
      0, 0, 0, 0,
      0x7F, -1, -1, -1,
    )
    val response = OpStreamTestEncoder.decodeResponse(OpStreamReloadHandler.handleFrame(absurd, HotSwanBlocks::install))
    assertTrue(response is OpStreamReloadResponse.Failed, "absurd count → Failed (no OOM), was $response")
  }

  @Test
  fun handleReportsTheFunKeysTheInstallerRefused() {
    // `installedCount` alone cannot say which streams a device threw away, so the handler also returns
    // the refused funKeys. Some streams install and some are rejected by `HotSwanBlocks.install` (an op
    // id its registries lack), as on a real device.
    val request = OpStreamReloadRequest(
      buildId = "t3-build",
      pluginVersion = "2.0.0",
      streams = mapOf(
        11 to worldViaThunkOpStream,
        22 to worldViaThunkOpStream,
        33 to worldViaThunkOpStream,
      ),
      valueParamCounts = mapOf(11 to 1, 22 to 1, 33 to 1),
    )
    val response = OpStreamReloadHandler.handle(request, install = { funKey, _, _ -> funKey == 22 })

    assertTrue(response is OpStreamReloadResponse.Ok, "response is Ok, was $response")
    assertEquals(1, response.installedCount, "only funKey 22 installed")
    assertEquals(listOf(11, 33), response.rejectedFunKeys, "the refused funKeys are named, in push order")
  }

  @Test
  fun handleReportsAnEmptyRejectionListWhenEverythingInstalls() {
    // A clean reload reports nothing rejected, which the codec then encodes with no trailer at all.
    val response = OpStreamReloadHandler.handle(greetingV4ReloadRequest(), install = { _, _, _ -> true })
    assertTrue(response is OpStreamReloadResponse.Ok, "response is Ok, was $response")
    assertEquals(1, response.installedCount)
    assertTrue(response.rejectedFunKeys.isEmpty(), "nothing rejected, was ${response.rejectedFunKeys}")
  }

  @Test
  fun installRunsThroughTheSuppliedComposeThreadExecutor() = runComposition {
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 3 }
    advance()

    // The production server hops install to the main thread via this seam (dispatch_sync(main)); the
    // handler must route all install work through it and honor the synchronous contract.
    var executorInvocations = 0
    val frame = OpStreamTestEncoder.encodeRequest(greetingV4ReloadRequest())
    OpStreamReloadHandler.handleFrame(frame, HotSwanBlocks::install) { block ->
      executorInvocations++
      block()
    }
    advance()

    assertEquals(1, executorInvocations, "install routed through the injected compose-thread executor")
    assertEquals("World#3", sink.text, "reload applied on the executor, state preserved")
  }
}
