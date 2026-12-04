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

import com.skydoves.compose.hotswan.bridge.AgentFrameClient
import com.skydoves.compose.hotswan.bridge.AgentFrameReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The iOS legs of the agent app-driving endpoints (`/api/semantics`, `/api/input/…`, `/api/stats`):
 * [AgentFrameClient]'s `0x17` semantics / `0x19` input-action / `0x13` stats round-trips against the KN
 * simulator reload server, pinned with the same one-shot loopback fake [IosReloadHealthBridgeTest]
 * uses: the request frame the client actually sends (type byte plus the `InputActionRequest` JSON
 * body the KN parser must read back), the reply passthrough, and the three-way honest
 * classification. Expected reply → [AgentFrameReply.Data]; an older runtime's foreign reply type (its
 * op-stream handler answers `0x1C` Failed for any unknown frame) → [AgentFrameReply.Unsupported];
 * nothing reachable or an oversized reply → [AgentFrameReply.Unavailable]. Never an exception, never
 * a fake success.
 */
class IosAgentDrivingBridgeTest {

  // ───────────────────────────── request-frame correctness ─────────────────────────────

  @Test fun `the semantics pull sends a no-payload 0x17 and passes the device dump through verbatim`() {
    val dump = """{"nodeCount":1,"nodes":[{"id":1,"parentId":-1,"text":"hi","contentDescription":"",""" +
      """"testTag":"","role":"","bounds":[],"actions":["OnClick"]}],"available":true}"""
    val (reply, seenType, seenPayload) = roundTripAgainstFakeServer(
      replyType = 0x18,
      replyPayload = dump.toByteArray(),
    ) { port -> AgentFrameClient.requestSemantics(port) }
    assertEquals("the pull must send the 0x17 semantics request", 0x17, seenType)
    assertEquals("a semantics request carries no payload", 0, seenPayload.size)
    assertEquals(AgentFrameReply.Data(dump), reply)
  }

  @Test fun `the stats pull sends a no-payload 0x13 and passes the device counters through verbatim`() {
    val stats = """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":3,""" +
      """"installedStreams":5,"installedKeys":2,"installedTopN":[],"containedCount":0}"""
    val (reply, seenType, seenPayload) = roundTripAgainstFakeServer(
      replyType = 0x14,
      replyPayload = stats.toByteArray(),
    ) { port -> AgentFrameClient.requestStats(port) }
    assertEquals("the pull must send the 0x13 stats request", 0x13, seenType)
    assertEquals(0, seenPayload.size)
    assertEquals(AgentFrameReply.Data(stats), reply)
  }

  @Test fun `an input action sends the InputActionRequest JSON the KN parser reads back`() {
    val (reply, seenType, seenPayload) = roundTripAgainstFakeServer(
      replyType = 0x1A,
      replyPayload = """{"success":true}""".toByteArray(),
    ) { port -> AgentFrameClient.performAction(port, nodeId = 7, action = "click", args = emptyMap()) }
    assertEquals("the action must send the 0x19 input-action request", 0x19, seenType)
    assertEquals(
      """{"nodeId":7,"action":"click","args":{}}""",
      String(seenPayload, Charsets.UTF_8),
    )
    assertEquals(AgentFrameReply.Data("""{"success":true}"""), reply)
  }

  @Test fun `action args are carried in request order and failure replies pass through verbatim`() {
    val failure = """{"success":false,"errorMessage":"Node 5 not found"}"""
    val (reply, _, seenPayload) = roundTripAgainstFakeServer(
      replyType = 0x1A,
      replyPayload = failure.toByteArray(),
    ) { port ->
      AgentFrameClient.performAction(
        port,
        nodeId = 5,
        action = "scroll",
        args = linkedMapOf("dx" to "0.0", "dy" to "600.0"),
      )
    }
    assertEquals(
      """{"nodeId":5,"action":"scroll","args":{"dx":"0.0","dy":"600.0"}}""",
      String(seenPayload, Charsets.UTF_8),
    )
    // The device's honest failure is the endpoint's answer: the client never rewrites an outcome.
    assertEquals(AgentFrameReply.Data(failure), reply)
  }

