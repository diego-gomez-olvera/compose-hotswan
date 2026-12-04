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

/**
 * One node of UIKit's accessibility mirror, without UIKit types, so the walk below is testable on headless
 * `macosArm64`. Compose iOS publishes its semantics into this public mirror, while its own `SemanticsOwner`
 * is not reachable from library code.
 *
 * The shell maps: [identifier] from `accessibilityIdentifier` (the testTag); [label] from
 * `accessibilityLabel`, where Compose merges `contentDescription` and `text`; [value] from
 * `accessibilityValue`; [traits] from `accessibilityTraits`; [frame] from `accessibilityFrame`, already
 * converted from points to pixels (`[left, top, right, bottom]`, or empty).
 */
interface IosAccessibilityNode {
  val identifier: String?
  val label: String?
  val value: String?
  val traits: Long
  val frame: List<Int>
  val children: List<IosAccessibilityNode>

  /** Invokes the element's default action (`accessibilityActivate()`); `false` means it refused. */
  fun activate(): Boolean
}

/** UIKit `UIAccessibilityTraits` bits this bridge understands. */
object IosAccessibilityTraits {
  const val BUTTON: Long = 1L shl 0
  const val LINK: Long = 1L shl 1
  const val IMAGE: Long = 1L shl 2
  const val SELECTED: Long = 1L shl 3
  const val STATIC_TEXT: Long = 1L shl 6
  const val HEADER: Long = 1L shl 16
}

/**
 * The [IosSemanticsProvider] that answers `0x17`/`0x19` from the UIKit accessibility mirror.
 *
 * An empty mirror is reported as no tree (`available:false`), never as an empty screen, because the mirror is
 * built lazily and may simply not be synced yet.
 *
 * `SemanticsNode.id` is not exposed through the mirror, and a walk index shifts under recomposition, so a
 * node id hashes its identity fields ([identifier], [label], [traits], depth, sibling occurrence; not
 * [value], so typing does not renumber a field). Ids are recomputed on every call, and [performAction]
 * refuses an id that no longer resolves, so a stale id never clicks the wrong element.
 *
 * @param readMirror returns the top-level elements, or `null` when unreachable; called on the main thread.
 */
class IosAccessibilitySemanticsProvider(
  private val readMirror: () -> List<IosAccessibilityNode>?,
) : IosSemanticsProvider {

  override fun dumpSemantics(): List<IosSemanticsNode>? {
    val walked = walk() ?: return null
    // Empty means no tree, never an empty screen.
    return if (walked.isEmpty()) null else walked.map { it.node }
  }

  override fun performAction(nodeId: Int, action: String, args: Map<String, String>): IosInputActionResult {
    val walked = walk()
      ?: return IosInputActionResult(false, MIRROR_UNAVAILABLE)
    val target = walked.firstOrNull { it.node.id == nodeId }
      ?: return IosInputActionResult(
        false,
        "node $nodeId is not in the current UI — it changed since the tree was read; read the " +
          "semantics tree again and retry with a fresh node id",
      )
    return when (action) {
      "click" ->
        if (target.source.activate()) {
          IosInputActionResult(true)
        } else {
          IosInputActionResult(false, "the UI refused to activate node $nodeId")
        }
      // The mirror exposes only activate; other actions are refused by name.
      else -> IosInputActionResult(
        false,
        "action '$action' is not available on this iOS runtime — the accessibility bridge can only " +
          "invoke 'click'",
      )
    }
  }

  /** One walked element: the wire node and its platform element. */
  private class Walked(val node: IosSemanticsNode, val source: IosAccessibilityNode)

  /** Pre-order flatten with parent links and content-derived ids; `null` when the mirror is absent. */
  private fun walk(): List<Walked>? {
    val roots = readMirror() ?: return null
    val out = ArrayList<Walked>()
    val taken = HashSet<Int>()
    val seenFingerprints = HashMap<String, Int>()
    for (root in roots) visit(root, parentId = -1, depth = 0, out = out, taken = taken, seen = seenFingerprints)
    return out
  }

  private fun visit(
    element: IosAccessibilityNode,
    parentId: Int,
    depth: Int,
    out: ArrayList<Walked>,
    taken: HashSet<Int>,
    seen: HashMap<String, Int>,
  ) {
    val fingerprint = fingerprintOf(element, depth)
    val occurrence = seen.getOrElse(fingerprint) { 0 }
    seen[fingerprint] = occurrence + 1
    val id = allocateId("$fingerprint$occurrence", taken)
    val label = element.label.orEmpty()
    out.add(
      Walked(
        IosSemanticsNode(
          id = id,
          parentId = parentId,
          // The label carries both `text` and `contentDescription`; a text field's content arrives as `value`.
          text = label.ifEmpty { element.value.orEmpty() },
          contentDescription = label,
          testTag = element.identifier.orEmpty(),
          role = roleOf(element.traits),
          bounds = if (element.frame.size == 4) element.frame else emptyList(),
          actions = actionsOf(element.traits),
        ),
        element,
      ),
    )
    for (child in element.children) {
      visit(child, parentId = id, depth = depth + 1, out = out, taken = taken, seen = seen)
    }
  }

  /** Excludes `value`, so typing into a field does not change its id. */
  private fun fingerprintOf(element: IosAccessibilityNode, depth: Int): String =
    "${element.identifier.orEmpty()}${element.label.orEmpty()}${element.traits}$depth"

  /** A stable, positive id for [key]; a collision is salted and rehashed so no two nodes share an id. */
  private fun allocateId(key: String, taken: HashSet<Int>): Int {
    var salt = 0
    while (true) {
      val candidate = stableHash(if (salt == 0) key else "$key$salt") and 0x7FFFFFFF
      // 0 is the JVM decoder's absent-int default, so it never names a node.
      if (candidate != 0 && taken.add(candidate)) return candidate
      salt++
    }
  }

  /** FNV-1a, so ids do not depend on a platform's `String.hashCode`. */
  private fun stableHash(s: String): Int {
    var h = -0x7ee3623b // 2166136261
    for (ch in s) {
      h = h xor ch.code
      h *= 0x01000193
    }
    return h
  }

  /** The JVM leg's role vocabulary, derived from the UIKit trait bitmask. */
  private fun roleOf(traits: Long): String = when {
    traits and IosAccessibilityTraits.BUTTON != 0L -> "Button"
    traits and IosAccessibilityTraits.LINK != 0L -> "Link"
    traits and IosAccessibilityTraits.IMAGE != 0L -> "Image"
    traits and IosAccessibilityTraits.HEADER != 0L -> "Header"
    else -> ""
  }

  /** Only `OnClick`, and only for activatable elements: the dump never advertises an action it cannot perform. */
  private fun actionsOf(traits: Long): List<String> {
    val activatable = IosAccessibilityTraits.BUTTON or IosAccessibilityTraits.LINK
    return if (traits and activatable != 0L) listOf("OnClick") else emptyList()
  }

  private companion object {
    const val MIRROR_UNAVAILABLE: String =
      "this screen is not exposing an accessibility tree right now, so nodeId-based input is " +
        "unavailable — read the semantics tree again, or drive the app from a screenshot"
  }
}
