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
package com.skydoves.compose.hotswan.reload

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import kotlinx.cinterop.toKString
import platform.posix.mkdir

/**
 * The iOS leg's half of the parity contract, mirrored by hand from `:testbench`'s
 * `com.skydoves.compose.hotswan.testbench.parity.Parity.kt`.
 *
 * It is a mirror and not a dependency because it cannot be anything else: `hotswan-ios` is a separate
 * Gradle build with its own wrapper and its own root project name, reachable from the main build only
 * through mavenLocal, and this leg is Kotlin/Native, so no module can be on both classpaths. What crosses
 * is the file format alone. [LegReport.render] therefore reproduces `LegReport.render()` byte for byte,
 * [ShapeOutcome.toLine] reproduces `ShapeOutcome.toLine()`, and `ShapeOutcome.parse` on the JVM side pins
 * the two together.
 */
enum class Verdict {
    /** Installed, and the composition afterwards is the one a from-scratch boot of the edit produces. */
    APPLIED,

    /** The leg declined the delta. Nothing was installed; on a product this costs a full leg, not a defect. */
    REFUSED,

    /** Installed and reported success, and the composition afterwards is not the edit. */
    WRONG,

    /** The cycle could not be run at all. Never a verdict about the product. */
    ERROR,

    /** This leg did not report on this shape. A hole in the matrix, printed as one. */
    ABSENT,
}

/** One leg's verdict on one shape, plus the evidence for it. */
class ShapeOutcome(
    val shapeId: String,
    val verdict: Verdict,
    val detail: String = "",
    val millis: Long = 0,
) {

    /**
     * One TSV record, byte-identical to the JVM `ShapeOutcome.toLine()`. The sentinel is U+2424 SYMBOL
     * FOR NEWLINE, the literal character the JVM side writes and its parser maps back; escaping newlines
     * keeps a multi-line diff on one tab-separated record. U+240A SYMBOL FOR LINE FEED looks the same in a
     * diff and would make every multi-line detail unparseable on the other side, so check the codepoint.
     */
    fun toLine(): String = listOf(
        shapeId,
        verdict.name,
        millis.toString(),
        detail.replace('\t', ' ').replace('\n', '␤'),
    ).joinToString("\t")

    override fun toString(): String =
        "$shapeId=${verdict.name}" + if (detail.isBlank()) "" else " ($detail)"
}

/**
 * Everything this leg reported, as a file: the wire between a leg and the JVM `ParityMatrix`.
 *
 * The row set is the corpus, not what the leg happened to produce: [ParityLeg.SHAPE_IDS] is written out in
 * full and a shape this leg did not attempt is an explicit [Verdict.ABSENT] line with its reason. A leg that
 * shortened the table instead would make a hole indistinguishable from a shape the corpus does not contain.
 */
class LegReport(val leg: String, val outcomes: List<ShapeOutcome>) {

    fun render(): String = buildString {
        append("# hotswan parity leg report\n")
        append("leg\t").append(leg).append('\n')
        for (o in outcomes) append(o.toLine()).append('\n')
    }

    companion object {
        const val FILE_NAME: String = "parity-leg.tsv"
    }
}

/**
 * The line-oriented tree diff the `WRONG` detail carries: the Kotlin/Native port of `:testbench`'s
 * `TreeDiff`.
 *
 * The simplest thing that still names the first divergence: the trees a leg compares are a handful of
 * lines, and a real LCS would add a second implementation to be wrong in. `-` is what a from-scratch boot
 * of the edit shows, `+` is what the reload left.
 */
object TreeDiff {

    fun unified(truth: String, actual: String): String {
        val a = truth.lines()
        val b = actual.lines()
        return buildString {
            for (i in 0 until maxOf(a.size, b.size)) {
                val l = a.getOrNull(i)
                val r = b.getOrNull(i)
                when {
                    l == r -> append("  ").append(l).append('\n')
                    else -> {
                        if (l != null) append("- ").append(l).append('\n')
                        if (r != null) append("+ ").append(r).append('\n')
                    }
                }
            }
        }.trimEnd('\n')
    }
}

/**
 * The leg-neutral facts one reload cycle produced: the Kotlin/Native mirror of the JVM `CycleFacts`,
 * carrying only what [Classify] reads so a disagreement between two legs is a disagreement about the product.
 */
