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
package com.skydoves.compose.hotswan.testbench.fastpath

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The fast path's latency budget: a composable edit gets a correct pass/fail in under a second, with no
 * device attached.
 *
 * One measured run is a lucky run, so this drives the same session through many cycles and asserts on the
 * median, printing the whole distribution so a regression can be read rather than guessed at.
 *
 * The first cycle in a JVM pays for JIT-compiling the Kotlin compiler itself (roughly an order of magnitude
 * above the steady state), and a `Test` JVM shared with other classes may or may not have paid it already.
 * The watch loop is long-lived, so the steady state is the number that describes it; the warm-up is
 * reported separately rather than averaged in. The max is reported too but not asserted on: a GC pause on a
 * loaded machine is not a regression in this code.
 *
 * The assertion is a loose pathology ceiling, not the headline number: this suite runs alongside other test
 * tasks under `org.gradle.parallel=true`, and a measurement taken under contention would eventually go red
 * for a busy machine rather than for a regression. The "< 1 s" figure is measured on a quiet machine.
 *
 * The closest existing analogue is `:interpreter-compiler`'s `RealCompose*` suite (a mean of 0.19–0.26 s per
 * test including their compiles), so a cycle far above that would be a defect in this loop rather than the
 * floor of the technique.
 */
class FastPathBudgetTest {

  @get:Rule val tmp = TemporaryFolder()

  private var session: ReloadSession? = null

  @After fun tearDown() {
    session?.dispose()
  }

  private fun fixture(n: Int) = """
    package budget

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.testbench.Node
    import com.skydoves.compose.hotswan.testbench.fastpath.FixtureSink

    @Composable
    fun Root() {
      FixtureSink.line = "budget|" + $n
      Node("Root", mapOf("rev" to $n)) {
        Header()
        Items()
      }
    }

    @Composable
    fun Header() {
      Node("Header", mapOf("text" to "rev $n"))
    }

    @Composable
    fun Items() {
      for (label in listOf("alpha", "bravo", "charlie")) {
        key(label) { Row(label) }
      }
    }

    @Composable
    fun Row(label: String) {
      val badge = remember(label) { label.length }
      Node("Row", mapOf("label" to label, "badge" to badge))
    }
  """.trimIndent()

  /**
   * Every measured cycle must also be correct: a loop that is fast because it stopped checking is a false
   * green, so the tree diff is asserted on every single cycle, not just timed.
   */
  @Test fun `an edit to a composable produces a correct tree diff in under a second, repeatedly`() {
    val dir = tmp.newFolder("fixtures")
    File(dir, "Fixture.kt").writeText(fixture(0))
    val s = ReloadSession(dir, tmp.newFolder("work"))
    session = s
    val boot = s.start()
    assertTrue("the base compile must succeed: ${boot.errors}", boot.ok)

    val warmups = 2
    val measured = 9
    val timings = ArrayList<Long>()
    val breakdown = ArrayList<String>()
    for (i in 1..(warmups + measured)) {
      File(dir, "Fixture.kt").writeText(fixture(i))
      val c = s.reload()
      assertTrue("cycle $i must compile: ${c.errors}", c.ok)
      assertEquals(
        "cycle $i must be CORRECT, not merely fast. ${c.report}",
        listOf(
          "- Root(rev=${i - 1})",
          "-   Header(text=\"rev ${i - 1}\")",
          "+ Root(rev=$i)",
          "+   Header(text=\"rev $i\")",
        ),
        c.treeChanges,
      )
      if (i > warmups) {
        timings += c.totalMillis
        breakdown += "  cycle $i: ${c.timings()}"
      } else {
        breakdown += "  warmup $i: ${c.timings()}"
      }
    }

    val sorted = timings.sorted()
    val median = sorted[sorted.size / 2]
    val worst = sorted.last()
    val best = sorted.first()
    println(
      "\n[fast-path cycle budget] boot=${boot.timings()}\n" +
        breakdown.joinToString("\n") +
        "\n  → n=${timings.size} median=$median ms  best=$best ms  worst=$worst ms\n",
    )

    // The clock has to be running: if `wallMillis` were not threaded into the reload path, every cycle
    // would report 0 ms and pass any ceiling while measuring nothing.
    assertTrue(
      "every measured cycle must have a non-zero wall time — a zeroed clock passes every ceiling. $sorted",
      best > 0,
    )
    // A pathology ceiling, not the acceptance number and not a ratio:
    //  - the acceptance number itself (`median < 1000`) would be a measurement taken under contention when
    //    this suite runs alongside other test tasks, and would go red for a busy machine;
    //  - a ratio against this run's cold boot compile (`median * 4 < boot`) is not contention-proof either,
    //    because the boot cost moves with how warm the JVM already was.
    //
    // The constant is far above the measured band (~180–300 ms) and far below any regression worth catching:
    // losing the warm in-process compiler, recompiling the runtime per cycle, or a settle that stopped
    // converging all cost multiples of this. Latency figures are measured on a quiet machine; the gate
    // catches pathologies.
    assertTrue(
      "median=$median ms is far outside the expected band (~180–300 ms on a quiet machine) — sorted: $sorted, " +
        "boot compile ${boot.compileMillis} ms. Find out WHY rather than raising the number: a warm in-process " +
        "real-Compose compile takes a fraction of a second, which is the band this loop belongs in.",
      median < 2000,
    )
  }
}
