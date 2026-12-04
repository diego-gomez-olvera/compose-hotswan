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
package com.skydoves.compose.hotswan.bridge

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * [GuardedHttpServer] over a real loopback socket: the same guard the IDE runs, in front of dummy handlers.
 * Host and Origin are restricted headers in [HttpURLConnection], so those cases go over a raw [Socket].
 */
class GuardedHttpServerSocketTest {

  private val token = BridgeAuth.newToken()
  private val paletteToken = BridgeAuth.newToken()
  private val reached = AtomicInteger(0)
  private val failures = CopyOnWriteArrayList<String>()
  private val executor = Executors.newFixedThreadPool(2)
  private lateinit var server: GuardedHttpServer

  @Before fun setUp() {
    server = GuardedHttpServer.bindLoopback(token, paletteToken) { message, cause -> failures.add("$message: $cause") }
    server.createContext("/api/echo") { exchange ->
      reached.incrementAndGet()
      val bytes = "{\"ok\":true}".toByteArray()
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.createContext("/api/boom") { _ -> error("handler blew up") }
    for (context in listOf("/api/palette/session", "/api/palette/show")) {
      server.createContext(context) { exchange ->
        reached.incrementAndGet()
        exchange.sendResponseHeaders(200, -1)
      }
    }
    server.createContext(BridgeAuth.PUBLIC_ASSET_CONTEXT) { exchange ->
      reached.incrementAndGet()
      exchange.sendResponseHeaders(200, -1)
    }
    server.start(executor)
  }

  @After fun tearDown() {
    server.stop()
    executor.shutdownNow()
  }

  private fun get(path: String, headerToken: String? = null): Pair<Int, String> {
    val conn = URI("http://127.0.0.1:${server.port}$path").toURL().openConnection() as HttpURLConnection
    headerToken?.let { conn.setRequestProperty(BridgeAuth.TOKEN_HEADER, it) }
    val code = conn.responseCode
    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
    return code to body
  }

  /** The status code of a hand-written request, so Host, Origin and the method can be anything. */
  private fun raw(path: String, vararg headers: String, method: String = "GET"): Int = Socket("127.0.0.1", server.port).use { socket ->
    val request = buildString {
      append("$method $path HTTP/1.1\r\n")
      headers.forEach { append(it).append("\r\n") }
      append("Connection: close\r\n\r\n")
    }
    socket.getOutputStream().write(request.toByteArray())
    val statusLine = socket.getInputStream().bufferedReader().readLine()
    statusLine.split(' ')[1].toInt()
  }

  @Test fun `no token is 401 with the remedy in a JSON body, and the handler never runs`() {
    val (code, body) = get("/api/echo")
    assertEquals(401, code)
    assertTrue(body, body.startsWith("{\"error\":") && body.contains(".hotswan/bridge.json"))
    assertEquals(0, reached.get())
  }

  @Test fun `a wrong token is 401`() {
    assertEquals(401, get("/api/echo", headerToken = "wrong").first)
    assertEquals(401, get("/api/echo?token=wrong").first)
    assertEquals(0, reached.get())
  }

  @Test fun `the right token in the header reaches the handler`() {
    assertEquals(200 to "{\"ok\":true}", get("/api/echo", headerToken = token))
    assertEquals(1, reached.get())
  }

  @Test fun `the right token in the query reaches the handler`() {
    assertEquals(200, get("/api/echo?token=$token").first)
    assertEquals(1, reached.get())
  }

  @Test fun `the policy follows the registered context, not the request path`() {
    // `/api/echoX` is routed to the `/api/echo` context, so it is guarded like it.
    assertEquals(401, get("/api/echoX").first)
    assertEquals(0, reached.get())
  }

  @Test fun `a foreign Host is 403 even with the right token`() {
    assertEquals(403, raw("/api/echo", "Host: evil.example:${server.port}", "${BridgeAuth.TOKEN_HEADER}: $token"))
    assertEquals(0, reached.get())
  }

  @Test fun `a localhost Host is allowed`() {
    assertEquals(200, raw("/api/echo", "Host: localhost:${server.port}", "${BridgeAuth.TOKEN_HEADER}: $token"))
  }

  @Test fun `a foreign Origin is 403 even with the right token`() {
    val code = raw(
      "/api/echo",
      "Host: 127.0.0.1:${server.port}",
      "Origin: https://evil.example",
      "${BridgeAuth.TOKEN_HEADER}: $token",
    )
    assertEquals(403, code)
    assertEquals(0, reached.get())
  }

  @Test fun `the bridge's own Origin is allowed`() {
    val code = raw(
      "/api/echo",
      "Host: 127.0.0.1:${server.port}",
      "Origin: http://127.0.0.1:${server.port}",
      "${BridgeAuth.TOKEN_HEADER}: $token",
    )
    assertEquals(200, code)
  }

  @Test fun `no Origin is allowed`() {
    assertEquals(200, raw("/api/echo", "Host: 127.0.0.1:${server.port}", "${BridgeAuth.TOKEN_HEADER}: $token"))
  }

  @Test fun `the palette assets need no token but are refused under a rebound Host`() {
    assertEquals(200, raw("/palette/app.js", "Host: 127.0.0.1:${server.port}"))
    assertEquals(403, raw("/palette/app.js", "Host: evil.example:${server.port}"))
  }

  @Test fun `every method is refused without the token, preflight included`() {
    for (method in listOf("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD")) {
      assertEquals(method, 401, raw("/api/echo", "Host: 127.0.0.1:${server.port}", "Content-Length: 0", method = method))
    }
    assertEquals(0, reached.get())
    assertEquals("a refusal is not a failure, HEAD included: $failures", 0, failures.size)
  }

  @Test fun `the palette token reaches a palette page route but not one that registers edits`() {
    assertEquals(200, get("/api/palette/session", headerToken = paletteToken).first)
    assertEquals(401, get("/api/palette/show", headerToken = paletteToken).first)
    assertEquals(401, get("/api/echo?token=$paletteToken").first)
    assertEquals(1, reached.get())
  }

  @Test fun `a throwing handler becomes a logged 500, not a dropped connection`() {
    val (code, body) = get("/api/boom", headerToken = token)
    assertEquals(500, code)
    assertTrue(body, body.contains("handler blew up"))
    assertEquals(failures.toString(), 1, failures.size)
  }
}