  @Test fun `buildInputActionJson escapes text args so the KN scanner reads back what the agent typed`() {
    assertEquals(
      """{"nodeId":3,"action":"setText","args":{"text":"a\"b\\c\nd\te"}}""",
      AgentFrameClient.buildInputActionJson(3, "setText", mapOf("text" to "a\"b\\c\nd\te")),
    )
    // Control characters below 0x20 go out as \\u escapes - the KN scanner's \\uXXXX arm reads them back.
    assertEquals(
      "{\"nodeId\":1,\"action\":\"setText\",\"args\":{\"text\":\"\\u0001\"}}",
      AgentFrameClient.buildInputActionJson(1, "setText", mapOf("text" to "\u0001")),
    )
  }

  // ───────────────────────────── honest degradation ─────────────────────────────

  @Test fun `an OLD runtime's op-stream Failed reply classifies as Unsupported - not an error`() {
    // A KN server that predates the agent frames routes any unknown type to its op-stream handler,
    // which answers an 0x1C OPSTREAM_RELOAD_RESPONSE: the reply-type mismatch is the signal.
    for (poll in listOf<(Int) -> AgentFrameReply>(
      { AgentFrameClient.requestSemantics(it) },
      { AgentFrameClient.requestStats(it) },
      { AgentFrameClient.performAction(it, 1, "click", emptyMap()) },
    )) {
      val (reply, _, _) =
        roundTripAgainstFakeServer(replyType = 0x1C, replyPayload = byteArrayOf(0, 0, 0, 0), poll = poll)
      assertEquals(AgentFrameReply.Unsupported, reply)
    }
  }

  @Test fun `nothing listening classifies as Unavailable`() {
    val freePort = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort } // bound then released: guaranteed dead.
    assertEquals(AgentFrameReply.Unavailable, AgentFrameClient.requestSemantics(freePort))
    assertEquals(AgentFrameReply.Unavailable, AgentFrameClient.requestStats(freePort))
    assertEquals(AgentFrameReply.Unavailable, AgentFrameClient.performAction(freePort, 1, "click", emptyMap()))
  }

  @Test fun `an insane declared reply size classifies as Unavailable instead of allocating it`() {
    val (reply, _, _) = roundTripAgainstFakeServer(
      replyType = 0x14,
      replyPayload = ByteArray(0),
      declaredSizeOverride = Int.MAX_VALUE,
    ) { port -> AgentFrameClient.requestStats(port) }
    assertEquals(AgentFrameReply.Unavailable, reply)
  }

  // ───────────────────────────── the one-shot loopback fake ─────────────────────────────

  /**
   * Serve exactly one framed request on an ephemeral loopback port: read `[type][size][payload]`,
   * reply `[replyType][size][replyPayload]` (or a lying [declaredSizeOverride] header for the
   * bounds test), and hand back what the client sent, asserted on the test thread.
   */
  private fun <T> roundTripAgainstFakeServer(
    replyType: Int,
    replyPayload: ByteArray,
    declaredSizeOverride: Int? = null,
    poll: (port: Int) -> T,
  ): Triple<T, Int, ByteArray> {
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      val seenType = AtomicInteger(-1)
      val seenPayload = AtomicReference<ByteArray>(ByteArray(0))
      val worker = thread(isDaemon = true) {
        runCatching {
          server.accept().use { socket ->
            val input = DataInputStream(socket.getInputStream())
            seenType.set(input.readByte().toInt())
            val size = input.readInt()
            if (size > 0) {
              val payload = ByteArray(size)
              input.readFully(payload)
              seenPayload.set(payload)
            }
            val declared = declaredSizeOverride ?: replyPayload.size
            val out = socket.getOutputStream()
            out.write(
              byteArrayOf(
                replyType.toByte(),
                (declared ushr 24).toByte(),
                (declared ushr 16).toByte(),
                (declared ushr 8).toByte(),
                declared.toByte(),
              ),
            )
            out.write(replyPayload)
            out.flush()
          }
        }
      }
      val result = poll(server.localPort)
      worker.join(5_000)
      assertTrue("the fake server must have served the one connection", !worker.isAlive)
      return Triple(result, seenType.get(), seenPayload.get())
    }
  }
}
