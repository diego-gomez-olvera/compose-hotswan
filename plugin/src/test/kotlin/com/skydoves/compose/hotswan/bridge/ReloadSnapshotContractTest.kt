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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **`reload → id → delta`: the chain, pinned across the functions it spans.**
 *
 * `hotswan_screen_delta` succeeds only if four pieces of wiring hold together, which no test of a
 * single function can see:
 *
 *  1. `/api/reload` must not suppress the before/after pair;
 *  2. `/api/screenshot` alone can never produce a "before", and must say so;
 *  3. `/api/reload` must return the pair's `snapshotId`;
 *  4. no MCP tool lists snapshots, so that id must reach the agent through the reload reply.
 *
 * `HttpBridgeServer` is 2000+ lines behind an `HttpExchange` and an IntelliJ `Project`, so this tier
 * cannot bind it and issue a request; its endpoints still lack request-level tests. What it can do
 * is pin the wiring facts by reading the source, exactly as `ProtocolMirrorParityTest` pins the
 * frame mirrors. Each assertion below is one of the four steps above.
 */
class ReloadSnapshotContractTest {

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private val bridgeSource: String by lazy {
    repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/bridge/HttpBridgeServer.kt").readText()
  }

  private val serviceSource: String by lazy {
    repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt").readText()
  }

  /**
   * The code of a Kotlin member function, from its header to the next member declaration.
   *
   * Comments are stripped: these assertions are about what the endpoint does, and a scan that also
   * matched prose would fail on a comment explaining the very defect it is guarding against, a
   * brittleness that teaches people to delete the test rather than fix the code.
   */
  private fun body(source: String, header: String): String {
    val start = source.indexOf(header)
    assertTrue("$header not found", start >= 0)
    val rest = source.substring(start + header.length)
    val end = Regex("""\n  (private |internal |public )?(fun|val|var|companion) """).find(rest)?.range?.first
    return rest.substring(0, end ?: rest.length)
      .lineSequence()
      .filterNot { line ->
        val t = line.trimStart()
        t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
      }
      .joinToString("\n")
  }

  // ── 1. the reload does not suppress its own pair ──────────────────────────────────────────────

  @Test fun `captureSnapshotPair is NOT short-circuited by a bridge-driven reload`() {
    val fn = body(serviceSource, "internal fun captureSnapshotPair(")
    assertFalse(
      "the bridge-driven flag must no longer suppress the pair — that is what made the tool unreachable",
      Regex("""if \(bridgeDrivenReload\)\s*return""").containsMatchIn(fn),
    )
    assertTrue(
      "a bridge-driven reload must capture even when the tool window toggle is off",
      fn.contains("!snapshotManager.isCapturing && !bridgeDrivenReload"),
    )
  }

  @Test fun `the old always-false flag name is gone everywhere`() {
    // The old name said "the bridge captured this reload" while the behaviour was "capture
    // nothing"; it must not come back.
    assertFalse(bridgeSource.contains("bridgeCapturedReload"))
    assertFalse(serviceSource.contains("bridgeCapturedReload"))
  }

  // ── 2 & 3. the id comes back from the reload that produced it ─────────────────────────────────

