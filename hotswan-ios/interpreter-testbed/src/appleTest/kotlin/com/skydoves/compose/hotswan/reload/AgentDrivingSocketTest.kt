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

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The agent app-driving frames over a real loopback socket (`macosArm64Test` natively; the booted
 * simulator for `iosSimulatorArm64Test`): a [HotSwanIosSocketServer] binds, a posix client (the shared
 * [hotSwanLoopbackRequest] helper) speaks the `0x13` stats / `0x17` semantics / `0x19` input frames, and
 * the server routes each to [IosAgentDrivingHandler] through the same [HotSwanIosSocketServer] dispatch
 * production uses, alongside (never disturbing) the op-stream reload path. The handler logic and its
 * live-composition interplay are covered deterministically in `IosAgentDrivingHandlerTest` and
 * `SemanticsBridgeRealCompositionTest`; this pins the pipe.
 */
class AgentDrivingSocketTest {

  @BeforeTest
  fun setUp() = resetAll()

  @AfterTest
  fun tearDown() = resetAll()

  private fun resetAll() {
    HotSwanBlocks.clear()
    IosReloadHealthRecorder.resetForTest()
    IosReloadStatsRecorder.resetForTest()
    IosSemanticsProviderRegistry.clear()
  }

  private fun startServer(): HotSwanIosSocketServer {
    val server = HotSwanIosSocketServer(install = HotSwanBlocks::install, runOnComposeThread = { it() })
    val port = server.start()
    assertTrue(port in 8601 until 8621, "server bound a port in the scan range, got $port")
    return server
  }

  private fun payloadText(response: ByteArray): String = response.decodeToString(5, response.size)

