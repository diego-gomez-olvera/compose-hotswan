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

import com.skydoves.compose.hotswan.palette.paletteWebUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.URI

/**
 * Every bridge route is behind [GuardedHttpServer], read off the source because `HttpBridgeServer` needs an
 * IntelliJ `Project` to construct. The socket tests prove the guard works; this proves nothing skips it.
 *
 * Sources are scanned raw, comments included: stripping comments can hide code (`/* x */ code`), while a
 * comment that mentions a pattern can only turn this red.
 */
class BridgeRouteGuardTest {

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.exists() }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private val pluginMain by lazy { repoFile("plugin/src/main/kotlin") }
  private val bridge by lazy { repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt").readText() }
  private val guarded by lazy { repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/GuardedHttpServer.kt").readText() }

  private val registration = Regex("""(?:(\w+)\s*\??\.\s*)?\bcreateContext\s*\(\s*"([^"]*)"""")

  private fun registeredPaths(): List<String> = registration.findAll(bridge).map { it.groupValues[2] }.toList()

  @Test fun `every createContext in HttpBridgeServer goes through a GuardedHttpServer`() {
    val calls = Regex("""\bcreateContext\s*\(""").findAll(bridge).count()
    val registrations = registration.findAll(bridge).toList()
    assertEquals(
      "every createContext( must register a literal path so its policy can be read here",
      calls,
      registrations.size,
    )
    // Non-vacuous: the routes the security fix exists for must be among those examined.
    val examined = registrations.map { it.groupValues[2] }.toSet()
    val mustExamine = setOf(
      "/api/build-and-install", "/api/palette/show", "/api/palette/preview", "/api/palette/apply",
      "/api/palette/screenshot", "/palette",
    )
    assertTrue("examined ${examined.size} routes, missing ${mustExamine - examined}", examined.containsAll(mustExamine))

    // A receiver counts only if this file declares it as a GuardedHttpServer; no other file may even name the
    // raw server type (next test), so such a variable cannot hold an unguarded server.
    val guardedNames = (
      Regex("""\b(?:val|var)\s+(\w+)\s*=\s*GuardedHttpServer\.bindLoopback\(""").findAll(bridge) +
        Regex("""\b(?:val|var)\s+(\w+)\s*:\s*GuardedHttpServer\b""").findAll(bridge)
      ).map { it.groupValues[1] }.toSet()
    for (match in registrations) {
      val receiver = match.groupValues[1]
      assertTrue(
        "createContext(\"${match.groupValues[2]}\") is called on '${receiver.ifEmpty { "<no receiver>" }}', " +
          "which is not a GuardedHttpServer ($guardedNames): ${match.value}",
        receiver in guardedNames,
      )
    }
  }

  @Test fun `no plugin source but GuardedHttpServer can name the raw JDK server`() {
    val forbidden = Regex("""\bHttps?Server\b|httpserver\s*\.\s*Https?Server|HttpServerProvider""")
    val files = pluginMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    assertTrue("expected the plugin's sources, found ${files.size}", files.size > 50)
    val offenders = files.filter { it.name != "GuardedHttpServer.kt" }.flatMap { file ->
      file.readLines().mapIndexedNotNull { idx, line ->
        if (forbidden.containsMatchIn(line)) "${file.name}:${idx + 1}: ${line.trim()}" else null
      }
    }
    assertEquals("a raw HttpServer outside GuardedHttpServer can serve unguarded routes", emptyList<String>(), offenders)
    assertTrue("positive control: the scan sees GuardedHttpServer's own use", forbidden.containsMatchIn(guarded))
  }

  @Test fun `GuardedHttpServer registers every handler behind the auth decision`() {
    val raw = Regex("""\bcreateContext\s*\(""").findAll(guarded).count()
    assertEquals("one public createContext and one raw registration inside it", 2, raw)
    assertTrue(
      "the raw registration must route through serve(), which runs BridgeAuth.decide",
      Regex("""server\.createContext\(path\)\s*\{\s*exchange\s*->\s*serve\(path,\s*exchange,\s*handler\)\s*}""")
        .containsMatchIn(guarded),
    )
    val serve = guarded.substringAfter("private fun serve(").substringBefore("\n  private fun ")
    val decide = serve.indexOf("BridgeAuth.decide(")
    assertTrue("serve() must decide first: $serve", decide >= 0)
    assertEquals("serve() calls the handler only on Allow", 1, Regex("""handler\.handle\(""").findAll(serve).count())
    assertTrue("the handler runs after the decision", serve.indexOf("handler.handle(") > decide)
    assertTrue(serve, Regex("""BridgeAuth\.Verdict\.Allow\s*->\s*handler\.handle\(exchange\)""").containsMatchIn(serve))
  }

  @Test fun `only the palette assets are public, every api route requires the token`() {
    val paths = registeredPaths()
    assertEquals(listOf(BridgeAuth.PUBLIC_ASSET_CONTEXT), paths.filterNot(BridgeAuth::requiresToken))
    for (path in paths - BridgeAuth.PUBLIC_ASSET_CONTEXT) {
      assertTrue("$path is not an /api/ route", path.startsWith("/api/"))
    }
  }

  @Test fun `the palette token opens exactly the routes the palette page calls, and they are registered`() {
    val js = repoFile("plugin/src/main/resources/palette-web/app.js").readText()
    val used = Regex("""['`](/api/[a-z0-9/-]+)""").findAll(js).map { it.groupValues[1] }.toSet()
    assertEquals(BridgeAuth.PALETTE_PAGE_CONTEXTS, used)
    assertTrue(registeredPaths().containsAll(BridgeAuth.PALETTE_PAGE_CONTEXTS))
  }

  @Test fun `the palette url carries the token in the fragment and its assets resolve under the palette context`() {
    assertEquals("http://127.0.0.1:4242/palette#token=abc", paletteWebUrl(4242, "abc"))
    assertEquals("", paletteWebUrl(0, "abc"))
    assertEquals("", paletteWebUrl(4242, null))

    val html = repoFile("plugin/src/main/resources/palette-web/index.html").readText()
    val refs = Regex("""(?:src|href)="([^"]+)"""").findAll(html).map { it.groupValues[1] }.toList()
    assertEquals(2, refs.size)
    for (page in listOf("http://127.0.0.1:4242/palette", "http://127.0.0.1:4242/palette/")) {
      for (ref in refs) {
        val resolved = URI(page).resolve(ref).path
        assertTrue("$ref from $page resolves to $resolved, outside /palette/", resolved.startsWith("/palette/"))
      }
    }
  }

  @Test fun `the palette page sends the token on each of its three ways of calling the bridge`() {
    val js = repoFile("plugin/src/main/resources/palette-web/app.js").readText()
    assertEquals("only apiFetch calls fetch directly", 1, Regex("""(?<![\w.])fetch\(""").findAll(js).count())
    assertTrue("apiFetch sets the header", js.contains("'X-HotSwan-Token': token"))
    val beacons = Regex("""sendBeacon\(([^,]*),""").findAll(js).map { it.groupValues[1].trim() }.toList()
    assertTrue("every sendBeacon URL goes through withToken: $beacons", beacons.isNotEmpty() && beacons.all { it.startsWith("withToken(") })
    val images = Regex("""\bimg\.src\s*=\s*(\S+)""").findAll(js).map { it.groupValues[1] }.toList()
    assertTrue("every <img> URL goes through withToken: $images", images.isNotEmpty() && images.all { it.startsWith("withToken(") })
    assertTrue("the token is removed from the address bar", js.contains("history.replaceState"))
  }
}
