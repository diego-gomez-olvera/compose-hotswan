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
package com.skydoves.compose.hotswan.inspector

import java.util.Locale

/**
 * What a diff of two successive inspector snapshots can prove about a single composition group.
 *
 * Four-valued because unknown is not the same as known-false: [SHAPE_IDENTICAL] and [NO_BASELINE] must
 * never be rendered as "unchanged".
 */
enum class GroupDelta {

  /**
   * The group has no counterpart in the previous snapshot, so the composer created it and provably ran
   * it (Compose only writes a group's slots while inserting).
   */
  ADDED,

  /**
   * The group matched a previous group by identity, but `slotsSize`, `sourceInfo` or its direct child
   * count differs. Only the composer can rewrite a group's slots, so it provably ran.
   */
  RESHAPED,

  /**
   * The group matched and every observable field is identical. This is unknown: a group that
   * re-composed to the same structure is indistinguishable in the slot table from one that was skipped,
   * and Compose exposes no per-group execution counter. Never render this as "did not recompose".
   */
  SHAPE_IDENTICAL,

  /** No previous snapshot to diff against (first snapshot of an inspector session). */
  NO_BASELINE,
  ;

  /** True only for the two states that are *proof* the composer ran the group. */
  val provesComposerRan: Boolean
    get() = this == ADDED || this == RESHAPED
}

/**
 * The result of diffing the previous inspector snapshot against the current one.
 *
 * [groupCount] counts groups in the current snapshot, so `added + reshaped + shapeIdentical == groupCount`
 * when [hasBaseline] is true (all three are `0` otherwise). [removed] is not part of that sum, but a
 * removal also proves the composer ran the parent.
 */
data class SnapshotDiff(
  /** False for the first snapshot of an inspector session: there is no predecessor. */
  val hasBaseline: Boolean,
  /** Groups in the current snapshot. */
  val groupCount: Int,
  val added: Int,
  val reshaped: Int,
  /** Matched with no observable difference: recompose state unknown. */
  val shapeIdentical: Int,
  /** Present in the previous snapshot, absent from the current one. */
  val removed: Int,
  private val deltaByGroupIndex: Map<Int, GroupDelta>,
) {

  /** Groups the composer provably ran between the two snapshots. */
  val provenChanged: Int get() = added + reshaped

  /** Groups whose recompose state this diff cannot determine. Never zero without a baseline. */
  val unknown: Int get() = if (hasBaseline) shapeIdentical else groupCount

  /** [provenChanged] as a percentage of [groupCount]; `0.0` for an empty snapshot. */
  val provenPercent: Double
    get() = if (groupCount <= 0) 0.0 else provenChanged.toDouble() / groupCount * 100.0

  /**
   * The verdict for one group of the current snapshot, keyed by its `groupIndex`. An index this diff
   * never saw answers [GroupDelta.NO_BASELINE].
   */
  fun deltaOf(groupIndex: Int): GroupDelta =
    deltaByGroupIndex[groupIndex] ?: GroupDelta.NO_BASELINE
}

/**
 * The user-visible blast-radius wording, pre-formatted so it can be asserted in a unit test
 * instead of only being read off a screenshot. Empty strings are lines the panel skips.
 */
data class BlastRadiusText(
  val headline: String,
  val breakdown: String,
  val unknownNote: String,
  val attribution: String?,
)

