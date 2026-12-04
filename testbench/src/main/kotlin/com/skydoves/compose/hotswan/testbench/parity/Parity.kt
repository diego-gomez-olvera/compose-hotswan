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

/**
 * One cell of the parity matrix. [REFUSED] (declined, costs a full reload) and [WRONG] (accepted and rendered something
 * else) must never be conflated; [ERROR] and [ABSENT] are bookkeeping, so an unrun cell never reads as a pass.
 */
public enum class Verdict {
  /** Installed, and the composition afterwards is the one a from-scratch boot of the edit produces. */
  APPLIED,

  /** The leg declined the delta. Nothing was installed; in the product this costs a full reload, not a defect. */
  REFUSED,

  /** Installed and reported success, but the composition afterwards is not the edit. */
  WRONG,

  /**
   * The leg's install path omits a product phase this edit needs, so it cannot judge the product. A false WRONG costs as
   * much as a false green.
   */
  UNCOVERED,

  /** The cycle could not be run at all (a compile failure, a throw). Never a verdict about the product. */
  ERROR,

  /** This leg did not report on this shape. A hole in the matrix, printed as one. */
  ABSENT,
  ;

  public val symbol: String
    get() = when (this) {
      APPLIED -> "applied"
      REFUSED -> "refused"
      WRONG -> "WRONG"
      UNCOVERED -> "uncovered"
      ERROR -> "error"
      ABSENT -> "—"
    }
}

/** One leg's verdict on one shape; [detail] says why, and is never blank for a non-applied verdict. */
public class ShapeOutcome(
  public val shapeId: String,
  public val verdict: Verdict,
  public val detail: String = "",
  public val millis: Long = 0,
) {

  /** One TSV record: the wire format between a leg and [ParityMatrix] (see [LegReport]). */
  public fun toLine(): String = listOf(
    shapeId,
    verdict.name,
    millis.toString(),
    detail.replace('\t', ' ').replace('\n', '␤'),
  ).joinToString("\t")

  override fun toString(): String = "$shapeId=${verdict.symbol}${if (detail.isBlank()) "" else " ($detail)"}"

  public companion object {
    public fun parse(line: String): ShapeOutcome? {
      val parts = line.split('\t')
      if (parts.size < 4) return null
      val verdict = Verdict.entries.firstOrNull { it.name == parts[1] } ?: return null
      return ShapeOutcome(parts[0], verdict, parts[3].replace('␤', '\n'), parts[2].toLongOrNull() ?: 0)
    }
  }
}

/**
 * One leg's report as a file: the legs run in different processes and builds (`hotswan-ios` is separate), so each writes
 * one and [ParityMatrix] merges whichever exist. A missing leg is [Verdict.ABSENT] everywhere.
 */
public class LegReport(
  public val leg: String,
  public val outcomes: List<ShapeOutcome>,
) {

  public fun byShape(): Map<String, ShapeOutcome> = outcomes.associateBy { it.shapeId }

  public fun render(): String = buildString {
    append("# hotswan parity leg report\n")
    append("leg\t").append(leg).append('\n')
    for (o in outcomes) append(o.toLine()).append('\n')
  }

  public companion object {
    public const val FILE_NAME: String = "parity-leg.tsv"

    /** A malformed file is an error, never an empty report that would read as "not wired up yet". */
    public fun parse(text: String): LegReport {
      val lines = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
      val legLine = lines.firstOrNull { it.startsWith("leg\t") }
        ?: throw IllegalArgumentException("not a leg report: no `leg\\t<name>` line in:\n$text")
      val leg = legLine.removePrefix("leg\t").trim()
      require(leg.isNotBlank()) { "leg report has a blank leg name" }
      val outcomes = lines.filterNot { it.startsWith("leg\t") }.map {
        ShapeOutcome.parse(it) ?: throw IllegalArgumentException("unparseable outcome line: `$it`")
      }
      return LegReport(leg, outcomes)
    }
  }
}

