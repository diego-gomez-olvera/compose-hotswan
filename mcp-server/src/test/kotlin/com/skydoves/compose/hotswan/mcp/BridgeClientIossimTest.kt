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
package com.skydoves.compose.hotswan.mcp

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * The MCP transport half of the iossim target extension: [BridgeClient] against a local fake HTTP
 * bridge (a real `com.sun.net.httpserver.HttpServer` on `127.0.0.1`, discovered through a temp
 * project dir's `.hotswan/bridge.json`, the same way the real plugin publishes its port). The MCP
 * tools are deliberate raw-JSON passthroughs, so what these pin is the load-bearing part: each tool's
 * endpoint + request body reaches the bridge intact (an `iossim:<UDID>` serial crosses verbatim; a
 * click body carries the nodeId the iOS leg requires), and the bridge's iossim-annotated replies
 * (`target`, `available`/`reason`, the `ios` stats legs) come back to the agent unrewritten.
 */
class BridgeClientIossimTest {

  private lateinit var server: HttpServer
  private lateinit var projectDir: File
  private lateinit var client: BridgeClient

  /** endpoint path → the request body it received (empty string for GET / bodyless POST). */
  private val seenBodies = ConcurrentHashMap<String, String>()

  /** endpoint path → the canned reply to serve. */
  private val replies = ConcurrentHashMap<String, String>()

  private val udid = "A1B2C3D4-0000-4000-8000-000000000002"

  @Before
  fun setUp() {
    server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      val path = exchange.requestURI.path
      seenBodies[path] = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
      val body = (replies[path] ?: """{"error":"no canned reply for $path"}""").toByteArray(Charsets.UTF_8)
      exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
      exchange.sendResponseHeaders(200, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()
    // The real discovery path: BridgeClient reads `<projectDir>/.hotswan/bridge.json` for the port.
    projectDir = Files.createTempDirectory("hotswan-mcp-iossim-test").toFile()
    File(projectDir, ".hotswan").mkdirs()
    File(projectDir, ".hotswan/bridge.json")
      .writeText("""{"port":${server.address.port},"projectName":"fake","pid":0}""")
    client = BridgeClient(projectDir.absolutePath)
  }

  @After
  fun tearDown() {
    server.stop(0)
    projectDir.deleteRecursively()
  }

  @Test
  fun `list devices passes an iossim entry through verbatim for the agent to select`() {
    val devices = """[{"serial":"emulator-5554","model":"sdk_gphone64","displayName":"Pixel"},""" +
      """{"serial":"iossim:$udid","model":"iPhone16-iOS265","displayName":"iPhone16-iOS265"}]"""
    replies["/api/devices"] = devices
    assertEquals(devices, client.listDevices())
  }

  @Test
  fun `selecting an iossim target sends the serial to the bridge unrewritten`() {
    replies["/api/select-devices"] = """{"success":true}"""
    client.selectDevices(listOf("iossim:$udid"))
    assertEquals("""{"serials":["iossim:$udid"]}""", seenBodies["/api/select-devices"])
  }

  @Test
  fun `the semantic tree tool hits its endpoint and keeps the ios annotations intact`() {
    val dump = """{"nodeCount":1,"nodes":[{"id":1,"parentId":-1,"text":"hi","contentDescription":"",""" +
      """"testTag":"","role":"Button","bounds":[0,0,10,10],"actions":["OnClick"]}],""" +
      """"available":true,"target":"ios(${udid.take(8)})"}"""
    replies["/api/semantics"] = dump
    assertEquals(dump, client.getSemanticTree())
    assertEquals("GET body is empty", "", seenBodies["/api/semantics"])
  }

  @Test
  fun `a click carries the nodeId the iOS semantics-action path requires`() {
    val reply = """{"success":true,"method":"semantics","target":"ios(${udid.take(8)})"}"""
    replies["/api/input/click"] = reply
    assertEquals(reply, client.click(nodeId = 7, x = null, y = null))
    assertEquals("""{"nodeId":7}""", seenBodies["/api/input/click"])
  }

  @Test
  fun `an unsupported-runtime degradation reaches the agent as data - never as a thrown error`() {
    val degraded = """{"available":false,"reason":"the iOS runtime predates the agent semantics """ +
      """frames (0x17) — update the HotSwan iOS runtime","target":"ios(${udid.take(8)})"}"""
    replies["/api/semantics"] = degraded
    // HTTP 200 + honest JSON: the passthrough contract means the agent sees the reason verbatim.
    assertEquals(degraded, client.getSemanticTree())
  }

  @Test
  fun `the stats tool passes the appended ios legs through`() {
    val stats = """{"available":true,"total":10,"tracked":2,"rateHz":1.0,"receivedAtMs":5,""" +
      """"topN":[],"ios":[{"target":"ios(${udid.take(8)})","available":true,""" +
      """"stats":{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":2,""" +
      """"installedStreams":3,"installedKeys":1,"installedTopN":[{"funKey":9,"count":3}],""" +
      """"containedCount":0}}]}"""
    replies["/api/stats"] = stats
    assertEquals(stats, client.getStats())
  }

  @Test
  fun `the screenshot tool posts to its endpoint and keeps the ios target annotation`() {
    val reply = """{"screenshotPath":"/tmp/shot.png","snapshotId":3,"target":"ios(${udid.take(8)})"}"""
    replies["/api/screenshot"] = reply
    assertEquals(reply, client.takeScreenshot())
    assertTrue(seenBodies.containsKey("/api/screenshot"))
  }

  @Test
  fun `type and scrollToIndex bodies carry what the iOS semantics actions need`() {
    replies["/api/input/type"] = """{"success":true,"method":"semantics","target":"ios(${udid.take(8)})"}"""
    client.typeText(text = "hello \"world\"", nodeId = 4)
    assertEquals("""{"text":"hello \"world\"","nodeId":4}""", seenBodies["/api/input/type"])

    replies["/api/input/scrolltoindex"] = """{"success":true,"method":"semantics","index":11}"""
    client.scrollToIndex(nodeId = 6, index = 11)
    assertEquals("""{"nodeId":6,"index":11}""", seenBodies["/api/input/scrolltoindex"])
  }
}
