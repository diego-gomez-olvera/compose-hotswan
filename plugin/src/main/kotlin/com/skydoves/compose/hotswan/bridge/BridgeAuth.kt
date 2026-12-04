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

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Who may talk to the HTTP bridge. Pure (no IntelliJ types), so the decision is tested without a project.
 *
 * Binding to loopback keeps the network out, but not other local processes, other OS users, or pages in the
 * user's browser. The Host check refuses DNS-rebound pages (their Host is their own domain), the Origin check
 * refuses cross-site requests, and the per-session token, published only in the owner-only
 * `.hotswan/bridge.json`, refuses everyone who cannot read that file.
 *
 * The palette page gets a second token in its URL. A URL is shown to people and ends up in transcripts and
 * browser history, so that token opens only [PALETTE_PAGE_CONTEXTS], never registering edits or building.
 */
internal object BridgeAuth {

  const val TOKEN_HEADER: String = "X-HotSwan-Token"

  /** For callers that cannot set a header: an `<img>` source and `navigator.sendBeacon`. */
  const val TOKEN_QUERY_PARAM: String = "token"

  /** The bundled palette page. Its files carry no project data, so it is checked for Host/Origin only. */
  const val PUBLIC_ASSET_CONTEXT: String = "/palette"

  /** Exactly the routes `palette-web/app.js` calls; the palette token is accepted on these alone. */
  val PALETTE_PAGE_CONTEXTS: Set<String> = setOf(
    "/api/palette/session",
    "/api/palette/preview",
    "/api/palette/reset",
    "/api/palette/screenshot",
  )

  /** The MCP server hands this body to the AI agent, so it names the remedy, not only the symptom. */
  const val UNAUTHORIZED_MESSAGE: String =
    "This HotSwan bridge requires the token from .hotswan/bridge.json. If you use the HotSwan MCP server, " +
      "restart your AI tool so it launches the server bundled with this plugin version (MCP servers from " +
      "HotSwan 2.2.0 or older do not send the token), or copy the MCP configuration again from HotSwan settings."

  private const val TOKEN_BYTES = 32

  sealed interface Verdict {
    object Allow : Verdict
    data class Deny(val status: Int, val message: String) : Verdict
  }

  /** 32 random bytes as unpadded base64url: 43 characters that need no escaping in a URL, a header or JSON. */
  fun newToken(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(TOKEN_BYTES)
    random.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  /** Default deny: a context needs the token unless it is the public palette assets, so a new route is covered. */
  fun requiresToken(contextPath: String): Boolean = contextPath != PUBLIC_ASSET_CONTEXT

  /**
   * @param contextPath the path the handler was registered under, not the request path, so a request cannot
   *   choose its own policy
   * @param expectedToken the bridge token from `bridge.json`, good for every route
   * @param paletteToken the palette page's token, good for [PALETTE_PAGE_CONTEXTS] only
   * @param header all values the request carries for a header name (case-insensitive lookup)
   * @param rawQuery the request's query string, not percent-decoded
   */
  fun decide(
    contextPath: String,
    port: Int,
    expectedToken: String,
    paletteToken: String,
    header: (String) -> List<String>,
    rawQuery: String?,
  ): Verdict {
    val hosts = header("Host")
    val host = hosts.singleOrNull()?.trim()
    if (host == null || !isOwnAuthority(host, port)) {
      return Verdict.Deny(
        403,
        "Refused: the Host header must be 127.0.0.1:$port or localhost:$port, got ${describe(hosts)}. " +
          "The HotSwan bridge answers only requests addressed to it on loopback, which keeps DNS-rebinding " +
          "web pages out.",
      )
    }
    val origins = header("Origin")
    if (origins.isNotEmpty()) {
      val origin = origins.singleOrNull()?.trim()
      if (origin == null || !isOwnOrigin(origin, port)) {
        return Verdict.Deny(
          403,
          "Refused: cross-origin request from ${describe(origins)}. The HotSwan bridge accepts browser " +
            "requests only from its own page at http://127.0.0.1:$port.",
        )
      }
    }
    if (!requiresToken(contextPath)) return Verdict.Allow
    val presented = header(TOKEN_HEADER).map { it.trim() } + queryValues(rawQuery, TOKEN_QUERY_PARAM)
    val allowed = presented.any { tokenMatches(it, expectedToken) } ||
      (contextPath in PALETTE_PAGE_CONTEXTS && presented.any { tokenMatches(it, paletteToken) })
    return if (allowed) {
      Verdict.Allow
    } else {
      Verdict.Deny(401, UNAUTHORIZED_MESSAGE)
    }
  }

  /** The JSON body every refusal and bridge-level failure is sent with. */
  fun errorJson(message: String): String = """{"error":${bridgeJsonQuote(message)}}"""

  /** Constant time, so the comparison does not leak how many leading characters were right. */
  internal fun tokenMatches(presented: String, expected: String): Boolean {
    if (presented.isEmpty() || expected.isEmpty()) return false
    return MessageDigest.isEqual(presented.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
  }

  private fun isOwnAuthority(host: String, port: Int): Boolean =
    host.equals("127.0.0.1:$port", ignoreCase = true) || host.equals("localhost:$port", ignoreCase = true)

  private fun isOwnOrigin(origin: String, port: Int): Boolean =
    origin.equals("http://127.0.0.1:$port", ignoreCase = true) ||
      origin.equals("http://localhost:$port", ignoreCase = true)

  // Not percent-decoded: the token alphabet is base64url, which encodeURIComponent leaves unchanged.
  private fun queryValues(rawQuery: String?, name: String): List<String> {
    if (rawQuery.isNullOrEmpty()) return emptyList()
    return rawQuery.split('&').mapNotNull { pair ->
      val eq = pair.indexOf('=')
      if (eq > 0 && pair.substring(0, eq) == name) pair.substring(eq + 1) else null
    }
  }

  private fun describe(values: List<String>): String =
    if (values.isEmpty()) "none" else values.joinToString(", ") { "'$it'" }
}

/** A JSON string literal for [s], for the hand-built JSON the bridge and `bridge.json` write. */
internal fun bridgeJsonQuote(s: String): String = buildString(s.length + 2) {
  append('"')
  for (ch in s) {
    when {
      ch == '"' -> append("\\\"")
      ch == '\\' -> append("\\\\")
      ch == '\n' -> append("\\n")
      ch == '\r' -> append("\\r")
      ch == '\t' -> append("\\t")
      ch.code < 0x20 -> append("\\u%04x".format(ch.code))
      else -> append(ch)
    }
  }
  append('"')
}
