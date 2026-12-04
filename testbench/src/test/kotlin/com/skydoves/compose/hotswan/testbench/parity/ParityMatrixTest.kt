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
package com.skydoves.compose.hotswan.testbench.parity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The parity-matrix generator's own gate.
 *
 * The three legs run in three processes and meet only as files, so the merge is the one place a leg's result
 * can be silently lost. Everything here is about that: a hole must print as a hole, a misfiled report must
 * fail loudly, and a `WRONG` cell must survive the round trip that carries it.
 */
class ParityMatrixTest {

  @Test
  fun aLegThatDidNotRunIsAHoleAndNotABlank() {
    val root = tempRoot()
    write(root, "desktop", LegReport("desktop", listOf(applied("literal-prop"))))
    val matrix = ParityMatrixMain.build(root)
    assertEquals(Verdict.APPLIED, matrix.cell("literal-prop", "desktop").verdict)
    assertEquals(
      "a leg with no report file must be ABSENT in every cell — a blank would read as a pass",
      Verdict.ABSENT,
      matrix.cell("literal-prop", "android").verdict,
    )
    assertEquals(Verdict.ABSENT, matrix.cell("literal-prop", "ios").verdict)
    // …and a shape the leg simply did not mention is `ABSENT` too, not `APPLIED` by omission.
    assertEquals(Verdict.ABSENT, matrix.cell("add-node", "desktop").verdict)
    assertTrue("the rendered table must say so", "—" in matrix.renderMarkdown())
  }

  @Test
  fun aReportFiledUnderTheWrongLegIsRefused() {
    val root = tempRoot()
    // The `android` directory holds a report that says it is the desktop leg.
    write(root, "android", LegReport("desktop", listOf(applied("literal-prop"))))
    try {
      ParityMatrixMain.build(root)
      fail("a misfiled report must not be merged — it would attribute one leg's verdicts to another")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message.orEmpty(), "misfiled" in e.message.orEmpty())
    }
  }

  @Test
  fun aLegRunningADifferentCorpusIsRefused() {
    val root = tempRoot()
    write(root, "ios", LegReport("ios", listOf(applied("a-shape-that-does-not-exist"))))
    try {
      ParityMatrixMain.build(root)
      fail("a leg reporting on shapes this corpus does not contain is two corpora in one table")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message.orEmpty(), "does not contain" in e.message.orEmpty())
    }
  }

  @Test
  fun anUnreadableReportIsAnErrorRatherThanAnEmptyLeg() {
    val root = tempRoot()
    File(root, "desktop").mkdirs()
    File(File(root, "desktop"), LegReport.FILE_NAME).writeText("garbage, no leg line\n")
    try {
      ParityMatrixMain.build(root)
      fail("an unparseable report must fail, not degrade into a leg that reported nothing")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message.orEmpty(), "not a leg report" in e.message.orEmpty())
    }
  }

  /** The value the whole table exists for has to survive being written to a file and read back. */
  @Test
  fun aWrongCellSurvivesTheRoundTripWithItsEvidence() {
    val detail = "installed 1/1 and reported success, but the composition is not the edit.\n" +
      "  Root\n-   Text(label=\"after\")\n+   Text(label=\"before\")"
    val report = LegReport("desktop", listOf(ShapeOutcome("remember-body", Verdict.WRONG, detail, 7)))
    val back = LegReport.parse(report.render())
    val cell = back.byShape()["remember-body"]!!
    assertEquals(Verdict.WRONG, cell.verdict)
    assertEquals("the evidence must survive, newlines included", detail, cell.detail)
    assertEquals(7L, cell.millis)

    val matrix = ParityMatrix(ShapeCorpus.IDS, listOf(back))
    assertEquals(listOf("desktop" to "remember-body"), matrix.wrongCells().map { it.first to it.second.shapeId })
    val md = matrix.renderMarkdown()
    assertTrue("the table must name its WRONG cells: $md", "**desktop / `remember-body`**" in md)
    assertTrue("a WRONG cell must be visually distinct from applied/refused", "| WRONG |" in md)
  }

  @Test
  fun legsThatDisagreeAreNamed() {
    val matrix = ParityMatrix(
      ShapeCorpus.IDS,
      listOf(
        LegReport("desktop", listOf(applied("literal-prop"), applied("add-node"))),
        LegReport("ios", listOf(applied("literal-prop"), ShapeOutcome("add-node", Verdict.REFUSED, "no op"))),
      ),
    )
    assertEquals(listOf("add-node"), matrix.divergences())
    assertTrue("desktop=applied, ios=refused" in matrix.renderMarkdown())
  }

  /** A shape whose base and edited halves cannot be told apart would grade every leg as `APPLIED`. */
  @Test
  fun theCorpusIsWellFormed() {
    assertEquals(ShapeCorpus.ALL.size, ShapeCorpus.IDS.distinct().size)
    for (shape in ShapeCorpus.ALL) {
      assertTrue("shape `${shape.id}` has no summary", shape.summary.isNotBlank())
      assertTrue("shape `${shape.id}` edits nothing", shape.base != shape.edited)
      assertEquals("shape `${shape.id}` changes its file set", shape.base.keys, shape.edited.keys)
    }
    // The corpus must contain at least one shape of each kind the matrix can report, or the matrix has
    // never been shown to be able to print anything but `applied`.
    assertTrue("no shape is expected to be refused", ShapeCorpus.ALL.any { it.expectRefusal })
  }

  private fun applied(id: String) = ShapeOutcome(id, Verdict.APPLIED)

  private fun write(root: File, leg: String, report: LegReport) {
    val dir = File(root, leg).also { it.mkdirs() }
    File(dir, LegReport.FILE_NAME).writeText(report.render())
  }

  private fun tempRoot(): File =
    Files.createTempDirectory("parity-matrix").toFile().also { it.deleteOnExit() }
}
