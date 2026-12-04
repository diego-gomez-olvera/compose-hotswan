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
import org.junit.Test
import java.io.File

/**
 * The desktop column of the parity matrix, and the place `wrong` is shown to be reachable.
 *
 * Coverage has to be measured as accepted and correct, not as sent. A matrix that can only print `applied`
 * and `refused` would measure sends, so this test's central assertion is that a real corpus shape, on a real
 * leg, comes back [Verdict.WRONG]: installed, reported as a success, and showing something other than the
 * edit.
 */
class ParityLegTest {

  @Test
  fun theDesktopLegRunsTheWholeCorpusAndWritesItsReport() {
    val report = runLeg()
    assertEquals(
      "every corpus shape must produce a verdict",
      ShapeCorpus.IDS,
      report.outcomes.map { it.shapeId },
    )
    val errored = report.outcomes.filter { it.verdict == Verdict.ERROR || it.verdict == Verdict.ABSENT }
    assertTrue("shapes that never produced a verdict: $errored", errored.isEmpty())
    // A leg where nothing ever installs would emit a full column of honest-looking `refused`.
    assertTrue(
      "not one shape installed:\n" + report.outcomes.joinToString("\n"),
      report.outcomes.count { it.verdict == Verdict.APPLIED } >= 6,
    )
  }

  @Test
  fun aRefusalIsReportedAsARefusalAndNotAsAPass() {
    val outcome = outcomeFor("rename-composable")
    assertEquals(
      "renaming a composable the running composition is keyed to must be REFUSED — the delta can " +
        "reach nothing, and the leg falls back to a full rebuild. Grading the tree first would score " +
        "that rebuild as a successful reload.\n" + outcome.detail,
      Verdict.REFUSED,
      outcome.verdict,
    )
  }

  /**
   * The false `WRONG` this leg could report, and the guard that prevents it.
   *
   * `remember { "before" }` → `remember { "after" }`. This leg installs (`installed 1/1`), runs the new body,
   * and `remember` returns the slot the base image stored, so the screen keeps the old value. That is not a
   * defect in HotSwan: the shipped `HotSwanV2Server` computes
   * `ClassTable.ComposableKeyDelta.changedCacheOrdinals` for exactly this edit and arms
   * `StackInterpreter.hotReloadCacheReinit` from it (`rememberReinitCount=1` through the real pusher into a
   * real server, and the only shape in the corpus with a non-zero one). The fast path installs a compiled
   * block through `HotSwanBlocks` and never constructs a `ClassTable`, so it cannot run that phase and must
   * not grade it.
   */
  @Test
  fun anEditInsideAnUnkeyedRememberIsNotPublishedAsADefectThisLegCannotSee() {
    val outcome = outcomeFor("remember-body")
    assertEquals(
      "this leg does not run the `ClassTable` half, and the shipped server arms a `remember{}` re-init " +
        "for exactly this edit — so the verdict is about the fast path, not about the product, and publishing " +
        "it as WRONG would send someone after a defect that is not there.\n" + outcome.detail,
      Verdict.UNCOVERED,
      outcome.verdict,
    )
    assertTrue(
      "the cell must name the phase the leg skipped: " + outcome.detail,
      "hotReloadCacheReinit" in outcome.detail && "rememberReinitCount=1" in outcome.detail,
    )
    // Nothing is hidden: what the leg actually rendered is still in the cell.
    assertTrue(
      "the measurement must survive the reclassification: " + outcome.detail,
      "before" in outcome.detail && "after" in outcome.detail,
    )
  }

  /**
   * The guard is surgical across the whole corpus.
   *
   * `rememberReinitCount` is non-zero for `remember-body` and for nothing else, so exactly one cell can be
   * excused. A guard that could excuse any cell would hide real defects, and this assertion goes red if
   * `ProductPhases.treeOracleNeeds` is ever widened into one.
   */
  @Test
  fun exactlyOneShapeInTheCorpusNeedsAPhaseThisLegDoesNotRun() {
    val uncovered = runLeg().outcomes.filter { it.verdict == Verdict.UNCOVERED }.map { it.shapeId }
    assertEquals(listOf("remember-body"), uncovered)
  }

  /**
   * The delta's classloader must be a sibling of the base's, locked on the desktop leg.
   *
   * As a child, parent-first delegation would hand the reloaded body the base image's copy of any class
   * present in both. `cross-file-val` reads a top-level `val` through a second file's facade (`TokensKt`),
   * exactly such a class, so a child loader leaves the old value on screen while every install-shaped oracle
   * reports success.
   *
   * Making `ReloadSession`'s delta loader a child of the base loader turns this cell `WRONG` and this
   * assertion red, on both this leg and the Android one. The same mutation leaves `hoisted-lambda-content`
   * green on both, so a lock pinned to the `ComposableSingletons` shape could not fail.
   */
  @Test
  fun aCrossFileValReadsTheDeltaImage() {
    val outcome = outcomeFor("cross-file-val")
    assertEquals(
      "a reloaded body must read the DELTA image's file facade, not the base's — see ReloadSession's " +
        "sibling-classloader arrangement.\n" + outcome.detail,
      Verdict.APPLIED,
      outcome.verdict,
    )
  }

  /** Two shapes, two verdicts, one leg: the matrix is not one value smeared across a column. */
  @Test
  fun theLegDistinguishesShapesRatherThanReportingOneVerdict() {
    val verdicts = runLeg().outcomes.map { it.verdict }.distinct()
    assertTrue("the leg reported only $verdicts", verdicts.size >= 3)
  }

  private fun outcomeFor(id: String): ShapeOutcome =
    runLeg().byShape()[id] ?: error("no outcome for `$id`")

  private companion object {
    private var cached: LegReport? = null

    /**
     * The corpus is run once per JVM and shared: twelve shapes cost twenty-four compiles plus twelve reloads,
     * and running that per test method would make this class the slowest thing in the build for no extra
     * evidence. The report is immutable, so sharing it cannot leak state between tests.
     */
    fun runLeg(): LegReport = cached ?: synchronized(this) {
      cached ?: DesktopLeg(File(workRoot(), "run")).runAll().also {
        cached = it
        val dir = File(workRoot(), "../parity/desktop").canonicalFile
        dir.mkdirs()
        File(dir, LegReport.FILE_NAME).writeText(it.render())
      }
    }

    fun workRoot(): File {
      val projectDir = requireNotNull(System.getProperty("hotswan.testbench.projectDir")) {
        "-Dhotswan.testbench.projectDir was not set; run through `:testbench:test`"
      }
      return File(projectDir, "build/parity-work").also { it.mkdirs() }
    }
  }
}
