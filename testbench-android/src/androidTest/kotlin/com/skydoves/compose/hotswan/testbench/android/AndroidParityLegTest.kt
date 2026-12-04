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
package com.skydoves.compose.hotswan.testbench.android

import androidx.test.platform.app.InstrumentationRegistry
import com.skydoves.compose.hotswan.testbench.parity.Classify
import com.skydoves.compose.hotswan.testbench.parity.CycleFacts
import com.skydoves.compose.hotswan.testbench.parity.LegReport
import com.skydoves.compose.hotswan.testbench.parity.PipelineHalf
import com.skydoves.compose.hotswan.testbench.parity.Shape
import com.skydoves.compose.hotswan.testbench.parity.ShapeCorpus
import com.skydoves.compose.hotswan.testbench.parity.ShapeOutcome
import com.skydoves.compose.hotswan.testbench.parity.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Android column of the parity matrix.
 *
 * The same corpus, the same classifier and the same tree-dump oracle as the desktop leg; the only difference
 * is that the classes were dexed on the host and are loaded here by ART. No Activity is created, no window
 * exists, no screenshot is taken: the whole run is inside the instrumentation process.
 *
 * The verdicts are written to a file the host pulls (`:testbench-android:pullParityLegReport`), because the
 * three legs cannot be run from one process (see `LegReport`).
 *
 * A parity leg's job is to report, so most cells are recorded rather than asserted: it is not this test's
 * business to decide that `remember-body` must be `wrong` on Android. Two things are asserted, because
 * without them a report can be produced by a leg that never ran:
 *
 *  1. every shape produced a verdict, and none of them is [Verdict.ERROR] or [Verdict.ABSENT];
 *  2. at least one shape came back [Verdict.APPLIED]; a leg where nothing ever installs would otherwise
 *     emit a full column of honest-looking `refused` and read as a working leg.
 */
class AndroidParityLegTest {

  @Test
  fun theCorpusRunsOnArtAndEveryShapeGetsAVerdict() {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    val baked = assets.open("parity/shapes.txt").use { it.reader().readText() }
      .lines().map { it.trim() }.filter { it.isNotEmpty() }
    assertEquals(
      "the baked corpus and the compiled-in corpus disagree — the fixtures on this device were baked " +
        "from a different `ShapeCorpus` than the classifier is grading against",
      ShapeCorpus.IDS,
      baked,
    )

    val outcomes = report().outcomes
    val bad = outcomes.filter { it.verdict == Verdict.ERROR || it.verdict == Verdict.ABSENT }
    assertTrue("shapes that never produced a verdict: $bad", bad.isEmpty())
    assertTrue(
      "not one shape installed — this leg reported a full column without ever reloading anything: " +
        outcomes.joinToString("\n"),
      outcomes.any { it.verdict == Verdict.APPLIED },
    )
  }

  /**
   * The delta's classloader must be a sibling of the base's, asserted on ART.
   *
   * Parent-first delegation resolves a class present in both images to the base's copy. `cross-file-val`
   * reads a top-level `val` through a second file's facade (`TokensKt`), so a child loader would hand the
   * reloaded body the base image's `TokensKt` and it would read the old value, while `installed`, `bodyRuns`
   * and every other install-shaped oracle report a clean success.
   *
   * Making `DexReloadSession`'s delta loader a child of the base loader turns this cell and
   * `conditional-branch` `WRONG` and this assertion red. The same mutation leaves `hoisted-lambda-content`
   * `APPLIED`, so an assertion pinned to the `ComposableSingletons` shape could not fail; it is pinned here.
   */
  @Test
  fun aCrossFileValReadsTheDeltaImageOnArt() {
    val outcome = report().byShape()["cross-file-val"]!!
    assertEquals(
      "a reloaded body must read the DELTA image's file facade, not the base's — see the classloader " +
        "arrangement in DexReloadSession.\n" + outcome.detail,
      Verdict.APPLIED,
      outcome.verdict,
    )
  }

  /**
   * The only change is inside a non-capturing `@Composable` lambda passed to a wrapper whose own arguments
   * did not move, on ART. Compose hoists that lambda into a `ComposableSingletons$…` field and passes it
   * with static `$changed` bits, so the wrapper's skip check never compares the new singleton to the old
   * one: the swap alone reaches nothing here, and only the forced pass delivers it.
   *
   * Deleting `forceAndMeasure()` from the cycle turns this cell `WRONG`. It does not guard the sibling
   * loader: the child-loader mutation leaves it green (see [aCrossFileValReadsTheDeltaImageOnArt]).
   */
  @Test
  fun aReloadedHoistedLambdaRunsTheNewContentOnArt() {
    val outcome = report().byShape()["hoisted-lambda-content"]!!
    assertEquals(
      "a reloaded non-capturing @Composable lambda must run the DELTA's content by the end of the " +
        "cycle.\n" + outcome.detail,
      Verdict.APPLIED,
      outcome.verdict,
    )
  }

