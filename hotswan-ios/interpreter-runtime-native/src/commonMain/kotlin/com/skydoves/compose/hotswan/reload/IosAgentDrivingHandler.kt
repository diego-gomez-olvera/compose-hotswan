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
@file:OptIn(ExperimentalAtomicApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

// ─── iOS agent app-driving channel (frames 0x13/0x14 stats, 0x17/0x18 semantics, 0x19/0x1A input) ────
//
// Device side of the agent loop: an agent (MCP / IDE) reads the semantics tree, invokes a node's semantics
// action by id, and polls reload stats. Semantics actions are the only input path on an iOS simulator
// (`simctl` cannot inject gestures). Screenshots are taken on the host.

/**
 * One node of the semantics dump; the Kotlin/Native copy of `Messages.SemanticsTreeNode`, so the `0x18` JSON
 * matches the Android client's. [bounds] is `[left, top, right, bottom]` in window pixels, or empty.
 */
class IosSemanticsNode(
  val id: Int,
  val parentId: Int,
  val text: String = "",
  val contentDescription: String = "",
  val testTag: String = "",
  val role: String = "",
  val bounds: List<Int> = emptyList(),
  /** Invokable action names, the JVM vocabulary: `OnClick`, `OnLongClick`, `ScrollBy`, `ScrollToIndex`, `SetText`. */
  val actions: List<String> = emptyList(),
)

/** Result of one [IosSemanticsProvider.performAction]; mirrors `Messages.InputActionResponse`. */
class IosInputActionResult(val success: Boolean, val errorMessage: String? = null)

/**
 * The semantics seam behind `0x17`/`0x19`, registered by the Compose layer (`HotSwanSemanticsBridge`). Both
 * members run on the Compose main thread inside the socket server's [runOnComposeThread] hop. Actions:
 * `click`, `longClick`, `scroll` (`dx`/`dy`), `scrollToIndex` (`index`), `setText` (`text`); unsupported ones
 * reply `success=false` with a message.
 */
interface IosSemanticsProvider {
  /** The current semantics tree as a flat parent-linked list, or `null` when no tree is reachable. */
  fun dumpSemantics(): List<IosSemanticsNode>?

  /** Invokes [action] on node [nodeId]; returns `success=false` with a message when unavailable. */
  fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult
}

/**
 * Cross-module registration point for the single [IosSemanticsProvider]; it lives in this transport module
 * because the dependency points compose -> native. Thread-safe.
 */
object IosSemanticsProviderRegistry {

  private val provider = AtomicReference<IosSemanticsProvider?>(null)

  /** Installs [p] as the semantics provider (last registration wins; one live scene at a time). */
  fun register(p: IosSemanticsProvider) {
    provider.store(p)
  }

  /**
   * Removes [mine] only if it is still registered, so disposing an older scene does not clear a newer
   * scene's provider. `clear(null)` clears unconditionally.
   */
  fun clear(mine: IosSemanticsProvider? = null) {
    if (mine == null) {
      provider.store(null)
      return
    }
    provider.compareAndSet(mine, null)
  }

  fun current(): IosSemanticsProvider? = provider.load()
}

/** Point-in-time read of [IosReloadStatsRecorder] for the `0x13` stats responder (and tests). */
class IosReloadStatsSnapshot(
  /** Reloaded bodies accepted into the block registry since this image loaded (the wire name is historical). */
  val installedStreams: Long,
  /** Per-funKey accepted-install counts (bounded; see [IosReloadStatsRecorder.MAX_TRACKED_KEYS]). */
  val perKey: Map<Int, Long>,
  /** `pluginVersion` of the last push, or null; the plugin and iOS runtime are published separately. */
  val lastPushPluginVersion: String? = null,
  /** Wire protocol version the last push announced, or null (an older plugin). */
  val lastPushWireProtocolVersion: Int? = null,
)

/**
 * Install counters the `0x13` stats frame answers from (the iOS counterpart of the JVM `DispatchStats`;
 * the interpreter has no per-dispatch counter). Written by the registry's install tail, so op-stream and
 * native delta installs are both counted. Atomics, with the per-key map swapped by CAS.
 */
object IosReloadStatsRecorder {

  /** Cap on distinct funKeys in the per-key histogram; the total keeps counting past it. */
  const val MAX_TRACKED_KEYS: Int = 512

  private val installedStreams = AtomicLong(0L)
  private val perKey = AtomicReference<Map<Int, Long>>(emptyMap())

  /** `pluginVersion` and wire generation of the last push, `null` until one arrives. */
  private val lastPushPluginVersion = AtomicReference<String?>(null)
  private val lastPushWireProtocolVersion = AtomicReference<Int?>(null)

  /** Records one accepted install at [funKey], from the registry's install tail after every refusal. */
  fun recordInstalled(funKey: Int) {
    installedStreams.incrementAndFetch()
    while (true) {
      val cur = perKey.load()
      val existing = cur[funKey]
      if (existing == null && cur.size >= MAX_TRACKED_KEYS) return // capped; the total still counted.
      val next = HashMap(cur)
      next[funKey] = (existing ?: 0L) + 1L
      if (perKey.compareAndSet(cur, next)) return
    }
  }

  /**
   * Records who pushed, for every decoded request and before any verdict, so a refused push is recorded too.
   * Blank normalizes to null.
   */
  fun recordPush(pluginVersion: String, wireProtocolVersion: Int?) {
    lastPushPluginVersion.store(pluginVersion.takeIf { it.isNotBlank() })
    lastPushWireProtocolVersion.store(wireProtocolVersion)
  }

  /** Point-in-time read for the `0x13` stats responder (and tests). */
  fun snapshot(): IosReloadStatsSnapshot =
    IosReloadStatsSnapshot(
      installedStreams.load(),
      perKey.load(),
      lastPushPluginVersion.load(),
      lastPushWireProtocolVersion.load(),
    )

  /** Test-only reset (process singleton would otherwise leak counts across unit tests). */
  fun resetForTest() {
    installedStreams.store(0L)
    perKey.store(emptyMap())
    lastPushPluginVersion.store(null)
    lastPushWireProtocolVersion.store(null)
  }
}

/** Decoded `0x19` request; the Kotlin/Native copy of the JVM `Messages.InputActionRequest`. */
class IosInputActionRequest(
  val nodeId: Int,
  val action: String,
  val args: Map<String, String>,
)

/**
 * Responder for `0x13` / `0x17` / `0x19`. The frame ids must match `:protocol` and the IDE bridge
 * (`HttpBridgeServer.IosAgentClient`), and the payloads use the JVM `Messages` JSON shapes, with these
 * differences (all tolerated by the JVM decoder):
 *  - `0x18` omits `timestamp` and adds `available` (plus `reason`), so "no tree" differs from an empty screen;
 *  - `0x1A` omits a null `errorMessage`;
 *  - `0x14` reports `0` / `[]` for the dispatch counters and adds the iOS install counters.
 *
 * Stats are answered on the accept worker; the semantics dump and actions hop to the Compose main thread.
 * Every handler returns a well-formed reply and never throws.
 */
object IosAgentDrivingHandler {

  // Must match `:protocol` and the IDE bridge's `AgentFrameClient`:
  // `Protocol.FRAME_TYPE_STATS_REQUEST/_RESPONSE (0x13/0x14)`,
  // `Protocol.FRAME_TYPE_SEMANTICS_REQUEST/FRAME_TYPE_SEMANTICS_DATA (0x17/0x18)`,
  // `Protocol.FRAME_TYPE_INPUT_ACTION_REQUEST/_RESPONSE (0x19/0x1A)`.
  const val FRAME_TYPE_STATS_REQUEST: Byte = 0x13
  const val FRAME_TYPE_STATS_RESPONSE: Byte = 0x14
  const val FRAME_TYPE_SEMANTICS_REQUEST: Byte = 0x17
  const val FRAME_TYPE_SEMANTICS_DATA: Byte = 0x18
  const val FRAME_TYPE_INPUT_ACTION_REQUEST: Byte = 0x19
  const val FRAME_TYPE_INPUT_ACTION_RESPONSE: Byte = 0x1A

  // ── 0x13 → 0x14 stats ────────────────────────────────────────────────────────────────────────────

  /** Answers one stats request [frame] (payload ignored) with an encoded `0x14` reply. */
  fun handleStatsFrame(
    @Suppress("UNUSED_PARAMETER") frame: ByteArray,
    health: IosReloadHealthSnapshot = IosReloadHealthRecorder.snapshot(),
    stats: IosReloadStatsSnapshot = IosReloadStatsRecorder.snapshot(),
  ): ByteArray = frameOf(FRAME_TYPE_STATS_RESPONSE, buildStatsJson(health, stats).encodeToByteArray())

  /** The `0x14` payload: the JVM `StatsResponse` schema with zeros, plus the iOS counters. */
  fun buildStatsJson(health: IosReloadHealthSnapshot, stats: IosReloadStatsSnapshot): String = buildString {
    append("{\"total\":0,\"tracked\":0,\"topN\":[]")
    append(",\"platform\":\"ios\"")
    append(",\"reloadGeneration\":").append(health.reloadGeneration)
    append(",\"installedStreams\":").append(stats.installedStreams)
    append(",\"installedKeys\":").append(stats.perKey.size)
    append(",\"installedTopN\":[")
    val top = stats.perKey.entries.sortedWith(
      compareByDescending<Map.Entry<Int, Long>> { it.value }.thenBy { it.key },
    ).take(INSTALLED_TOP_N)
    top.forEachIndexed { i, e ->
      if (i > 0) append(',')
      append("{\"funKey\":").append(e.key).append(",\"count\":").append(e.value).append('}')
    }
    append(']')
    append(",\"containedCount\":").append(health.containedCount)
    // Last-push provenance, omitted until a push arrives.
    stats.lastPushPluginVersion?.let { append(",\"pushPluginVersion\":").append(jsonString(it)) }
    stats.lastPushWireProtocolVersion?.let { append(",\"pushWireProtocolVersion\":").append(it) }
    append('}')
  }

  // ── 0x17 → 0x18 semantics dump ───────────────────────────────────────────────────────────────────

  /** Answers one semantics request [frame] with an encoded `0x18` reply. */
  fun handleSemanticsFrame(
    frame: ByteArray,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
    provider: IosSemanticsProvider? = IosSemanticsProviderRegistry.current(),
  ): ByteArray {
    if (provider == null) {
      return frameOf(
        FRAME_TYPE_SEMANTICS_DATA,
        buildSemanticsJson(null, NO_PROVIDER_REASON).encodeToByteArray(),
      )
    }
    var nodes: List<IosSemanticsNode>? = null
    var failure: String? = null
    try {
      runOnComposeThread {
        nodes = try {
          provider.dumpSemantics()
        } catch (t: Throwable) {
          failure = "semantics provider threw ${t::class.simpleName ?: "Throwable"}: ${t.message ?: ""}"
          null
        }
      }
    } catch (t: Throwable) {
      failure = "compose-thread hop failed: ${t.message ?: t::class.simpleName ?: ""}"
    }
    val reason = failure ?: if (nodes == null) "the semantics provider returned no tree" else null
    return frameOf(FRAME_TYPE_SEMANTICS_DATA, buildSemanticsJson(nodes, reason).encodeToByteArray())
  }

  /**
   * The `0x18` payload in the `Messages.SemanticsTreeData` shape. A `null` [nodes] means no tree
   * (`available:false`); an empty list is a real, empty dump.
   */
  fun buildSemanticsJson(nodes: List<IosSemanticsNode>?, reason: String? = null): String = buildString {
    val list = nodes ?: emptyList()
    append("{\"nodeCount\":").append(list.size)
    append(",\"nodes\":[")
    list.forEachIndexed { i, n ->
      if (i > 0) append(',')
      append("{\"id\":").append(n.id)
      append(",\"parentId\":").append(n.parentId)
      append(",\"text\":").append(jsonString(n.text))
      append(",\"contentDescription\":").append(jsonString(n.contentDescription))
      append(",\"testTag\":").append(jsonString(n.testTag))
      append(",\"role\":").append(jsonString(n.role))
      append(",\"bounds\":[").append(n.bounds.joinToString(",")).append(']')
      append(",\"actions\":[")
      n.actions.forEachIndexed { j, a ->
        if (j > 0) append(',')
        append(jsonString(a))
      }
      append("]}")
    }
    append(']')
    append(",\"available\":").append(nodes != null)
    if (nodes == null) append(",\"reason\":").append(jsonString(reason ?: "unavailable"))
    append('}')
  }

  // ── 0x19 → 0x1A input action ─────────────────────────────────────────────────────────────────────

  /** Answers one input-action request [frame]; every failure replies `success:false` with a message. */
  fun handleInputActionFrame(
    frame: ByteArray,
    runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
    provider: IosSemanticsProvider? = IosSemanticsProviderRegistry.current(),
  ): ByteArray {
    val payload = payloadOf(frame)
      ?: return inputActionResponse(false, "malformed 0x19 frame (truncated header/payload)")
    val request = parseInputActionRequest(payload.decodeToString())
      ?: return inputActionResponse(false, "malformed InputActionRequest payload (expected {nodeId,action,args})")
    if (provider == null) return inputActionResponse(false, NO_PROVIDER_ACTION_REASON)
    var result: IosInputActionResult? = null
    try {
      runOnComposeThread {
        result = try {
          provider.performAction(request.nodeId, request.action, request.args)
        } catch (t: Throwable) {
          IosInputActionResult(
            success = false,
            errorMessage = "semantics provider threw ${t::class.simpleName ?: "Throwable"}: ${t.message ?: ""}",
          )
        }
      }
    } catch (t: Throwable) {
      result = IosInputActionResult(false, "compose-thread hop failed: ${t.message ?: ""}")
    }
    val r = result ?: IosInputActionResult(false, "action was not executed")
    return inputActionResponse(r.success, r.errorMessage)
  }

  /** Encodes a `0x1A` reply; [errorMessage] is omitted when null. */
  private fun inputActionResponse(success: Boolean, errorMessage: String?): ByteArray {
    val json = buildString {
      append("{\"success\":").append(success)
      if (errorMessage != null) append(",\"errorMessage\":").append(jsonString(errorMessage))
      append('}')
    }
    return frameOf(FRAME_TYPE_INPUT_ACTION_RESPONSE, json.encodeToByteArray())
  }

  /**
   * Parses `{"nodeId":N,"action":"…","args":{…}}` with a minimal scanner (no JSON library here); returns
   * null unless `nodeId` and `action` are present.
   */
  internal fun parseInputActionRequest(json: String): IosInputActionRequest? = try {
    val s = JsonScanner(json)
    s.skipWs()
    s.expect('{')
    var nodeId: Int? = null
    var action: String? = null
    var args: Map<String, String> = emptyMap()
    s.skipWs()
    if (!s.tryConsume('}')) {
      while (true) {
        s.skipWs()
        val key = s.readString()
        s.skipWs()
        s.expect(':')
        s.skipWs()
        when (key) {
          "nodeId" -> nodeId = s.readInt()
          "action" -> action = s.readString()
          "args" -> args = s.readStringMap()
          else -> s.skipValue()
        }
        s.skipWs()
        if (s.tryConsume('}')) break
        s.expect(',')
      }
    }
    val id = nodeId
    val act = action
    if (id == null || act == null) null else IosInputActionRequest(id, act, args)
  } catch (_: Exception) {
    null
  }

  // ── shared plumbing ──────────────────────────────────────────────────────────────────────────────

  /** Shown verbatim to MCP/agent callers, so it names no internal symbol. */
  private const val NO_PROVIDER_REASON: String =
    "this app's HotSwan runtime is not exposing a semantics tree — take a screenshot instead"

  /** The same fact, for a caller that tried to act. */
  private const val NO_PROVIDER_ACTION_REASON: String =
    "this app's HotSwan runtime is not exposing a semantics tree, so nodeId-based input is " +
      "unavailable on this target"

  private const val INSTALLED_TOP_N: Int = 10

  /** The frame's payload bytes, or null when the 5-byte header/declared size don't fit the buffer. */
  private fun payloadOf(frame: ByteArray): ByteArray? {
    if (frame.size < 5) return null
    val size = ((frame[1].toInt() and 0xFF) shl 24) or
      ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or
      (frame[4].toInt() and 0xFF)
    if (size < 0 || size > frame.size - 5) return null
    return frame.copyOfRange(5, 5 + size)
  }

  private fun frameOf(type: Byte, payload: ByteArray): ByteArray {
    val frame = ByteArray(5 + payload.size)
    frame[0] = type
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  /** JSON string literal, quoted and escaped. */
  private fun jsonString(s: String): String = buildString(s.length + 2) {
    append('"')
    for (ch in s) {
      when {
        ch == '"' -> append("\\\"")
        ch == '\\' -> append("\\\\")
        ch == '\n' -> append("\\n")
        ch == '\r' -> append("\\r")
        ch == '\t' -> append("\\t")
        ch.code < 0x20 -> {
          append("\\u")
          append(ch.code.toString(16).padStart(4, '0'))
        }
        else -> append(ch)
      }
    }
    append('"')
  }

  /** Minimal strict JSON scanner for [parseInputActionRequest]; throws on malformed input. */
  private class JsonScanner(private val src: String) {
    private var pos = 0

    fun skipWs() {
      while (pos < src.length && src[pos].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) pos++
    }

    fun expect(c: Char) {
      check(pos < src.length && src[pos] == c) { "expected '$c' at $pos" }
      pos++
    }

    fun tryConsume(c: Char): Boolean {
      if (pos < src.length && src[pos] == c) {
        pos++
        return true
      }
      return false
    }

    fun readString(): String {
      expect('"')
      val sb = StringBuilder()
      while (true) {
        check(pos < src.length) { "unterminated string" }
        when (val ch = src[pos++]) {
          '"' -> return sb.toString()
          '\\' -> {
            check(pos < src.length) { "unterminated escape" }
            when (val esc = src[pos++]) {
              '"' -> sb.append('"')
              '\\' -> sb.append('\\')
              '/' -> sb.append('/')
              'n' -> sb.append('\n')
              'r' -> sb.append('\r')
              't' -> sb.append('\t')
              'b' -> sb.append('\b')
              'f' -> sb.append('\u000C')
              'u' -> {
                check(pos + 4 <= src.length) { "truncated \\u escape" }
                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                pos += 4
              }
              else -> error("bad escape '\\$esc'")
            }
          }
          else -> sb.append(ch)
        }
      }
    }

    fun readInt(): Int {
      val start = pos
      if (pos < src.length && src[pos] == '-') pos++
      while (pos < src.length && src[pos].isDigit()) pos++
      return src.substring(start, pos).toInt()
    }

    /** A flat `{"k":"v",…}` string map; non-string values are skipped. */
    fun readStringMap(): Map<String, String> {
      expect('{')
      skipWs()
      if (tryConsume('}')) return emptyMap()
      val map = LinkedHashMap<String, String>()
      while (true) {
        skipWs()
        val key = readString()
        skipWs()
        expect(':')
        skipWs()
        if (pos < src.length && src[pos] == '"') map[key] = readString() else skipValue()
        skipWs()
        if (tryConsume('}')) return map
        expect(',')
      }
    }

    /** Skips one value of any JSON type (unknown keys). */
    fun skipValue() {
      skipWs()
      check(pos < src.length) { "value expected" }
      when (src[pos]) {
        '"' -> readString()
        '{' -> skipComposite('{', '}')
        '[' -> skipComposite('[', ']')
        else -> {
          // number / true / false / null: consume the token.
          while (pos < src.length && src[pos] !in ",}] \t\n\r") pos++
        }
      }
    }

    private fun skipComposite(open: Char, close: Char) {
      expect(open)
      var depth = 1
      while (depth > 0) {
        check(pos < src.length) { "unterminated composite" }
        when (src[pos]) {
          '"' -> readString()
          open -> {
            depth++
            pos++
          }
          close -> {
            depth--
            pos++
          }
          else -> pos++
        }
      }
    }
  }
}
