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

import com.skydoves.compose.hotswan.testbench.TreeDiff
import com.skydoves.compose.hotswan.testbench.fastpath.CycleResult
import com.skydoves.compose.hotswan.testbench.fastpath.ReloadSession
import java.io.File

/** The leg-neutral facts a verdict is computed from, so legs disagree only about the product. */
public class CycleFacts(
  /** The cycle ran to completion. False means a compile error or a throw, i.e. [Verdict.ERROR]. */
  public val ok: Boolean,
  /** Blocks the delta actually installed. Zero means the leg declined. */
  public val installed: Int,
  /** Blocks the delta was asked to carry. */
  public val requested: Int,
  /** The leg fell back to a full rebuild instead of reloading. Also a decline. */
  public val booted: Boolean,
  /** The composition's tree after the cycle: the oracle. */
  public val treeAfter: String,
  /** Slots holding snapshot state whose identity was replaced. A reload that loses state is not correct. */
  public val replacedStates: List<String> = emptyList(),
  /** The leg's own reason for declining, verbatim. */
  public val refusals: List<String> = emptyList(),
  /** Compiler or runtime errors. */
  public val errors: List<String> = emptyList(),
)

/** Flatten a fast-path cycle into the leg-neutral facts. */
public fun CycleResult.facts(): CycleFacts = CycleFacts(
  ok = ok,
  installed = installed,
  requested = requested,
  booted = booted,
  treeAfter = treeAfter,
  replacedStates = replacedStates,
  refusals = refusals,
  errors = errors,
)

/**
 * Turns a cycle into a matrix cell. Order matters:
 *
 *  1. Not ok: [Verdict.ERROR].
 *  2. Nothing installed or re-booted: [Verdict.REFUSED], checked before the tree because a re-boot reproduces the truth.
 *  3. Tree differs from a from-scratch boot of the edit: [Verdict.WRONG], unless the shipped server arms a phase this leg
 *     does not run (or the probe failed), which makes it [Verdict.UNCOVERED].
 *  4. Snapshot state replaced: [Verdict.WRONG], with the same exception.
 *  5. Otherwise [Verdict.APPLIED].
 *
 * @param truthTree the tree a never-reloaded composition of [Shape.edited] produces.
 * @param phases what the shipped server says the edit needs; unprobed by default, which never permits `WRONG`.
 */
public object Classify {

  /** @param legRuns the pipeline halves this leg runs; no default, since it decides whether `WRONG` may be published. */
  public fun of(
    shape: Shape,
    truthTree: String,
    facts: CycleFacts,
    millis: Long = 0,
    phases: ProductPhases = ProductPhases.unprobed("no product-phase probe was supplied"),
    legRuns: Set<PipelineHalf>,
  ): ShapeOutcome {
    if (!facts.ok) {
      return ShapeOutcome(
        shape.id,
        Verdict.ERROR,
        "the cycle did not complete: " + facts.errors.take(2).joinToString(" | ").ifBlank { "(no detail)" },
        millis,
      )
    }
    if (facts.booted || facts.installed == 0) {
      val why = facts.refusals.firstOrNull()
        ?: "the delta installed ${facts.installed}/${facts.requested} blocks" +
        if (facts.booted) " and the leg fell back to a full rebuild" else ""
      return ShapeOutcome(shape.id, Verdict.REFUSED, why, millis)
    }
    if (facts.treeAfter != truthTree) {
      val diff = TreeDiff.of(truthTree, facts.treeAfter)
      val measured =
        "what this leg measured: installed ${facts.installed}/${facts.requested} and reported success, " +
          "but the composition is not the edit. `-` = what a from-scratch boot of the edit shows, " +
          "`+` = what the reload left:\n" + diff.unified()
      // The tree oracle's verdict depends on the CLASS_TABLE half only through `hotReloadCacheReinit`.
      val omitted = if (PipelineHalf.CLASS_TABLE in legRuns) emptyList() else phases.treeOracleNeeds
      if (!phases.probed) {
        return ShapeOutcome(
          shape.id,
          Verdict.UNCOVERED,
          "this leg rendered something other than the edit, but the shipped server was never asked " +
            "which phases the edit needs (${phases.failure}), so this cannot be published as a defect. " +
            measured,
          millis,
        )
      }
      if (omitted.isNotEmpty()) {
        return ShapeOutcome(
          shape.id,
          Verdict.UNCOVERED,
          "the shipped server arms " + omitted.joinToString("; ") + ", and this leg's install path — a " +
            "compiled block through `HotSwanBlocks` — has no such phase. The verdict is about the fast " +
            "path, not about the product, so it is not published as one. " + measured,
          millis,
        )
      }
      return ShapeOutcome(
        shape.id,
        Verdict.WRONG,
        "installed ${facts.installed}/${facts.requested} and reported success, but the composition is " +
          "not the edit. The shipped server arms no phase this leg omits for this edit " +
          "(${phases.summary()}). `-` = what a from-scratch boot of the edit shows, `+` = what the " +
          "reload left:\n" + diff.unified(),
        millis,
      )
    }
    if (facts.replacedStates.isNotEmpty()) {
      // Slot write-back for structural and body-changed keys lives in the CLASS_TABLE half, so without it no state
      // verdict about the product can be published.
      val stateNeeds = if (PipelineHalf.CLASS_TABLE in legRuns) emptyList() else phases.stateOracleNeeds
      val measured = "what this leg measured: the tree is right but snapshot state was replaced: " +
        facts.replacedStates.joinToString(", ")
      if (!phases.probed || stateNeeds.isNotEmpty()) {
        return ShapeOutcome(
          shape.id,
          Verdict.UNCOVERED,
          if (!phases.probed) {
            "this leg saw snapshot state replaced, but the shipped server was never asked which phases " +
              "the edit needs (${phases.failure}), so this cannot be published as a defect. " + measured
          } else {
            "the shipped server arms " + stateNeeds.joinToString("; ") + ", and this leg does not run " +
              "the `ClassTable` half of the pipeline at all. The verdict is about this host, not about " +
              "the product. " + measured
          },
          millis,
        )
      }
      return ShapeOutcome(
        shape.id,
        Verdict.WRONG,
        "the tree is right but snapshot state was replaced, and the shipped server arms no slot " +
          "write-back for this edit (${phases.summary()}): " + facts.replacedStates.joinToString(", "),
        millis,
      )
    }
    return ShapeOutcome(shape.id, Verdict.APPLIED, "", millis)
  }
}

