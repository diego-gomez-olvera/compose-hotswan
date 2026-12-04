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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The Inspector's "Blast radius" readout is computed IDE-side by diffing successive snapshots.**
 *
 * The device writes `"recomposed":false` on every node of every snapshot (`InspectorService.appendJson`)
 * and its KDoc says the real diff is computed IDE-side, so an IDE that read the device's constant
 * `false` would tell a user whose reload visibly changed the screen that it recomposed nothing
 * (`0 direct / M total (0.0%)`).
 *
 * These tests drive [CompositionSnapshotDiff], the successive-snapshot diff, and pin two things that
 * are easy to lose:
 *
 *  1. **Identity is a path, never `groupIndex`.** `groupIndex` is the pre-order counter assigned by
 *     the device's walk, so inserting one group shifts every later index; matching on it would
 *     report the whole tail of the tree as changed.
 *  2. **Unknown is not known-false.** A group that re-composed to the same structure is
 *     indistinguishable in the slot table from one that was skipped. Nothing here may call that
 *     "unchanged".
 */
class CompositionSnapshotDiffTest {

  // ── no baseline: the first snapshot of a session ─────────────────────────────────────────────

  @Test fun `the first snapshot has no predecessor and every group is unknown`() {
    val diff = CompositionSnapshotDiff.diff(previous = null, current = smallTree())

    assertFalse("a first snapshot cannot have a baseline", diff.hasBaseline)
    assertEquals("nothing may be claimed proven without a baseline", 0, diff.provenChanged)
    assertEquals("every group is unknown, not 'unchanged'", diff.groupCount, diff.unknown)
    for (node in smallTree().nodes) {
      assertEquals(
        "group ${node.groupIndex} must report NO_BASELINE",
        GroupDelta.NO_BASELINE,
        diff.deltaOf(node.groupIndex),
      )
    }
  }

  @Test fun `the first snapshot must not render as 0 percent`() {
    // A percentage is a claim, and with no baseline there is nothing to claim.
    val text = CompositionSnapshotDiff.describe(
      CompositionSnapshotDiff.diff(null, smallTree()),
      smallTree(),
      changedFileNames = listOf("Screen.kt"),
    )
    assertEquals(
      "Blast radius: not measurable yet — no earlier snapshot to compare against.",
      text.headline,
    )
    assertEquals(
      "The delta is measured between two successive snapshots; save a file, or press Refresh, to take a second one.",
      text.breakdown,
    )
    assertEquals(
      "4 groups in this snapshot — recompose state unknown for all of them.",
      text.unknownNote,
    )
    assertNull("attribution is meaningless with no baseline", text.attribution)
    val rendered = listOf(text.headline, text.breakdown, text.unknownNote).joinToString(" ")
    assertFalse("no percentage may be shown with no baseline: $rendered", rendered.contains("%"))
  }

  // ── the honest unknown ───────────────────────────────────────────────────────────────────────

  @Test fun `two identical snapshots prove nothing and say so`() {
    val diff = CompositionSnapshotDiff.diff(smallTree(), smallTree())

    assertTrue(diff.hasBaseline)
    assertEquals(0, diff.added)
    assertEquals(0, diff.reshaped)
    assertEquals(0, diff.removed)
    assertEquals(4, diff.shapeIdentical)
    assertEquals("shape-identical groups are unknown, never known-false", 4, diff.unknown)
    for (node in smallTree().nodes) {
      assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(node.groupIndex))
      assertFalse(diff.deltaOf(node.groupIndex).provesComposerRan)
    }

