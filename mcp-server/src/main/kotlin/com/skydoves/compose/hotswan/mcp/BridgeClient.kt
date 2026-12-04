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

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * The MCP process's HTTP client for the IDE plugin's bridge. [projectDir] is public because
 * `hotswan_revert_change` runs `git` there (after `HotSwanTools.revertFilesToHead` verifies it).
 */
class BridgeClient(val projectDir: String) {

  /** Where the bridge listens and the token it requires; [token] is null for an IDE plugin that predates it. */
  private data class BridgeEndpoint(val port: Int, val token: String?)

  @Volatile private var cachedEndpoint: BridgeEndpoint? = null

  /** Port and token are read together, so a restarted IDE never pairs a new port with an old token. */
  private fun discoverEndpoint(): BridgeEndpoint {
    cachedEndpoint?.let { return it }
    val bridgeFile = File(projectDir, ".hotswan/bridge.json")
    if (!bridgeFile.exists()) error("Bridge file not found: ${bridgeFile.absolutePath}. Is IntelliJ running with the HotSwan plugin?")
    val content = bridgeFile.readText()
    val port = Regex(""""port"\s*:\s*(\d+)""").find(content)?.groupValues?.get(1)?.toIntOrNull()
      ?: error("Invalid bridge.json: port not found")
    val token = Regex(""""token"\s*:\s*"([^"]+)"""").find(content)?.groupValues?.get(1)
    return BridgeEndpoint(port, token).also { cachedEndpoint = it }
  }

  fun getStatus(): String = get("/api/status")

  fun listDevices(): String = get("/api/devices")

  fun takeScreenshot(): String = post("/api/screenshot", "")

  fun triggerReloadFiles(files: List<String>): String {
    val filesJson = files.joinToString(",") { escapeJson(it) }
    return post("/api/reload", """{"files":[$filesJson]}""")
  }

  fun buildAndInstall(): String = post("/api/build-and-install", "")

  fun getLogs(count: Int = 50): String = get("/api/logs?count=$count")

  /** Every recorded snapshot (`[{id,timestamp,…,hasPair,…}]`); `hotswan_list_snapshots` renders it. */
  fun getSnapshots(): String = get("/api/snapshots")

  /**
   * The device's own log from `/api/device-logs`, one entry per leg (see `HotSwanTools.renderDeviceLogs`).
   * [filter] is percent-encoded, so a value containing `&` cannot split into extra query parameters.
   */
  fun getDeviceLogs(target: String = "all", count: Int = 200, filter: String = ""): String {
    val encoded = URLEncoder.encode(filter, "UTF-8")
    return get("/api/device-logs?target=$target&count=$count&filter=$encoded")
  }

  fun getStats(): String = get("/api/stats")

  fun getReloadHealth(): String = get("/api/reload-health")

  fun screenDelta(snapshotId: Int): String = get("/api/snapshots/diff?id=$snapshotId")

  fun start(): String = post("/api/start", "")

  fun stop(): String = post("/api/stop", "")

  fun selectSnapshot(selectedId: Int, reason: String): String {
    return post("/api/select-snapshot", """{"selectedId":$selectedId,"reason":${escapeJson(reason)}}""")
  }

  fun getDecisionHistory(): String = get("/api/decision-history")

  fun clearDecisions(): String = post("/api/clear-decisions", "")

  fun selectDevices(serials: List<String>): String {
    val body = """{"serials":[${serials.joinToString(",") { escapeJson(it) }}]}"""
    return post("/api/select-devices", body)
  }

  fun getConnectedDevices(): String = get("/api/connected-devices")

  fun getInspectorTree(): String = get("/api/inspector")

  fun getSemanticTree(): String = get("/api/semantics")

  fun click(nodeId: Int?, x: Int?, y: Int?): String = post("/api/input/click", pointBody(nodeId, x, y))

  fun longClick(nodeId: Int?, x: Int?, y: Int?): String = post("/api/input/longclick", pointBody(nodeId, x, y))

  fun scroll(nodeId: Int?, x: Int?, y: Int?, direction: String, distancePx: Int): String {
    val parts = mutableListOf<String>()
    if (nodeId != null) parts.add("\"nodeId\":$nodeId")
    if (x != null) parts.add("\"x\":$x")
    if (y != null) parts.add("\"y\":$y")
    parts.add("\"direction\":${escapeJson(direction)}")
    parts.add("\"distancePx\":$distancePx")
    return post("/api/input/scroll", "{${parts.joinToString(",")}}")
  }

  fun typeText(text: String, nodeId: Int?): String {
    val parts = mutableListOf<String>()
    parts.add("\"text\":${escapeJson(text)}")
    if (nodeId != null) parts.add("\"nodeId\":$nodeId")
    return post("/api/input/type", "{${parts.joinToString(",")}}")
  }

  fun scrollToIndex(nodeId: Int, index: Int): String =
    post("/api/input/scrolltoindex", """{"nodeId":$nodeId,"index":$index}""")

  private fun pointBody(nodeId: Int?, x: Int?, y: Int?): String {
    val parts = mutableListOf<String>()
    if (nodeId != null) parts.add("\"nodeId\":$nodeId")
    if (x != null) parts.add("\"x\":$x")
    if (y != null) parts.add("\"y\":$y")
    return "{${parts.joinToString(",")}}"
  }

  fun startSnapshot(): String = post("/api/start-snapshot", "")

  fun stopSnapshot(): String = post("/api/stop-snapshot", "")

  fun runPreview(composableFqName: String): String {
    val body = """{"composable":"${composableFqName.replace("\\", "\\\\").replace("\"", "\\\"")}"}"""
    return post("/api/run-preview", body)
  }

  fun capturePreviews(): String = post("/api/capture-previews", "")

  /**
   * [variantCountRaw] is the caller's `variantCount` verbatim as JSON text, or null when omitted, so the
   * plugin can tell absent, valid and malformed apart.
   */
  fun explorePalette(
    axes: List<String>,
    variantCountRaw: String?,
    scopeFile: String?,
    scopeFunction: String?,
  ): String {
    val axesJson = axes.joinToString(",") { escapeJson(it) }
    val sb = StringBuilder()
    sb.append("""{"axes":[$axesJson]""")
    if (variantCountRaw != null) {
      sb.append(""","variantCount":""").append(variantCountRaw)
    }
    if (scopeFile != null) {
      sb.append(""","scopeFile":""").append(escapeJson(scopeFile))
    }
    if (scopeFunction != null) {
      sb.append(""","scopeFunction":""").append(escapeJson(scopeFunction))
    }
    sb.append("}")
    return post("/api/palette/explore", sb.toString())
  }

  fun applyPaletteVariant(variantId: String, reason: String): String {
    val body = """{"variantId":${escapeJson(variantId)},"reason":${escapeJson(reason)}}"""
    return post("/api/palette/apply", body)
  }

  fun showPaletteGrid(variantsJsonArray: String): String {
    val body = """{"variants":$variantsJsonArray}"""
    return post("/api/palette/show", body)
  }

  fun getPaletteStatus(): String = get("/api/palette/status")

  private fun get(path: String): String = request("GET", path, null)

  private fun post(path: String, body: String): String = request("POST", path, body)

  private fun request(method: String, path: String, body: String?): String {
    var lastError: Exception? = null
    var reReadAfterUnauthorized = false
    var attempt = 0

    while (attempt < MAX_ATTEMPTS) {
      try {
        val endpoint = discoverEndpoint()
        val url = URI("http://127.0.0.1:${endpoint.port}$path").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 120_000 // long timeout for build operations
        conn.setRequestProperty("Accept", "application/json")
        endpoint.token?.let { conn.setRequestProperty(TOKEN_HEADER, it) }

        if (body != null && method == "POST") {
          conn.doOutput = true
          conn.setRequestProperty("Content-Type", "application/json")
          conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }

        val responseCode = conn.responseCode
        if (responseCode in 200..299) return conn.inputStream.bufferedReader().readText()
        val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: ""
        if (responseCode == HttpURLConnection.HTTP_UNAUTHORIZED) {
          if (!reReadAfterUnauthorized) {
            // The IDE may have restarted with a new token: re-read bridge.json once, then believe the 401.
            reReadAfterUnauthorized = true
            cachedEndpoint = null
            continue
          }
          throw BridgeUnauthorizedException("HTTP $responseCode: $errorBody")
        }
        error("HTTP $responseCode: $errorBody")
      } catch (e: BridgeUnauthorizedException) {
        throw e
      } catch (e: Exception) {
        lastError = e
        attempt++
        if (attempt < MAX_ATTEMPTS) {
          // Re-read port and token in case the plugin restarted on a new port.
          cachedEndpoint = null
          Thread.sleep(500)
        }
      }
    }
    throw lastError ?: RuntimeException("Request failed after $MAX_ATTEMPTS attempts")
  }

  /** A 401 that survived re-reading bridge.json; retrying cannot fix it, so it is not retried. */
  private class BridgeUnauthorizedException(message: String) : IllegalStateException(message)

  private companion object {
    const val MAX_ATTEMPTS = 3

    /** Must match the IDE plugin's `BridgeAuth.TOKEN_HEADER`. */
    const val TOKEN_HEADER = "X-HotSwan-Token"
  }

  private fun escapeJson(s: String): String {
    val sb = StringBuilder("\"")
    for (ch in s) {
      when (ch) {
        '"' -> sb.append("\\\"")
        '\\' -> sb.append("\\\\")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
      }
    }
    sb.append("\"")
    return sb.toString()
  }
}
