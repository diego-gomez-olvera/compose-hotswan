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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.mutableStateOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [HotSwanStateDiagnostics], the "why did my UI state reset?" detector.
 *
 * The fixtures reproduce the saved-state shapes a warm-restart reload leaves behind:
 *  - [driftFromSignatureChange]: adding a parameter to `SpeakersScreen` moved its function-level
 *    group key (`-1v5t63nlsbq7q` to `1v5t63q8xwkut`), and the grid scroll came back `[0, 0]` instead
 *    of `[14, 328]`.
 *  - [driftFromOrdinaryBodyEdit]: one ordinary edit inside `ScheduleScreenContent`'s body orphaned
 *    three of `ScheduleScreen`'s six nested slots (`-3o5498dymtk2` to `-3o5498dymr6q`, …).
 */
class HotSwanStateDiagnosticsTest {

  /** Wrap a nested registry-save map the way a `SaveableStateHolder` provider slot carries it. */
  private fun holder(vararg dest: Pair<String, Map<String, List<Any?>>>): List<Any?> =
    listOf(mapOf(*dest))

  @Test
  fun noDriftWhenNothingChanged() {
    val tree = mapOf("a" to listOf(1, "x"), "b" to listOf(true))
    assertTrue(HotSwanStateDiagnostics.detectDrift(tree, tree).isEmpty())
  }

  @Test
  fun noDriftWhenThereIsNoRestoredTree() {
    assertTrue(HotSwanStateDiagnostics.detectDrift(null, mapOf("a" to listOf(1))).isEmpty())
    assertTrue(HotSwanStateDiagnostics.detectDrift(emptyMap(), mapOf("a" to listOf(1))).isEmpty())
  }

  @Test
  fun driftFromSignatureChange() {
    // SpeakersScreen's single multi-provider slot is [enum(dropped), state(String), [i,i]].
    val old = listOf<Any?>(null, mutableStateOf(""), listOf(14, 328))
    val new = listOf<Any?>(null, mutableStateOf(""), listOf(0, 0))
    val restored = mapOf(
      "root" to holder("SpeakersScreen" to mapOf("-1v5t63nlsbq7q" to old)),
    )
    val current = mapOf(
      "root" to holder(
        "SpeakersScreen" to mapOf(
          "-1v5t63nlsbq7q" to old, // orphan: unchanged, never consumed
          "1v5t63q8xwkut" to new, // the fresh key that replaced it (scroll reset)
        ),
      ),
    )
    val pairs = HotSwanStateDiagnostics.detectDrift(restored, current)
    assertEquals(1, pairs.size, "expected exactly one drift pair, got $pairs")
    assertEquals("-1v5t63nlsbq7q", pairs[0].orphanKey)
    assertEquals("1v5t63q8xwkut", pairs[0].replacementKey)
    assertEquals("<root>/root/SpeakersScreen", pairs[0].scope)
    val text = assertNotNull(HotSwanStateDiagnostics.describe(pairs))
    assertTrue("positional-key drift" in text, text)
  }

  @Test
  fun driftFromOrdinaryBodyEdit() {
    // One body edit in ScheduleScreenContent orphaned three of six nested slots.
    val days = listOf<Any?>(listOf("May 20", "May 21", "May 22"))
    val flag = listOf<Any?>(mutableStateOf(false))
    val restored = mapOf(
      "root" to holder(
        "ScheduleScreen" to mapOf(
          "-3o5498dymtk2" to days,
          "1gljtcnm1hqqf" to flag,
          "-mslt2uypc773" to listOf<Any?>(mutableStateOf(false), listOf(4, 364)),
        ),
      ),
    )
    val current = mapOf(
      "root" to holder(
        "ScheduleScreen" to mapOf(
          "-3o5498dymtk2" to days, // orphan
          "1gljtcnm1hqqf" to flag, // orphan
          "-mslt2uypc773" to listOf<Any?>(mutableStateOf(false), listOf(4, 364)), // survived (stable key)
          "-3o5498dymr6q" to days, // replacement
          "1gljpgcix59xz" to flag, // replacement
        ),
      ),
    )
    val pairs = HotSwanStateDiagnostics.detectDrift(restored, current)
    assertEquals(2, pairs.size, "expected two drift pairs, got $pairs")
    assertEquals(
      setOf("-3o5498dymtk2" to "-3o5498dymr6q", "1gljtcnm1hqqf" to "1gljpgcix59xz"),
      pairs.map { it.orphanKey to it.replacementKey }.toSet(),
    )
    // The stable-key slot must not be reported: it was genuinely restored.
    assertTrue(pairs.none { it.orphanKey == "-mslt2uypc773" })
  }

