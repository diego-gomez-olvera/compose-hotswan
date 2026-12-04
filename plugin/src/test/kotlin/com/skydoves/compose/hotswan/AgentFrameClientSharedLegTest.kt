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
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * The parts of [AgentFrameClient] that exist because it serves both legs: the JVM `HotSwanV2Server`
 * on Android as well as the KN iOS simulator server. [IosAgentDrivingBridgeTest] covers the
 * iOS-shaped round-trips; this covers what the Android leg adds.
 *
 *  1. A connection that accepts the request and then dies without answering is
 *     [AgentFrameReply.Unavailable] ("your app isn't reachable"), and specifically not
 *     [AgentFrameReply.Unsupported] ("rebuild with a newer runtime"). Those two send a user in
 *     opposite directions, and the EOF case genuinely means the first: an older JVM
 *     `HotSwanV2Server` does not hang up silently on an unknown frame, it writes an
 *     `InterpreterReloadResponse.Failed` first and so lands in the foreign-reply-type branch.
 *  2. [AgentFrameClient.findBounds] gives the adb coordinate fallback a node's bounds from a
 *     semantics dump fetched over this client, with no persistent socket or cached tree.
 */
class AgentFrameClientSharedLegTest {

  // ── a connection that dies mid-request ───────────────────────────────────────────────────────

  @Test fun `a server that accepts then hangs up is Unavailable, not a rebuild-your-app verdict`() {
    withServerThatHangsUp { port ->
      assertEquals(AgentFrameReply.Unavailable, AgentFrameClient.requestSemantics(port))
    }
    withServerThatHangsUp { port ->
      assertEquals(
        AgentFrameReply.Unavailable,
        AgentFrameClient.performAction(port, 1, "click", emptyMap()),
      )
    }
  }

  /** One-shot loopback server: drain the whole framed request, then hang up without writing a byte.
   *  Draining matters: leaving bytes unread makes the OS send RST instead of FIN, which would test
   *  a different failure than the one intended. */
  private fun withServerThatHangsUp(block: (port: Int) -> Unit) {
    val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val accept = thread(isDaemon = true) {
      try {
        server.accept().use { socket ->
          val input = DataInputStream(socket.getInputStream())
          input.readByte()
          val size = input.readInt()
          if (size in 0..65_536) input.readFully(ByteArray(size))
        }
      } catch (_: Exception) {
      }
    }
    try {
      block(server.localPort)
    } finally {
      accept.join(2_000)
      server.close()
    }
  }

  // ── nodeId → bounds against a real dump payload ──────────────────────────────────────────────

  private val dump: String =
    """{"nodeCount":3,"nodes":[""" +
      """{"id":1,"parentId":-1,"text":"root","contentDescription":"","testTag":"",""" +
      """"role":"","bounds":[0,0,1080,2400],"actions":[]},""" +
      """{"id":7,"parentId":1,"text":"Sessions","contentDescription":"","testTag":"tab",""" +
      """"role":"Tab","bounds":[10,20,110,80],"actions":["OnClick"]},""" +
      """{"id":9,"parentId":1,"text":"no rect","contentDescription":"","testTag":"",""" +
      """"role":"","bounds":[],"actions":[]}""" +
      """],"available":true}"""

  @Test fun `findBounds resolves a node's screen rectangle`() {
    assertEquals(listOf(10, 20, 110, 80), AgentFrameClient.findBounds(dump, 7))
    assertEquals(listOf(0, 0, 1080, 2400), AgentFrameClient.findBounds(dump, 1))
  }

  @Test fun `findBounds returns null for an absent node, an empty rect, and a refusal payload`() {
    assertNull("node not in the tree", AgentFrameClient.findBounds(dump, 42))
    assertNull("node present but with no bounds", AgentFrameClient.findBounds(dump, 9))
    assertNull(
      "a degraded dump has no nodes at all",
      AgentFrameClient.findBounds(
        """{"nodeCount":0,"nodes":[],"available":false,"reason":"backgrounded"}""",
        7,
      ),
    )
  }

  @Test fun `findBounds never reports a neighbour's rectangle when the label mimics the wire shape`() {
    // A label is user data: it may contain the very bytes the scan looks for. Missing is fine (the
    // caller then refuses by name); reporting the wrong node's rectangle would tap the wrong thing.
    val hostile =
      """{"nodeCount":2,"nodes":[""" +
        """{"id":5,"parentId":-1,"text":"x\"bounds\":[9,9,9,9]","contentDescription":"","testTag":"",""" +
        """"role":"","bounds":[],"actions":[]},""" +
        """{"id":6,"parentId":5,"text":"","contentDescription":"","testTag":"",""" +
        """"role":"","bounds":[1,2,3,4],"actions":[]}""" +
        """],"available":true}"""
    val resolved = AgentFrameClient.findBounds(hostile, 5)
    assertNull("node 5 has no real rectangle — it must not borrow node 6's", resolved)
    assertEquals(listOf(1, 2, 3, 4), AgentFrameClient.findBounds(hostile, 6))
  }
}
