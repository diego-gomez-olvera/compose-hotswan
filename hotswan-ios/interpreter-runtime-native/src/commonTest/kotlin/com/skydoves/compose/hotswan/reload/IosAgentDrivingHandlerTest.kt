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
package com.skydoves.compose.hotswan.reload

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agent app-driving frames (`0x13` stats / `0x17` semantics dump / `0x19` input action), tested
 * without a socket (the socket dispatch is covered separately over a real loopback connection in
 * `:interpreter-testbed`'s `AgentDrivingSocketTest`): the [IosReloadStatsRecorder] ledger, the
 * hand-rolled JSON emitters whose shapes the host's bridge parses (and whose field set matches the JVM
 * `Messages.SemanticsTreeData` / `InputActionResponse` / `StatsResponse` contracts), the hand-rolled
 * `0x19` request parser, and the degradation matrix (no provider / throwing provider / malformed
 * payload: never an exception, never a fake success).
 */
class IosAgentDrivingHandlerTest {

  @BeforeTest
  fun setUp() {
    IosReloadStatsRecorder.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosSemanticsProviderRegistry.clear()
  }

  @AfterTest
  fun tearDown() {
    IosReloadStatsRecorder.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    IosSemanticsProviderRegistry.clear()
  }

  // ── stats (0x13 → 0x14) ─────────────────────────────────────────────────────────────────────────

  @Test
  fun statsJsonKeepsTheJvmSchemaWithHonestZerosAndCarriesTheIosCounters() {
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordReloadApplied()
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 1L)
    IosReloadStatsRecorder.recordInstalled(10)
    IosReloadStatsRecorder.recordInstalled(10)
    IosReloadStatsRecorder.recordInstalled(20)