  @Test fun `handleReload arms the before-capture, awaits the pair, and returns its id`() {
    val fn = body(bridgeSource, "private fun handleReload(exchange: HttpExchange): String {")
    assertTrue("no before-capture is armed ahead of the trigger", fn.contains("armBeforeScreenshot()"))
    assertTrue("the pair's id is never resolved", fn.contains("awaitReloadSnapshotId("))
    assertTrue("the reply carries no snapshotId", fn.contains("""put("snapshotId""""))
    assertTrue("a missing pair must be explained, not left silent", fn.contains("snapshotNote"))
  }

  @Test fun `the before-capture is armed BEFORE the reload is triggered`() {
    val fn = body(bridgeSource, "private fun handleReload(exchange: HttpExchange): String {")
    val armed = fn.indexOf("armBeforeScreenshot()")
    val triggered = fn.indexOf("service.triggerReload(files)")
    assertTrue(armed >= 0 && triggered >= 0)
    assertTrue(
      "arming after the trigger throws away the head start the shot needs to predate the reload",
      armed < triggered,
    )
  }

  @Test fun `the id is read while the bridge-driven flag is still set`() {
    val fn = body(bridgeSource, "private fun handleReload(exchange: HttpExchange): String {")
    assertTrue(
      fn.indexOf("awaitReloadSnapshotId(") < fn.indexOf("service.bridgeDrivenReload = false"),
    )
  }

  @Test fun `a standalone screenshot files WHY it can never have a before`() {
    val fn = body(bridgeSource, "private fun storeScreenshotReply(")
    assertTrue(fn.contains("beforeSkipReason = STANDALONE_SCREENSHOT_REASON"))
    // …and the reason names the tool that does produce a pair, so the agent's next call is obvious.
    assertTrue(bridgeSource.contains("hotswan_reload"))
  }

  // ── 4. what the agent actually receives ───────────────────────────────────────────────────────

  @Test fun `the MCP reload tool echoes the raw reply, so snapshotId reaches the agent unchanged`() {
    // This is why a new `/api/reload` field needs no `mcp-server` change: `handleReload` there builds
    // an English summary from a fixed set of fields and then appends `raw: <response>`, so every
    // field added to `/api/reload` travels to the agent inside that block. Without the echo the id
    // would be invisible while every other test in this file still passes, so it is pinned here.
    val tools = repoFile("mcp-server/src/main/kotlin/com/skydoves/compose/hotswan/mcp/HotSwanTools.kt").readText()
    assertTrue(
      "hotswan_reload must keep echoing the raw /api/reload JSON",
      tools.contains("""append("\n\nraw: ${'$'}response")"""),
    )
  }

  @Test fun `hotswan_screen_delta forwards the endpoint's JSON verbatim`() {
    // Same contract on the other end: `afterAnchor` / `verdictLimitedBy` / `reason` reach the agent
    // only because the tool does not re-shape the reply.
    val tools = repoFile("mcp-server/src/main/kotlin/com/skydoves/compose/hotswan/mcp/HotSwanTools.kt").readText()
    assertTrue(tools.contains("""client.screenDelta(id)"""))
  }

  // ── the delta's own honesty ───────────────────────────────────────────────────────────────────

  @Test fun `the diff endpoint explains a missing pair instead of dead-ending`() {
    val fn = body(bridgeSource, "private fun handleSnapshotDelta(exchange: HttpExchange): String {")
    assertTrue(fn.contains("snap.beforeSkipReason"))
    assertTrue(fn.contains("""put("reason""""))
  }

  @Test fun `the diff endpoint states what timed the after-shot`() {
    val fn = body(bridgeSource, "private fun handleSnapshotDelta(exchange: HttpExchange): String {")
    assertTrue(fn.contains("""put("afterAnchor""""))
    assertTrue(fn.contains("verdictLimitedBy"))
  }

  @Test fun `visiblyChanged uses the named threshold, not a bare literal`() {
    val fn = body(bridgeSource, "private fun handleSnapshotDelta(exchange: HttpExchange): String {")
    assertTrue(fn.contains("delta.changedPercent >= VISIBLY_CHANGED_PERCENT"))
    assertFalse("the bare 0.1 is back", fn.contains("changedPercent >= 0.1"))
  }

  // ── the device counts come from the real device list ──────────────────────────────────────────

  @Test fun `connected-devices and status answer from the real device list`() {
    for (header in listOf(
      "private fun handleConnectedDevices(): String {",
      "private fun handleStatus(): String {",
    )) {
      val fn = body(bridgeSource, header)
      assertFalse(
        "$header still reads deviceBridges, a `val = emptyMap()` with no assignment anywhere",
        fn.contains("deviceBridges"),
      )
      assertTrue("$header must enumerate what is attached", fn.contains("attachedTargets("))
    }
  }
}