/**
 * IDE-side diff of successive inspector snapshots.
 *
 * The device's `InspectorService` emits `"recomposed":false` on every node, because Compose exposes no
 * per-group execution counter. The blast-radius signal is computed here instead.
 *
 * ## What it can and cannot prove
 *
 * A snapshot carries `{groupIndex, key, parentIndex, size, sourceInfo, name}` per group. That proves the
 * composer wrote a group (its shape changed, or it did not exist before) but not that it did not: a group
 * that re-composed to an identical structure is bit-identical to one that was skipped. That case is
 * reported as [GroupDelta.SHAPE_IDENTICAL], unknown, and the UI says "changed shape", not "recomposed".
 *
 * ## Identity
 *
 * - `groupIndex` is a pre-order walk counter assigned by `InspectorService.walkAndCollect`, not an
 *   identity: inserting one group shifts every later index.
 * - `key` is stable per call site but not unique (a composable called in a loop repeats it).
 * - `sourceInfo` is written only while inserting (`GapComposer.sourceInformation` and
 *   `LinkComposer.sourceInformation` guard on `inserting && sourceMarkersEnabled`), so it is useless as
 *   a "did it re-run" signal but a good content signal: if it changed, the group was re-inserted.
 *
 * Identity is therefore the path: the parent's identity, the group's `key`, and its ordinal among
 * siblings sharing that key. This is stable when unrelated siblings change and gives the minimal answer
 * for list insert/delete. `sourceInfo` is not part of the identity, or a re-inserted subtree would be
 * reported as wholly added.
 *
 * ## What makes a matched group [GroupDelta.RESHAPED]
 *
 * `slotsSize`, `sourceInfo`, and the number of direct children. `name` is derived from `sourceInfo` and
 * adds nothing. `slotsSize` is best-effort on the device (it defaults to `0` on `CompositionGroup`); when
 * it is unavailable the diff reports unknown more often, never a false negative.
 *
 * ## Scope
 *
 * The diff covers everything between the two snapshots, including ordinary app activity (animations,
 * scrolling), so the wording says "since the previous snapshot" and never claims the edit caused it.
 */
object CompositionSnapshotDiff {

  /** `":FileName.kt#hash"` inside a Compose `sourceInfo` string. */
  private val SOURCE_FILE_REGEX = Regex(""":([^#:]+\.kt)""")

  /** Seed for the synthetic path root, and for groups unreachable from any root (see [identities]). */
  private const val ROOT_SEED: Long = 0x243F6A8885A308D3L
  private const val ORPHAN_SEED: Long = 0x13198A2E03707344L

  /** The source file a group was compiled from, or `""` when `sourceInfo` carries none. */
  fun sourceFileOf(sourceInfo: String): String =
    SOURCE_FILE_REGEX.find(sourceInfo)?.groupValues?.get(1) ?: ""

  /**
   * Diffs [current] against [previous]. A `null` [previous] (the first snapshot of an inspector session)
   * yields a diff with [SnapshotDiff.hasBaseline] `false` in which every group reports
   * [GroupDelta.NO_BASELINE], not 0 %.
   */
  fun diff(previous: InspectorData?, current: InspectorData): SnapshotDiff {
    if (previous == null) {
      return SnapshotDiff(
        hasBaseline = false,
        groupCount = current.nodes.size,
        added = 0,
        reshaped = 0,
        shapeIdentical = 0,
        removed = 0,
        deltaByGroupIndex = emptyMap(),
      )
    }

    val previousShapes = shapesByIdentity(previous)
    val currentIdentities = identities(current)
    val currentChildCounts = childCounts(current)

    val deltas = HashMap<Int, GroupDelta>(current.nodes.size * 2)
    val matched = HashSet<Long>(previousShapes.size * 2)
    var added = 0
    var reshaped = 0
    var identical = 0

    for (node in current.nodes) {
      if (deltas.containsKey(node.groupIndex)) continue // malformed duplicate index: first wins
      val identity = currentIdentities[node.groupIndex]
      val before = if (identity == null) null else previousShapes[identity]
      val delta = when {
        before == null -> GroupDelta.ADDED
        before != shapeOf(node, currentChildCounts[node.groupIndex] ?: 0) -> GroupDelta.RESHAPED
        else -> GroupDelta.SHAPE_IDENTICAL
      }
      if (identity != null && before != null) matched.add(identity)
      when (delta) {
        GroupDelta.ADDED -> added++
        GroupDelta.RESHAPED -> reshaped++
        else -> identical++
      }
      deltas[node.groupIndex] = delta
    }

    return SnapshotDiff(
      hasBaseline = true,
      groupCount = deltas.size,
      added = added,
      reshaped = reshaped,
      shapeIdentical = identical,
      removed = previousShapes.size - matched.size,
      deltaByGroupIndex = deltas,
    )
  }

