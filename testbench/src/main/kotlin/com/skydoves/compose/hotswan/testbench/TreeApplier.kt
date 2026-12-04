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
package com.skydoves.compose.hotswan.testbench

import androidx.compose.runtime.AbstractApplier

/**
 * A node in the headless tree: a [name], [props] and ordered [children], with no layout or rendering. [name] and
 * [props] are updated in place when the emitter reuses a node, so node identity means Compose kept the node.
 */
public class Node(
  name: String,
  props: Map<String, Any?>,
  children: MutableList<Node>,
) {

  /** The emitted node's kind (`Column`, `Text`, `Row`, ...). Updated in place on reuse. */
  public var name: String = name

  /** The node's attributes, rendered sorted by key so a map's iteration order cannot leak into a dump. */
  public var props: Map<String, Any?> = props

  /** Ordered children, mutated exclusively by [TreeApplier]. */
  public val children: MutableList<Node> = children

  /** This node and its subtree, one node per line, two spaces of indent per level. */
  public fun dump(): String = StringBuilder().also { appendTo(it, 0) }.toString().trimEnd('\n')

  internal fun appendTo(out: StringBuilder, depth: Int) {
    repeat(depth) { out.append("  ") }
    out.append(renderName(name)).append(renderProps(props)).append('\n')
    for (child in children) child.appendTo(out, depth + 1)
  }

  override fun toString(): String = renderName(name) + renderProps(props)

  public companion object {
    private fun renderProps(props: Map<String, Any?>): String =
      if (props.isEmpty()) {
        ""
      } else {
        props.entries.sortedBy { it.key }.joinToString(separator = ", ", prefix = "(", postfix = ")") { e ->
          renderName(e.key) + "=" + renderValue(e.value)
        }
      }

    /**
     * A name or key, rendered so it cannot forge a line: anything outside a conservative identifier alphabet is quoted, so
     * `Node("Evil\n  Ghost")` cannot fake a child and `Node("  X")` cannot look like a deeper node.
     */
    private fun renderName(raw: String): String =
      if (raw.isNotEmpty() && SAFE_NAME.matches(raw)) raw else renderValue(raw)

    /** Conservative: what a real emitted node kind looks like, and nothing that can forge a line. */
    private val SAFE_NAME = Regex("[A-Za-z0-9_$.<>\\[\\]-]+")

    /**
     * A prop value's stable text. A class without a `toString` override renders by type, since its identity hash would
     * differ on every run.
     */
    private fun renderValue(v: Any?): String = when {
      v == null -> "null"
      v is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
      v is CharSequence -> renderValue(v.toString())
      hasStableToString(v) -> v.toString()
      else -> v.javaClass.simpleName + "@?"
    }

    private fun hasStableToString(v: Any): Boolean = try {
      v.javaClass.getMethod("toString").declaringClass != java.lang.Object::class.java
    } catch (_: NoSuchMethodException) {
      false
    }
  }
}

/** A childless [Node]: the terse form tests and applier roots are built from. */
public fun node(name: String, vararg props: Pair<String, Any?>): Node =
  Node(name, if (props.isEmpty()) emptyMap() else linkedMapOf(*props), ArrayList())

/**
 * The applier the harness composes into, maintaining a real [Node] tree. `move` and `remove` use [AbstractApplier]'s own
 * helpers, the code every Compose applier runs, because the `move` contract (`to` indexes the list before the move) is
 * easy to get subtly wrong; `TreeApplierTest` checks this against a composed keyed list. The counters and [ops] record
 * tree work that actually happened. `open` only so `TreeApplierTest` can substitute a naive `move`.
 */
public open class TreeApplier(
  root: Node = node("Root"),
) : AbstractApplier<Node>(root) {

  /** Applier calls in order (`insert(Row[0]=Text)`, `move(List 3->0 x1)`, ...), useful in failure messages. */
  public val ops: MutableList<String> = ArrayList()

  public var inserts: Int = 0
    private set

  public var removes: Int = 0
    private set

  public var moves: Int = 0
    private set

  public var clears: Int = 0
    private set

  /** Total tree mutations since [reset]: the tree's "did work actually happen" number. */
  public val opCount: Int
    get() = inserts + removes + moves + clears

  /** Ignored: the tree is built bottom-up, like `UiApplier`; implementing both would insert every node twice. */
  override fun insertTopDown(index: Int, instance: Node) {
    // Intentionally empty; see [insertBottomUp].
  }

  override fun insertBottomUp(index: Int, instance: Node) {
    current.children.add(index, instance)
    inserts++
    ops.add("insert(" + current.name + "[" + index + "]=" + instance.name + ")")
  }

  override fun remove(index: Int, count: Int) {
    current.children.remove(index, count)
    removes++
    ops.add("remove(" + current.name + "[" + index + "]x" + count + ")")
  }

  override fun move(from: Int, to: Int, count: Int) {
    current.children.move(from, to, count)
    moves++
    ops.add("move(" + current.name + " " + from + "->" + to + " x" + count + ")")
  }

  override fun onClear() {
    root.children.clear()
    clears++
    ops.add("clear")
  }

  /** The tree below [root], one node per line, indented. The synthetic root itself is not printed. */
  public fun dump(): String = StringBuilder()
    .also { out -> for (child in root.children) child.appendTo(out, 0) }
    .toString()
    .trimEnd('\n')

  /** Every node below [root], in composition order, for identity assertions across a reload. */
  public fun nodes(): List<Node> = ArrayList<Node>().also { collect(root, it) }

  private fun collect(from: Node, into: MutableList<Node>) {
    for (child in from.children) {
      into.add(child)
      collect(child, into)
    }
  }

  /** Empty the tree and zero the counters, so one applier can host successive [Harness.start] calls. */
  public fun reset() {
    clear()
    ops.clear()
    inserts = 0
    removes = 0
    moves = 0
    clears = 0
  }
}
