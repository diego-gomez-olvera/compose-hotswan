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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The agent-driving reader's wire contract and its refusal discipline.
 *
 * The bar these pin: an agent caller must never receive an empty result it cannot interpret. A dump with
 * `available:false` always carries a `reason`; an empty `nodes` array with `available:true` means something
 * different (Compose is up and published nothing) and must stay distinguishable. The JVM shape is also the KN iOS
 * shape (`IosAgentDrivingHandler.buildSemanticsJson`), so the IDE parses one payload for both legs; a divergence
 * here silently breaks the other leg's passthrough.
 *
 * The reflective walk itself needs a live Android view hierarchy, so what a plain JVM test can cover is the other
 * half of the contract: on a host with no `android.app.ActivityThread` the reader refuses by name instead of
 * reporting a blank screen.
 */
class ComposeSemanticsReaderTest {

  private val loader: ClassLoader = ComposeSemanticsReaderTest::class.java.classLoader

  // ── Refusal discipline ───────────────────────────────────────────────────────────────────────

  @Test fun `a JVM host with no ActivityThread refuses the dump by name, never a blank tree`() {
    val json = ComposeSemanticsReader.collectTreeJson(loader)
    assertTrue("must be marked unavailable", json.contains("\"available\":false"))
    assertTrue(
      "the refusal must name the Android-only limitation, got: $json",
      json.contains(ComposeSemanticsReader.NO_ANDROID_HOST_REASON),
    )
    assertTrue("an unavailable dump still reports zero nodes", json.contains("\"nodeCount\":0"))
  }

  @Test fun `a JVM host with no ActivityThread refuses an input action by name`() {
    val json = ComposeSemanticsReader.performActionJson(loader, nodeId = 7, action = "click", args = emptyMap())
    assertTrue(json.contains("\"success\":false"))
    assertTrue(
      "the failure must name why, got: $json",
      json.contains(ComposeSemanticsReader.NO_ANDROID_HOST_REASON),
    )
  }

  @Test fun `every refusal constant is actionable prose, not an internal knob name`() {
    for (reason in listOf(
      ComposeSemanticsReader.NO_ANDROID_HOST_REASON,
      ComposeSemanticsReader.NO_ACTIVITY_REASON,
      ComposeSemanticsReader.NO_COMPOSE_VIEW_REASON,
    )) {
      assertTrue("a reason must be a sentence, not a token: '$reason'", reason.length > 20)
      assertTrue("a reason must contain spaces: '$reason'", reason.contains(' '))
    }
  }

  // ── Wire shape ───────────────────────────────────────────────────────────────────────────────

  @Test fun `an empty-but-available dump is distinguishable from an unavailable one`() {
    val empty = ComposeSemanticsReader.buildTreeJson(emptyList(), reason = null)
    assertTrue("Compose is up and published nothing", empty.contains("\"available\":true"))
    assertFalse("an available dump carries no reason", empty.contains("\"reason\""))
    assertTrue(empty.contains("\"nodeCount\":0"))
    assertTrue(empty.contains("\"nodes\":[]"))

    val unavailable = ComposeSemanticsReader.unavailableTreeJson("the app is backgrounded")
    assertTrue(unavailable.contains("\"available\":false"))
    assertTrue(unavailable.contains("\"reason\":\"the app is backgrounded\""))
  }

  @Test fun `a node emits the full SemanticsTreeNode field set in the shared order`() {
    val json = ComposeSemanticsReader.buildTreeJson(
      listOf(
        ComposeSemanticsReader.SemanticsNode(
          id = 12,
          parentId = -1,
          text = "Sessions",
          contentDescription = "cd",
          testTag = "tag",
          role = "Button",
          bounds = listOf(0, 10, 100, 60),
          actions = listOf("OnClick", "OnLongClick"),
        ),
      ),
      reason = null,
    )
    assertTrue(json.contains("\"nodeCount\":1"))
    assertTrue(
      json.contains(
        "{\"id\":12,\"parentId\":-1,\"text\":\"Sessions\",\"contentDescription\":\"cd\"," +
          "\"testTag\":\"tag\",\"role\":\"Button\",\"bounds\":[0,10,100,60]," +
          "\"actions\":[\"OnClick\",\"OnLongClick\"]}",
      ),
    )
    assertTrue("the JVM shape keeps Messages.SemanticsTreeData's timestamp", json.contains("\"timestamp\":"))
  }

  @Test fun `a label with quotes, backslashes and control characters cannot break the payload`() {
    val json = ComposeSemanticsReader.buildTreeJson(
      listOf(
        ComposeSemanticsReader.SemanticsNode(
          id = 1,
          parentId = -1,
          text = "say \"hi\"\n\tC:\\path",
          contentDescription = "",
          testTag = "",
          role = "",
          bounds = emptyList(),
          actions = emptyList(),
        ),
      ),
      reason = null,
    )
    assertTrue(json.contains("""\"hi\""""))
    assertTrue(json.contains("""\n"""))
    assertTrue(json.contains("""\t"""))
    assertTrue(json.contains("""C:\\path"""))
    assertEquals("\"a\\u0001b\"", ComposeSemanticsReader.jsonString("a\u0001b"))
  }

  @Test fun `an action reply omits errorMessage on success and names it on failure`() {
    assertEquals("""{"success":true}""", ComposeSemanticsReader.actionJson(true, null))
    assertEquals(
      """{"success":false,"errorMessage":"node 3 is gone"}""",
      ComposeSemanticsReader.actionJson(false, "node 3 is gone"),
    )
  }

  @Test fun `an unknown action name is refused by name rather than reported as a no-op success`() {
    // Reached before any Android lookup would matter only on a real device; on the JVM the host refusal fires
    // first. Either way the caller learns the action was not performed.
    val json = ComposeSemanticsReader.performActionJson(loader, 1, "teleport", emptyMap())
    assertTrue(json.contains("\"success\":false"))
    assertTrue("must carry a reason", json.contains("\"errorMessage\""))
  }
}