    val json = IosAgentDrivingHandler.buildStatsJson(
      IosReloadHealthRecorder.snapshot(),
      IosReloadStatsRecorder.snapshot(),
    )
    assertEquals(
      "{\"total\":0,\"tracked\":0,\"topN\":[],\"platform\":\"ios\",\"reloadGeneration\":2," +
        "\"installedStreams\":3,\"installedKeys\":2," +
        "\"installedTopN\":[{\"funKey\":10,\"count\":2},{\"funKey\":20,\"count\":1}]," +
        "\"containedCount\":1}",
      json,
    )
  }

  @Test
  fun statsFrameIsWellFormedWithTheResponseTypeByte() {
    val frame = IosAgentDrivingHandler.handleStatsFrame(byteArrayOf(0x13, 0, 0, 0, 0))
    assertEquals(IosAgentDrivingHandler.FRAME_TYPE_STATS_RESPONSE, frame[0])
    val size = ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF)
    assertEquals(frame.size - 5, size, "declared payload size must match the payload")
    val payload = frame.decodeToString(5, frame.size)
    assertTrue("\"total\":0" in payload, payload)
    assertTrue("\"platform\":\"ios\"" in payload, payload)
  }

  @Test
  fun statsRecorderStopsTrackingNewKeysAtTheCapButTheTotalKeepsCounting() {
    repeat(IosReloadStatsRecorder.MAX_TRACKED_KEYS) { IosReloadStatsRecorder.recordInstalled(it) }
    IosReloadStatsRecorder.recordInstalled(999_999) // past the cap: not tracked per-key…
    IosReloadStatsRecorder.recordInstalled(0) // …but an existing key still increments.
    val snapshot = IosReloadStatsRecorder.snapshot()
    assertEquals(IosReloadStatsRecorder.MAX_TRACKED_KEYS + 2L, snapshot.installedStreams)
    assertEquals(IosReloadStatsRecorder.MAX_TRACKED_KEYS, snapshot.perKey.size)
    assertNull(snapshot.perKey[999_999])
    assertEquals(2L, snapshot.perKey[0])
  }

  // ── semantics dump (0x17 → 0x18) ────────────────────────────────────────────────────────────────

  @Test
  fun semanticsJsonMirrorsTheJvmNodeShapeFieldForField() {
    val json = IosAgentDrivingHandler.buildSemanticsJson(
      listOf(
        IosSemanticsNode(
          id = 7,
          parentId = -1,
          text = "Hello \"world\"\n",
          contentDescription = "desc",
          testTag = "tag",
          role = "Button",
          bounds = listOf(1, 2, 3, 4),
          actions = listOf("OnClick", "ScrollBy"),
        ),
        IosSemanticsNode(id = 8, parentId = 7),
      ),
    )
    assertEquals(
      "{\"nodeCount\":2,\"nodes\":[" +
        "{\"id\":7,\"parentId\":-1,\"text\":\"Hello \\\"world\\\"\\n\",\"contentDescription\":\"desc\"," +
        "\"testTag\":\"tag\",\"role\":\"Button\",\"bounds\":[1,2,3,4],\"actions\":[\"OnClick\",\"ScrollBy\"]}," +
        "{\"id\":8,\"parentId\":7,\"text\":\"\",\"contentDescription\":\"\",\"testTag\":\"\",\"role\":\"\"," +
        "\"bounds\":[],\"actions\":[]}" +
        "],\"available\":true}",
      json,
    )
  }

  @Test
  fun semanticsWithoutAProviderRepliesTheHonestEmptyUnavailableTree() {
    var hopped = false
    val frame = IosAgentDrivingHandler.handleSemanticsFrame(
      byteArrayOf(0x17, 0, 0, 0, 0),
      runOnComposeThread = { hopped = true; it() },
      provider = null,
    )
    assertEquals(IosAgentDrivingHandler.FRAME_TYPE_SEMANTICS_DATA, frame[0])
    val payload = frame.decodeToString(5, frame.size)
    assertTrue("\"nodeCount\":0" in payload, payload)
    assertTrue("\"available\":false" in payload, payload)
    assertTrue("not exposing a semantics tree" in payload, payload)
    // The reason reaches an agent verbatim, so it must stay free of internal symbol names.
    assertFalse("HotSwanSemanticsBridge" in payload, payload)
    assertFalse(hopped, "no provider → no compose-thread hop")
  }

  @Test
  fun semanticsDumpRunsInsideTheComposeThreadHop() {
    var inHop = false
    var dumpedInHop = false
    val provider = object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> {
        dumpedInHop = inHop
        return listOf(IosSemanticsNode(id = 1, parentId = -1, text = "hi"))
      }

      override fun performAction(nodeId: Int, action: String, args: Map<String, String>) =
        IosInputActionResult(false)
    }
    val frame = IosAgentDrivingHandler.handleSemanticsFrame(
      byteArrayOf(0x17, 0, 0, 0, 0),
      runOnComposeThread = { block ->
        inHop = true
        block()
        inHop = false
      },
      provider = provider,
    )
    assertTrue(dumpedInHop, "dumpSemantics must run inside the runOnComposeThread hop")
    val payload = frame.decodeToString(5, frame.size)
    assertTrue("\"text\":\"hi\"" in payload, payload)
    assertTrue("\"available\":true" in payload, payload)
  }

  @Test
  fun throwingProviderDegradesTheDumpHonestly() {
    val provider = object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> = error("boom")
      override fun performAction(nodeId: Int, action: String, args: Map<String, String>) =
        IosInputActionResult(true)
    }
    val payload = IosAgentDrivingHandler.handleSemanticsFrame(
      byteArrayOf(0x17, 0, 0, 0, 0),
      provider = provider,
    ).let { it.decodeToString(5, it.size) }
    assertTrue("\"available\":false" in payload, payload)
    assertTrue("threw" in payload, payload)
    assertTrue("boom" in payload, payload)
  }

  @Test
  fun registryRoundTripFeedsTheHandlerDefault() {
    assertNull(IosSemanticsProviderRegistry.current())
    val provider = object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> = emptyList()
      override fun performAction(nodeId: Int, action: String, args: Map<String, String>) =
        IosInputActionResult(true)
    }
    IosSemanticsProviderRegistry.register(provider)
    // An empty dump is a real (available) answer, distinguishable from the no-provider reply.
    val payload = IosAgentDrivingHandler.handleSemanticsFrame(byteArrayOf(0x17, 0, 0, 0, 0))
      .let { it.decodeToString(5, it.size) }
    assertTrue("\"nodeCount\":0" in payload, payload)
    assertTrue("\"available\":true" in payload, payload)
    IosSemanticsProviderRegistry.clear()
    assertNull(IosSemanticsProviderRegistry.current())
  }

  // ── input action (0x19 → 0x1A) ──────────────────────────────────────────────────────────────────

  private class RecordingProvider(private val result: IosInputActionResult) : IosSemanticsProvider {
    var nodeId: Int? = null
    var action: String? = null
    var args: Map<String, String>? = null

    override fun dumpSemantics(): List<IosSemanticsNode> = emptyList()

    override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult {
      this.nodeId = nodeId
      this.action = action
      this.args = args
      return result
    }
  }

  private fun actionFrame(json: String): ByteArray {
    val payload = json.encodeToByteArray()
    val frame = ByteArray(5 + payload.size)
    frame[0] = 0x19
    frame[1] = (payload.size ushr 24).toByte()
    frame[2] = (payload.size ushr 16).toByte()
    frame[3] = (payload.size ushr 8).toByte()
    frame[4] = payload.size.toByte()
    payload.copyInto(frame, 5)
    return frame
  }

  @Test
  fun clickActionReachesTheProviderAndRepliesSuccess() {
    val provider = RecordingProvider(IosInputActionResult(true))
    val frame = IosAgentDrivingHandler.handleInputActionFrame(
      actionFrame("""{"nodeId":42,"action":"click","args":{}}"""),
      provider = provider,
    )
    assertEquals(IosAgentDrivingHandler.FRAME_TYPE_INPUT_ACTION_RESPONSE, frame[0])
    assertEquals("{\"success\":true}", frame.decodeToString(5, frame.size))
    assertEquals(42, provider.nodeId)
    assertEquals("click", provider.action)
    assertEquals(emptyMap(), provider.args)
  }

  @Test
  fun scrollActionCarriesItsArgsVerbatim() {
    val provider = RecordingProvider(IosInputActionResult(true))
    IosAgentDrivingHandler.handleInputActionFrame(
      actionFrame("""{"nodeId":5,"action":"scroll","args":{"dx":"0.0","dy":"600.0"}}"""),
      provider = provider,
    )
    assertEquals("scroll", provider.action)
    assertEquals(mapOf("dx" to "0.0", "dy" to "600.0"), provider.args)
  }

  @Test
  fun actionRunsInsideTheComposeThreadHopAndFailureIsRelayedVerbatim() {
    var inHop = false
    var actedInHop = false
    val provider = object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> = emptyList()
      override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult {
        actedInHop = inHop
        return IosInputActionResult(false, "Node $nodeId not found")
      }
    }
    val payload = IosAgentDrivingHandler.handleInputActionFrame(
      actionFrame("""{"nodeId":9,"action":"click","args":{}}"""),
      runOnComposeThread = { block ->
        inHop = true
        block()
        inHop = false
      },
      provider = provider,
    ).let { it.decodeToString(5, it.size) }
    assertTrue(actedInHop, "performAction must run inside the runOnComposeThread hop")
    assertEquals("{\"success\":false,\"errorMessage\":\"Node 9 not found\"}", payload)
  }

  @Test
  fun actionWithoutAProviderFailsHonestly() {
    val payload = IosAgentDrivingHandler.handleInputActionFrame(
      actionFrame("""{"nodeId":1,"action":"click","args":{}}"""),
      provider = null,
    ).let { it.decodeToString(5, it.size) }
    assertTrue("\"success\":false" in payload, payload)
    // The action refusal additionally says what is unavailable, not just that a tree is missing.
    assertTrue("nodeId-based input is unavailable" in payload, payload)
    assertFalse("HotSwanSemanticsBridge" in payload, payload)
  }

  @Test
  fun malformedActionPayloadFailsWithoutThrowing() {
    val provider = RecordingProvider(IosInputActionResult(true))
    for (bad in listOf("", "not json", """{"action":"click"}""", """{"nodeId":1}""", """[1,2]""")) {
      val payload = IosAgentDrivingHandler.handleInputActionFrame(actionFrame(bad), provider = provider)
        .let { it.decodeToString(5, it.size) }
      assertTrue("\"success\":false" in payload, "for input <$bad>: $payload")
      assertNull(provider.nodeId, "a malformed payload must never reach the provider")
    }
  }

  @Test
  fun throwingProviderActionDegradesHonestly() {
    val provider = object : IosSemanticsProvider {
      override fun dumpSemantics(): List<IosSemanticsNode> = emptyList()
      override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult =
        throw IllegalStateException("action exploded")
    }
    val payload = IosAgentDrivingHandler.handleInputActionFrame(
      actionFrame("""{"nodeId":3,"action":"click","args":{}}"""),
      provider = provider,
    ).let { it.decodeToString(5, it.size) }
    assertTrue("\"success\":false" in payload, payload)
    assertTrue("action exploded" in payload, payload)
  }

  // ── the 0x19 request parser ─────────────────────────────────────────────────────────────────────

  @Test
  fun parserAcceptsAnyKeyOrderUnknownKeysAndEscapes() {
    val request = IosAgentDrivingHandler.parseInputActionRequest(
      """ { "args" : {"text":"a\"b\nc\u0041"} , "future": [1, {"x": 2}], "action" : "setTe\u0078t", "nodeId" : -7 } """,
    )
    assertEquals(-7, request?.nodeId)
    assertEquals("setText", request?.action)
    assertEquals(mapOf("text" to "a\"b\ncA"), request?.args)
  }

  @Test
  fun parserDropsNonStringArgValuesInsteadOfFailing() {
    val request = IosAgentDrivingHandler.parseInputActionRequest(
      """{"nodeId":1,"action":"scroll","args":{"dx":"1.0","weird":42,"dy":"2.0"}}""",
    )
    assertEquals(mapOf("dx" to "1.0", "dy" to "2.0"), request?.args)
  }

  @Test
  fun parserRejectsMissingRequiredFields() {
    assertNull(IosAgentDrivingHandler.parseInputActionRequest("""{"action":"click","args":{}}"""))
    assertNull(IosAgentDrivingHandler.parseInputActionRequest("""{"nodeId":1,"args":{}}"""))
    assertNull(IosAgentDrivingHandler.parseInputActionRequest("""{"nodeId":"1","action":"click"}"""))
    assertNull(IosAgentDrivingHandler.parseInputActionRequest("{"))
  }

  @Test
  fun parserToleratesAMissingArgsMap() {
    val request = IosAgentDrivingHandler.parseInputActionRequest("""{"nodeId":3,"action":"longClick"}""")
    assertEquals(3, request?.nodeId)
    assertEquals("longClick", request?.action)
    assertEquals(emptyMap(), request?.args)
  }
}
