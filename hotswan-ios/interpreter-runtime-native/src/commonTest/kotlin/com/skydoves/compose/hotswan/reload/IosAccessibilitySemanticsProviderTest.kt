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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The accessibility-mirror semantics provider: the tree source that makes a shipped iOS app answer
 * `0x17`/`0x19` instead of the "no provider registered" refusal.
 *
 * Everything here runs headlessly on `macosArm64` because the provider is written against the platform-free
 * [IosAccessibilityNode] seam: the UIKit half is a thin property adapter in the shell, and every decision
 * worth testing (the walk, the id policy, the safety rule, the refusals) lives on this side, where no
 * simulator is needed to reach it.
 *
 * Three properties are pinned below:
 *  1. an absent or empty mirror reports no tree, never an empty screen (a silent lie);
 *  2. a node id survives a value change (typing) so the read-then-act loop works;
 *  3. a stale id is refused, never acted on, so it can never become a click on the wrong element.
 */
class IosAccessibilitySemanticsProviderTest {

  /** A fake accessibility element; `activated` records what a `click` actually reached. */
  private class FakeElement(
    override val identifier: String? = null,
    override val label: String? = null,
    override val value: String? = null,
    override val traits: Long = 0L,
    override val frame: List<Int> = emptyList(),
    override val children: List<IosAccessibilityNode> = emptyList(),
    val activatable: Boolean = true,
  ) : IosAccessibilityNode {
    var activated: Int = 0
    override fun activate(): Boolean {
      activated++
      return activatable
    }
  }

  private fun button(label: String, tag: String? = null, frame: List<Int> = emptyList()) =
    FakeElement(
      identifier = tag,
      label = label,
      traits = IosAccessibilityTraits.BUTTON,
      frame = frame,
    )

  // ── the safety rule: empty/absent ⇒ no tree, never an empty screen ────────────────────────────

  @Test
  fun anAbsentMirrorReportsNoTree() {
    val provider = IosAccessibilitySemanticsProvider { null }
    assertNull(provider.dumpSemantics(), "an unreachable mirror must be 'no tree', not an empty one")
  }

  @Test
  fun anEmptyMirrorReportsNoTreeRatherThanAnEmptyScreen() {
    val provider = IosAccessibilitySemanticsProvider { emptyList() }
    // The mirror is built lazily and torn down when idle, so "zero elements" is indistinguishable from "not
    // synced yet". Answering `available:true, nodeCount:0` for that would be a silent lie, worse than the
    // honest refusal. Reporting null makes the handler emit `available:false` + reason.
    assertNull(provider.dumpSemantics())

    val json = IosAgentDrivingHandler.handleSemanticsFrame(
      byteArrayOf(0x17, 0, 0, 0, 0),
      provider = provider,
    ).let { it.decodeToString(5, it.size) }
    assertTrue("\"available\":false" in json, json)
    assertTrue("\"nodeCount\":0" in json, json)
  }

  // ── the walk ─────────────────────────────────────────────────────────────────────────────────

  @Test
  fun theWalkIsPreOrderParentLinkedAndCarriesTheWireFields() {
    val child = button("Save", tag = "save-btn", frame = listOf(10, 20, 110, 60))
    val root = FakeElement(label = "Form", children = listOf(child))
    val provider = IosAccessibilitySemanticsProvider { listOf(root) }

    val nodes = provider.dumpSemantics()!!
    assertEquals(2, nodes.size, "root + child")
    assertEquals(-1, nodes[0].parentId, "a top-level element has no parent")
    assertEquals(nodes[0].id, nodes[1].parentId, "the child links to the root's id")

    val saved = nodes[1]
    assertEquals("Save", saved.text)
    assertEquals("Save", saved.contentDescription, "the mirror fuses text and contentDescription")
    assertEquals("save-btn", saved.testTag)
    assertEquals("Button", saved.role)
    assertEquals(listOf(10, 20, 110, 60), saved.bounds)
    assertEquals(listOf("OnClick"), saved.actions)
  }

  @Test
  fun aTextFieldsContentIsReportedWhenItHasNoLabel() {
    // A field's payload arrives as `value`, not `label`; without the fallback an agent reading a
    // form would see the field as blank.
    val field = FakeElement(identifier = "email", label = "", value = "me@example.com")
    val provider = IosAccessibilitySemanticsProvider { listOf(field) }
    assertEquals("me@example.com", provider.dumpSemantics()!!.single().text)
  }

  @Test
  fun onlyActivatableElementsAdvertiseAnAction() {
    // Under-promise on purpose: advertising a verb the 0x19 handler cannot perform would be a
    // promise it then has to break.
    val plain = FakeElement(label = "Just text", traits = IosAccessibilityTraits.STATIC_TEXT)
    val provider = IosAccessibilitySemanticsProvider { listOf(plain) }
    assertEquals(emptyList(), provider.dumpSemantics()!!.single().actions)
  }

  @Test
  fun identicalSiblingsGetDistinctIds() {
    val a = button("Delete")
    val b = button("Delete")
    val provider = IosAccessibilitySemanticsProvider { listOf(a, b) }
    val nodes = provider.dumpSemantics()!!
    assertEquals(2, nodes.size)
    assertNotEquals(nodes[0].id, nodes[1].id, "two identical rows must not collapse onto one id")
  }