/**
 * The desktop leg: two fresh [ReloadSession]s per shape, one booting `edited` (the truth) and one booting `base` and
 * reloading. Each shape and session gets its own work root, so a refused delta can never pick up another's entry.
 */
public class DesktopLeg(private val workRoot: File) {

  public fun runAll(shapes: List<Shape> = ShapeCorpus.ALL): LegReport =
    LegReport(LEG, shapes.map { run(it) })

  public fun run(shape: Shape): ShapeOutcome {
    val t0 = System.nanoTime()
    val home = File(workRoot, shape.id).also { it.deleteRecursively() }
    return try {
      val truth = groundTruth(shape, File(home, "truth"))
      val facts = reloadCycle(shape, File(home, "run"))
      // Ask the server what the edit needs before grading (see `Classify`).
      val phases = ProductPhaseProbe.probe(shape, File(home, "probe"))
      Classify.of(shape, truth, facts, (System.nanoTime() - t0) / 1_000_000, phases, RUNS)
    } catch (t: Throwable) {
      ShapeOutcome(
        shape.id,
        Verdict.ERROR,
        (t.javaClass.simpleName + ": " + (t.message ?: "")).lineSequence().first(),
        (System.nanoTime() - t0) / 1_000_000,
      )
    }
  }

  /** The tree a never-reloaded composition of [Shape.edited] produces, compiled through the same pipeline. */
  public fun groundTruth(shape: Shape, home: File): String {
    val fixtures = File(home, "fixtures").also { it.mkdirs() }
    shape.edited.forEach { (name, text) -> File(fixtures, name).writeText(text) }
    val session = ReloadSession(fixtures, File(home, "work"))
    try {
      val boot = session.start()
      check(boot.ok) {
        "shape `${shape.id}`: the EDITED source does not compile, so there is no ground truth to " +
          "compare a reload against:\n" + boot.errors.joinToString("\n")
      }
      return boot.treeAfter
    } finally {
      session.dispose()
    }
  }

  private fun reloadCycle(shape: Shape, home: File): CycleFacts {
    val fixtures = File(home, "fixtures").also { it.mkdirs() }
    shape.base.forEach { (name, text) -> File(fixtures, name).writeText(text) }
    val session = ReloadSession(fixtures, File(home, "work"))
    try {
      val boot = session.start()
      if (!boot.ok) return boot.facts()
      shape.edited.forEach { (name, text) -> File(fixtures, name).writeText(text) }
      return session.reload().facts()
    } finally {
      session.dispose()
    }
  }

  public companion object {
    public const val LEG: String = "desktop"

    /** Composition half only: the fast path never constructs a `ClassTable`. */
    public val RUNS: Set<PipelineHalf> = setOf(PipelineHalf.COMPOSITION)

    /** One line, for the artifact's disclosure block. */
    public const val INSTALL_PATH: String =
      "in-process fast path — a real K2 compile (Compose + hotswan plugins, production order), the generated " +
        "delta entry installed through `HotSwanBlocks.installNative` into a live headless Compose " +
        "composition, then the product's own forced recomposition. NO `ClassTable`, no socket, no server."
  }
}
