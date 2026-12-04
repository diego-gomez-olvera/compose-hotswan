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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Oracle 1: the unified diff that answers "what is on screen?". */
class TreeDiffTest {

  @Test fun `identical trees produce an empty diff`() {
    val diff = TreeDiff.of(TREE, TREE)
    assertTrue(diff.isEmpty)
    assertEquals(emptyList<String>(), diff.changes)
    assertEquals("", diff.unified())
    assertEquals("(no change)", diff.toString())
  }

  @Test fun `a changed leaf is one removal and one addition`() {
    val diff = TreeDiff.of(TREE, TREE.replace("Bulbasaur", "Charmander"))
    assertFalse(diff.isEmpty)
    assertEquals(listOf("      Text(text=\"Bulbasaur\")"), diff.removed)
    assertEquals(listOf("      Text(text=\"Charmander\")"), diff.added)
    assertEquals(
      listOf("- " + "      Text(text=\"Bulbasaur\")", "+ " + "      Text(text=\"Charmander\")"),
      diff.changes,
    )
  }

  @Test fun `an inserted subtree is additions only`() {
    val after = TREE + "\n    Row(key=2)\n      Text(text=\"Ivysaur\")"
    val diff = TreeDiff.of(TREE, after)
    assertEquals(emptyList<String>(), diff.removed)
    assertEquals(listOf("    Row(key=2)", "      Text(text=\"Ivysaur\")"), diff.added)
  }

  /**
   * The reason the edit script is a real LCS and not a heuristic: "the reload replaced the list" and "the
   * reload reordered it" are materially different claims, and a heuristic diff reports the second as the
   * first. Here one line moved, so exactly one line may be reported as moving.
   */
  @Test fun `a reordered line is reported as ONE move, not as a wholesale replacement`() {
    val before = listOf("List", "  a", "  b", "  c")
    val after = listOf("List", "  b", "  c", "  a")
    val diff = TreeDiff.of(before, after)
    assertEquals(listOf("  a"), diff.removed)
    assertEquals(listOf("  a"), diff.added)
    assertEquals(2, diff.changes.size)
  }

  @Test fun `unified output carries context around each hunk and elides the rest`() {
    val before = (1..12).map { "line$it" }
    val after = before.toMutableList().also { it[5] = "CHANGED" }
    val unified = TreeDiff.of(before, after).unified(context = 1)
    assertEquals(
      "  line5\n- line6\n+ CHANGED\n  line7",
      unified,
    )
    assertTrue(
      "an elided region must be marked, or two hunks read as one contiguous block",
      "@@" in TreeDiff.of(
        before,
        before.toMutableList().also {
          it[1] = "X"
          it[10] = "Y"
        },
      ).unified(context = 0),
    )
  }

  @Test fun `an empty dump is zero lines, not one blank line`() {
    val diff = TreeDiff.of("", "Root")
    assertEquals(emptyList<String>(), diff.removed)
    assertEquals(listOf("Root"), diff.added)
  }

  private companion object {
    val TREE = """
      Column(padding=8)
        Text(text="Pokédex")
        LazyColumn
          Row(key=1)
            Text(text="Bulbasaur")
    """.trimIndent()
  }
}
