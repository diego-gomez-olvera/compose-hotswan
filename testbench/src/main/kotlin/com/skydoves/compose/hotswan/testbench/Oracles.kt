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

/**
 * The group-balance oracle: a reload that should keep a body's shape but did not shows a non-zero [delta], with
 * [keyDelta] naming the key. The harness adds a group whose key depends on `Harness.kt`'s offsets, so assert deltas and
 * key lookups, never absolute counts or whole dumps.
 */
public class GroupBalance(
  /** `groupDump` before the reload. */
  public val before: List<String>,
  /** `groupDump` after it. */
  public val after: List<String>,
) {

  public val countBefore: Int get() = before.size

  public val countAfter: Int get() = after.size

  /** `after - before`. Zero means the composition kept its shape. */
  public val delta: Int get() = after.size - before.size

  /** True when the group count did not change: the composer's shape is intact. */
  public val balanced: Boolean get() = delta == 0

  /** Per group key, `after - before`, non-zero entries only: which group changed shape, not just that one did. */
  public val keyDelta: Map<String, Int> by lazy {
    val counts = LinkedHashMap<String, Int>()
    for (line in before) counts[key(line)] = (counts[key(line)] ?: 0) - 1
    for (line in after) counts[key(line)] = (counts[key(line)] ?: 0) + 1
    counts.filterValues { it != 0 }
  }

  /** Per key, the change in own-slot count; a different count displaces everything after it in the caller. */
  public val slotDelta: Map<String, Int> by lazy {
    val counts = LinkedHashMap<String, Int>()
    for (line in before) counts[key(line)] = (counts[key(line)] ?: 0) - slots(line)
    for (line in after) counts[key(line)] = (counts[key(line)] ?: 0) + slots(line)
    counts.filterValues { it != 0 }
  }

  public fun report(): String = "groups: " + countBefore + " -> " + countAfter + " (delta=" + delta +
    ", keyDelta=" + keyDelta + ", slotDelta=" + slotDelta + ")"

  override fun toString(): String = report()

  private companion object {
    fun key(line: String): String = line.substringBefore('|')
    fun slots(line: String): Int =
      line.substringAfter('|').split(',').count { it.isNotEmpty() }
  }
}

/** A point to measure from: `Harness.mark()`, then `Harness.workSince(mark)`. */
public class Mark internal constructor(
  internal val bodyRuns: Int,
  internal val treeOps: Int,
  internal val pumps: Int,
  internal val tree: String,
  internal val groupDump: List<String>,
  internal val state: StateFingerprint,
  internal val rendered: String,
)

/**
 * The tree, state and group oracles for one window. [happened] counts body runs, applier operations and tree changes,
 * not `recompose()`'s boolean, which reports applier changes only.
 */
public class Work internal constructor(
  /** Recompose-scope bodies entered in the window, from `CompositionObserver.onScopeEnter`. */
  public val bodyRuns: Int,
  /** `TreeApplier` insert/move/remove/clear calls in the window. */
  public val treeOps: Int,
  /** Pumps spent in the window. */
  public val pumps: Int,
  /** The tree before vs after. */
  public val tree: TreeDiff,
  /** The group-count and slot-count balance. */
  public val groups: GroupBalance,
  /** Which remembered values and states survived. */
  public val state: StateFingerprint.Diff,
  /** `render()` before the window. */
  public val renderedBefore: String,
  /** `render()` after it. */
  public val renderedAfter: String,
) {

  /** Body runs, applier operations or a changed tree. */
  public val happened: Boolean = bodyRuns > 0 || treeOps > 0 || !tree.isEmpty

  /** The whole verdict in one block, for an assertion message. */
  public fun report(): String = buildString {
    append("work: happened=").append(happened)
      .append(" bodyRuns=").append(bodyRuns)
      .append(" treeOps=").append(treeOps)
      .append(" pumps=").append(pumps)
    append("\n").append(groups.report())
    append("\n").append(state.report())
    append("\nrendered: ").append(renderedBefore).append("  ->  ").append(renderedAfter)
    append("\ntree diff:\n").append(if (tree.isEmpty) "(no change)" else tree.unified())
  }

  override fun toString(): String = report()
}
