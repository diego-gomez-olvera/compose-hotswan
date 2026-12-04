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
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * The registered MCP tools driven end to end: the real handler the SDK would invoke, through the real
 * [BridgeClient], against a fake HTTP bridge and a real throwaway git repository.
 *
 * Testing the helpers directly would prove less than it looks: a correct function nothing calls is a real
 * failure mode, so these go through `server.tools[name].handler` to prove the registered tool reaches the
 * code.
 *
 * The fixture lives in a system temp directory, deliberately not inside the project checkout: the revert
 * path runs `git`, and `git rev-parse --show-toplevel` walks up, so a fixture repository nested inside this
 * repository would point the test's own `git checkout` at the developer's working tree. A temp directory
 * has no enclosing repository, which is also what makes the "not a git repository" refusal testable.
 */
class HotSwanToolCallTest {

  private lateinit var server: Server
  private lateinit var httpServer: HttpServer
  private lateinit var projectDir: File
  private lateinit var client: BridgeClient

  private val seenBodies = ConcurrentHashMap<String, String>()
  private val replies = ConcurrentHashMap<String, String>()

  /**
   * The tool handlers take a [ClientConnection] receiver they must never use: they answer from the
   * HTTP bridge alone. A proxy that throws on any call turns "quietly started using the session" into
   * a failing test instead of a surprise at runtime.
   */
  private val noConnection: ClientConnection = Proxy.newProxyInstance(
    ClientConnection::class.java.classLoader,
    arrayOf(ClientConnection::class.java),
  ) { _, method, _ ->
    throw UnsupportedOperationException("a tool handler used the client connection: ${method.name}")
  } as ClientConnection

