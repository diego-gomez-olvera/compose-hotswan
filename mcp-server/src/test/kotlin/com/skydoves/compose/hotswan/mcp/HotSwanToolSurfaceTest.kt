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

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The MCP tool definitions: the layer whose strings an agent acts on directly.
 *
 * A wrong description is worse than a wrong log line, because the description is the API documentation for
 * a model. A description that tells the agent to call a tool that does not exist (for example a renamed
 * tool whose old name lingers in another description) costs the agent a failed call plus whatever it
 * concludes from the failure.
 *
 * So the first test here is the general gate: every `hotswan_*` token that appears anywhere an agent reads
 * (descriptions and schema property descriptions alike) must be a registered tool name. The rest pin
 * specific claims, each with the reason in the test name so an edit that reintroduces a false claim fails
 * with an explanation rather than a diff.
 */
class HotSwanToolSurfaceTest {

  private lateinit var server: Server

  @Before
  fun setUp() {
    server = Server(
      Implementation(name = "hotswan-test", version = "0.0.0"),
      ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
    )
    // The real registration path, both registrars, exactly as Main.kt wires them.
    val client = BridgeClient(projectDir = "/nonexistent-project-for-registration-only")
    HotSwanTools.register(server, client)
    PaletteExplorer.register(server, client)
  }

  private fun tools(): List<Tool> = server.tools.values.map { it.tool }

  private fun descriptionOf(name: String): String =
    server.tools.getValue(name).tool.description ?: fail("tool $name has no description")

  private fun fail(message: String): Nothing = throw AssertionError(message)

  /** Every string in a tool definition that an agent will read: the description + each parameter's. */
  private fun agentReadableStrings(tool: Tool): List<String> = buildList {
    tool.description?.let { add(it) }
    tool.inputSchema.properties?.values?.forEach { property ->
      (property as? JsonObject)?.get("description")?.jsonPrimitive?.content?.let { add(it) }
    }
  }

  private val toolNamePattern = Regex("""hotswan_[a-z_]+""")

  @Test
  fun `both registrars are wired and the registered surface is the 33 tools we ship`() {
    // Guards the registration call itself: a registrar dropped from Main.kt, or a tool silently
    // shadowed by a duplicate name (addTool is a map put), would land here first.
    assertEquals(33, server.tools.size)
    assertTrue("HotSwanTools did not register", server.tools.containsKey("hotswan_reload"))
    assertTrue("PaletteExplorer did not register", server.tools.containsKey("hotswan_palette_status"))
  }

  @Test
  fun `no tool description tells the agent to call a tool that does not exist`() {
    val registered = server.tools.keys
    val dangling = sortedMapOf<String, MutableSet<String>>()
    for (tool in tools()) {
      for (text in agentReadableStrings(tool)) {
        for (mentioned in toolNamePattern.findAll(text).map { it.value }) {
          if (mentioned !in registered) {
            dangling.getOrPut(mentioned) { sortedSetOf() }.add(tool.name)
          }
        }
      }
    }
    assertTrue(
      "these tool names are advertised to agents but are not registered: $dangling",
      dangling.isEmpty(),
    )
  }

