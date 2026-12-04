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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bridge's access decision, one request shape per test. */
class BridgeAuthTest {

  private val port = 54321
  private val token = "tok_" + "A".repeat(39)
  private val paletteToken = "pal_" + "B".repeat(39)

  private fun decide(
    headers: Map<String, List<String>>,
    query: String? = null,
    context: String = "/api/status",
  ): BridgeAuth.Verdict {
    val lower = headers.mapKeys { it.key.lowercase() }
    return BridgeAuth.decide(context, port, token, paletteToken, { lower[it.lowercase()].orEmpty() }, query)
  }

  private fun ownHost(extra: Map<String, List<String>> = emptyMap()) =
    mapOf("Host" to listOf("127.0.0.1:$port")) + extra

  private fun BridgeAuth.Verdict.status(): Int = when (this) {
    BridgeAuth.Verdict.Allow -> 200
    is BridgeAuth.Verdict.Deny -> status
  }

  @Test fun `no token is 401 and the message names bridge json and the MCP remedy`() {
    val verdict = decide(ownHost())
    assertEquals(401, verdict.status())
    val message = (verdict as BridgeAuth.Verdict.Deny).message
    assertTrue(message, message.contains(".hotswan/bridge.json"))
    assertTrue(message, message.contains("restart your AI tool"))
  }

  @Test fun `a wrong token is 401`() {
    assertEquals(401, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf("wrong")))).status())
    assertEquals(401, decide(ownHost(), query = "token=wrong").status())
  }

  @Test fun `an empty token never matches`() {
    assertEquals(401, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf("")))).status())
    assertEquals(401, decide(ownHost(), query = "token=").status())
    assertFalse(BridgeAuth.tokenMatches("", ""))
  }

  @Test fun `the right token in the header is allowed`() {
    assertEquals(200, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf(token)))).status())
  }

  @Test fun `the header name is matched case-insensitively`() {
    assertEquals(200, decide(ownHost(mapOf("x-hotswan-token" to listOf(token)))).status())
  }

  @Test fun `the right token in the query is allowed, among other parameters`() {
    assertEquals(200, decide(ownHost(), query = "token=$token").status())
    assertEquals(200, decide(ownHost(), query = "id=3&token=$token").status())
  }

  @Test fun `a token prefix or a differently named parameter is refused`() {
    assertEquals(401, decide(ownHost(), query = "token=${token.dropLast(1)}").status())
    assertEquals(401, decide(ownHost(), query = "xtoken=$token").status())
  }

  @Test fun `a foreign Host is 403 even with the right token`() {
    val headers = mapOf("Host" to listOf("evil.example:$port"), BridgeAuth.TOKEN_HEADER to listOf(token))
    assertEquals(403, decide(headers).status())
  }

  @Test fun `the right host on another port is 403`() {
    val headers = mapOf("Host" to listOf("127.0.0.1:${port + 1}"), BridgeAuth.TOKEN_HEADER to listOf(token))
    assertEquals(403, decide(headers).status())
  }

  @Test fun `a missing or duplicated Host is 403`() {
    assertEquals(403, decide(mapOf(BridgeAuth.TOKEN_HEADER to listOf(token))).status())
    val twice = mapOf(
      "Host" to listOf("127.0.0.1:$port", "evil.example"),
      BridgeAuth.TOKEN_HEADER to listOf(token),
    )
    assertEquals(403, decide(twice).status())
  }

  @Test fun `a localhost Host is allowed`() {
    val headers = mapOf("Host" to listOf("localhost:$port"), BridgeAuth.TOKEN_HEADER to listOf(token))
    assertEquals(200, decide(headers).status())
  }

  @Test fun `a foreign Origin is 403 even with the right token`() {
    val headers = ownHost(
      mapOf("Origin" to listOf("https://evil.example"), BridgeAuth.TOKEN_HEADER to listOf(token)),
    )
    assertEquals(403, decide(headers).status())
  }

  @Test fun `an opaque null Origin is 403`() {
    val headers = ownHost(mapOf("Origin" to listOf("null"), BridgeAuth.TOKEN_HEADER to listOf(token)))
    assertEquals(403, decide(headers).status())
  }

  @Test fun `the bridge's own Origin is allowed, by either loopback name`() {
    for (origin in listOf("http://127.0.0.1:$port", "http://localhost:$port")) {
      val headers = ownHost(mapOf("Origin" to listOf(origin), BridgeAuth.TOKEN_HEADER to listOf(token)))
      assertEquals(origin, 200, decide(headers).status())
    }
  }

  @Test fun `an https or other-port Origin is 403`() {
    for (origin in listOf("https://127.0.0.1:$port", "http://127.0.0.1:${port + 1}")) {
      val headers = ownHost(mapOf("Origin" to listOf(origin), BridgeAuth.TOKEN_HEADER to listOf(token)))
      assertEquals(origin, 403, decide(headers).status())
    }
  }

  @Test fun `no Origin is allowed with the token`() {
    assertEquals(200, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf(token)))).status())
  }

  @Test fun `the palette assets need no token but still need the right Host and Origin`() {
    val ctx = BridgeAuth.PUBLIC_ASSET_CONTEXT
    assertEquals(200, decide(ownHost(), context = ctx).status())
    assertEquals(403, decide(mapOf("Host" to listOf("evil.example:$port")), context = ctx).status())
    assertEquals(403, decide(ownHost(mapOf("Origin" to listOf("https://evil.example"))), context = ctx).status())
  }

  @Test fun `every api context requires the token, and only the palette assets are public`() {
    assertTrue(BridgeAuth.requiresToken("/api/palette/screenshot"))
    assertTrue(BridgeAuth.requiresToken("/api/build-and-install"))
    assertTrue("an unknown future route is protected by default", BridgeAuth.requiresToken("/anything"))
    assertFalse(BridgeAuth.requiresToken("/palette"))
  }

  @Test fun `only the exact palette context is public, not every path that starts like it`() {
    for (context in listOf("/palettes", "/palette-admin", "/palette/api", "/palette/")) {
      assertTrue(context, BridgeAuth.requiresToken(context))
    }
  }

  @Test fun `the palette token opens the palette page's routes`() {
    for (context in BridgeAuth.PALETTE_PAGE_CONTEXTS) {
      assertEquals(context, 200, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf(paletteToken))), context = context).status())
      assertEquals(context, 200, decide(ownHost(), query = "token=$paletteToken", context = context).status())
    }
  }

  @Test fun `the palette token cannot register edits, apply, or build`() {
    for (context in listOf("/api/palette/show", "/api/palette/apply", "/api/palette/explore", "/api/build-and-install", "/api/reload", "/api/status")) {
      assertEquals(context, 401, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf(paletteToken))), context = context).status())
    }
  }

  @Test fun `the bridge token opens the palette page's routes too`() {
    for (context in BridgeAuth.PALETTE_PAGE_CONTEXTS) {
      assertEquals(context, 200, decide(ownHost(mapOf(BridgeAuth.TOKEN_HEADER to listOf(token))), context = context).status())
    }
  }

  @Test fun `tokens are 43 url-safe characters and differ per call`() {
    val a = BridgeAuth.newToken()
    val b = BridgeAuth.newToken()
    assertEquals(43, a.length)
    assertTrue(a, a.matches(Regex("[A-Za-z0-9_-]{43}")))
    assertNotEquals(a, b)
  }

  @Test fun `the error body is JSON with an error field`() {
    assertEquals("""{"error":"a \"quoted\" \\ path"}""", BridgeAuth.errorJson("a \"quoted\" \\ path"))
  }
}