class CycleFacts(
    val ok: Boolean,
    val installed: Int,
    val requested: Int,
    val treeAfter: String,
    val refusals: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)

/**
 * The one function that turns a cycle into a matrix cell. The branch order is copied from the JVM
 * `Classify.of` and is the whole design:
 *
 *  1. `ok == false` ⇒ [Verdict.ERROR]: a cycle that could not run says nothing about a leg.
 *  2. nothing installed ⇒ [Verdict.REFUSED], checked before the tree. This matters on this leg too: a
 *     rejected `HotSwanBlocks.install` keeps the compiled baseline, so for a shape whose edit the base
 *     already renders the tree afterwards would equal the ground truth and a tree-first grader would score
 *     every refusal `applied`.
 *  3. the tree differs from a from-scratch boot of the edit ⇒ [Verdict.WRONG].
 *  4. otherwise [Verdict.APPLIED].
 *
 * The JVM version has a fifth branch (`replacedStates` ⇒ WRONG) which this leg does not reproduce because
 * it has no equivalent instrument (the desktop leg reads its own `ReloadSession`'s state fingerprints). So
 * an iOS `applied` means "the tree is the edit", not "and no snapshot state was replaced".
 */
object Classify {

    fun of(shapeId: String, truthTree: String, facts: CycleFacts, millis: Long): ShapeOutcome {
        if (!facts.ok) {
            return ShapeOutcome(
                shapeId,
                Verdict.ERROR,
                "the cycle did not complete: " +
                    facts.errors.take(2).joinToString(" | ").ifBlank { "(no detail)" },
                millis,
            )
        }
        if (facts.installed == 0) {
            val why = facts.refusals.firstOrNull()
                ?: "the delta installed ${facts.installed}/${facts.requested} blocks"
            return ShapeOutcome(shapeId, Verdict.REFUSED, why, millis)
        }
        if (facts.treeAfter != truthTree) {
            return ShapeOutcome(
                shapeId,
                Verdict.WRONG,
                "installed ${facts.installed}/${facts.requested} and reported success, but the " +
                    "composition is not the edit. `-` = what a from-scratch boot of the edit shows, " +
                    "`+` = what the reload left:\n" + TreeDiff.unified(truthTree, facts.treeAfter),
                millis,
            )
        }
        return ShapeOutcome(shapeId, Verdict.APPLIED, "", millis)
    }
}

/**
 * Writing the report from Kotlin/Native.
 *
 * `java.io` does not exist here, so the file goes out through `platform.posix`. The directory comes from
 * the `HOTSWAN_PARITY_OUT` environment variable, which `interpreter-testbed/build.gradle.kts` sets on the
 * `macosArm64Test`/`iosSimulatorArm64Test` tasks; an env var rather than a hardcoded path because a
 * Kotlin/Native test binary's working directory is not something the test may assume.
 *
 * A missing env var is not a failure. The suite must stay runnable from anywhere (a bare `./gradlew
 * build`, an IDE run, another task wiring); the leg then still measures everything and prints the report
 * to stdout, and only the file is skipped. Failing here would turn the whole suite red for a reason that
 * has nothing to do with the product.
 */
@OptIn(ExperimentalForeignApi::class)
object ParityReportWriter {

    const val OUT_DIR_ENV: String = "HOTSWAN_PARITY_OUT"

    /** The directory the report was written to, or null when [OUT_DIR_ENV] was unset / the write failed. */
    fun write(report: LegReport): String? {
        val dir = getenv(OUT_DIR_ENV)?.toKString() ?: return null
        if (dir.isBlank()) return null
        mkdirs(dir)
        val path = "$dir/${LegReport.FILE_NAME}"
        val handle = fopen(path, "w") ?: return null
        return try {
            if (fputs(report.render(), handle) < 0) null else path
        } finally {
            fclose(handle)
        }
    }

    /** `mkdir -p`, POSIX-style: every missing component, ignoring EEXIST (mkdir's own return says so). */
    private fun mkdirs(dir: String) {
        val parts = dir.trim('/').split('/').filter { it.isNotEmpty() }
        var sofar = if (dir.startsWith("/")) "" else "."
        for (p in parts) {
            sofar = "$sofar/$p"
            mkdir(sofar, MKDIR_MODE.convert())
        }
    }

    /** `0755`: the mode a build directory is normally created with. */
    private const val MKDIR_MODE: Int = 493
}