  @Test
  fun addingADifferentlyShapedSaveableIsNotDrift() {
    // A user edit that adds a `rememberSaveable` of a different shape must not be mistaken for drift:
    // a false positive here would (if it ever drove eviction) delete live state.
    val restored = mapOf("k" to listOf<Any?>(mutableStateOf("hello"), listOf(3, 9)))
    val current = mapOf(
      "k" to listOf<Any?>(mutableStateOf("hello"), listOf(3, 9)),
      "newKey" to listOf<Any?>(true),
    )
    assertTrue(HotSwanStateDiagnostics.detectDrift(restored, current).isEmpty())
  }

  @Test
  fun aChangedOrphanIsNotReported() {
    // If the "orphan" value changed, the slot is live (it was consumed and the user edited it), so it
    // must not be paired with anything.
    val restored = mapOf("k" to listOf<Any?>(listOf(4, 364)))
    val current = mapOf(
      "k" to listOf<Any?>(listOf(9, 12)), // changed ⇒ live
      "k2" to listOf<Any?>(listOf(0, 0)),
    )
    assertTrue(HotSwanStateDiagnostics.detectDrift(restored, current).isEmpty())
  }

  @Test
  fun eachReplacementIsUsedAtMostOnce() {
    val v = listOf<Any?>(listOf(1, 2))
    val restored = mapOf("a" to v, "b" to v)
    val current = mapOf("a" to v, "b" to v, "c" to listOf<Any?>(listOf(0, 0)))
    val pairs = HotSwanStateDiagnostics.detectDrift(restored, current)
    assertEquals(1, pairs.size, "one replacement can only account for one orphan, got $pairs")
  }

  @Test
  fun shapeIgnoresValuesButNotStructure() {
    assertEquals(
      HotSwanStateDiagnostics.shapeOf(listOf(14, 328)),
      HotSwanStateDiagnostics.shapeOf(listOf(0, 0)),
    )
    assertTrue(
      HotSwanStateDiagnostics.shapeOf(mutableStateOf("a")) != HotSwanStateDiagnostics.shapeOf("a"),
      "a MutableState<String> must not share a shape with a bare String",
    )
    assertTrue(
      HotSwanStateDiagnostics.shapeOf(listOf(1, 2)) != HotSwanStateDiagnostics.shapeOf(listOf(1, 2, 3)),
    )
  }

  @Test
  fun topLevelDriftIsDetectedToo() {
    val restored = mapOf("oldTop" to listOf<Any?>(mutableStateOf(1)))
    val current = mapOf(
      "oldTop" to listOf<Any?>(mutableStateOf(1)),
      "newTop" to listOf<Any?>(mutableStateOf(0)),
    )
    val pairs = HotSwanStateDiagnostics.detectDrift(restored, current)
    assertEquals(1, pairs.size)
    assertEquals("<root>", pairs[0].scope)
  }

  @Test
  fun describeIsNullWhenClean() {
    assertNull(HotSwanStateDiagnostics.describe(emptyList()))
  }

  // ── The unified "why did my state reset?" report ────────────────────────────────────────────────

  private fun drift() = listOf(
    HotSwanStateDiagnostics.DriftPair("<root>", "oldKey", "newKey", valueUnchanged = true),
  )