  /**
   * Renders [diff] as the panel's blast-radius lines.
   *
   * [changedFileNames] is used only for attribution (how much of the delta sits in the edited files). It
   * never gates or scales the delta, so both halves of the ratio describe the same population.
   */
  fun describe(
    diff: SnapshotDiff,
    current: InspectorData,
    changedFileNames: List<String>,
  ): BlastRadiusText {
    if (!diff.hasBaseline) {
      return BlastRadiusText(
        headline = "Blast radius: not measurable yet — no earlier snapshot to compare against.",
        breakdown = "The delta is measured between two successive snapshots; save a file, or press Refresh, to take a second one.",
        unknownNote = "${plural(diff.groupCount, "group")} in this snapshot — recompose state unknown for all of them.",
        attribution = null,
      )
    }
    if (diff.groupCount <= 0) {
      return BlastRadiusText(
        headline = "Blast radius: the device reported an empty composition — nothing to measure.",
        breakdown = "",
        unknownNote = "",
        attribution = null,
      )
    }

    val percent = String.format(Locale.ROOT, "%.1f", diff.provenPercent)
    val headline = "Blast radius: ${diff.provenChanged} of ${plural(diff.groupCount, "group")} " +
      "changed shape since the previous snapshot ($percent%)."

    val parts = buildList {
      if (diff.added > 0) add("${diff.added} added")
      if (diff.reshaped > 0) add("${diff.reshaped} reshaped")
      if (diff.removed > 0) add("${diff.removed} removed")
    }
    val breakdown = if (parts.isEmpty()) {
      "Nothing in the composition tree changed shape between the two snapshots."
    } else {
      parts.joinToString(" · ") + " — a shape change proves the composer re-ran that group."
    }

    val unknownNote = if (diff.shapeIdentical > 0) {
      "${plural(diff.shapeIdentical, "group")} unchanged in shape — the slot table cannot tell whether these re-composed."
    } else {
      ""
    }

    return BlastRadiusText(
      headline = headline,
      breakdown = breakdown,
      unknownNote = unknownNote,
      attribution = attribution(diff, current, changedFileNames),
    )
  }

  /** One-word status for a single group, for the per-node list. None of the four is "unchanged". */
  fun deltaLabel(delta: GroupDelta): String = when (delta) {
    GroupDelta.ADDED -> "new"
    GroupDelta.RESHAPED -> "re-composed"
    GroupDelta.SHAPE_IDENTICAL -> "unknown"
    GroupDelta.NO_BASELINE -> "unknown"
  }

  /** The same verdict spelled out, for tooltips and the context menu. */
  fun deltaDescription(delta: GroupDelta): String = when (delta) {
    GroupDelta.ADDED -> "new — this group did not exist in the previous snapshot, so the composer created it."
    GroupDelta.RESHAPED -> "re-composed — this group's shape changed, which only the composer can do."
    GroupDelta.SHAPE_IDENTICAL ->
      "unknown — identical in shape. A group that re-composed to the same structure is " +
        "indistinguishable from one that was skipped; the slot table cannot tell them apart."
    GroupDelta.NO_BASELINE -> "unknown — there is no earlier snapshot to compare this one against."
  }

  /** "Of the 14 groups that changed shape, 6 are in HomeScreen.kt.", or null when meaningless. */
  private fun attribution(
    diff: SnapshotDiff,
    current: InspectorData,
    changedFileNames: List<String>,
  ): String? {
    if (changedFileNames.isEmpty() || diff.provenChanged <= 0) return null
    val inEditedFiles = current.nodes.count { node ->
      if (!diff.deltaOf(node.groupIndex).provesComposerRan) return@count false
      val file = sourceFileOf(node.sourceInfo)
      file.isNotEmpty() && changedFileNames.any { file.equals(it, ignoreCase = true) }
    }
    val named = changedFileNames.take(3).joinToString(", ") +
      if (changedFileNames.size > 3) ", …" else ""
    return "Of the ${plural(diff.provenChanged, "group")} that changed shape, " +
      "$inEditedFiles ${if (inEditedFiles == 1) "is" else "are"} in $named."
  }

  private fun plural(count: Int, noun: String): String =
    "$count $noun" + if (count == 1) "" else "s"

  // ── identity + shape ─────────────────────────────────────────────────────────────────────────

  /**
   * The observable state of one group. Compared only for groups that matched by identity, so the identity
   * components (`key`, path) are absent; including them would make every comparison trivially equal.
   */
  private data class Shape(val size: Int, val sourceInfo: String, val childCount: Int)

