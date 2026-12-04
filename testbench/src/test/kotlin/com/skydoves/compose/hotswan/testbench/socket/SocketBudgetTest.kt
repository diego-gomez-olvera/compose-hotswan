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
package com.skydoves.compose.hotswan.testbench.socket

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The socket flavour's cost, as a number.
 *
 * The socket flavour is slower than the in-process fast path but covers transport, framing, the
 * accept/refuse gate and port negotiation. This drives the same session through many socket cycles and
 * reports the median split into the compile (the part both flavours share) and the round trip (the part
 * the socket adds).
 *
 * Every measured cycle is asserted correct (the interpreter must be running the body that arrived over
 * the wire), for the same reason `FastPathBudgetTest` asserts its tree diff on every cycle: a loop that
 * is fast because it stopped checking is the failure a budget must not hide.
 *
 * The ceiling assertion is a pathology ceiling, not the headline number, as in `FastPathBudgetTest`:
 * this suite can run alongside other test tasks under `org.gradle.parallel=true`, so a tight wall-clock
 * assertion would be a measurement taken under contention and would eventually go red for a busy
 * machine rather than for a regression.
 */
class SocketBudgetTest {

  @get:Rule val tmp = TemporaryFolder()

  private var session: SocketReloadSession? = null

  @After fun tearDown() {
    session?.close()
  }

  private fun fixture(n: Int) = """
    package budget

    fun greeting(): String = "rev $n"

    fun badge(): Int = $n
  """.trimIndent()

  @Test fun `a socket cycle costs the compile plus a round trip, repeatedly`() {
    val dir = tmp.newFolder("fixtures")
    File(dir, "Fixture.kt").writeText(fixture(0))
    val s = SocketReloadSession(dir, tmp.newFolder("work"))
    session = s
    val boot = s.start()
    assertTrue("the base compile must succeed: ${boot.errors}", boot.ok)
    assertNotNull("the server must have bound, or every cycle below measures a connect failure", s.boundPort)

    val warmups = 2
    val measured = 9
    val cycles = ArrayList<Long>()
    val pushes = ArrayList<Long>()
    val pushMicros = ArrayList<Long>()
    val compiles = ArrayList<Long>()
    val breakdown = ArrayList<String>()
    for (i in 1..(warmups + measured)) {
      File(dir, "Fixture.kt").writeText(fixture(i))
      val c = s.reload()
      assertEquals("cycle $i must be accepted: $c", Verdict.OK, c.verdict)
      assertEquals(
        "cycle $i must be CORRECT, not merely fast — the interpreter has to be running the body that " +
          "arrived over the socket. $c",
        "rev $i",
        s.dispatch("budget/FixtureKt", "greeting()Ljava/lang/String;"),
      )
      if (i > warmups) {
        cycles += c.wallMillis
        pushes += c.pushMillis
        pushMicros += c.pushMicros
        compiles += c.compileMillis
        breakdown += "  cycle $i: ${c.timings()}"
      } else {
        breakdown += "  warmup $i: ${c.timings()}"
      }
    }

    val median = { xs: List<Long> -> xs.sorted()[xs.size / 2] }
    val cycleMedian = median(cycles)
    val pushMedian = median(pushes)
    val compileMedian = median(compiles)
    println(
      "\n[socket cycle budget] boot=${boot.timings()}\n" +
        breakdown.joinToString("\n") +
        "\n  → n=${cycles.size} median=$cycleMedian ms  best=${cycles.min()} ms  worst=${cycles.max()} ms" +
        "\n  → of which compile=$compileMedian ms (shared with the fast path) and round trip=$pushMedian ms " +
        "(what the socket adds)" +
        "\n  → Compare with the fast-path cycle budget: the " +
        "round-trip column is the only directly comparable number — the two flavours compile different " +
        "fixtures.\n",
    )

    // The clock has to be running on both components. A zeroed `wallMillis` would pass every ceiling,
    // and a `pushMillis` that never left zero would hide the entire round trip inside the compile's
    // number and make the comparison this test publishes a fiction.
    assertTrue("every measured cycle must have a non-zero wall time: $cycles", cycles.min() > 0)
    // The round trip is checked in microseconds: it is about 1 ms, so a millisecond figure sits on the
    // truncation boundary and a healthy, fast round trip can read as 0. The guard's purpose is "the
    // clock is running", which `pushMicros` measures at a resolution the round trip cannot outrun.
    assertTrue(
      "every measured ROUND TRIP must have a non-zero wall time: ${pushMicros}us (millis: $pushes)",
      pushMicros.min() > 0,
    )
    assertTrue(
      "the round trip must be part of the cycle it is reported inside: cycles=$cycles pushes=$pushes",
      cycles.indices.all { pushes[it] <= cycles[it] },
    )

    // A pathology ceiling (see the class KDoc). The round trip is a localhost request/response of a few
    // KB with Nagle disabled on both ends, so it lives in single-digit milliseconds; a socket cycle that
    // costs multiples of a fast-path one means the transport, not the compiler, has regressed.
    assertTrue(
      "the round trip alone is $pushMedian ms — a localhost push of a few KB should be single-digit. " +
        "pushes=$pushes. Find out WHY rather than raising the number.",
      pushMedian < 500,
    )
    assertTrue(
      "median=$cycleMedian ms is far outside the band a compile plus a localhost round trip belongs in. " +
        "cycles=$cycles compile median=$compileMedian ms round-trip median=$pushMedian ms.",
      cycleMedian < 2000,
    )
  }
}
