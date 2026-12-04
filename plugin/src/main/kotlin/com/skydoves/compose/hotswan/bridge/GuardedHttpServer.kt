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

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executor

/**
 * The bridge's loopback HTTP server. [createContext] is the only way to register a route, and it puts
 * [BridgeAuth] in front of every handler. `HttpBridgeServer` never sees the raw [HttpServer], so a route
 * cannot be registered unguarded; `BridgeRouteGuardTest` pins that.
 *
 * Pure JDK, so the real-socket tests run the same guard the IDE does.
 */
internal class GuardedHttpServer private constructor(
  private val server: HttpServer,
  val token: String,
  val paletteToken: String,
  private val onFailure: (String, Throwable) -> Unit,
) {

  init {
    require(token.isNotEmpty() && paletteToken.isNotEmpty()) { "bridge tokens must not be empty" }
    require(token != paletteToken) { "the palette token must differ from the bridge token" }
  }

  /** Bound at creation, so the Host and Origin checks know it before [start]. */
  val port: Int = server.address.port

  fun createContext(path: String, handler: HttpHandler) {
    server.createContext(path) { exchange -> serve(path, exchange, handler) }
  }

  fun start(executor: Executor) {
    server.executor = executor
    server.start()
  }

  fun stop() {
    server.stop(0)
  }

  private fun serve(contextPath: String, exchange: HttpExchange, handler: HttpHandler) {
    try {
      val verdict = BridgeAuth.decide(
        contextPath = contextPath,
        port = port,
        expectedToken = token,
        paletteToken = paletteToken,
        header = { name -> exchange.requestHeaders[name].orEmpty() },
        rawQuery = exchange.requestURI.rawQuery,
      )
      when (verdict) {
        BridgeAuth.Verdict.Allow -> handler.handle(exchange)
        is BridgeAuth.Verdict.Deny -> sendJson(exchange, verdict.status, BridgeAuth.errorJson(verdict.message))
      }
    } catch (e: Exception) {
      onFailure("HTTP bridge: ${exchange.requestMethod} $contextPath failed", e)
      // -1: nothing was sent yet. Past that point the client already holds a status line.
      if (exchange.responseCode == -1) {
        try {
          sendJson(exchange, 500, BridgeAuth.errorJson(e.message ?: e::class.java.simpleName))
        } catch (sendFailure: IOException) {
          onFailure("HTTP bridge: could not send the 500 for $contextPath", sendFailure)
        }
      }
    } finally {
      exchange.close()
    }
  }

  private fun sendJson(exchange: HttpExchange, status: Int, body: String) {
    exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
    // A HEAD reply carries no body; the JDK rejects one, which would surface as a failure.
    if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) {
      exchange.sendResponseHeaders(status, -1)
      return
    }
    val bytes = body.toByteArray(Charsets.UTF_8)
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  companion object {
    /** Binds `127.0.0.1` on an ephemeral port with fresh tokens. Not started until [start]. */
    fun bindLoopback(
      token: String = BridgeAuth.newToken(),
      paletteToken: String = BridgeAuth.newToken(),
      onFailure: (String, Throwable) -> Unit,
    ): GuardedHttpServer =
      GuardedHttpServer(HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0), token, paletteToken, onFailure)
  }
}