    val text = CompositionSnapshotDiff.describe(diff, smallTree(), emptyList())
    assertEquals(
      "Blast radius: 0 of 4 groups changed shape since the previous snapshot (0.0%).",
      text.headline,
    )
    assertEquals(
      "Nothing in the composition tree changed shape between the two snapshots.",
      text.breakdown,
    )
    assertEquals(
      "4 groups unchanged in shape — the slot table cannot tell whether these re-composed.",
      text.unknownNote,
    )
  }

  @Test fun `no verdict may ever be worded 'unchanged'`() {
    // A per-node status of `if (node.recomposed) "recomposed" else "unchanged"` would read a constant
    // `false`, and "unchanged" is a claim about a group we cannot measure.
    for (delta in GroupDelta.entries) {
      val label = CompositionSnapshotDiff.deltaLabel(delta)
      assertFalse("$delta must not be labelled '$label'", label.contains("unchanged"))
      if (!delta.provesComposerRan) {
        assertEquals("$delta is unknown and must say so", "unknown", label)
        assertTrue(
          "$delta's description must spell out why it is unknown",
          CompositionSnapshotDiff.deltaDescription(delta).startsWith("unknown — "),
        )
      }
    }
    assertEquals("new", CompositionSnapshotDiff.deltaLabel(GroupDelta.ADDED))
    assertEquals("re-composed", CompositionSnapshotDiff.deltaLabel(GroupDelta.RESHAPED))
  }

  // ── identity: a path, not the walk counter ───────────────────────────────────────────────────

  @Test fun `inserting a sibling shifts every later groupIndex and must not churn the diff`() {
    // 0:root, 1:A, 2:B, 3:B1  →  0:root, 1:A, 2:X(new), 3:B, 4:B1
    // Every index from 2 on has moved. A groupIndex-keyed diff calls that 3 changes; there is 1.
    val before = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5),
      node(2, key = 2, parent = 0, size = 6),
      node(3, key = 21, parent = 2, size = 7),
    )
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5),
      node(2, key = 9, parent = 0, size = 4, source = "C(Inserted):Screen.kt#a"),
      node(3, key = 2, parent = 0, size = 6),
      node(4, key = 21, parent = 3, size = 7),
    )

    val diff = CompositionSnapshotDiff.diff(before, after)

    assertEquals("only the inserted group is new", 1, diff.added)
    assertEquals(GroupDelta.ADDED, diff.deltaOf(2))
    assertEquals("root gained a child, which only the composer can do", GroupDelta.RESHAPED, diff.deltaOf(0))
    assertEquals(1, diff.reshaped)
    assertEquals("A, B and B1 must survive the index shift", GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(1))
    assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(3))
    assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(4))
    assertEquals(0, diff.removed)
    assertEquals(5, diff.groupCount)
  }

  @Test fun `deleting one list item does not report the whole list as changed`() {
    // Four siblings at the same call site (same key): a loop body. Delete the second.
    val before = data(
      node(0, key = 100, parent = -1),
      node(1, key = 7, parent = 0, size = 3),
      node(2, key = 7, parent = 0, size = 3),
      node(3, key = 7, parent = 0, size = 3),
      node(4, key = 7, parent = 0, size = 3),
    )
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 7, parent = 0, size = 3),
      node(2, key = 7, parent = 0, size = 3),
      node(3, key = 7, parent = 0, size = 3),
    )

    val diff = CompositionSnapshotDiff.diff(before, after)

    assertEquals("the surviving items match by ordinal", 3, diff.shapeIdentical)
    assertEquals(0, diff.added)
    assertEquals("only the parent's child list changed", 1, diff.reshaped)
    assertEquals(GroupDelta.RESHAPED, diff.deltaOf(0))
    assertEquals("exactly one group disappeared", 1, diff.removed)
  }

  @Test fun `same key under different parents must not cross-match`() {
    fun tree(firstSize: Int, secondSize: Int) = data(
      node(0, key = 100, parent = -1),
      node(1, key = 5, parent = 0),
      node(2, key = 7, parent = 1, size = firstSize),
      node(3, key = 6, parent = 0),
      node(4, key = 7, parent = 3, size = secondSize),
    )

    // Swap the two sizes. If identity ignored the parent chain, each would find the other's old
    // shape and the diff would report "nothing happened".
    val diff = CompositionSnapshotDiff.diff(tree(1, 2), tree(2, 1))

    assertEquals(GroupDelta.RESHAPED, diff.deltaOf(2))
    assertEquals(GroupDelta.RESHAPED, diff.deltaOf(4))
    assertEquals(2, diff.reshaped)
    assertEquals(0, diff.added)
    assertEquals(0, diff.removed)
  }

  // ── what makes a matched group RESHAPED ──────────────────────────────────────────────────────

  @Test fun `a resized group is reshaped and its siblings are untouched`() {
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5),
      node(2, key = 2, parent = 0, size = 99), // was 6
      node(3, key = 21, parent = 2, size = 7),
    )

    val diff = CompositionSnapshotDiff.diff(smallTree(), after)

    assertEquals(1, diff.reshaped)
    assertEquals(GroupDelta.RESHAPED, diff.deltaOf(2))
    assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(1))
    assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(3))
    assertEquals(0, diff.added)
    assertEquals(0, diff.removed)
  }

  @Test fun `re-recorded sourceInfo is a reshape, not an add plus a remove`() {
    // Compose records sourceInfo only while inserting (GapComposer/LinkComposer both guard on
    // `if (inserting && sourceMarkersEnabled)`), so a changed sourceInfo means the group was
    // re-inserted. Keeping sourceInfo out of the identity is what keeps that from reading as a
    // wholesale replacement: overstating is the same defect as understating.
    val before = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, source = "C(Header)12@100L20:Screen.kt#h"),
    )
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, source = "C(Header)14@140L20:Screen.kt#h"),
    )

    val diff = CompositionSnapshotDiff.diff(before, after)

    assertEquals(GroupDelta.RESHAPED, diff.deltaOf(1))
    assertEquals(0, diff.added)
    assertEquals("a re-sourced group is the SAME group", 0, diff.removed)
  }

  @Test fun `a removed subtree is counted as removed and never inflates the snapshot counts`() {
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5),
    )

    val diff = CompositionSnapshotDiff.diff(smallTree(), after)

    assertEquals("B and B1 are gone", 2, diff.removed)
    assertEquals("removed groups are not in the current snapshot", 2, diff.groupCount)
    assertEquals(diff.groupCount, diff.added + diff.reshaped + diff.shapeIdentical)
  }

  // ── the label says what it measures ──────────────────────────────────────────────────────────

  @Test fun `the blast radius label reports shape change, its breakdown, and the unknown remainder`() {
    // `A` is compiled from the edited file too and did not change: attribution must count the
    // groups that changed, not the groups that merely live in the file you touched.
    val before = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5, source = "C(Header)10@1L2:Screen.kt#h"),
      node(2, key = 2, parent = 0, size = 6),
      node(3, key = 21, parent = 2, size = 7),
    )
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 5, source = "C(Header)10@1L2:Screen.kt#h"),
      node(2, key = 9, parent = 0, size = 4, source = "C(Inserted):Screen.kt#a"),
      node(3, key = 2, parent = 0, size = 6),
      node(4, key = 21, parent = 3, size = 7),
    )
    val diff = CompositionSnapshotDiff.diff(before, after)

    assertEquals("the unchanged Screen.kt group stays unknown", GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(1))
    val text = CompositionSnapshotDiff.describe(diff, after, changedFileNames = listOf("Screen.kt"))

    assertEquals(
      "Blast radius: 2 of 5 groups changed shape since the previous snapshot (40.0%).",
      text.headline,
    )
    assertEquals(
      "1 added · 1 reshaped — a shape change proves the composer re-ran that group.",
      text.breakdown,
    )
    assertEquals(
      "3 groups unchanged in shape — the slot table cannot tell whether these re-composed.",
      text.unknownNote,
    )
    assertEquals("Of the 2 groups that changed shape, 1 is in Screen.kt.", text.attribution)
  }

  @Test fun `the percentage is over the whole snapshot, decimal-pointed, and locale-proof`() {
    // A label dividing "matching nodes that recomposed" by "every named node" mixes two populations
    // either side of the slash. And `String.format("%.1f")` without a Locale renders "40,0" on a
    // comma-locale machine, which is a different string in a different UI.
    val previousLocale = java.util.Locale.getDefault()
    try {
      java.util.Locale.setDefault(java.util.Locale.GERMANY)
      val before = data(node(0, key = 100, parent = -1), node(1, key = 1, parent = 0, size = 1))
      val after = data(node(0, key = 100, parent = -1), node(1, key = 1, parent = 0, size = 2))
      val diff = CompositionSnapshotDiff.diff(before, after)
      assertEquals(50.0, diff.provenPercent, 0.0001)
      assertTrue(
        "percentage must use a decimal point: ${diff.let { CompositionSnapshotDiff.describe(it, after, emptyList()).headline }}",
        CompositionSnapshotDiff.describe(diff, after, emptyList()).headline.contains("(50.0%)"),
      )
    } finally {
      java.util.Locale.setDefault(previousLocale)
    }
  }

  @Test fun `removed groups appear in the breakdown but not in the percentage`() {
    val after = data(node(0, key = 100, parent = -1), node(1, key = 1, parent = 0, size = 5))
    val diff = CompositionSnapshotDiff.diff(smallTree(), after)

    val text = CompositionSnapshotDiff.describe(diff, after, emptyList())
    assertTrue("breakdown must mention the removal: ${text.breakdown}", text.breakdown.contains("2 removed"))
    // root reshaped (lost a child) out of the 2 groups that are still here = 50 %. Folding the 2
    // removed groups into the denominator would say 25 %, and the ratio would stop being "how much
    // of what I am looking at changed".
    assertEquals(
      "Blast radius: 1 of 2 groups changed shape since the previous snapshot (50.0%).",
      text.headline,
    )
  }

  @Test fun `attribution is omitted when there is nothing to attribute`() {
    val identical = CompositionSnapshotDiff.diff(smallTree(), smallTree())
    assertNull(
      "nothing changed, so nothing can be attributed to the edited file",
      CompositionSnapshotDiff.describe(identical, smallTree(), listOf("Screen.kt")).attribution,
    )
    val after = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 55),
      node(2, key = 2, parent = 0, size = 6),
      node(3, key = 21, parent = 2, size = 7),
    )
    assertNull(
      "no edited file was recorded",
      CompositionSnapshotDiff.describe(CompositionSnapshotDiff.diff(smallTree(), after), after, emptyList())
        .attribution,
    )
  }

  @Test fun `an empty snapshot is reported honestly instead of dividing by zero`() {
    val empty = InspectorData(compositionCount = 0, totalGroups = 0, nodes = emptyList())
    val diff = CompositionSnapshotDiff.diff(smallTree(), empty)

    assertEquals(0, diff.groupCount)
    assertEquals(0.0, diff.provenPercent, 0.0)
    assertEquals(
      "Blast radius: the device reported an empty composition — nothing to measure.",
      CompositionSnapshotDiff.describe(diff, empty, listOf("Screen.kt")).headline,
    )
  }

  // ── malformed snapshots must degrade, not lie ────────────────────────────────────────────────

  @Test fun `a parentIndex cycle is deterministic rather than reported as a wholesale replacement`() {
    val cyclic = data(node(0, key = 1, parent = 1, size = 3), node(1, key = 2, parent = 0, size = 4))

    val diff = CompositionSnapshotDiff.diff(cyclic, cyclic)

    assertEquals("identical malformed snapshots must still match", 2, diff.shapeIdentical)
    assertEquals(0, diff.added)
    assertEquals(0, diff.removed)
  }

  @Test fun `an orphan whose parent is absent is still counted as a group`() {
    val orphaned = data(node(0, key = 100, parent = -1), node(5, key = 3, parent = 77, size = 2))

    val diff = CompositionSnapshotDiff.diff(orphaned, orphaned)

    assertEquals("dropping the orphan would silently shrink the denominator", 2, diff.groupCount)
    assertEquals(2, diff.shapeIdentical)
  }

  @Test fun `a duplicate groupIndex resolves to one verdict instead of an ambiguous one`() {
    val duped = data(
      node(0, key = 100, parent = -1),
      node(1, key = 1, parent = 0, size = 1),
      node(1, key = 2, parent = 0, size = 9),
    )

    val diff = CompositionSnapshotDiff.diff(duped, duped)

    assertEquals(2, diff.groupCount)
    assertEquals(GroupDelta.SHAPE_IDENTICAL, diff.deltaOf(1))
  }

  @Test fun `an unseen groupIndex answers unknown, never 'not recomposed'`() {
    val diff = CompositionSnapshotDiff.diff(smallTree(), smallTree())
    assertEquals(GroupDelta.NO_BASELINE, diff.deltaOf(9_999))
    assertFalse(diff.deltaOf(9_999).provesComposerRan)
  }

  @Test fun `sourceFileOf reads the file out of a Compose sourceInfo string`() {
    assertEquals("Screen.kt", CompositionSnapshotDiff.sourceFileOf("C(Foo)P(1)72@2876L45:Screen.kt#abc"))
    assertEquals("", CompositionSnapshotDiff.sourceFileOf(""))
    assertEquals("", CompositionSnapshotDiff.sourceFileOf("C(Foo)"))
  }

  // ── the contract between the two sides ───────────────────────────────────────────────────────

  @Test fun `the device KDoc and the IDE implementation describe the same mechanism`() {
    val deviceSource = repoFile(
      "interpreter-runtime/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/runtime/InspectorService.kt",
    ).readText()

    assertTrue(
      "the device still writes a constant false — if that changed, this whole class needs revisiting",
      deviceSource.contains("\"\"\"\"recomposed\":false\"\"\""),
    )
    assertTrue(
      "the device KDoc must name the IDE-side implementation that actually computes the diff",
      deviceSource.contains("CompositionSnapshotDiff"),
    )
    assertFalse(
      "the device KDoc must not send readers back to `lastChangedFileNames`, which is a list of " +
        "edited FILE NAMES and computes no diff — that sentence is what made both sides believe " +
        "the other one did this",
      Regex("""diff is computed IDE-side[\s\S]{0,200}lastChangedFileNames""").containsMatchIn(deviceSource),
    )
  }

  @Test fun `no Inspector UI may read the device's never-written recomposed flag`() {
    val panel = repoFile(
      "plugin/src/main/kotlin/com/skydoves/compose/hotswan/inspector/InspectorPanel.kt",
    ).readText()
    val offenders = panel.lines()
      .withIndex()
      .filter { (_, line) -> Regex("""\.recomposed\b""").containsMatchIn(line) }
      .map { (i, line) -> "InspectorPanel.kt:${i + 1}: ${line.trim()}" }

    assertEquals(
      "`InspectorTreeNode.recomposed` is `false` on every node the device has ever sent. Reading " +
        "it back into the UI is the defect this class exists to fix — use CompositionSnapshotDiff.",
      emptyList<String>(),
      offenders,
    )
  }

  // ── fixtures ─────────────────────────────────────────────────────────────────────────────────

  /** 0:root ─ 1:A, 2:B ─ 3:B1. Four groups, one of them nested. */
  private fun smallTree() = data(
    node(0, key = 100, parent = -1),
    node(1, key = 1, parent = 0, size = 5),
    node(2, key = 2, parent = 0, size = 6),
    node(3, key = 21, parent = 2, size = 7),
  )

  private fun node(
    groupIndex: Int,
    key: Int,
    parent: Int,
    size: Int = 0,
    source: String = "",
    name: String = "",
  ) = InspectorTreeNode(
    groupIndex = groupIndex,
    key = key,
    parentIndex = parent,
    size = size,
    sourceInfo = source,
    name = name,
  )

  private fun data(vararg nodes: InspectorTreeNode) = InspectorData(
    compositionCount = 1,
    totalGroups = nodes.size,
    nodes = nodes.toList(),
    timestamp = 0L,
  )

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
