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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The generic refusal must say how much it cut and what the mix is made of.**
 *
 * Cutting the generic sentence silently at six names hides how much was refused, and a set change (adds and
 * removals) filed under it reads as a coverage gap. The head stays byte-for-byte (every reader keys on it); what
 * follows it discloses the cut and counts each class the gate already split out.
 */
class FastGateRefusalMixTest {

  private val head = "edit not instant-reloadable yet: "

  @Test fun `a cut list says how much it cut, in the gate's order`() {
    val offending = listOf("a.Add1", "a.Add2", "a.Gone1", "a.M1()", "a.M2()", "a.M3()", "a.M4()", "a.M5()")
    val gate = FastReloadGate(
      false,
      offending,
      added = listOf("a.Add1", "a.Add2"),
      removed = listOf("a.Gone1"),
      notCovered = listOf("a.M1()", "a.M2()", "a.M3()", "a.M4()", "a.M5()"),
    )
    assertEquals(
      head + "[a.Add1, a.Add2, a.Gone1, a.M1(), a.M2(), a.M3()] (+2 more) " +
        "(mixed: 2 added, 1 removed, 5 not expressible by the producer)",
      fastGateRefusalReason(gate),
    )
  }

  @Test fun `the anchor-swap shape names its set change instead of reading as coverage`() {
    val gate = FastReloadGate(
      false,
      listOf("s.SkyColors", "s.StarfieldDivider()", "s.ScheduleScreenContent()"),
      added = listOf("s.SkyColors"),
      removed = listOf("s.StarfieldDivider()"),
      notCovered = listOf("s.ScheduleScreenContent()"),
    )
    val reason = fastGateRefusalReason(gate)
    assertTrue(reason, reason.startsWith(head))
    assertTrue(reason, reason.contains("1 added"))
    assertTrue(reason, reason.contains("1 removed"))
  }

  @Test fun `a list at or under the limit is not marked as cut`() {
    val reason = fastGateRefusalReason(
      FastReloadGate(false, listOf("a.M1()", "a.M2()"), notCovered = listOf("a.M1()"), noAdapterSite = listOf("a.M2()")),
    )
    assertEquals(
      head + "[a.M1(), a.M2()] (mixed: 1 not expressible by the producer, 1 with no adapter site)",
      reason,
    )
    assertFalse(reason, reason.contains("more)"))
  }

  @Test fun `a gate that split nothing out gets no invented composition`() {
    assertEquals(head + "[demo.helper()]", fastGateRefusalReason(FastReloadGate(false, listOf("demo.helper()"))))
  }

  @Test fun `CONTROL - the single-reason sentences do not move`() {
    // A change that asserts a change must also assert what must not change: every arm above the generic
    // one keeps its exact text.
    val onlyAdded = FastReloadGate(false, listOf("a.New()"), added = listOf("a.New()"))
    assertEquals(
      "the running app has no reloadable site for this declaration — it is newly added, or the app was " +
        "built from different sources; the instant path installs over existing sites, so the full " +
        "reload will: [a.New()]",
      fastGateRefusalReason(onlyAdded),
    )
    val onlyNotCovered = FastReloadGate(false, listOf("a.B()"), notCovered = listOf("a.B()"))
    assertEquals(
      "the op-stream producer could not express this body, so the instant path has nothing to carry — " +
        "the full reload will: [a.B()]",
      fastGateRefusalReason(onlyNotCovered),
    )
  }

  @Test fun `namedInGateOrder keeps insertion order and never sorts`() {
    assertEquals("[z, a]", namedInGateOrder(listOf("z", "a")))
    assertEquals("[z, a] (+1 more)", namedInGateOrder(listOf("z", "a", "m"), limit = 2))
  }
}