  @Test
  fun aHealthySessionReportsNothing() {
    assertNull(
      HotSwanStateDiagnostics.describeStateLoss(drift = emptyList(), dropSummary = null, saveFailure = null),
      "nothing was lost, so the save loop must stay silent — a diagnostic that speaks every tick is " +
        "how this project once produced 4426 log lines in 20 minutes",
    )
  }

  @Test
  fun causeFourAloneIsSILENT_andThatLimitIsDeliberate() {
    // The limit stated as behaviour. A `remember` the promoter refused emits no save code, so it
    // registers nothing: no drift pair, no codec drop, no save failure. Every argument is therefore
    // empty in exactly the situation PROMOTE_REPORT_HINT was written for, and the hint (which only rides
    // an existing report) never reaches the device log.
    //
    // This is intended: speaking anyway would warn on every reload without knowing whether anything was
    // refused, and would undo `aHealthySessionReportsNothing`. The developer-facing coverage is on the
    // build side: `RememberSaveablePromoter` names the count, the types and the fix in the IDE log.
    assertNull(
      HotSwanStateDiagnostics.describeStateLoss(
        drift = emptyList(),
        dropSummary = null,
        saveFailure = null,
        domainDetail = null,
      ),
      "cause (4) alone must stay silent here — the hint is a rider, and the build log is what covers it",
    )
  }

  @Test
  fun everyLiveCauseIsRenderedInOneReport() {
    val report = assertNotNull(
      HotSwanStateDiagnostics.describeStateLoss(
        drift = drift(),
        dropSummary = "List<Page>×2 … at 'navKey[0]' ×3",
        saveFailure = "periodic state save FAILED …",
      ),
    )
    assertTrue("positional-key drift" in report, "cause (1) missing from: $report")
    assertTrue("navKey[0]" in report, "cause (2) missing from: $report")
    assertTrue("save FAILED" in report, "cause (3) missing from: $report")
  }

  @Test
  fun theReportAlwaysNamesTheCauseThisProcessCannotSee() {
    // A plain `remember` the compiler refused to promote emits no save code, so it never registers and
    // can appear in neither the drop tally nor the drift report. A developer told only about drift and
    // drops would reasonably conclude those are the only ways state is lost, so every report says so and
    // points at the build log, whichever cause triggered it.
    for (report in listOf(
      HotSwanStateDiagnostics.describeStateLoss(drift(), dropSummary = null),
      HotSwanStateDiagnostics.describeStateLoss(emptyList(), dropSummary = "x"),
      HotSwanStateDiagnostics.describeStateLoss(emptyList(), null, saveFailure = "y"),
    )) {
      val text = assertNotNull(report)
      assertTrue(
        HotSwanStateDiagnostics.PROMOTE_REPORT_HINT in text,
        "every state-loss report must name the cause that is invisible from the device, got: $text",
      )
      assertTrue("BUILD log" in text, "…and point at where that cause IS listed, got: $text")
    }
  }

  // ── Save-failure tally (a throwing consumer `Saver`) ─────────────────────────────────────────────

  @Test
  fun aPersistentlyFailingSaveIsReportedOnceNotOncePerTick() {
    HotSwanStateDiagnostics.resetSaveFailureStats()
    assertNull(HotSwanStateDiagnostics.consumeFreshSaveFailure(), "a fresh world has no failures")

    // The save loop ticks ~3×/s and a throwing `Saver` throws on every one of them.
    repeat(50) { HotSwanStateDiagnostics.noteSaveFailure("performSave() threw IllegalStateException: boom") }
    val first = assertNotNull(
      HotSwanStateDiagnostics.consumeFreshSaveFailure(),
      "the first failure MUST be reported — silently swallowing it is the defect",
    )
    assertTrue("boom" in first, "the report must carry the cause, got: $first")
    assertNull(
      HotSwanStateDiagnostics.consumeFreshSaveFailure(),
      "…and the same failure repeating must NOT re-log; the latch polls the distinct-reason COUNT, " +
        "never the rendered summary (whose embedded tally grows every tick)",
    )

    HotSwanStateDiagnostics.noteSaveFailure("encode() threw ConcurrentModificationException: <no message>")
    assertNotNull(
      HotSwanStateDiagnostics.consumeFreshSaveFailure(),
      "a genuinely NEW kind of failure is worth another line",
    )
    val summary = assertNotNull(HotSwanStateDiagnostics.saveFailureSummary())
    assertTrue("×50" in summary, "the tally must keep counting the repeats, got: $summary")
    HotSwanStateDiagnostics.resetSaveFailureStats()
    assertNull(HotSwanStateDiagnostics.saveFailureSummary())
  }
}

