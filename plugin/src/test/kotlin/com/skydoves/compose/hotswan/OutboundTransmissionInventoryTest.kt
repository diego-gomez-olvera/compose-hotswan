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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **What leaves the user's machine, pinned instead of grepped.**
 *
 * The plugin opens no programmatic outbound connection: everything it talks to is the app, over loopback.
 * This test keeps that a fact a reviewer can read rather than the result of a grep, which can be silently
 * wrong (see [theCommentStripperMustNotCutInsideAUrlScheme]), so a first endpoint fails here and has to be
 * argued for.
 */
class OutboundTransmissionInventoryTest {

  /**
   * Every programmatic outbound call in the plugin, through any of the HTTP APIs in [OUTBOUND_CALLS]:
   * `URLConnection`, IntelliJ's `HttpRequests`, `java.net.http` and other `HttpClient`s, OkHttp, and reading a
   * `URL` directly. `openConnection()` is how this codebase opened one, and there are none left.
   *
   * Out of scope: the loopback sockets to the app (device port forwards, the desktop and simulator servers),
   * which speak HotSwan's own framing rather than HTTP and never leave the machine, and the HTTP bridge,
   * which only listens. `BrowserUtil.browse(...)` is deliberately not counted either: handing a URL to the
   * user's browser when they click something is a navigation they initiated, not a transmission the plugin
   * made, and conflating the two would make this pin cry wolf and get deleted.
   */
  @Test
  fun `the plugin opens no outbound connection`() {
    val calls = mutableListOf<String>()
    for ((path, text) in pluginSources()) {
      text.lines().forEachIndexed { idx, line ->
        outboundCallIn(line)?.let { calls += "$path:${idx + 1} ($it)" }
      }
    }
    assertEquals(
      "the plugin opens a network connection again. Every entry here is traffic that leaves the " +
        "user's machine; a new one must be argued for, not absorbed. Found: $calls",
      emptyList<String>(),
      calls,
    )
  }

  /** A zero from the scan above means something only because the scan sees a call that is there. */
  @Test
  fun `the connection scan sees a planted call and ignores a commented one`() {
    assertTrue(opensConnection("""    val c = URL(endpoint).openConnection() as HttpURLConnection"""))
    assertTrue(opensConnection("""    return URL(u).openConnection() // verify"""))
    assertFalse(opensConnection("""    // URL(u).openConnection() is not used any more"""))
    assertFalse(opensConnection("""   * calls `openConnection()` on the endpoint"""))
  }

  /**
   * Each detector, on its own, sees a planted call: one that matched nothing would keep the scan green while
   * that API went unwatched. Keyed by name with set equality, so a detector cannot be added without a plant.
   */
  @Test
  fun `every outbound detector sees its own planted call`() {
    val planted = mapOf(
      "URLConnection" to """    val c = URL(endpoint).openConnection() as HttpURLConnection""",
      "IntelliJ HttpRequests" to """    val body = HttpRequests.request(url).readString()""",
      "HttpClient" to """    private val client = HttpClient.newHttpClient()""",
      "java.net.http" to """import java.net.http.HttpRequest""",
      "OkHttp" to """    private val client = okhttp3.OkHttpClient()""",
      "URL read" to """    val latest = URL("https://example.org/latest").readText()""",
      "openStream" to """    URI(u).toURL().openStream().use { it.readBytes() }""",
    )
    assertEquals(OUTBOUND_CALLS.keys, planted.keys)
    for ((name, line) in planted) {
      assertTrue("the $name detector must see: $line", OUTBOUND_CALLS.getValue(name).containsMatchIn(line))
      assertEquals(name, outboundCallIn(line))
      assertEquals("a commented-out $name call is not a call", null, outboundCallIn("    // $line"))
    }
    assertEquals("a loopback socket is not HTTP", null, outboundCallIn("""    Socket("127.0.0.1", port).use { }"""))
    assertEquals("an inbound server is not a call", null, outboundCallIn("""    val server = HttpServer.create(addr, 0)"""))
  }