  @Before
  fun setUp() {
    httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    httpServer.createContext("/") { exchange ->
      val path = exchange.requestURI.path
      seenBodies[path] = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
      val body = (replies[path] ?: """{"error":"no canned reply for $path"}""").toByteArray(Charsets.UTF_8)
      exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
      exchange.sendResponseHeaders(200, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    httpServer.start()

    projectDir = Files.createTempDirectory("hotswan-mcp-toolcall").toFile()
    writeBridgeFile(projectDir)
    client = BridgeClient(projectDir.absolutePath)

    server = Server(
      Implementation(name = "hotswan-test", version = "0.0.0"),
      ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
    )
    HotSwanTools.register(server, client)
    PaletteExplorer.register(server, client)
  }

  @After
  fun tearDown() {
    httpServer.stop(0)
    projectDir.deleteRecursively()
  }

  private fun writeBridgeFile(dir: File) {
    File(dir, ".hotswan").mkdirs()
    File(dir, ".hotswan/bridge.json")
      .writeText("""{"port":${httpServer.address.port},"projectName":"fake","pid":0}""")
  }

  private fun call(tool: String, arguments: JsonObject = buildJsonObject {}): CallToolResult =
    runBlocking {
      val registered = server.tools[tool] ?: error("tool not registered: $tool")
      registered.handler.invoke(noConnection, CallToolRequest(CallToolRequestParams(name = tool, arguments = arguments)))
    }

  private fun CallToolResult.text(): String =
    content.filterIsInstance<TextContent>().joinToString("\n") { it.text.orEmpty() }

  // ---------------------------------------------------------------- git revert

  private fun git(dir: File, vararg args: String): Int =
    ProcessBuilder(
      listOf(
        "git",
        "-c", "user.email=test@hotswan.invalid",
        "-c", "user.name=HotSwan Test",
        "-c", "commit.gpgsign=false",
      ) + args,
    ).directory(dir).redirectErrorStream(true).start()
      .also { it.inputStream.readBytes() }
      .waitFor()

  private fun initRepoWithCommittedFile(dir: File, name: String, content: String): File {
    assertEquals(0, git(dir, "init", "--quiet"))
    val file = File(dir, name)
    file.writeText(content)
    assertEquals(0, git(dir, "add", name))
    assertEquals(0, git(dir, "commit", "--quiet", "-m", "baseline"))
    return file
  }

  @Test
  fun `revert restores the committed content and reloads only what it actually reverted`() {
    val file = initRepoWithCommittedFile(projectDir, "Screen.kt", "val committed = 1\n")
    file.writeText("val edited = 2\n")
    replies["/api/reload"] =
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":1,"message":"ok"}"""

    val result = call(
      "hotswan_revert_change",
      buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive(file.absolutePath)) }) },
    )

    assertEquals("val committed = 1\n", file.readText())
    assertEquals(false, result.isError)
    assertTrue(result.text(), result.text().startsWith("Reverted 1 of 1 file(s) to git HEAD in"))
    // The reload is triggered for the reverted file, and rendered through the same reload summary.
    assertTrue(seenBodies.containsKey("/api/reload"))
    assertTrue(seenBodies["/api/reload"]!!.contains(file.absolutePath))
    assertTrue(result.text(), result.text().contains("Reload SUCCESS"))
  }

  @Test
  fun `a file git cannot revert is reported as not reverted and triggers no reload`() {
    // The exit code must be read: an untracked path, which git refuses outright, must not produce
    // "Reverted 1 file(s) and triggered reload."
    initRepoWithCommittedFile(projectDir, "Screen.kt", "val committed = 1\n")
    val untracked = File(projectDir, "Untracked.kt")
    untracked.writeText("val stillHere = 3\n")

    val result = call(
      "hotswan_revert_change",
      buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive(untracked.absolutePath)) }) },
    )

    assertEquals("val stillHere = 3\n", untracked.readText())
    assertEquals(true, result.isError)
    assertTrue(result.text(), result.text().startsWith("Reverted 0 of 1 file(s)"))
    assertTrue(result.text(), result.text().contains("git checkout exited"))
    assertTrue(result.text(), result.text().contains("No reload was triggered"))
    assertNull("nothing was reverted, so nothing may be reloaded", seenBodies["/api/reload"])
  }

  @Test
  fun `a partial revert reloads the restored file and still reports the one that failed`() {
    val tracked = initRepoWithCommittedFile(projectDir, "Screen.kt", "val committed = 1\n")
    tracked.writeText("val edited = 2\n")
    val untracked = File(projectDir, "Untracked.kt")
    untracked.writeText("val stillHere = 3\n")
    replies["/api/reload"] =
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":1,"message":""}"""

    val result = call(
      "hotswan_revert_change",
      buildJsonObject {
        put(
          "filePaths",
          buildJsonArray {
            add(JsonPrimitive(tracked.absolutePath))
            add(JsonPrimitive(untracked.absolutePath))
          },
        )
      },
    )

    assertEquals("val committed = 1\n", tracked.readText())
    assertEquals(true, result.isError)
    assertTrue(result.text(), result.text().startsWith("Reverted 1 of 2 file(s)"))
    val reloadBody = seenBodies.getValue("/api/reload")
    assertTrue(reloadBody, reloadBody.contains(tracked.absolutePath))
    assertFalse("the file that was NOT reverted must not be reloaded", reloadBody.contains(untracked.absolutePath))
  }

  @Test
  fun `revert refuses by name when the project directory cannot be identified`() {
    // Main.kt falls back to the MCP process's CWD when it discovers no project. Running `git checkout` there
    // could rewrite an unrelated repository, so an unidentified directory is refused by name rather than
    // used.
    val unknown = Files.createTempDirectory("hotswan-mcp-no-bridge").toFile()
    try {
      val guest = File(unknown, "Screen.kt")
      guest.writeText("untouched\n")
      val strayServer = Server(
        Implementation(name = "hotswan-test", version = "0.0.0"),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
      )
      HotSwanTools.register(strayServer, BridgeClient(unknown.absolutePath))

      val result = runBlocking {
        strayServer.tools.getValue("hotswan_revert_change").handler.invoke(
          noConnection,
          CallToolRequest(
            CallToolRequestParams(
              name = "hotswan_revert_change",
              arguments = buildJsonObject {
                put("filePaths", buildJsonArray { add(JsonPrimitive(guest.absolutePath)) })
              },
            ),
          ),
        )
      }

      assertEquals(true, result.isError)
      assertTrue(result.text(), result.text().contains("cannot identify the project directory"))
      assertTrue(result.text(), result.text().contains("--project-dir"))
      assertEquals("untouched\n", guest.readText())
    } finally {
      unknown.deleteRecursively()
    }
  }

  @Test
  fun `revert refuses by name when the project directory is not a git repository`() {
    val file = File(projectDir, "Screen.kt")
    file.writeText("untouched\n")

    val result = call(
      "hotswan_revert_change",
      buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive(file.absolutePath)) }) },
    )

    assertEquals(true, result.isError)
    assertTrue(result.text(), result.text().contains("is not inside a git repository"))
    assertEquals("untouched\n", file.readText())
    assertNull(seenBodies["/api/reload"])
  }

  @Test
  fun `revert refuses a path outside the project's repository instead of reverting it elsewhere`() {
    initRepoWithCommittedFile(projectDir, "Screen.kt", "val committed = 1\n")
    val outside = Files.createTempDirectory("hotswan-mcp-outside").toFile()
    try {
      val stranger = File(outside, "Stranger.kt")
      stranger.writeText("not ours\n")

      val result = call(
        "hotswan_revert_change",
        buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive(stranger.absolutePath)) }) },
      )

      assertEquals(true, result.isError)
      assertTrue(result.text(), result.text().contains("outside the project's git repository"))
      assertEquals("not ours\n", stranger.readText())
      assertNull(seenBodies["/api/reload"])
    } finally {
      outside.deleteRecursively()
    }
  }

  @Test
  fun `revert rejects an empty file list rather than reporting a revert of nothing`() {
    val result = call("hotswan_revert_change", buildJsonObject { put("filePaths", buildJsonArray {}) })
    assertEquals(true, result.isError)
    assertTrue(result.text(), result.text().contains("nothing to revert"))
  }

  // ---------------------------------------------------------------- palette body

  @Test
  fun `explore omits variantCount when the caller did so, leaving the plugin's own default in force`() {
    replies["/api/palette/explore"] = """{"webUrl":"http://127.0.0.1/palette"}"""
    call(
      "hotswan_explore_palette",
      buildJsonObject { put("axes", buildJsonArray { add(JsonPrimitive("color")) }) },
    )
    assertEquals("""{"axes":["color"]}""", seenBodies.getValue("/api/palette/explore"))
  }

  @Test
  fun `explore forwards an out-of-range variantCount verbatim so the plugin refuses it by name`() {
    // No clamping into 1..9 here: that would rewrite the caller's request before the side that knows how
    // many variants exist could answer "9 cannot be produced, there are 5".
    replies["/api/palette/explore"] = """{"error":"…","refused":true}"""
    call(
      "hotswan_explore_palette",
      buildJsonObject {
        put("axes", buildJsonArray { add(JsonPrimitive("color")) })
        put("variantCount", 9)
      },
    )
    assertEquals("""{"axes":["color"],"variantCount":9}""", seenBodies.getValue("/api/palette/explore"))
  }

  @Test
  fun `explore forwards a malformed variantCount verbatim instead of silently dropping it`() {
    // A quoted "3" must not arrive as "absent": absent means "explore everything", which is not a safe
    // reading of a typo. The plugin detects the malformed shape in the body itself.
    replies["/api/palette/explore"] = """{"error":"…","refused":true}"""
    call(
      "hotswan_explore_palette",
      buildJsonObject {
        put("axes", buildJsonArray { add(JsonPrimitive("color")) })
        put("variantCount", "3")
      },
    )
    assertEquals("""{"axes":["color"],"variantCount":"3"}""", seenBodies.getValue("/api/palette/explore"))
  }

  // ---------------------------------------------------------------- passthrough

  @Test
  fun `the logs tool honours count and returns the bridge's array untouched`() {
    val entries = """[{"timestamp":1,"message":"hotReload: applied","isError":false,"isWarning":false,"isSuccess":true}]"""
    replies["/api/logs"] = entries
    val result = call("hotswan_get_logs", buildJsonObject { put("count", 7) })
    assertEquals(entries, result.text())
  }

  @Test
  fun `an unmeasured reload reaches the agent as NOT MEASURED through the registered tool`() {
    replies["/api/reload"] =
      """{"success":false,"state":"WATCHING","health":"unknown","reloadedCount":0,"message":""}"""
    val result = call(
      "hotswan_reload",
      buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive("/tmp/A.kt")) }) },
    )
    assertTrue(result.text(), result.text().startsWith("Reload NOT MEASURED"))
    assertTrue(result.text(), result.text().contains("hotswan_get_reload_health"))
  }

  // ---------------------------------------------------------------- snapshot ids
  //
  // Driven through the registered tool rather than the renderer, because the risk is code that exists
  // and that nothing reaches: `/api/snapshots` is the only enumeration of the ids `hotswan_screen_delta`
  // requires, so it must be reachable from the agent surface.

  @Test
  fun `the snapshot list separates the ids screen_delta accepts from the ids it refuses`() {
    replies["/api/snapshots"] = """[
      {"id":3,"timestamp":1757635200000,"screenshotFile":"/s/3.png","beforeScreenshotFile":"",
       "hasPair":false,"beforeSkipReason":"this snapshot is a standalone screenshot, so there is nothing it could be a change FROM.",
       "afterAnchor":"","classCount":0,"compileTimeMs":0,"changedFiles":[]},
      {"id":4,"timestamp":1757635260000,"screenshotFile":"/s/4.png","beforeScreenshotFile":"/s/4_before.png",
       "hasPair":true,"beforeSkipReason":"","afterAnchor":"render-confirm-settled","classCount":12,
       "compileTimeMs":840,"changedFiles":["/p/Screen.kt"]}
    ]"""

    val text = call("hotswan_list_snapshots").text()

    assertTrue(text, text.startsWith("2 snapshot(s) recorded — 1 diffable, 1 not."))
    assertTrue("the diffable ids must be named as such: $text", text.contains("DIFFABLE — hotswan_screen_delta accepts these ids:"))
    assertTrue(text, text.contains("#4"))
    // The anchor decides whether a `visiblyChanged:false` from the delta means anything, so it rides
    // along with the id it qualifies.
    assertTrue(text, text.contains("anchor=render-confirm-settled"))
    assertTrue(text, text.contains("changed: /p/Screen.kt"))
    assertTrue("the agent needs to know which id to reach for: $text", text.contains("Highest diffable id: 4"))
    // …and the refused one is refused by name, with the plugin's own reason.
    assertTrue(text, text.contains("NOT DIFFABLE — hotswan_screen_delta refuses these ids (no before/after pair):"))
    assertTrue(text, text.contains("#3"))
    assertTrue(text, text.contains("why: this snapshot is a standalone screenshot"))
  }

  @Test
  fun `a snapshot whose missing-pair reason was never recorded gets no invented reason`() {
    // Restored-from-disk metadata predating the pairing decisions carries `beforeSkipReason:""`.
    // "Not recorded" is the truthful state; printing one of the named reasons would put a diagnosis on
    // a snapshot nobody diagnosed.
    replies["/api/snapshots"] = """[
      {"id":1,"timestamp":1757635200000,"screenshotFile":"/s/1.png","beforeScreenshotFile":"",
       "hasPair":false,"beforeSkipReason":"","afterAnchor":"","classCount":0,"compileTimeMs":0,"changedFiles":[]}
    ]"""

    val text = call("hotswan_list_snapshots").text()

    assertTrue(text, text.contains("NOT DIFFABLE"))
    assertTrue(text, text.contains("#1"))
    assertFalse("an absent reason must produce no reason line at all: $text", text.contains("why:"))
    assertTrue(
      "with nothing diffable it has to say so outright: $text",
      text.contains("NONE of them can be diffed"),
    )
  }

  @Test
  fun `an empty snapshot list says what would create one instead of printing empty sections`() {
    replies["/api/snapshots"] = "[]"
    val text = call("hotswan_list_snapshots").text()
    assertTrue(text, text.startsWith("No snapshots recorded."))
    assertTrue("it must name what produces an id: $text", text.contains("hotswan_reload"))
    assertFalse(text, text.contains("DIFFABLE"))
  }

  @Test
  fun `the reload tool hands the agent the snapshot id and the evidence through the registered handler`() {
    // The whole chain in one call: reload → snapshotId → hotswan_screen_delta, plus the device's own
    // account of what the composition did with the patch.
    replies["/api/reload"] = """{"success":true,"state":"WATCHING","health":"applied_fast","reloadedCount":2,
      "nothingApplied":false,"partialReinstall":false,"restartRequired":false,"fastPath":true,
      "message":"Android: patched 2","snapshotId":8,
      "evidence":{"tsMillis":9,"timing":{"prepMs":1,"iosMs":0,"pushMs":7,"confirmMs":22,"totalMs":30},
      "legs":[{"target":"Android","pushAccepted":true,"keysAccepted":2,"attribution":"this_reload",
      "outcome":"some_keys_read","askedGeneration":4,"answeredGeneration":4,"settled":"proven",
      "recomposerIdle":"refuted","settleMs":22,"keysPatched":2,"keysObserved":1,"caughtCount":0,
      "firstErrorClass":null,"invalidationError":null}]}}"""

    val text = call(
      "hotswan_reload",
      buildJsonObject { put("filePaths", buildJsonArray { add(JsonPrimitive("/tmp/A.kt")) }) },
    ).text()

    assertTrue(text, text.startsWith("Reload SUCCESS — health=applied_fast"))
    assertTrue(text, text.contains("snapshotId=8"))
    assertTrue(text, text.contains("1 of 2 patched literal(s) were read by the running composition"))
    // `recomposerIdle=refuted` means the drain ended at the poll cap, so the counts are a floor: the
    // difference between "one key is genuinely not on screen" and "we stopped counting too early".
    assertTrue(text, text.contains("these counts are a floor"))
    assertFalse("a healthy partial read is not a warning: $text", text.contains("⚠️"))
  }
}