  // ── the id policy ────────────────────────────────────────────────────────────────────────────

  @Test
  fun idsAreStableAcrossDumpsAndSurviveAValueChange() {
    var typed = ""
    val provider = IosAccessibilitySemanticsProvider {
      listOf(
        button("Submit", tag = "submit"),
        FakeElement(identifier = "email", label = "Email", value = typed),
      )
    }
    val before = provider.dumpSemantics()!!.map { it.id }
    typed = "hello@example.com" // the user types: `value` changes, identity must not
    val after = provider.dumpSemantics()!!.map { it.id }
    assertEquals(before, after, "typing into a field must not renumber the tree")
  }

  @Test
  fun aClickReachesExactlyTheAddressedElement() {
    val save = button("Save")
    val cancel = button("Cancel")
    val provider = IosAccessibilitySemanticsProvider { listOf(save, cancel) }
    val cancelId = provider.dumpSemantics()!!.first { it.text == "Cancel" }.id

    val result = provider.performAction(cancelId, "click", emptyMap())
    assertTrue(result.success, result.errorMessage ?: "")
    assertEquals(1, cancel.activated, "the addressed element was activated")
    assertEquals(0, save.activated, "and only that one")
  }

  @Test
  fun aStaleIdIsRefusedAndActivatesNothing() {
    // The property that keeps a changed UI from turning a click into a click on the wrong row.
    var showAdmin = true
    val admin = button("Admin")
    val home = button("Home")
    val provider = IosAccessibilitySemanticsProvider {
      if (showAdmin) listOf(admin, home) else listOf(home)
    }
    val adminId = provider.dumpSemantics()!!.first { it.text == "Admin" }.id

    showAdmin = false // the UI moved on between the dump and the act
    val result = provider.performAction(adminId, "click", emptyMap())

    assertFalse(result.success, "a node that is no longer on screen must not be acted on")
    assertEquals(0, admin.activated)
    assertEquals(0, home.activated, "and the id must NOT slide onto whatever took its place")
    assertTrue("read the semantics tree again" in (result.errorMessage ?: ""), "${result.errorMessage}")
  }

  @Test
  fun anUnsupportedActionIsRefusedByName() {
    val row = button("Row")
    val provider = IosAccessibilitySemanticsProvider { listOf(row) }
    val id = provider.dumpSemantics()!!.single().id

    val result = provider.performAction(id, "setText", mapOf("text" to "x"))
    assertFalse(result.success)
    assertEquals(0, row.activated, "a refused verb must not fall through to a click")
    assertTrue("setText" in (result.errorMessage ?: ""), "${result.errorMessage}")
  }

  @Test
  fun aPlatformRefusalIsRelayedHonestly() {
    val stubborn = FakeElement(label = "Nope", traits = IosAccessibilityTraits.BUTTON, activatable = false)
    val provider = IosAccessibilitySemanticsProvider { listOf(stubborn) }
    val id = provider.dumpSemantics()!!.single().id

    val result = provider.performAction(id, "click", emptyMap())
    assertFalse(result.success, "the platform said no; never invent a success")
    assertEquals(1, stubborn.activated)
  }

  @Test
  fun actingWithNoMirrorIsRefusedNotCrashed() {
    val provider = IosAccessibilitySemanticsProvider { null }
    val result = provider.performAction(1, "click", emptyMap())
    assertFalse(result.success)
    assertTrue("accessibility tree" in (result.errorMessage ?: ""), "${result.errorMessage}")
  }

  // ── the wire, end to end through the real handler ─────────────────────────────────────────────

  @Test
  fun theProviderAnswersTheRealFramesThroughTheRegistry() {
    val ok = button("Confirm", tag = "confirm", frame = listOf(0, 0, 100, 40))
    val provider = IosAccessibilitySemanticsProvider { listOf(ok) }
    IosSemanticsProviderRegistry.register(provider)
    try {
      val dump = IosAgentDrivingHandler.handleSemanticsFrame(byteArrayOf(0x17, 0, 0, 0, 0))
        .let { it.decodeToString(5, it.size) }
      assertTrue("\"available\":true" in dump, dump)
      assertTrue("\"testTag\":\"confirm\"" in dump, dump)
      assertTrue("\"bounds\":[0,0,100,40]" in dump, dump)

      val id = provider.dumpSemantics()!!.single().id
      val payload = """{"nodeId":$id,"action":"click","args":{}}""".encodeToByteArray()
      val frame = ByteArray(5 + payload.size)
      frame[0] = 0x19
      frame[4] = payload.size.toByte()
      payload.copyInto(frame, 5)

      val reply = IosAgentDrivingHandler.handleInputActionFrame(frame)
        .let { it.decodeToString(5, it.size) }
      assertEquals("{\"success\":true}", reply)
      assertEquals(1, ok.activated, "the 0x19 frame reached the real element")
    } finally {
      IosSemanticsProviderRegistry.clear()
    }
  }
}