  /**
   * The false `WRONG` the desktop leg guards against, and the same guard, on ART.
   *
   * The shipped server arms `StackInterpreter.hotReloadCacheReinit` for this edit (`rememberReinitCount=1`,
   * measured on the host at bake time and baked into `meta.properties`). This leg installs a compiled block
   * through `HotSwanBlocks` and never constructs a `ClassTable`, so it cannot run that phase and must not
   * grade it, however clearly it saw the old value on screen.
   */
  @Test
  fun anEditInsideAnUnkeyedRememberIsNotPublishedAsADefectThisLegCannotSee() {
    val outcome = report().byShape()["remember-body"]!!
    assertEquals(
      "this leg does not run the `ClassTable` half, so the verdict is about the harness.\n" +
        outcome.detail,
      Verdict.UNCOVERED,
      outcome.verdict,
    )
    assertTrue(outcome.detail, "hotReloadCacheReinit" in outcome.detail)
  }

  /**
   * The guard is surgical here too: exactly one shape in the corpus needs a phase this leg does not run, and
   * the rest are graded normally. A guard that could excuse any cell would hide real defects.
   */
  @Test
  fun exactlyOneShapeOnArtNeedsAPhaseThisLegDoesNotRun() {
    assertEquals(
      listOf("remember-body"),
      report().outcomes.filter { it.verdict == Verdict.UNCOVERED }.map { it.shapeId },
    )
  }

  /**
   * A static argument needs the forced pass, asserted on ART.
   *
   * `literal-prop` passes an argument Compose's compiler proves static, so the callee's skip check never
   * compares it: the block swap alone leaves the old prop on screen however new the caller's body is. The
   * shipped runtime answers that with a forced recomposition, and so does this leg's phase 2. Deleting the
   * `forceAndMeasure()` call turns this cell `WRONG`.
   */
  @Test
  fun aLiteralArgumentEditReachesTheScreenOnArt() {
    val outcome = report().byShape()["literal-prop"]!!
    assertEquals(
      "a literal argument edit must reach the screen by the end of the cycle.\n" + outcome.detail,
      Verdict.APPLIED,
      outcome.verdict,
    )
  }

  /**
   * The corpus is run once per instrumentation process and shared. Twenty-four dex images and twelve reload
   * cycles is cheap on ART (single-digit milliseconds each) but not free, and re-running it per test method
   * would buy no extra evidence.
   */
  private fun report(): LegReport = cached ?: synchronized(AndroidParityLegTest::class.java) {
    cached ?: run {
      val assets = InstrumentationRegistry.getInstrumentation().context.assets
      LegReport(LEG, ShapeCorpus.ALL.map { runShape(assets, it) }).also {
        cached = it
        write(it)
      }
    }
  }

  private fun runShape(assets: android.content.res.AssetManager, shape: Shape): ShapeOutcome {
    val t0 = System.nanoTime()
    return try {
      val session = DexReloadSession(assets, shape.id)
      val truth = session.groundTruth()
      // A second session, so the reload cycle boots its own runtime rather than inheriting the ground
      // truth's `HotSwanBlocks`.
      val reload = DexReloadSession(assets, shape.id)
      val facts = reload.cycle()
      // The shipped server's own answer about which phases this edit needs, measured on the host at bake
      // time (see `DexReloadSession.productPhases`). Without it this leg would grade a phase it does not
      // run and report a false `WRONG`.
      Classify.of(shape, truth, facts, (System.nanoTime() - t0) / 1_000_000, reload.productPhases, RUNS)
    } catch (t: Throwable) {
      Classify.of(
        shape,
        "",
        CycleFacts(
          ok = false,
          installed = 0,
          requested = 0,
          booted = false,
          treeAfter = "",
          errors = listOf(t.javaClass.name + ": " + (t.message ?: "").lineSequence().firstOrNull().orEmpty()),
        ),
        (System.nanoTime() - t0) / 1_000_000,
        legRuns = RUNS,
      )
    }
  }

  /**
   * The report goes to AGP's additional test output directory.
   *
   * The instrumentation app's own external files dir does not survive: `connectedAndroidTest` uninstalls the
   * test APK when it finishes, and scoped storage takes the app's directory with it, so an `adb pull`
   * afterwards finds nothing. A missing report is not a loud failure either: `ParityMatrixMain` prints an
   * absent leg as an empty column, which reads as "not wired up yet" about a leg that ran perfectly.
   *
   * AGP passes `-e additionalTestOutputDir <path>` to the runner and copies that directory back to
   * `build/outputs/connected_android_test_additional_output/…` before the uninstall: the supported channel
   * for this, and the only one that outlives the APK.
   */
  private fun write(report: LegReport) {
    val ctx = InstrumentationRegistry.getInstrumentation().context
    val fromAgp = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
    val dir = fromAgp?.let(::File)?.also { it.mkdirs() }
      ?: ctx.getExternalFilesDir(null)
      ?: ctx.filesDir
    val out = File(dir, LegReport.FILE_NAME)
    out.writeText(report.render())
    // Also on stdout, so a run driven by `am instrument` rather than by Gradle still yields the report.
    println("[parity] wrote ${out.absolutePath} (additionalTestOutputDir=$fromAgp)")
    report.outcomes.forEach { println("[parity] $it") }
  }

  private companion object {
    const val LEG = "android"

    /**
     * Same half as the desktop leg: this leg loads DEX and installs a compiled block through `HotSwanBlocks`.
     * It never constructs a `ClassTable`, so it cannot see anything the server arms from a
     * `ComposableKeyDelta`. Declared so `Classify` enforces it.
     */
    val RUNS: Set<PipelineHalf> = setOf(PipelineHalf.COMPOSITION)

    @Volatile
    var cached: LegReport? = null
  }
}