/** The `shape x leg` matrix. Rows come from the corpus, so a skipped shape leaves a hole rather than a shorter table. */
public class ParityMatrix(
  public val shapes: List<String>,
  public val legs: List<LegReport>,
) {

  public fun cell(shape: String, leg: String): ShapeOutcome =
    legs.firstOrNull { it.leg == leg }?.byShape()?.get(shape)
      ?: ShapeOutcome(shape, Verdict.ABSENT, "not reported by $leg")

  /** Every `shape x leg` pair whose verdict is [Verdict.WRONG]: the reason the table exists. */
  public fun wrongCells(): List<Pair<String, ShapeOutcome>> = shapes.flatMap { shape ->
    legs.mapNotNull { leg ->
      val c = cell(shape, leg.leg)
      if (c.verdict == Verdict.WRONG) leg.leg to c else null
    }
  }

  /** Shapes where the legs do not agree. */
  public fun divergences(): List<String> = shapes.filter { shape ->
    val present = legs.map { cell(shape, it.leg).verdict }.filter { it != Verdict.ABSENT }
    present.distinct().size > 1
  }

  /** What each leg runs and omits, owned by the generator and always rendered into the artifact. */
  public var disclosure: Map<String, String> = emptyMap()

  public fun renderMarkdown(title: String = "HotSwan leg parity"): String = buildString {
    append("# ").append(title).append("\n\n")
    append("Generated by `:testbench`. ")
    append("**Do not hand-edit** — re-run the legs.\n\n")
    // The disclosure comes first: a reader acts on cells, so the artifact itself must say what each leg cannot see.
    append("> ## ⚠ Read this before acting on a cell\n>\n")
    append("> **Hotswan's reload pipeline has two halves, and NO host in this testbench runs both.**\n>\n")
    append("> ```\n")
    append("> composition half   executes the reloaded code, a tree comes out\n")
    append("> ClassTable half    computes the ComposableKeyDelta, arms the\n")
    append(">                    interpreter: hotReloadCacheReinit / CacheRestore /\n")
    append(">                    SkipCacheRestore, SlotPreservation, SlotTableWriteBack\n")
    append("> ```\n>\n")
    append("> Every leg below runs the **composition half only**. So a shape whose correct handling ")
    append("lives in the `ClassTable` half is graded `uncovered`, never `applied` and never `WRONG` — ")
    append("the leg is told what the shipped server armed for that edit (measured by pushing it through ")
    append("the real pusher into a real `HotSwanV2Server`) and refuses to publish a verdict it cannot ")
    append("defend. `wrong` therefore means *accepted, incorrect, and the product has no phase this leg ")
    append("skipped*.\n>\n")
    if (disclosure.isNotEmpty()) {
      append("> ### What each leg actually runs\n>\n")
      for ((leg, text) in disclosure) {
        append("> - **").append(leg).append("** — ").append(text).append("\n")
      }
      append(">\n")
    }
    append("> This table is a CONFORMANCE net, not a coverage number. It cannot see ART DEX ")
    append("verification, the JNI agent, Kotlin/Native `dlopen`, frame timing, Skia, or latency ")
    append("— nor, per the above, its own product's `ClassTable` half.\n\n")
    append("| shape |")
    for (l in legs) append(' ').append(l.leg).append(" |")
    append('\n').append("|---|")
    for (unused in legs) append("---|")
    append('\n')
    for (shape in shapes) {
      append("| `").append(shape).append("` |")
      for (l in legs) append(' ').append(cell(shape, l.leg).verdict.symbol).append(" |")
      append('\n')
    }
    append('\n')
    val wrong = wrongCells()
    append("## `WRONG` cells — accepted and incorrect (").append(wrong.size).append(")\n\n")
    if (wrong.isEmpty()) {
      append("None in this run.\n")
    } else {
      // The full evidence (both trees), not just the summary line every WRONG cell shares.
      for ((leg, o) in wrong) {
        append("- **").append(leg).append(" / `").append(o.shapeId).append("`**\n\n")
        append("  ```\n")
        for (line in o.detail.lines()) append("  ").append(line).append('\n')
        append("  ```\n\n")
      }
    }
    val uncovered = shapes.flatMap { shape ->
      legs.mapNotNull { l -> cell(shape, l.leg).takeIf { it.verdict == Verdict.UNCOVERED }?.let { l.leg to it } }
    }
    append("\n## `uncovered` cells — a phase this leg does not run decides the answer (")
      .append(uncovered.size).append(")\n\n")
    if (uncovered.isEmpty()) {
      append("None in this run.\n")
    } else {
      for ((leg, o) in uncovered) {
        append("- **").append(leg).append(" / `").append(o.shapeId).append("`**\n\n")
        append("  ```\n")
        for (line in o.detail.lines()) append("  ").append(line).append('\n')
        append("  ```\n\n")
      }
    }
    append("\n## Legs that disagree (").append(divergences().size).append(")\n\n")
    if (divergences().isEmpty()) {
      append("None in this run.\n")
    } else {
      for (shape in divergences()) {
        append("- `").append(shape).append("` — ")
        append(legs.joinToString(", ") { it.leg + "=" + cell(shape, it.leg).verdict.symbol })
        append('\n')
      }
    }
    append("\n## Detail\n\n")
    for (l in legs) {
      append("### ").append(l.leg).append("\n\n")
      for (shape in shapes) {
        val c = cell(shape, l.leg)
        append("- `").append(shape).append("` → **").append(c.verdict.symbol).append("**")
        if (c.detail.isNotBlank()) append(" — ").append(c.detail.lineSequence().first())
        append('\n')
      }
      append('\n')
    }
  }
}
