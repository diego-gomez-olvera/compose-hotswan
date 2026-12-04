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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReusableComposeNode

/**
 * Tree-dump oracle for the iOS testbed; the Kotlin/Native port of the JVM testbench `TreeApplier`. The
 * composition builds a real [Node] tree that [TreeApplier.dump] renders, so a reload that emits the wrong
 * tree is caught even when side-channel recorders look right. Lives here because the exits that emit nodes
 * must be in the module that owns the `@ComposableThunk` targets. Not a UI node, so the headless
 * `macosArm64Test` can run it.
 */
public class Node(
    name: String,
    props: Map<String, Any?>,
    children: MutableList<Node>,
) {

    /** The emitted node's kind (`Column`, `Text`, `Row`, …). Updated in place on reuse. */
    public var name: String = name

    /** The node's attributes, rendered sorted by key. */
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
                props.entries.sortedBy { it.key }
                    .joinToString(separator = ", ", prefix = "(", postfix = ")") { e ->
                        renderName(e.key) + "=" + renderValue(e.value)
                    }
            }

        /**
         * Renders a node name or prop key; anything outside a safe identifier alphabet is quoted and escaped,
         * so a name containing a newline or leading spaces cannot forge a line in the dump.
         */
        private fun renderName(raw: String): String =
            if (raw.isNotEmpty() && SAFE_NAME.matches(raw)) raw else renderValue(raw)

        private val SAFE_NAME = Regex("[A-Za-z0-9_$.<>\\[\\]-]+")

        /**
         * A prop value's stable text. On Kotlin/Native a class without its own `toString` renders an
         * identity hash that changes every run, so such values are rendered by type instead.
         */
        private fun renderValue(v: Any?): String = when {
            v == null -> "null"
            v is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
            v is CharSequence -> renderValue(v.toString())
            hasStableToString(v) -> v.toString()
            else -> (v::class.simpleName ?: "?") + "@?"
        }

        /** True when [v]'s `toString` is not the default identity-hash rendering. */
        private fun hasStableToString(v: Any): Boolean {
            val text = v.toString()
            val at = text.lastIndexOf('@')
            if (at <= 0 || at == text.length - 1) return true
            // Only the hex suffix is checked; Kotlin/Native's default prefix is not specified.
            return !text.substring(at + 1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }
    }
}

/** A childless [Node]. */
public fun node(name: String, vararg props: Pair<String, Any?>): Node =
    Node(name, if (props.isEmpty()) emptyMap() else linkedMapOf(*props), ArrayList())

/**
 * A real applier for the Kotlin/Native testbed. `move`/`remove` delegate to [AbstractApplier]'s own helpers,
 * as every Compose applier does, since Compose's `move` index contract is easy to get subtly wrong.
 */
public open class TreeApplier(
    root: Node = node("Root"),
) : AbstractApplier<Node>(root) {

    /** Applier calls in order, for failure messages. */
    public val ops: MutableList<String> = ArrayList()

    public var inserts: Int = 0
        private set

    public var removes: Int = 0
        private set

    public var moves: Int = 0
        private set

    public var clears: Int = 0
        private set

    /** Total tree mutations since [reset]. */
    public val opCount: Int
        get() = inserts + removes + moves + clears

    /** Ignored: the tree is built bottom-up, like `UiApplier`; implementing both would insert twice. */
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

    /** The tree below [root], one node per line, indented. */
    public fun dump(): String = StringBuilder()
        .also { out -> for (child in root.children) child.appendTo(out, 0) }
        .toString()
        .trimEnd('\n')

    /** Every node below [root], in composition order. */
    public fun nodes(): List<Node> = ArrayList<Node>().also { collect(root, it) }

    private fun collect(from: Node, into: MutableList<Node>) {
        for (child in from.children) {
            into.add(child)
            collect(child, into)
        }
    }

    /** Empties the tree and zeroes the counters. */
    public fun reset() {
        clear()
        ops.clear()
        inserts = 0
        removes = 0
        moves = 0
        clears = 0
    }
}

/**
 * Emits a [Node] from a fixture, e.g. `Node("Column", mapOf("padding" to 8)) { Node("Text", …) }`. Built on
 * `ReusableComposeNode`, so node identity across a reload distinguishes an update from a replacement. Both
 * `set` calls are needed: a reused node must also pick up a changed name.
 */
@Composable
public fun Node(
    name: String,
    props: Map<String, Any?> = emptyMap(),
    content: @Composable () -> Unit = {},
) {
    ReusableComposeNode<Node, TreeApplier>(
        factory = { Node(name, emptyMap(), ArrayList()) },
        update = {
            set(name) { updated -> this.name = updated }
            set(props) { updated -> this.props = updated }
        },
        content = content,
    )
}