/**
 * The drop tally for non-encodable state: the save loop re-encodes about 3 times a second, so logging
 * per encode would flood the device log with identical lines for a single non-encodable `enum`.
 */
class HotSwanStateCodecDropSummaryTest {

  private enum class Mode { Title, Search }

  @Test
  fun dropsAreTalliedNotSpammed() {
    HotSwanStateCodec.resetDropStats()
    assertNull(HotSwanStateCodec.dropSummary(), "a fresh world has no drops")

    val map = mapOf("k" to listOf<Any?>(mutableStateOf(Mode.Search), 7))
    repeat(50) { HotSwanStateCodec.encode(map) }

    val summary = assertNotNull(HotSwanStateCodec.dropSummary())
    assertTrue("Mode" in summary, summary)
    assertTrue("×50" in summary, "expected a tally of 50, got: $summary")
    HotSwanStateCodec.resetDropStats()
  }

  /**
   * The re-log trigger, separate from the tally itself. [HotSwanStateCodec.dropSummary] embeds a
   * per-encode count, so a caller that re-logs "whenever the summary text changed" would fire on every
   * save tick and just move the spam from the codec to the caller. [HotSwanReloadableRoot] therefore
   * polls [HotSwanStateCodec.dropKindCount], which must be flat across repeated encodes of the same
   * unsaveable type and only tick up when a genuinely new kind of state became unsaveable.
   */
  @Test
  fun dropKindCountIsFlatUntilAGenuinelyNewKindAppears() {
    HotSwanStateCodec.resetDropStats()
    assertEquals(0, HotSwanStateCodec.dropKindCount(), "a fresh world has no drop kinds")

    val enumState = mapOf("k" to listOf<Any?>(mutableStateOf(Mode.Search)))
    repeat(50) { HotSwanStateCodec.encode(enumState) }
    assertEquals(
      1,
      HotSwanStateCodec.dropKindCount(),
      "50 encodes of the SAME unsaveable type are ONE reportable kind, not 50 log lines",
    )

    HotSwanStateCodec.encode(mapOf("other" to listOf<Any?>(Any())))
    assertEquals(2, HotSwanStateCodec.dropKindCount(), "a different unsaveable type IS a new kind")
    HotSwanStateCodec.resetDropStats()
    assertEquals(0, HotSwanStateCodec.dropKindCount())
  }

  @Test
  fun droppingTheEnumStillKeepsItsEncodableSiblings() {
    HotSwanStateCodec.resetDropStats()
    // The captured shape: [enum(dropped), searchText, lazyScroll]. The enum must become a bare null
    // without shifting its siblings, or the scroll would restore into the wrong slot.
    val decoded = HotSwanStateCodec.decode(
      HotSwanStateCodec.encode(
        mapOf("s" to listOf(mutableStateOf(Mode.Search), mutableStateOf("axel"), listOf(14, 328))),
      ),
    )
    val slot = assertNotNull(decoded)["s"]!!
    assertEquals(3, slot.size)
    assertNull(slot[0], "the enum position must be a BARE null (never MutableState(null))")
    assertEquals("axel", (slot[1] as androidx.compose.runtime.MutableState<*>).value)
    assertEquals(listOf(14, 328), slot[2])
    HotSwanStateCodec.resetDropStats()
  }
}