  @Test
  fun statsOverLoopbackReflectAnInstallThatWentThroughTheSamePipe() {
    val server = startServer()
    try {
      // Install one op-stream through the real socket path first; the 0x13 ledger must count it.
      val push = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "agent-stats",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val pushReply = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(server.boundPort, push))
      assertTrue(pushReply is OpStreamReloadResponse.Ok && pushReply.installedCount == 1, "arrange: $pushReply")

      val response = hotSwanLoopbackRequest(server.boundPort, byteArrayOf(0x13, 0, 0, 0, 0))
      assertEquals(IosAgentDrivingHandler.FRAME_TYPE_STATS_RESPONSE, response[0])
      val json = payloadText(response)
      assertTrue("\"total\":0" in json, json) // no dispatch counter on Kotlin/Native, so the total is zero by design
      assertTrue("\"platform\":\"ios\"" in json, json)
      assertTrue("\"installedStreams\":1" in json, json)
      assertTrue("\"installedTopN\":[{\"funKey\":$GREETINGV4_KEY,\"count\":1}]" in json, json)
      // HotSwanBlocks.install → IosReloadCrashBackstop.markReloadApplied → the generation advanced.
      assertTrue("\"reloadGeneration\":1" in json, json)
      assertTrue("\"containedCount\":0" in json, json)
    } finally {
      server.stop()
    }
  }

  @Test
  fun semanticsWithoutAProviderDegradesHonestlyAndTheServerKeepsServing() {
    val server = startServer()
    try {
      val response = hotSwanLoopbackRequest(server.boundPort, byteArrayOf(0x17, 0, 0, 0, 0))
      assertEquals(IosAgentDrivingHandler.FRAME_TYPE_SEMANTICS_DATA, response[0])
      val json = payloadText(response)
      assertTrue("\"nodeCount\":0" in json, json)
      assertTrue("\"available\":false" in json, json)
      assertTrue("not exposing a semantics tree" in json, json)

      // The accept loop survives a degraded pull: a stats poll right after still answers.
      val stats = hotSwanLoopbackRequest(server.boundPort, byteArrayOf(0x13, 0, 0, 0, 0))
      assertEquals(IosAgentDrivingHandler.FRAME_TYPE_STATS_RESPONSE, stats[0])
    } finally {
      server.stop()
    }
  }

  @Test
  fun dumpAndClickRoundTripThroughTheRegisteredProviderOnTheComposeHop() {
    // The bridge registration (the seam production's reloadable root wires) feeds the server's dispatch.
    var label = "before"
    var sawArgs: Map<String, String>? = null
    HotSwanSemanticsBridge.register(object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> = listOf(
        IosSemanticsNode(id = 3, parentId = -1, text = label, testTag = "probe", actions = listOf("OnClick")),
      )

      override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult {
        sawArgs = args
        return if (nodeId == 3 && action == "click") {
          label = "after"
          IosInputActionResult(true)
        } else {
          IosInputActionResult(false, "Action '$action' unavailable on node $nodeId")
        }
      }
    })
    val server = startServer()
    try {
      val dump1 = payloadText(hotSwanLoopbackRequest(server.boundPort, byteArrayOf(0x17, 0, 0, 0, 0)))
      assertTrue("\"text\":\"before\"" in dump1, dump1)
      assertTrue("\"testTag\":\"probe\"" in dump1, dump1)

      val clickJson = """{"nodeId":3,"action":"click","args":{"why":"loopback"}}""".encodeToByteArray()
      val click = ByteArray(5 + clickJson.size).also {
        it[0] = 0x19
        it[1] = (clickJson.size ushr 24).toByte()
        it[2] = (clickJson.size ushr 16).toByte()
        it[3] = (clickJson.size ushr 8).toByte()
        it[4] = clickJson.size.toByte()
        clickJson.copyInto(it, 5)
      }
      val reply = hotSwanLoopbackRequest(server.boundPort, click)
      assertEquals(IosAgentDrivingHandler.FRAME_TYPE_INPUT_ACTION_RESPONSE, reply[0])
      assertEquals("{\"success\":true}", payloadText(reply))
      assertEquals(mapOf("why" to "loopback"), sawArgs, "args must cross the wire verbatim")

      // Observe, act, verify over the same socket: the next dump reflects the action.
      val dump2 = payloadText(hotSwanLoopbackRequest(server.boundPort, byteArrayOf(0x17, 0, 0, 0, 0)))
      assertTrue("\"text\":\"after\"" in dump2, dump2)
    } finally {
      server.stop()
    }
  }

  @Test
  fun malformedInputActionPayloadFailsHonestlyOverTheWire() {
    val server = startServer()
    try {
      val garbage = "definitely-not-json".encodeToByteArray()
      val frame = ByteArray(5 + garbage.size).also {
        it[0] = 0x19
        it[1] = (garbage.size ushr 24).toByte()
        it[2] = (garbage.size ushr 16).toByte()
        it[3] = (garbage.size ushr 8).toByte()
        it[4] = garbage.size.toByte()
        garbage.copyInto(it, 5)
      }
      val reply = hotSwanLoopbackRequest(server.boundPort, frame)
      assertEquals(IosAgentDrivingHandler.FRAME_TYPE_INPUT_ACTION_RESPONSE, reply[0])
      assertTrue("\"success\":false" in payloadText(reply), payloadText(reply))

      // And the op-stream reload path is untouched by the new dispatch arms.
      val push = OpStreamTestEncoder.encodeRequest(
        OpStreamReloadRequest(
          buildId = "after-agent-frames",
          pluginVersion = "2.0.0",
          streams = mapOf(GREETINGV4_KEY to worldViaThunkOpStream),
          valueParamCounts = mapOf(GREETINGV4_KEY to 1),
        ),
      )
      val ok = OpStreamTestEncoder.decodeResponse(hotSwanLoopbackRequest(server.boundPort, push))
      assertTrue(ok is OpStreamReloadResponse.Ok && ok.installedCount == 1, "op-stream path intact, was $ok")
    } finally {
      server.stop()
    }
  }
}
