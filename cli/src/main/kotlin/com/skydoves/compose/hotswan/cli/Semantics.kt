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
package com.skydoves.compose.hotswan.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class UiNode(
  val id: Int,
  val parentId: Int,
  val text: String,
  val contentDescription: String,
  val testTag: String,
  val role: String,
  /** `[left, top, right, bottom]` in screen pixels. */
  val bounds: List<Int>,
  val actions: List<String>,
) {
  val centerX: Int get() = if (bounds.size == 4) (bounds[0] + bounds[2]) / 2 else 0
  val centerY: Int get() = if (bounds.size == 4) (bounds[1] + bounds[3]) / 2 else 0
  val width: Int get() = if (bounds.size == 4) bounds[2] - bounds[0] else 0
  val height: Int get() = if (bounds.size == 4) bounds[3] - bounds[1] else 0
  val clickable: Boolean get() = "OnClick" in actions
  val meaningful: Boolean
    get() = text.isNotEmpty() || contentDescription.isNotEmpty() || testTag.isNotEmpty() || actions.isNotEmpty()

  /** The label a person would read for this node. */
  val label: String
    get() = when {
      text.isNotEmpty() -> text
      contentDescription.isNotEmpty() -> contentDescription
      else -> testTag
    }
}

/** A semantics dump: [nodes] in tree order, or `available == false` with the device's [reason]. */
internal class UiTree(val nodes: List<UiNode>, val available: Boolean, val reason: String?) {
  private val byId: Map<Int, UiNode> = nodes.associateBy { it.id }

  fun node(id: Int): UiNode? = byId[id]

  fun parentOf(node: UiNode): UiNode? = byId[node.parentId]

  /** [node] itself when it publishes [action], else the nearest ancestor that does. */
  fun actionTarget(node: UiNode, action: String): UiNode? {
    var current: UiNode? = node
    var guard = 0
    while (current != null && guard++ < 256) {
      if (action in current.actions) return current
      current = byId[current.parentId]
    }
    return null
  }

  /** What a scroll or a transition moves: every on-screen node's label and position (ids change on recompose). */
  fun motionSignature(): List<String> {
    val screen = extent()
    return nodes.filter { screen == null || onScreen(it, screen) }.map { "${it.label}@${it.bounds}" }
  }

  /**
   * The window's extent: the furthest right and bottom edge of the root nodes, each the full size of its
   * Compose view. Read from the dump itself, so it is right after a rotation or an unfold.
   */
  fun extent(): Pair<Int, Int>? {
    val roots = nodes.filter { it.parentId !in byId && it.bounds.size == 4 }
    if (roots.isEmpty()) return null
    val w = roots.maxOf { it.bounds[2] }
    val h = roots.maxOf { it.bounds[3] }
    return if (w > 0 && h > 0) w to h else null
  }

  /**
   * Texts on screen, one entry per node (so a duplicated label counts twice). Nodes outside the window are
   * left out: a lazy list keeps a few prefetched items composed off-screen, and they come and go on their own.
   */
  fun texts(): List<String> {
    val screen = extent()
    return nodes.filter { screen == null || onScreen(it, screen) }.mapNotNull { n -> n.text.takeIf { it.isNotBlank() } }
  }

  /**
   * An indented outline of the meaningful nodes, the token-cheap form an agent reads instead of the
   * raw JSON. Nodes without text, description, tag or actions are folded into their children.
   */
  fun outline(all: Boolean = false, screen: Pair<Int, Int>? = null): String = buildString {
    val children = nodes.groupBy { it.parentId }
    val roots = nodes.filter { it.parentId !in byId }
    fun visit(node: UiNode, depth: Int) {
      val show = all || node.meaningful
      if (show) {
        append("  ".repeat(depth)).append(describe(node, screen)).append('\n')
      }
      for (child in children[node.id].orEmpty()) visit(child, if (show) depth + 1 else depth)
    }
    roots.forEach { visit(it, 0) }
  }.trimEnd()

