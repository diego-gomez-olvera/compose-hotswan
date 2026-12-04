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

/**
 * The classifier's five branches, one test each, including the two the corpus does not reach.
 *
 * `ParityLegTest` exercises [Verdict.APPLIED], [Verdict.REFUSED] and [Verdict.WRONG] through real reloads,
 * which is the evidence that matters. It does not reach [Verdict.ERROR], nor the state-loss half of
 * `WRONG` (no corpus shape loses snapshot state). An unreached branch is an unverified branch, and a dead
 * `WRONG` arm would silently grade a state-destroying reload as a success.
 *
 * These drive [Classify] directly with synthetic [CycleFacts], so the arms are pinned by construction
 * rather than by whichever shapes happen to be in the corpus.
 */
class ClassifyTest {

  private val shape = ShapeCorpus.LITERAL_PROP

  /** A leg that runs the composition half only: both JVM legs, and the iOS one. */
  private val composesOnly = setOf(PipelineHalf.COMPOSITION)

  /** The reading a shape gets when the shipped server arms nothing this leg skips. */
  private val armsNothing = ProductPhases(rememberReinit = 0, structuralKeys = 0, bodyChangedKeys = 0)
  private val truth = "Root\n  Header(text=\"after\")"

  @Test
  fun aCycleThatDidNotCompleteIsAnErrorAndNotAVerdictAboutTheProduct() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(ok = false, errors = listOf("ERROR: Unresolved reference 'Nod'")),
      phases = armsNothing,
      legRuns = composesOnly,
    )
    assertEquals(Verdict.ERROR, outcome.verdict)
    assertTrue(outcome.detail, "Unresolved reference" in outcome.detail)
  }

  @Test
  fun nothingInstalledIsARefusalEvenWhenTheTreeIsPerfect() {
    // The tree here is exactly the ground truth, which is what a re-boot fallback produces. Grading the tree
    // first would call this a successful reload.
    val outcome = Classify.of(shape, truth, facts(installed = 0, booted = true, treeAfter = truth), phases = armsNothing, legRuns = composesOnly)
    assertEquals(Verdict.REFUSED, outcome.verdict)
    assertTrue(outcome.detail, "full rebuild" in outcome.detail || outcome.detail.isNotBlank())
  }

  @Test
  fun aRefusalCarriesTheLegsOwnReasonVerbatim() {
    val why = "[HotSwan v2] the reload-delta option named 2 declaration(s) but this module declares none"
    val outcome = Classify.of(shape, truth, facts(installed = 0, refusals = listOf(why)), phases = armsNothing, legRuns = composesOnly)
    assertEquals(Verdict.REFUSED, outcome.verdict)
    assertEquals("a leg's own reason must not be paraphrased", why, outcome.detail)
  }

  @Test
  fun anInstalledDeltaThatLeftTheWrongTreeIsWrong() {
    val outcome = Classify.of(shape, truth, facts(treeAfter = "Root\n  Header(text=\"before\")"), phases = armsNothing, legRuns = composesOnly)
    assertEquals(Verdict.WRONG, outcome.verdict)
    assertTrue("the evidence must be a diff: " + outcome.detail, "-   Header(text=\"after\")" in outcome.detail)
    assertTrue(outcome.detail, "+   Header(text=\"before\")" in outcome.detail)
  }

  /**
   * The branch the corpus does not reach. A reload that puts the right thing on screen by throwing the
   * user's state away is not a reload, and `stateReplaced` alone cannot say so: a correct reload has a
   * floor there (a delta is a separate image, so every hoisted `@Composable` lambda is a new
   * `ComposableLambdaImpl`). Only snapshot state being replaced is always a defect.
   */
  @Test
  fun aReloadThatLostSnapshotStateIsWrongEvenWithTheRightTree() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = truth, replacedStates = listOf("SnapshotMutableStateImpl")),
      phases = armsNothing,
      legRuns = composesOnly,
    )
    assertEquals(Verdict.WRONG, outcome.verdict)
    assertTrue(outcome.detail, "snapshot state was replaced" in outcome.detail)
    assertTrue(outcome.detail, "SnapshotMutableStateImpl" in outcome.detail)
  }

  @Test
  fun anInstalledDeltaThatReachedTheGroundTruthIsApplied() {
    val outcome = Classify.of(shape, truth, facts(treeAfter = truth), phases = armsNothing, legRuns = composesOnly)
    assertEquals(Verdict.APPLIED, outcome.verdict)
    assertEquals("an applied cell carries no complaint", "", outcome.detail)
  }

  // ── The pipeline-half guard ──────────────────────────────────────────────────────────────────────

  /**
   * The false `WRONG` this guard exists for, reproduced as a unit.
   *
   * A leg that runs only the composition half renders something other than the edit, and the shipped
   * server armed a `remember{}` re-init for it. The verdict is about the harness, so it must not be
   * published as a defect in the product.
   */
  @Test
  fun aWrongTreeIsNotADefectWhenTheServerArmsAPhaseTheLegDoesNotRun() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = "Root\n  Header(text=\"before\")"),
      phases = ProductPhases(rememberReinit = 1, structuralKeys = 1, bodyChangedKeys = 1),
      legRuns = composesOnly,
    )
    assertEquals(
      "the server arms `hotReloadCacheReinit` for this edit and this leg does not run the ClassTable " +
        "half — publishing WRONG would accuse the product of a defect the harness invented.\n" +
        outcome.detail,
      Verdict.UNCOVERED,
      outcome.verdict,
    )
    assertTrue("the reason must name the phase: " + outcome.detail, "hotReloadCacheReinit" in outcome.detail)
    // Nothing is hidden: what the leg saw is still in the cell, so the finding is not lost.
    assertTrue("the measurement must survive: " + outcome.detail, "what this leg measured" in outcome.detail)
    assertTrue(outcome.detail, "+   Header(text=\"before\")" in outcome.detail)
  }

  /**
   * And it is surgical: the same wrong tree, on a shape the server arms nothing for, is still `WRONG`.
   * Otherwise every inconvenient cell could be explained away by a phase that has nothing to do with it.
   */
  @Test
  fun aWrongTreeIsStillWrongWhenTheServerArmsNothingTheLegSkipped() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = "Root\n  Header(text=\"before\")"),
      phases = ProductPhases(rememberReinit = 0, structuralKeys = 1, bodyChangedKeys = 1),
      legRuns = composesOnly,
    )
    assertEquals(
      "a structural key alone does not excuse a wrong TREE — only `hotReloadCacheReinit` can move it.\n" +
        outcome.detail,
      Verdict.WRONG,
      outcome.verdict,
    )
  }

  /** A leg that does run the ClassTable half grades the same facts as a real defect. */
  @Test
  fun aLegThatRunsBothHalvesMayStillPublishAWrong() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = "Root\n  Header(text=\"before\")"),
      phases = ProductPhases(rememberReinit = 1, structuralKeys = 1, bodyChangedKeys = 1),
      legRuns = setOf(PipelineHalf.COMPOSITION, PipelineHalf.CLASS_TABLE),
    )
    assertEquals(
      "a host that runs both halves HAS run the phase, so a wrong tree is a real finding.\n" +
        outcome.detail,
      Verdict.WRONG,
      outcome.verdict,
    )
  }

  /**
   * An unverifiable accusation must not be published: a probe that never ran can never permit a `WRONG`.
   */
  @Test
  fun aShapeWhoseProbeDidNotRunCanNeverBeGradedWrong() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = "Root\n  Header(text=\"before\")"),
      phases = ProductPhases.unprobed("the server refused the push"),
      legRuns = composesOnly,
    )
    assertEquals(Verdict.UNCOVERED, outcome.verdict)
    assertTrue(outcome.detail, "the server refused the push" in outcome.detail)
  }

  /**
   * The state oracle is guarded more widely than the tree one: `hotReloadCacheRestore` /
   * `hotReloadSkipCacheRestore` decide state preservation for any edit with a structural or body-changed
   * key, and neither JVM leg runs them.
   */
  @Test
  fun aLostStateVerdictIsUncoveredWheneverTheServerArmsSlotWriteBack() {
    val outcome = Classify.of(
      shape,
      truth,
      facts(treeAfter = truth, replacedStates = listOf("SnapshotMutableStateImpl")),
      phases = ProductPhases(rememberReinit = 0, structuralKeys = 1, bodyChangedKeys = 0),
      legRuns = composesOnly,
    )
    assertEquals(
      "state preservation across a structural edit is decided by the half this leg does not run.\n" +
        outcome.detail,
      Verdict.UNCOVERED,
      outcome.verdict,
    )
    assertTrue(outcome.detail, "hotReloadCacheRestore" in outcome.detail)
  }

  private fun facts(
    ok: Boolean = true,
    installed: Int = 1,
    requested: Int = 1,
    booted: Boolean = false,
    treeAfter: String = "",
    replacedStates: List<String> = emptyList(),
    refusals: List<String> = emptyList(),
    errors: List<String> = emptyList(),
  ) = CycleFacts(ok, installed, requested, booted, treeAfter, replacedStates, refusals, errors)
}