  @Test
  fun `the reload summary's advice for an unknown outcome names a real tool`() {
    // `health=unknown` is the branch that matters most: the agent has just been told the outcome of its edit
    // is unmeasured, so the sentence that tells it how to find out must name a tool that exists. Rendering
    // is asserted through the same function the handler calls.
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":false,"state":"WATCHING","health":"unknown","reloadedCount":0,"message":"m"}""",
    )
    val registered = server.tools.keys
    val mentioned = toolNamePattern.findAll(summary).map { it.value }.toSet()
    assertTrue("the unknown-branch advice names no tool at all", mentioned.isNotEmpty())
    assertTrue("advice names unregistered tools: ${mentioned - registered}", registered.containsAll(mentioned))
  }

  @Test
  fun `an unmeasured reload is rendered NOT MEASURED and never as a failure of the edit`() {
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":false,"state":"WATCHING","health":"unknown","reloadedCount":0,"message":""}""",
    )
    assertTrue(summary, summary.startsWith("Reload NOT MEASURED"))
    assertFalse("an unmeasured reload must not read as FAILED", summary.contains("Reload FAILED"))
    assertTrue(summary, summary.contains("UNKNOWN, not failed"))
  }

  @Test
  fun `the other two reload verdicts still render as success and failure`() {
    assertTrue(
      HotSwanTools.renderReloadSummary(
        """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":3,"message":""}""",
      ).startsWith("Reload SUCCESS — health=applied, reloadedCount=3"),
    )
    assertTrue(
      HotSwanTools.renderReloadSummary(
        """{"success":false,"state":"WATCHING","health":"failed","reloadedCount":0,"message":""}""",
      ).startsWith("Reload FAILED — health=failed"),
    )
  }

  // ─────────────────────────── the snapshot-id chain: reload → list → delta ───────────────────────

  @Test
  fun `hotswan_screen_delta has a tool that can supply it an id`() {
    // `/api/snapshots` is the only enumeration of snapshot ids, so a tool must reach it; otherwise the one
    // required parameter of `hotswan_screen_delta` could not be obtained by any sequence of calls an agent
    // could make. A registered tool that cannot be satisfied is worse than no tool.
    assertTrue("hotswan_list_snapshots is not registered", server.tools.containsKey("hotswan_list_snapshots"))
    val description = descriptionOf("hotswan_list_snapshots")
    assertTrue(
      "it must say what it is FOR — supplying hotswan_screen_delta an id: $description",
      description.contains("hotswan_screen_delta"),
    )
    assertTrue(
      "the diffable/not-diffable split IS the answer; it has to be advertised: $description",
      description.contains("DIFFABLE") && description.contains("NOT diffable"),
    )
    assertTrue(
      "a before-image is adb-only, so a Desktop/iOS session can never diff — say so: $description",
      description.contains("Desktop-only or iOS-simulator session"),
    )
  }

  @Test
  fun `the screen-delta parameter does not offer a standalone screenshot id as a diffable source`() {
    // `hotswan_take_screenshot`'s own description says its snapshot has no before image and cannot be
    // diffed, so this parameter must not advertise it as a source. The two would contradict each other on
    // the parameter the agent has to fill in.
    val property = server.tools.getValue("hotswan_screen_delta").tool.inputSchema.properties
      ?.get("snapshotId") as JsonObject
    val text = property["description"]!!.jsonPrimitive.content
    assertTrue("it must name the tool that enumerates diffable ids: $text", text.contains("hotswan_list_snapshots"))
    assertTrue(
      "it must say a take_screenshot id is NOT usable rather than listing it as a source: $text",
      text.contains("NOT one of them"),
    )
  }

  @Test
  fun `a reload that captured a pair names the id and the call that consumes it`() {
    // `/api/reload` returns this id, so the summary must mention it; otherwise the chain
    // reload → snapshotId → hotswan_screen_delta is reachable only by reading the raw JSON dump.
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":2,"message":"",""" +
        """"snapshotId":7,"evidence":null}""",
    )
    assertTrue(summary, summary.contains("Snapshot #7"))
    assertTrue("it must name the call that uses the id: $summary", summary.contains("hotswan_screen_delta"))
    assertTrue("…and hand over the argument, not just the tool name: $summary", summary.contains("snapshotId=7"))
  }

  @Test
  fun `a reload with no pair gives the bridge's own reason instead of a silent -1`() {
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":1,"message":"",""" +
        """"snapshotId":-1,"snapshotNote":"no before/after pair for this reload: the session has no adb device",""" +
        """"evidence":null}""",
    )
    assertTrue("-1 must never be offered as an id: $summary", !summary.contains("snapshotId=-1"))
    assertTrue(summary, summary.contains("hotswan_screen_delta has no id from this reload"))
    assertTrue("the bridge's reason is the actionable half: $summary", summary.contains("the session has no adb device"))
    assertTrue("the note points at an endpoint; the agent needs the tool: $summary", summary.contains("hotswan_list_snapshots"))
  }

  @Test
  fun `a bridge that sends no snapshotId at all gets no invented snapshot line`() {
    // The absent-field rule. An older plugin sends neither field; claiming a pair exists or that none does
    // would both be inventions, so the summary says nothing about snapshots.
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":1,"message":"ok"}""",
    )
    assertFalse("it invented a snapshot claim from a field that was never sent: $summary", summary.contains("Snapshot #"))
    assertFalse(summary, summary.contains("has no id from this reload"))
  }

  // ─────────────────────────── the reload's own evidence ──────────────────────────────────────────

  @Test
  fun `a reload that records no evidence says nothing about evidence - that is the common path`() {
    // Scope, and the one way this rendering could lie on the path most edits take: `evidence` is populated
    // by the literal fast path only (`HotReloadService.lastReloadEvidence` has a single assignment site, and
    // `reloadEvidenceForRequest` additionally gates it on `fastPath`), so every full Gradle reload answers
    // `"evidence":null`. Rendering that absence as a finding would report a defect on every structural edit.
    val nulled = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":9,"message":"","evidence":null}""",
    )
    assertFalse("a null evidence must not produce an evidence section: $nulled", nulled.contains("Evidence"))
    assertFalse(nulled, nulled.contains("⚠️"))
    // …and a reply that omits the key entirely is the same answer.
    val absent = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied","reloadedCount":9,"message":""}""",
    )
    assertFalse(absent, absent.contains("Evidence"))
  }

  @Test
  fun `a caught recompose error lands on line 2 where an agent cannot miss it`() {
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied_fast","reloadedCount":2,"message":"Android: patched 2",""" +
        """"snapshotId":4,"evidence":{"tsMillis":1,"timing":null,"legs":[{"target":"Android","pushAccepted":true,""" +
        """"keysAccepted":2,"attribution":"this_reload","outcome":"composition_threw","askedGeneration":3,""" +
        """"answeredGeneration":3,"settled":"proven","recomposerIdle":"proven","settleMs":41,"keysPatched":2,""" +
        """"keysObserved":0,"caughtCount":1,"firstErrorClass":"java.lang.ClassCastException","invalidationError":null}]}}""",
    )
    val lines = summary.lines()
    assertTrue("line 1 must stay the verdict: $summary", lines[0].startsWith("Reload SUCCESS"))
    assertTrue("the error class belongs on line 2, not in the raw dump: $summary", lines[1].contains("java.lang.ClassCastException"))
    assertTrue(lines[1], lines[1].startsWith("⚠️"))
    // …and the leg line explains what it means for the edit.
    assertTrue(summary, summary.contains("the app's composition THREW while re-composing this patch"))
    assertTrue("the overlay/screen distinction is the actionable part: $summary", summary.contains("in the overlay"))
  }

  @Test
  fun `an unmeasured evidence leg is not rendered as a failure - three states here too`() {
    // `attribution=not_asked` builds a record with no facts in it by construction. Reading that as "nothing
    // was read, so the edit is dead" is the same collapse `health=unknown` must not make.
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied_fast","reloadedCount":1,"message":"",""" +
        """"evidence":{"tsMillis":1,"timing":null,"legs":[{"target":"iossim(1A2B3C4D)","pushAccepted":true,""" +
        """"keysAccepted":3,"attribution":"not_asked","outcome":"not_measured","askedGeneration":null,""" +
        """"answeredGeneration":null,"settled":"unknown","recomposerIdle":"unknown","settleMs":null,""" +
        """"keysPatched":null,"keysObserved":null,"caughtCount":null,"firstErrorClass":null,"invalidationError":null}]}}""",
    )
    assertTrue(summary, summary.contains("nothing about the screen was measured on this leg"))
    assertTrue("the third state has to be said in words: $summary", summary.contains("neither success nor failure"))
    assertFalse("an unmeasured leg must carry no warning mark: $summary", summary.contains("⚠️"))
    // A null count must never print as 0: `keysPatched:null` is "not measured", not "none".
    assertFalse(summary, summary.contains("0 patched literal"))
    // The map receipt is named as a receipt, never as a screen fact.
    assertTrue(summary, summary.contains("map receipt"))
  }

  @Test
  fun `a refuted settle is flagged while an unknown settle is not turned into one`() {
    fun withSettled(settled: String) = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied_fast","reloadedCount":1,"message":"",""" +
        """"evidence":{"tsMillis":1,"timing":null,"legs":[{"target":"Android","pushAccepted":true,""" +
        """"keysAccepted":1,"attribution":"this_reload","outcome":"not_measured","askedGeneration":2,""" +
        """"answeredGeneration":2,"settled":"$settled","recomposerIdle":"unknown","settleMs":null,""" +
        """"keysPatched":null,"keysObserved":null,"caughtCount":null,"firstErrorClass":null,"invalidationError":null}]}}""",
    )
    val refuted = withSettled("refuted")
    assertTrue("a MEASURED non-settle must be impossible to miss: $refuted", refuted.lines()[1].startsWith("⚠️"))
    assertTrue(refuted, refuted.contains("did NOT settle"))

    val unknown = withSettled("unknown")
    assertFalse("an UNMEASURED settle is not a non-settle: $unknown", unknown.contains("did NOT settle"))
    assertFalse(unknown, unknown.contains("⚠️"))
  }

  @Test
  fun `evidence never overrides the NOT MEASURED verdict of a health-unknown reload`() {
    // The two facts are about different things (`health` is the IDE's record of the reload, `evidence` is
    // the device's record of a literal push), so an error in one may not rewrite the other's verdict.
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":false,"state":"WATCHING","health":"unknown","reloadedCount":0,"message":"",""" +
        """"evidence":{"tsMillis":1,"timing":null,"legs":[{"target":"Android","pushAccepted":true,""" +
        """"keysAccepted":1,"attribution":"this_reload","outcome":"hotswan_recompose_threw","askedGeneration":1,""" +
        """"answeredGeneration":1,"settled":"proven","recomposerIdle":"proven","settleMs":12,"keysPatched":1,""" +
        """"keysObserved":0,"caughtCount":0,"firstErrorClass":null,""" +
        """"invalidationError":"java.lang.IllegalStateException: no group"}]}}""",
    )
    assertTrue(summary, summary.startsWith("Reload NOT MEASURED"))
    assertTrue(summary, summary.contains("UNKNOWN, not failed"))
    assertTrue("HotSwan's own throw must still be reported: $summary", summary.contains("HotSwan's own recompose THREW"))
    assertTrue(summary, summary.contains("java.lang.IllegalStateException: no group"))
  }

  @Test
  fun `a leg that read every key reports a read and never promises a pixel`() {
    val summary = HotSwanTools.renderReloadSummary(
      """{"success":true,"state":"WATCHING","health":"applied_fast","reloadedCount":3,"message":"",""" +
        """"snapshotId":11,"evidence":{"tsMillis":1,"timing":{"prepMs":1,"iosMs":0,"pushMs":8,"confirmMs":30,"totalMs":39},""" +
        """"legs":[{"target":"Android","pushAccepted":true,"keysAccepted":3,"attribution":"this_reload",""" +
        """"outcome":"all_keys_read","askedGeneration":5,"answeredGeneration":5,"settled":"proven",""" +
        """"recomposerIdle":"proven","settleMs":30,"keysPatched":3,"keysObserved":3,"caughtCount":0,""" +
        """"firstErrorClass":null,"invalidationError":null}]}}""",
    )
    assertTrue(summary, summary.contains("all 3 patched literal(s) were READ by the running composition"))
    assertTrue("the read/pixel boundary is the discipline this whole surface holds: $summary", summary.contains("a read, not a pixel"))
    assertFalse("a healthy leg carries no warning mark: $summary", summary.contains("⚠️"))
  }

  @Test
  fun `hotswan_get_hierarchy does not promise a recompose flag the payload does not carry`() {
    // The device's `recomposed` field is not published (a snapshot diff cannot answer "did this recompose"),
    // so the description must not promise "whether it recomposed in the last hot reload", a field an agent
    // would wait for forever. If the verdict is ever published it will have an `unknown` state, so adding
    // the word here must be a deliberate rewrite.
    val description = descriptionOf("hotswan_get_hierarchy")
    assertFalse(description, description.contains("recomposed"))
    listOf("groupIndex", "key", "parentIndex", "size", "sourceInfo", "name").forEach {
      assertTrue("the actual field $it is undocumented", description.contains(it))
    }
  }

  @Test
  fun `hotswan_get_logs does not let an agent mistake the IDE ring buffer for the app's log`() {
    // It returns the plugin's own 500-entry in-memory ring. There is no logcat reader in HotSwan at
    // all, so the one thing this description must never imply is that the app's own output is in it.
    val description = descriptionOf("hotswan_get_logs")
    assertTrue(description, description.contains("logcat"))
    assertTrue("it must say whose log this is", description.contains("not your application's log"))
  }

  @Test
  fun `the semantics tool quotes the refusal string the iOS runtime actually sends`() {
    // The description must not quote a refusal reason that exists in no runtime source: an agent matching on
    // the quoted reason would never match it.
    val description = descriptionOf("hotswan_get_semantic_tree")
    assertTrue(
      description,
      description.contains("this app's HotSwan runtime is not exposing a semantics tree"),
    )
    assertFalse(description, description.contains("no semantics provider registered on this runtime"))
  }

  @Test
  fun `tools that Compose Desktop does not serve say so instead of leaving it to be discovered`() {
    // Desktop has no screenshot, no semantics and no input path; the inspector answers a well-formed empty
    // envelope rather than refusing, and the descriptions must say so.
    listOf(
      "hotswan_take_screenshot",
      "hotswan_get_semantic_tree",
      "hotswan_click",
      "hotswan_get_hierarchy",
    ).forEach { name ->
      val description = descriptionOf(name)
      assertTrue("$name says nothing about Compose Desktop", description.contains("Desktop"))
    }
  }

  @Test
  fun `the two vacuous-by-construction reports warn instead of reading as a liveness answer`() {
    // `deviceBridges` is a `val = emptyMap()` with no assignment anywhere, so these fields are constant.
    // `connectedDevices:0` read as "nothing is running" would be the single most misleading response on
    // this surface.
    val connected = descriptionOf("hotswan_get_connected_devices")
    assertTrue(connected, connected.contains("CONSTANT"))
    val status = descriptionOf("hotswan_get_status")
    assertTrue(status, status.contains("ALWAYS false") && status.contains("ALWAYS 0"))
  }

  @Test
  fun `hotswan_select_variant discloses that it deletes every other snapshot`() {
    // `SnapshotManager.selectVariant` deletes every snapshot whose id differs from the selected one, with no
    // scoping to the variants under comparison, including unrelated earlier work.
    val description = descriptionOf("hotswan_select_variant")
    assertTrue(description, description.contains("EVERY other snapshot"))
  }

  @Test
  fun `the preview tools disclose that they ignore the device selection`() {
    // Both still resolve their serial as `adb devices`.first(), so a session with an Android device
    // incidentally attached can still launch the preview on it, and the description must disclose that. An
    // iOS-only session is refused by name at the bridge (the same guard `PreviewLauncher` has), while
    // Desktop-only and mixed sessions are not refused, and the description must keep saying so rather than
    // implying the endpoint is safe.
    listOf("hotswan_run_preview", "hotswan_capture_previews").forEach { name ->
      val description = descriptionOf(name)
      assertTrue("$name does not disclose the ignored selection", description.contains("IGNORES") || description.contains("inherits every caveat"))
    }
    val runPreview = descriptionOf("hotswan_run_preview")
    assertTrue(
      "hotswan_run_preview must disclose that an iOS-only session is refused by name: $runPreview",
      runPreview.contains("iOS-ONLY session is refused by name"),
    )
    assertTrue(
      "…and must NOT imply the endpoint is safe on every non-Android session — Desktop-only and mixed " +
        "sessions are still not refused: $runPreview",
      runPreview.contains("DESKTOP-only session is still NOT refused"),
    )
  }

  @Test
  fun `no tool advertises an axis Palette does not implement as if it worked`() {
    val description = descriptionOf("hotswan_explore_palette")
    assertTrue(description, description.contains("ONLY the color axis is implemented"))
    // The enum still declares all five for forward compatibility (the plugin's contract), and it rejects the
    // other four by name. The description must not claim that they vary anything.
    assertTrue(description, description.contains("rejected by name"))
  }

  @Test
  fun `hotswan_palette_status does not advertise fields the reply does not have`() {
    val description = descriptionOf("hotswan_palette_status")
    listOf("themeFile", "variantCount", "confirmedCount", "snapshots").forEach {
      assertTrue("the real field $it is undocumented", description.contains(it))
    }
    assertFalse("the grid-open state does not exist", description.contains("whether the web comparison grid is open"))
    assertFalse("axes are not recorded on the session", description.contains("axes already explored"))
  }

  @Test
  fun `hotswan_apply_palette_variant does not claim a PSI rewrite it does not do`() {
    // It is a whole-file Document.setText inside a write command, computed by string offsets. No PSI type is
    // touched anywhere in the palette package, and the sibling tool's description says "Document API", so
    // the two must not contradict each other.
    val description = descriptionOf("hotswan_apply_palette_variant")
    assertFalse(description, description.contains("PSI"))
    assertTrue(description, description.contains("Document API"))
  }

  @Test
  fun `every declared schema property carries a description an agent can act on`() {
    val undocumented = tools().flatMap { tool ->
      tool.inputSchema.properties.orEmpty().entries
        .filter { (_, property) ->
          (property as? JsonObject)?.get("description")?.jsonPrimitive?.content.isNullOrBlank()
        }
        .map { (name, _) -> "${tool.name}.$name" }
    }
    assertTrue("parameters declared with no description: $undocumented", undocumented.isEmpty())
  }

  // ─── hotswan_get_device_logs ──────────────────────────────────────────────────────────────────
  // The characteristic lie of a log tool is silence read as health. `/api/device-logs` keeps a refusal, an
  // empty read and a leg nobody consulted apart in JSON; these pin that the prose keeps them apart too,
  // because the prose is what the model acts on.

  @Test
  fun `a leg that answered nothing says so instead of leaving an empty section`() {
    val out = HotSwanTools.renderDeviceLogs(
      """{"target":"android","count":200,"filter":"","available":true,"skipped":[],""" +
        """"legs":[{"leg":"android","label":"android(emulator-5554)","available":true,"lineCount":0,""" +
        """"matched":0,"scanned":180,"truncated":false,"scope":"pid","pid":4711,"lines":[]}]}""",
    )
    assertTrue("an empty read must not be silent: $out", out.contains("The read SUCCEEDED and returned nothing"))
    assertTrue("…and must refuse to be read as health: $out", out.contains("not evidence the app is healthy"))
  }

  @Test
  fun `a refused leg prints its reason and never a zero-line count`() {
    val out = HotSwanTools.renderDeviceLogs(
      """{"target":"desktop","count":200,"filter":"","available":false,"skipped":[],""" +
        """"legs":[{"leg":"desktop","label":"desktop","available":false,"lineCount":0,"matched":0,""" +
        """"scanned":0,"truncated":false,"reason":"desktop: no stdout capture exists","lines":[]}]}""",
    )
    assertTrue(out, out.contains("NOT AVAILABLE"))
    assertTrue("the named refusal is the whole answer: $out", out.contains("no stdout capture exists"))
    assertFalse("a refusal rendered with a line count reads as a quiet leg: $out", out.contains("0 line(s)"))
  }

  @Test
  fun `legs outside the device selection are named, not silently dropped`() {
    // Otherwise an iOS-only read looks exactly like an Android leg that had nothing to report, and an
    // agent can conclude an absent crash from a leg nobody ever consulted.
    val out = HotSwanTools.renderDeviceLogs(
      """{"target":"all","count":200,"filter":"","available":true,"skipped":["android","desktop"],""" +
        """"legs":[{"leg":"ios","label":"ios(ABCD1234)","available":true,"lineCount":1,"matched":1,""" +
        """"scanned":1,"truncated":false,"scope":"app-bundles","window":"2m","lines":["boot"]}]}""",
    )
    assertTrue(out, out.contains("NOT READ"))
    assertTrue(out, out.contains("android"))
    assertTrue(out, out.contains("desktop"))
  }

  @Test
  fun `a widened scope is stated above the lines it qualifies`() {
    // A device-wide fallback mixes in other processes' lines, which changes how every line below must be
    // read, so it cannot be a footnote after them.
    val out = HotSwanTools.renderDeviceLogs(
      """{"target":"android","count":200,"filter":"","available":true,"skipped":[],""" +
        """"legs":[{"leg":"android","label":"android(emulator-5554)","available":true,"lineCount":1,""" +
        """"matched":1,"scanned":1,"truncated":false,"scope":"device-wide",""" +
        """"note":"the app process was not found, so this is a device-wide read","lines":["some line"]}]}""",
    )
    // Asserting only that the note precedes the line would also pass against a raw JSON dump, where the
    // field order happens to agree. The marker proves it was rendered as a caveat, and the header proves the
    // leg was rendered at all.
    assertTrue(out, out.contains("⚠️ the app process was not found"))
    assertTrue("the leg header must be rendered, not dumped: $out", out.contains("── android(emulator-5554)"))
    assertTrue(
      "the caveat must precede the lines it qualifies: $out",
      out.indexOf("device-wide read") < out.indexOf("some line"),
    )
  }

  @Test
  fun `truncation is reported with the number that was withheld`() {
    val out = HotSwanTools.renderDeviceLogs(
      """{"target":"android","count":2,"filter":"","available":true,"skipped":[],""" +
        """"legs":[{"leg":"android","label":"android(emulator-5554)","available":true,"lineCount":2,""" +
        """"matched":900,"scanned":1000,"truncated":true,"scope":"pid","lines":["a","b"]}]}""",
    )
    assertTrue(out, out.contains("Truncated"))
    assertTrue("the agent needs the size of what it is not seeing: $out", out.contains("900"))
  }

  @Test
  fun `a reply that is not the expected object is passed through rather than reshaped`() {
    assertEquals("not json at all", HotSwanTools.renderDeviceLogs("not json at all"))
    val err = HotSwanTools.renderDeviceLogs("""{"error":"unknown target \"foo\""}""")
    assertTrue(err, err.contains("unknown target"))
  }

  @Test
  fun `every required parameter is named in its own tool's schema properties`() {
    // A `required` entry with no matching property is a schema an agent cannot satisfy: declared parameters
    // that reach nothing.
    val orphans = tools().flatMap { tool ->
      tool.inputSchema.required.orEmpty()
        .filter { it !in tool.inputSchema.properties.orEmpty().keys }
        .map { "${tool.name}.$it" }
    }
    assertTrue("required parameters with no property declaration: $orphans", orphans.isEmpty())
  }
}