  /**
   * The hosts the plugin's own sources name, transmissions and browser links together. An allowlist
   * rather than a count, so adding a link is cheap and adding a host is a decision.
   */
  @Test
  fun `the plugin names only known hosts`() {
    val hosts = sortedSetOf<String>()
    for ((_, text) in pluginSources()) {
      for (line in text.lines()) {
        if (isCommentLine(line)) continue
        Regex("""https?://([A-Za-z0-9._\-]+)""").findAll(stripTrailingComment(line))
          .forEach { hosts += it.groupValues[1] }
      }
    }
    assertEquals(
      "the set of hosts named in plugin sources changed. `127.0.0.1` is loopback and leaves nothing; " +
        "`hotswan.dev` is only a browse target (documentation links); `localhost` is loopback too and is " +
        "only compared against the Origin of a request the HTTP bridge received, never dialled. Found: $hosts",
      listOf("127.0.0.1", "hotswan.dev", "localhost"),
      hosts.toList(),
    )
  }

  /**
   * The instrument's own failure mode, banked as a test.
   *
   * Stripping trailing comments with `line.split("//")[0]` cuts inside `https://`, so a scan built that
   * way reports 0 hosts across every file: a green that cannot fail. A scanner that silently finds
   * nothing is worse than no scanner, so the stripper is pinned directly.
   */
  @Test
  fun theCommentStripperMustNotCutInsideAUrlScheme() {
    assertTrue(
      "a URL in code must survive comment-stripping, or every assertion above passes while measuring " +
        "nothing",
      stripTrailingComment("""  const val U = "https://example.org/docs/page"""")
        .contains("https://example.org"),
    )
    assertEquals(
      "a genuine trailing comment must still be removed",
      "  val x = 1 ",
      stripTrailingComment("  val x = 1 // see https://example.com/docs"),
    )
    assertTrue("a full-line comment is not code", isCommentLine("   // https://example.com"))
    assertTrue("a KDoc continuation is not code", isCommentLine("   * https://example.com"))
    assertTrue("code is code", !isCommentLine("""  val u = "https://example.com""""))
  }

  // ── helpers, shared by every assertion above so they cannot disagree about what "code" means ──

  private fun opensConnection(line: String): Boolean = outboundCallIn(line) == "URLConnection"

  /** The name of the first [OUTBOUND_CALLS] detector that matches [line] as code, or null. */
  private fun outboundCallIn(line: String): String? {
    if (isCommentLine(line)) return null
    val code = stripTrailingComment(line)
    return OUTBOUND_CALLS.entries.firstOrNull { it.value.containsMatchIn(code) }?.key
  }

  private val OUTBOUND_CALLS: Map<String, Regex> = linkedMapOf(
    "URLConnection" to Regex("""\bopenConnection\("""),
    "IntelliJ HttpRequests" to Regex("""\bHttpRequests\."""),
    "HttpClient" to Regex("""\bHttpClient"""),
    "java.net.http" to Regex("""\bjava\.net\.http\b"""),
    "OkHttp" to Regex("""okhttp""", RegexOption.IGNORE_CASE),
    "URL read" to Regex("""\bURL\(.*\)\.read(Text|Bytes)\("""),
    "openStream" to Regex("""\.openStream\("""),
  )

  private fun isCommentLine(line: String): Boolean =
    line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

  /** Removes a trailing `//` comment without cutting the `//` of a URL scheme. */
  private fun stripTrailingComment(line: String): String = line.replace(Regex("""(?<!:)//.*"""), "")

  /** Every plugin main source, keyed by its path below the package root. */
  private fun pluginSources(): List<Pair<String, String>> {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        val root = File(dir, "$prefix/com/skydoves/compose/hotswan")
        if (root.isDirectory) {
          return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(root).path to it.readText() }
            .toList()
            .also { require(it.size > 20) { "only ${it.size} plugin sources found — the walk is wrong" } }
        }
      }
      dir = dir.parentFile
    }
    error("plugin sources not found from user.dir=${System.getProperty("user.dir")}")
  }
}