  private fun shapeOf(node: InspectorTreeNode, childCount: Int): Shape =
    Shape(node.size, node.sourceInfo, childCount)

  private fun shapesByIdentity(data: InspectorData): Map<Long, Shape> {
    val identities = identities(data)
    val childCounts = childCounts(data)
    val out = HashMap<Long, Shape>(data.nodes.size * 2)
    for (node in data.nodes) {
      val identity = identities[node.groupIndex] ?: continue
      // First wins: a repeated identity can only come from a hash collision or a malformed
      // snapshot, and silently overwriting would make the diff order-dependent.
      if (!out.containsKey(identity)) {
        out[identity] = shapeOf(node, childCounts[node.groupIndex] ?: 0)
      }
    }
    return out
  }

  private fun childCounts(data: InspectorData): Map<Int, Int> {
    val counts = HashMap<Int, Int>(data.nodes.size * 2)
    for (node in data.nodes) {
      if (node.parentIndex >= 0) counts[node.parentIndex] = (counts[node.parentIndex] ?: 0) + 1
    }
    return counts
  }

  /**
   * `groupIndex` → path-identity fingerprint, for every group in [data].
   *
   * Walks parents before children from the roots, chaining each fingerprint off the parent's, the
   * group's `key`, and its ordinal among siblings sharing that key. Groups no root can reach (a
   * `parentIndex` cycle in a malformed snapshot) get a deterministic fingerprint, so identical malformed
   * snapshots still match.
   *
   * 64-bit splitmix64: for 10^3 to 10^4 groups the collision probability is below 10^-11, and a collision
   * merges two groups into one match rather than inventing a difference.
   */
  private fun identities(data: InspectorData): Map<Int, Long> {
    val nodes = data.nodes
    val byIndex = HashMap<Int, InspectorTreeNode>(nodes.size * 2)
    for (node in nodes) byIndex.putIfAbsent(node.groupIndex, node)

    val childrenOf = HashMap<Int, MutableList<InspectorTreeNode>>()
    val roots = ArrayList<InspectorTreeNode>()
    for (node in nodes) {
      if (byIndex[node.groupIndex] !== node) continue // duplicate groupIndex: first wins
      val parent = node.parentIndex
      // A parent that is not in this snapshot makes the node a root: an orphan is still a group,
      // and dropping it would silently shrink the denominator.
      if (parent < 0 || !byIndex.containsKey(parent) || parent == node.groupIndex) {
        roots.add(node)
      } else {
        childrenOf.getOrPut(parent) { ArrayList() }.add(node)
      }
    }

    val out = HashMap<Int, Long>(nodes.size * 2)
    val rootOrdinals = HashMap<Int, Int>()
    val stack = ArrayDeque<InspectorTreeNode>()
    for (root in roots) {
      val ordinal = rootOrdinals.getOrDefault(root.key, 0)
      rootOrdinals[root.key] = ordinal + 1
      out[root.groupIndex] = mix(mix(ROOT_SEED, root.key), ordinal)
      stack.addLast(root)
    }
    while (stack.isNotEmpty()) {
      val parent = stack.removeLast()
      val parentIdentity = out[parent.groupIndex] ?: continue
      val children = childrenOf[parent.groupIndex] ?: continue
      val ordinals = HashMap<Int, Int>()
      for (child in children) {
        if (out.containsKey(child.groupIndex)) continue // cycle guard
        val ordinal = ordinals.getOrDefault(child.key, 0)
        ordinals[child.key] = ordinal + 1
        out[child.groupIndex] = mix(mix(parentIdentity, child.key), ordinal)
        stack.addLast(child)
      }
    }

    // Anything a root could not reach: a parentIndex cycle. Deterministic, not unique.
    for (node in nodes) {
      if (byIndex[node.groupIndex] !== node) continue
      out.getOrPut(node.groupIndex) { mix(mix(ORPHAN_SEED, node.key), node.groupIndex) }
    }
    return out
  }

  /** splitmix64 finalizer: cheap, well-distributed, and order-sensitive when chained. */
  private fun mix(accumulator: Long, value: Int): Long {
    var z = accumulator + value.toLong() * -0x61c8864680b583ebL
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
  }
}
