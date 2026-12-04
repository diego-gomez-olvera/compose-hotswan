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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [BridgeClient] against a local bridge that checks `X-HotSwan-Token` the way the IDE plugin does: the token
 * comes from `.hotswan/bridge.json`, and a 401 makes the client re-read that file once before giving up.
 */
class BridgeClientTokenTest {

  private lateinit var server: HttpServer
  private lateinit var projectDir: File

  /** The token value of each request the bridge received, null when the header was absent. */
  private val seenTokens = CopyOnWriteArrayList<String?>()

  /** The token the fake bridge accepts; null accepts anything, like a bridge from before tokens. */
  @Volatile private var acceptedToken: String? = null

  /** Runs once, on the first request, before it is judged: simulates the IDE restarting mid-call. */
  @Volatile private var onFirstRequest: (() -> Unit)? = null

  private val unauthorizedBody = """{"error":"This HotSwan bridge requires the token from .hotswan/bridge.json."}"""

  @Before fun setUp() {
    server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      onFirstRequest?.let {
        onFirstRequest = null
        it()
      }
      val presented = exchange.requestHeaders.getFirst("X-HotSwan-Token")
      seenTokens.add(presented)
      val expected = acceptedToken
      val (code, body) = if (expected == null || presented == expected) {
        200 to """{"ok":true}"""
      } else {
        401 to unauthorizedBody
      }
      val bytes = body.toByteArray()
      exchange.sendResponseHeaders(code, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    projectDir = Files.createTempDirectory("hotswan-mcp-token-test").toFile()
  }

  @After fun tearDown() {
    server.stop(0)
    projectDir.deleteRecursively()
  }

  private fun writeBridgeFile(token: String?) {
    File(projectDir, ".hotswan").mkdirs()
    val tokenField = if (token == null) "" else ""","token":"$token""""
    File(projectDir, ".hotswan/bridge.json")
      .writeText("""{"port":${server.address.port}$tokenField,"projectName":"fake","pid":0}""")
  }

  @Test fun `the token from bridge json is sent as X-HotSwan-Token`() {
    writeBridgeFile("tok-1")
    acceptedToken = "tok-1"
    assertEquals("""{"ok":true}""", BridgeClient(projectDir.path).getStatus())
    assertEquals(listOf<String?>("tok-1"), seenTokens.toList())
  }

  @Test fun `an older bridge json without a token sends no header`() {
    writeBridgeFile(null)
    assertEquals("""{"ok":true}""", BridgeClient(projectDir.path).getStatus())
    assertEquals(1, seenTokens.size)
    assertNull(seenTokens.single())
  }

  @Test fun `a 401 re-reads bridge json once and succeeds with the new token`() {
    writeBridgeFile("old")
    acceptedToken = "new"
    val client = BridgeClient(projectDir.path)
    onFirstRequest = { writeBridgeFile("new") }
    assertEquals("""{"ok":true}""", client.getStatus())
    assertEquals(listOf<String?>("old", "new"), seenTokens.toList())
  }

  @Test fun `a 401 that survives the re-read surfaces the bridge's error body without more retries`() {
    writeBridgeFile("stale")
    acceptedToken = "something-else"
    try {
      BridgeClient(projectDir.path).getStatus()
      fail("a persistent 401 must be an error")
    } catch (e: IllegalStateException) {
      assertTrue(e.message, e.message!!.contains("HTTP 401"))
      assertTrue(e.message, e.message!!.contains(".hotswan/bridge.json"))
    }
    assertEquals("one request, one re-read, then stop", 2, seenTokens.size)
  }

  @Test fun `the cached token is reused across calls`() {
    writeBridgeFile("tok-1")
    acceptedToken = "tok-1"
    val client = BridgeClient(projectDir.path)
    client.getStatus()
    File(projectDir, ".hotswan/bridge.json").delete()
    assertEquals("""{"ok":true}""", client.getStats())
    assertEquals(listOf<String?>("tok-1", "tok-1"), seenTokens.toList())
  }
}