  companion object {
    private val JSON = Json { ignoreUnknownKeys = true }

    fun parse(json: String): UiTree {
      val root = JSON.parseToJsonElement(json).jsonObject
      val available = root["available"]?.jsonPrimitive?.booleanOrNull ?: true
      val reason = root["reason"]?.jsonPrimitive?.contentOrNull
      val nodes = (root["nodes"] as? JsonArray).orEmpty().mapNotNull { element ->
        val o = element as? JsonObject ?: return@mapNotNull null
        UiNode(
          id = o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
          parentId = o["parentId"]?.jsonPrimitive?.intOrNull ?: -1,
          text = o.string("text"),
          contentDescription = o.string("contentDescription"),
          testTag = o.string("testTag"),
          role = o.string("role"),
          bounds = (o["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty(),
          actions = (o["actions"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
        )
      }
      return UiTree(nodes, available, reason)
    }

    private fun JsonObject.string(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    fun describe(node: UiNode, screen: Pair<Int, Int>? = null): String = buildString {
      append('#').append(node.id)
      if (node.role.isNotEmpty()) append(' ').append(node.role)
      if (node.text.isNotEmpty()) append(" \"").append(node.text.oneLine(80)).append('"')
      if (node.contentDescription.isNotEmpty() && node.contentDescription != node.text) {
        append(" desc=\"").append(node.contentDescription.oneLine(60)).append('"')
      }
      if (node.testTag.isNotEmpty()) append(" tag=").append(node.testTag)
      val acts = node.actions.mapNotNull { ACTION_SHORT[it] }.distinct()
      if (acts.isNotEmpty()) append(" [").append(acts.joinToString(",")).append(']')
      if (node.bounds.size == 4) {
        append(" @").append(node.centerX).append(',').append(node.centerY)
        if (screen != null && !onScreen(node, screen)) append(" (off-screen)")
      }
    }

    fun onScreen(node: UiNode, screen: Pair<Int, Int>): Boolean =
      node.bounds.size == 4 && node.centerX in 0 until screen.first && node.centerY in 0 until screen.second &&
        node.width > 0 && node.height > 0

    /** The actions an agent can drive, by their CLI names; anything else is hidden from the outline. */
    private val ACTION_SHORT = mapOf(
      "OnClick" to "click",
      "OnLongClick" to "long-click",
      "ScrollBy" to "scroll",
      "ScrollToIndex" to "scroll-to",
      "SetText" to "type",
    )
  }
}

private fun String.oneLine(max: Int): String {
  val flat = replace('\n', ' ').replace("\"", "\\\"")
  return if (flat.length > max) flat.take(max - 1) + "…" else flat
}

/**
 * Which node a user means. Plain text matches the visible text, then the content description, then the
 * test tag; `text=`, `desc=`, `tag=` and `id=` (or `#12`) pin the field.
 */
internal data class Selector(val field: Field, val value: String) {
  enum class Field { ANY, TEXT, DESC, TAG, ID }

  override fun toString(): String = when (field) {
    Field.ANY -> "\"$value\""
    Field.ID -> "#$value"
    else -> "${field.name.lowercase()}=\"$value\""
  }

  companion object {
    fun parse(raw: String): Selector {
      val s = raw.trim()
      if (s.isEmpty()) throw UsageException("an empty selector matches nothing; pass the text you see, or tag=/desc=/id=")
      if (s.startsWith("#") && s.drop(1).toIntOrNull() != null) return Selector(Field.ID, s.drop(1))
      val prefix = s.substringBefore('=', missingDelimiterValue = "")
      val rest = s.substringAfter('=')
      return when (prefix.lowercase()) {
        "id" -> {
          rest.toIntOrNull() ?: throw UsageException("id= expects a node number, got '$rest'")
          Selector(Field.ID, rest)
        }
        "text" -> Selector(Field.TEXT, rest)
        "desc", "description", "contentdescription" -> Selector(Field.DESC, rest)
        "tag", "testtag" -> Selector(Field.TAG, rest)
        else -> Selector(Field.ANY, s)
      }
    }
  }
}

/**
 * The result of resolving a [Selector]: the nodes of the best match tier. Tiers, best first: exact,
 * exact ignoring case, contains ignoring case. A tier with any hit hides the weaker ones, so `"Save"`
 * never also picks `"Save draft"` when an exact `"Save"` exists.
 */
internal data class Match(val nodes: List<UiNode>, val tier: String)

internal object Matcher {
  fun find(tree: UiTree, selector: Selector): Match {
    if (selector.field == Selector.Field.ID) {
      val node = tree.node(selector.value.toInt())
      return Match(listOfNotNull(node), "id")
    }
    val fields: List<Pair<String, (UiNode) -> String>> = when (selector.field) {
      Selector.Field.TEXT -> listOf("text" to { n -> n.text })
      Selector.Field.DESC -> listOf("desc" to { n -> n.contentDescription })
      Selector.Field.TAG -> listOf("tag" to { n -> n.testTag })
      else -> listOf("text" to { n -> n.text }, "desc" to { n -> n.contentDescription }, "tag" to { n -> n.testTag })
    }
    val want = selector.value
    val modes = listOf<Pair<String, (String) -> Boolean>>(
      "exact" to { it == want },
      "ignore-case" to { it.equals(want, ignoreCase = true) },
      "contains" to { it.contains(want, ignoreCase = true) },
    )
    // Match strength first, then field: an exact tag beats a text that merely contains the words, and at
    // equal strength the visible text beats the description, which beats the test tag.
    for ((mode, test) in modes) {
      for ((field, read) in fields) {
        val hits = tree.nodes.filter { node -> read(node).let { it.isNotEmpty() && test(it) } }
        if (hits.isNotEmpty()) return Match(hits, if (fields.size == 1) mode else "$mode $field")
      }
    }
    return Match(emptyList(), "none")
  }
}

/** What changed in the on-screen text between two dumps, as multisets. */
internal data class TextDiff(val added: List<String>, val removed: List<String>) {
  val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()

  companion object {
    fun of(before: List<String>, after: List<String>): TextDiff {
      val remaining = before.groupingBy { it }.eachCount().toMutableMap()
      val added = ArrayList<String>()
      for (t in after) {
        val n = remaining[t] ?: 0
        if (n > 0) remaining[t] = n - 1 else added += t
      }
      val removed = remaining.flatMap { (t, n) -> List(n) { t } }
      return TextDiff(added, removed)
    }
  }
}

/** Reads [UiNode] fields back from the semantics JSON for `--json` output. */
internal fun UiNode.toJson(): JsonObject = buildJsonObject {
  put("id", JsonPrimitive(id))
  put("parentId", JsonPrimitive(parentId))
  if (text.isNotEmpty()) put("text", JsonPrimitive(text))
  if (contentDescription.isNotEmpty()) put("contentDescription", JsonPrimitive(contentDescription))
  if (testTag.isNotEmpty()) put("testTag", JsonPrimitive(testTag))
  if (role.isNotEmpty()) put("role", JsonPrimitive(role))
  put("bounds", JsonArray(bounds.map { JsonPrimitive(it) }))
  put("center", JsonArray(listOf(JsonPrimitive(centerX), JsonPrimitive(centerY))))
  if (actions.isNotEmpty()) put("actions", JsonArray(actions.map { JsonPrimitive(it) }))
}
