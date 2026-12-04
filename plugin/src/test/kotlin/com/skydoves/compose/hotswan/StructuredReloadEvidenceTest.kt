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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The strongest honesty primitive in the plugin, said in a shape a machine can read.**
 *
 * `literalPatchVerdict` computes, from the device's own render-confirm reply, a strong set of facts:
 * whether the settle record it read belongs to this reload's `generation`, the device's own `settleMs`
 * and whether the recomposer went idle or merely hit its poll cap, how many patched keys a
 * **compiler-emitted wrapper actually read** during the recompose (a typed-hit read probe: the
 * difference between *the map was written* and *the screen consumed it*), and whether Compose caught a
 * throwable. Flattened into an English sentence alone, an agent driving edit → reload → observe would
 * have to regex it and could not tell *"your edit is live"* from *"the map was written and nothing
 * read it"*, the exact false green this verdict was built to remove.
 *
 * ### What is pinned here
 *  - **1.** the sentence is rendered from the facts ([literalVerdictText] ∘ [literalPatchEvidence]),
 *    pinned as equalities, so "it still says something" cannot pass for "it says the same thing";
 *  - **2.** the provenance model: three states, never two. A fact nobody measured is
 *    [EvidenceState.UNKNOWN] and never `false`/`0`, and the protocol's `-1` never surfaces as a number;
 *  - **3.** the generation check, the load-bearing one. Another reload's settle is not merely
 *    unreported, it is **unrepresentable**: the record for it is built by a constructor that cannot
 *    carry a measurement;
 *  - **4.** the host-side segment timing, and that it is not confused with the device's own settle;
 *  - **5.** the JSON an agent actually reads, including that `-1` and `false`-for-unknown cannot
 *    appear in it;
 *  - **6.** [reloadEvidenceForRequest]: the two gates that stop the previous save's proof being
 *    attributed to this request;
 *  - **7.** the wiring, because a signal like this is easily computed and then dropped at the aggregate
 *    ([LiteralLegPush] exists for that reason), and no unit test could see it.
 */
class StructuredReloadEvidenceTest {

  /** The confirm body a healthy save produces. */
  private fun confirm(
    generation: Long = 7,
    settled: Boolean = true,
    idle: Boolean = false,
    settleMs: Long = 1551,
    caught: Int = 0,
    firstErrorClass: String = "",
    invalidationError: String = "",
    patched: Int = 1,
    observed: Int = 1,
  ) = """{"generation":$generation,"settled":$settled,"recomposerIdle":$idle,"settleMs":$settleMs,""" +
    """"caughtCount":$caught,"firstErrorClass":"$firstErrorClass","firstErrorMessage":"",""" +
    """"invalidationError":"$invalidationError","literalKeysPatched":$patched,"literalKeysObserved":$observed}"""

  // ══ 1. one parse, two renderings ══════════════════════════════════════════════════════════════

  @Test fun `THE POINT — the facts the sentence carries are fields, and the sentence is unchanged`() {
    val e = literalPatchEvidence(confirm(idle = true, settleMs = 471, patched = 2, observed = 2), 7)
    // Every fact the English sentence flattened, addressable without a regex.
    assertEquals(ConfirmAttribution.THIS_RELOAD, e.attribution)
    assertEquals(LiteralPatchOutcome.ALL_KEYS_READ, e.outcome)
    assertEquals(7L, e.askedGeneration)
    assertEquals(7L, e.answeredGeneration)
    assertEquals(EvidenceState.PROVEN, e.settled)
    assertEquals(EvidenceState.PROVEN, e.recomposerIdle)
    assertEquals(471L, e.settleMs)
    assertEquals(2, e.keysPatched)
    assertEquals(2, e.keysObserved)
    assertEquals(0, e.caughtCount)
    assertNull(e.firstErrorClass)
    assertNull(e.invalidationError)
    // …and the human's line is identical. This is additive or it is a regression.
    assertEquals(" — all 2 read by the running composition (settled in 471ms)", literalVerdictText(e))
  }

  @Test fun `the sentence is byte-for-byte the same with the structured facts attached`() {
    // The whole table, as equalities. A renderer that drifted by one character (a moved space, a
    // reworded cause) would pass any `contains` assertion and fail here.
    val cases = listOf(
      confirm(idle = true, settleMs = 471, patched = 2, observed = 2) to
        " — all 2 read by the running composition (settled in 471ms)",
      confirm(patched = 3, observed = 1) to
        " — 1 of 3 patched literal(s) read by the running composition " +
        "(1551ms — the composition had not gone quiescent when the app stopped waiting)",
      confirm(patched = 2, observed = 0) to
        " — none of the 2 patched literal(s) was read while re-composing, so this edit is either " +
        "off-screen right now or was never wrapped by the compiler (a literal inside remember{}, or a " +
        "resource whose call site is not wrapped); if the screen you are looking at did not change, it " +
        "is the latter and a rebuild is what makes it live (1551ms — the composition had not gone " +
        "quiescent when the app stopped waiting)",
      confirm(invalidationError = "java.lang.IllegalStateException: boom", settleMs = -1) to
        " — ⚠ NOT on screen: HotSwan's own recompose THREW (java.lang.IllegalStateException: boom); " +
        "the value is in the overlay but the screen still shows the pre-edit UI",
      confirm(caught = 1, firstErrorClass = "java.lang.ClassCastException", settleMs = -1) to
        " — ⚠ NOT on screen: the app's composition THREW while re-composing this patch " +
        "(java.lang.ClassCastException)",
      confirm(caught = 1, firstErrorClass = "", settleMs = -1) to
        " — ⚠ NOT on screen: the app's composition THREW while re-composing this patch (an exception)",
      confirm(generation = -1, settled = false, settleMs = -1, caught = -1) to literalConfirmTimeoutVerdict(),
      confirm(patched = 2, observed = -1) to "",
    )
    for ((json, expected) in cases) {
      assertEquals("the prose may not move: $json", expected, literalPatchVerdict(json, 7))
      assertEquals(
        "…and it must be the SAME string the facts render, or there are two parsers again",
        expected,
        literalVerdictText(literalPatchEvidence(json, 7)),
      )
    }
  }

  @Test fun `a leg's verdict is DERIVED from its evidence, never carried beside it`() {
    // A verdict computed, paid for with a second socket round trip, and then dropped by the aggregate is
    // why `LiteralLegPush` exists. Carrying both a string and the facts would re-open that door one
    // refactor later, so the string is a getter over the record and a hand-written verdict is not
    // expressible.
    val push = LiteralLegPush(
      HotReloadService.Result(true, 2, "patched 2 literal(s) via 0x0F"),
      confirm = literalPatchEvidence(confirm(patched = 2, observed = 2), 7),
    )
    assertEquals(literalVerdictText(push.confirm!!), push.verdict)
    assertTrue("the verdict must still reach the aggregate: ${push.verdict}", push.verdict.contains("all 2 read"))
    // A leg with no confirm renders exactly what an empty verdict rendered.
    assertEquals("", LiteralLegPush(HotReloadService.Result(true, 2, "x")).verdict)
    assertEquals(
      "Android: patched 2",
      aggregateLiteralPatchResults(listOf("Android" to LiteralLegPush(HotReloadService.Result(true, 2, "x")))).message,
    )
  }

  // ══ 2. three states, never two ════════════════════════════════════════════════════════════════

  @Test fun `THE POINT — 'the app said no' and 'nobody asked' are different facts`() {
    // The defect this surface exists to prevent. `settled=false` because the device measured it is a
    // REFUTED fact about a real reload; `settled` absent because the confirm never answered is UNKNOWN.
    // An agent that reads the second as the first reports a healthy reload as broken.
    val deviceSaidNo = literalPatchEvidence(confirm(settled = false, settleMs = 900), 7)
    assertEquals(EvidenceState.REFUTED, deviceSaidNo.settled)
    assertEquals(ConfirmAttribution.THIS_RELOAD, deviceSaidNo.attribution)

    val nobodyAnswered = literalPatchEvidence("", 7)
    assertEquals(EvidenceState.UNKNOWN, nobodyAnswered.settled)
    assertEquals(ConfirmAttribution.NO_REPLY, nobodyAnswered.attribution)

    val neverAsked = LiteralPatchEvidence.notAsked()
    assertEquals(EvidenceState.UNKNOWN, neverAsked.settled)
    assertEquals(ConfirmAttribution.NOT_ASKED, neverAsked.attribution)

    // …and the three must not be flattened back together by anything downstream.
    assertNotEquals(deviceSaidNo.settled, nobodyAnswered.settled)
    assertNotEquals(nobodyAnswered.attribution, neverAsked.attribution)
  }

  @Test fun `an absent boolean must never read as false`() {
    // `evidenceOf` is the only mapping into the tri-state, and the mutation to fear is `null -> REFUTED`
    // (or a plain `Boolean` field, which is the same mutation spelled as a type).
    assertEquals(EvidenceState.PROVEN, evidenceOf(true))
    assertEquals(EvidenceState.REFUTED, evidenceOf(false))
    assertEquals(EvidenceState.UNKNOWN, evidenceOf(null))
    // The live shape: a runtime that reports a settle but omits `recomposerIdle`. The prose keeps the
    // conservative "had not gone quiescent" wording, but the field may not claim the device said
    // `false`, because it said nothing.
    val e = literalPatchEvidence("""{"generation":7,"settled":true,"settleMs":900,"literalKeysPatched":1,"literalKeysObserved":1}""", 7)
    assertEquals(EvidenceState.UNKNOWN, e.recomposerIdle)
    assertNotEquals("an omitted field is not a measurement", EvidenceState.REFUTED, e.recomposerIdle)
    assertEquals(
      " — all 1 read by the running composition (900ms — the composition had not gone quiescent when the app stopped waiting)",
      literalVerdictText(e),
    )
  }

  @Test fun `zero is a measurement and absent is not — the caughtCount pair`() {
    // `caughtCount:0` is the device saying "Compose caught nothing", which is a real, useful fact. A
    // runtime that omits the field said nothing at all. Same `0` in prose; two answers here.
    assertEquals(0, literalPatchEvidence(confirm(caught = 0), 7).caughtCount)
    assertNull(
      literalPatchEvidence("""{"generation":7,"settled":true,"literalKeysPatched":1,"literalKeysObserved":1}""", 7).caughtCount,
    )
  }

  @Test fun `the protocol's -1 never surfaces as a number`() {
    // `-1` means "not reported" for every one of these fields. Rendering it as a duration is the
    // mistake `RenderConfirmationTest.an unknown settleMs is not rendered as a duration` pins on the
    // prose side; the structured surface has the same rule, applied once, at the parse.
    val e = literalPatchEvidence(confirm(settleMs = -1, caught = -1, patched = -1, observed = -1), 7)
    assertNull(e.settleMs)
    assertNull(e.caughtCount)
    assertNull(e.keysPatched)
    assertNull(e.keysObserved)
    assertEquals(LiteralPatchOutcome.NOT_MEASURED, e.outcome)
    assertFalse("no -1 may reach the agent: ${reloadEvidenceJson(oneLegRecord(e))}", reloadEvidenceJson(oneLegRecord(e)).contains("-1"))
  }

  @Test fun `a superseded read probe is NOT zero reads`() {
    // `literalKeysObserved = -1` is `armLiteralReadProbe`'s "the window was superseded, I did not
    // measure", and `0` is "I measured, nothing read your patch". Collapsing the first into the
    // second is a false negative inside the very feature built to remove a false positive: the agent
    // reverts a correct edit.
    val notMeasured = literalPatchEvidence(confirm(patched = 2, observed = -1), 7)
    assertNull(notMeasured.keysObserved)
    assertEquals(LiteralPatchOutcome.NOT_MEASURED, notMeasured.outcome)
    assertEquals("", literalVerdictText(notMeasured))

    val measuredZero = literalPatchEvidence(confirm(patched = 2, observed = 0), 7)
    assertEquals(0, measuredZero.keysObserved)
    assertEquals(LiteralPatchOutcome.NO_KEYS_READ, measuredZero.outcome)
    assertNotEquals(notMeasured.outcome, measuredZero.outcome)
  }

  @Test fun `an empty device string is absent, never an error class named ''`() {
    val e = literalPatchEvidence(confirm(firstErrorClass = "", invalidationError = ""), 7)
    assertNull(e.firstErrorClass)
    assertNull(e.invalidationError)
    assertEquals(LiteralPatchOutcome.ALL_KEYS_READ, e.outcome)
  }

  // ══ 3. the generation check: the load-bearing one ═════════════════════════════════════════════

  @Test fun `THE POINT — another reload's settle is unrepresentable, not merely unreported`() {
    // The device answers about the newest settle whose generation is >= the ask, and the fast path
    // shares the reload counter, so a second save landing during this patch's drain hands us its
    // verdict. The prose refuses to speak; the structured record must refuse to carry, otherwise the
    // facts sit in the object and the next consumer reads them.
    val e = literalPatchEvidence(confirm(generation = 4, settleMs = 900, patched = 5, observed = 5, caught = 3), 9)
    assertEquals(ConfirmAttribution.OTHER_RELOAD, e.attribution)
    assertEquals(LiteralPatchOutcome.NOT_MEASURED, e.outcome)
    assertEquals("the numbers are legible so the mismatch is auditable", 9L, e.askedGeneration)
    assertEquals(4L, e.answeredGeneration)
    // Not one fact of the other reload's may be present, and none may read as a `false`/`0` either.
    assertEquals(EvidenceState.UNKNOWN, e.settled)
    assertEquals(EvidenceState.UNKNOWN, e.recomposerIdle)
    assertNull(e.settleMs)
    assertNull(e.keysPatched)
    assertNull(e.keysObserved)
    assertNull(e.caughtCount)
    assertNull(e.firstErrorClass)
    assertNull(e.invalidationError)
    assertEquals("", literalVerdictText(e))
  }

  @Test fun `no attribution but THIS_RELOAD or NOT_CHECKED may carry a fact`() {
    // Structural, over every value of the enum: an unattributable record is built by a constructor
    // that has no parameter to put a measurement in. A future branch that forgets to null a field
    // cannot exist, because there is no field to forget.
    for (attribution in ConfirmAttribution.entries) {
      if (attribution == ConfirmAttribution.THIS_RELOAD || attribution == ConfirmAttribution.NOT_CHECKED) continue
      val e = LiteralPatchEvidence.unattributed(attribution, askedGeneration = 7, answeredGeneration = 4)
      assertEquals("$attribution", EvidenceState.UNKNOWN, e.settled)
      assertEquals("$attribution", EvidenceState.UNKNOWN, e.recomposerIdle)
      assertNull("$attribution", e.settleMs)
      assertNull("$attribution", e.keysPatched)
      assertNull("$attribution", e.keysObserved)
      assertNull("$attribution", e.caughtCount)
      assertNull("$attribution", e.firstErrorClass)
      assertNull("$attribution", e.invalidationError)
    }
  }

  @Test fun `the ONE not-equal shape that IS about this push keeps its own name`() {
    // `generation = -1` + not settled is `buildReloadConfirm(null)`: the runtime's own "I have no
    // settle record for what you asked about", i.e. the confirm wait expired. It is about this push,
    // so it must not be swallowed with every other mismatch.
    val e = literalPatchEvidence(confirm(generation = -1, settled = false, settleMs = -1, caught = -1), 7)
    assertEquals(ConfirmAttribution.NO_SETTLE_RECORD, e.attribution)
    assertEquals(LiteralPatchOutcome.SETTLE_NOT_REPORTED, e.outcome)
    assertEquals(7L, e.askedGeneration)
    assertEquals(NO_SETTLE_RECORD_GENERATION, e.answeredGeneration)
    assertEquals(literalConfirmTimeoutVerdict(), literalVerdictText(e))
    // "unproven" is not "not live": it must not claim a settle it never received, in either surface.
    assertNull(e.settleMs)
    assertFalse(literalPatchVerdictIsWarning(literalVerdictText(e)))
  }

  @Test fun `a matching generation still gets through, or the feature goes dark`() {
    val e = literalPatchEvidence(confirm(generation = 7, patched = 2, observed = 2), 7)
    assertEquals(ConfirmAttribution.THIS_RELOAD, e.attribution)
    assertEquals(LiteralPatchOutcome.ALL_KEYS_READ, e.outcome)
    assertEquals(2, e.keysObserved)
  }

  @Test fun `an unchecked read is NOT claimed as this reload's`() {
    // `expectedGeneration < 0` is the diagnostic call shape ("do not check"). The facts are read (the
    // prose has always rendered them), but the record may not say they were proven to belong here.
    val e = literalPatchEvidence(confirm(generation = 4, patched = 2, observed = 2))
    assertEquals(ConfirmAttribution.NOT_CHECKED, e.attribution)
    assertNull("nothing was asked, so nothing may be reported as asked", e.askedGeneration)
    assertEquals(4L, e.answeredGeneration)
    assertEquals(2, e.keysObserved)
    assertNotEquals(ConfirmAttribution.THIS_RELOAD, e.attribution)
  }

  @Test fun `a confirm body that names no generation cannot be attributed`() {
    // Not OTHER_RELOAD: nothing said "another reload". It is a reply we cannot place, which has a
    // different remedy (upgrade the runtime) from "wait for your own settle".
    val e = literalPatchEvidence("""{"settled":true,"literalKeysPatched":2,"literalKeysObserved":2}""", 7)
    assertEquals(ConfirmAttribution.NO_REPLY, e.attribution)
    assertNull(e.answeredGeneration)
    assertEquals("", literalVerdictText(e))
  }

  // ══ 4. the segment timing: the other measurement, and not the same one ════════════════════════

  @Test fun `the timing record and the timing line are the same five numbers`() {
    val timing = LiteralFastPathTiming(prepMs = 48, iosMs = 316, pushMs = 6, confirmMs = 1551, totalMs = 1921)
    assertEquals(
      "literal fast path: prep=48ms ios=316ms push=6ms confirm=1551ms total=1921ms",
      literalFastPathTimingLine(timing),
    )
    assertEquals(literalFastPathTimingLine(48, 316, 6, 1551, 1921), literalFastPathTimingLine(timing))
  }

  @Test fun `the host's confirm segment and the device's settle are kept apart`() {
    // They bracket each other (the gap between them is the socket), and an agent that subtracts one
    // from the other is measuring something real only if both are labelled. Same record, two keys,
    // never merged into "how long the reload took".
    val json = reloadEvidenceJson(
      ReloadEvidence(
        tsMillis = 1_000L,
        timing = LiteralFastPathTiming(48, 316, 6, 1600, 1970),
        legs = listOf(ReloadEvidenceLeg("Android", true, 2, literalPatchEvidence(confirm(settleMs = 1551), 7))),
      ),
    )
    assertTrue(json, json.contains("\"confirmMs\":1600"))
    assertTrue(json, json.contains("\"settleMs\":1551"))
  }

  // ══ 5. the JSON an agent reads ════════════════════════════════════════════════════════════════

  @Test fun `THE POINT — the whole verdict, branchable without one regex`() {
    val json = reloadEvidenceJson(
      ReloadEvidence(
        tsMillis = 1_723_500_000_000L,
        timing = LiteralFastPathTiming(48, 0, 6, 471, 525),
        legs = listOf(
          ReloadEvidenceLeg("Android", true, 2, literalPatchEvidence(confirm(idle = true, settleMs = 471, patched = 2, observed = 2), 7)),
          ReloadEvidenceLeg("iOS(0F0F0F0F)", true, 2, LiteralPatchEvidence.notAsked()),
        ),
      ),
    )
    assertEquals(
      """{"tsMillis":1723500000000,"timing":{"prepMs":48,"iosMs":0,"pushMs":6,"confirmMs":471,"totalMs":525},""" +
        """"legs":[""" +
        """{"target":"Android","pushAccepted":true,"keysAccepted":2,"attribution":"this_reload",""" +
        """"outcome":"all_keys_read","askedGeneration":7,"answeredGeneration":7,"settled":"proven",""" +
        """"recomposerIdle":"proven","settleMs":471,"keysPatched":2,"keysObserved":2,"caughtCount":0,""" +
        """"firstErrorClass":null,"invalidationError":null},""" +
        """{"target":"iOS(0F0F0F0F)","pushAccepted":true,"keysAccepted":2,"attribution":"not_asked",""" +
        """"outcome":"not_measured","askedGeneration":null,"answeredGeneration":null,"settled":"unknown",""" +
        """"recomposerIdle":"unknown","settleMs":null,"keysPatched":null,"keysObserved":null,""" +
        """"caughtCount":null,"firstErrorClass":null,"invalidationError":null}]}""",
      json,
    )
  }

  @Test fun `'unknown' is the word 'unknown', never false and never absent`() {
    // The failure this whole feature exists to prevent, at the last inch: a serializer that writes
    // `"settled":false` for a fact nobody measured. An agent branching on a boolean cannot recover.
    val json = reloadEvidenceJson(
      ReloadEvidence(1L, null, listOf(ReloadEvidenceLeg("Android", false, null, literalPatchEvidence("", 7)))),
    )
    assertTrue(json, json.contains("\"settled\":\"unknown\""))
    assertTrue(json, json.contains("\"recomposerIdle\":\"unknown\""))
    assertFalse("an unmeasured fact must not be serialized as a decision: $json", json.contains("\"settled\":false"))
    assertFalse("…nor may an unmeasured count become a zero: $json", json.contains("\"keysObserved\":0"))
    assertTrue("a leg that was pushed and refused says so: $json", json.contains("\"pushAccepted\":false"))
    assertTrue("…and 'we asked, nothing came back' keeps its own name: $json", json.contains("\"attribution\":\"no_reply\""))
  }

  @Test fun `no evidence serializes as null, never as an object full of defaults`() {
    assertEquals("null", reloadEvidenceJson(null))
    // …and an empty-legged record is legibly empty rather than absent: the save happened, no leg was
    // reachable. `no reachable literal-patch target` is a real exit and it must leave a record.
    assertEquals(
      """{"tsMillis":5,"timing":{"prepMs":1,"iosMs":2,"pushMs":3,"confirmMs":0,"totalMs":6},"legs":[]}""",
      reloadEvidenceJson(ReloadEvidence(5L, LiteralFastPathTiming(1, 2, 3, 0, 6), emptyList())),
    )
  }

  @Test fun `a device error message that contains a quote stays valid JSON`() {
    // The device's strings are captured as JSON string bodies (the capture regex cannot cross an
    // unescaped quote), so they are emitted verbatim: re-escaping would double every backslash the
    // device correctly escaped, and the prose and the field would then show different bytes.
    val body = """{"generation":7,"settled":true,"caughtCount":1,"firstErrorClass":"java.lang.IllegalStateException: \"x\" is null","literalKeysPatched":1,"literalKeysObserved":0}"""
    val e = literalPatchEvidence(body, 7)
    assertEquals("""java.lang.IllegalStateException: \"x\" is null""", e.firstErrorClass)
    val json = reloadEvidenceJson(ReloadEvidence(1L, null, listOf(ReloadEvidenceLeg("Android", true, 1, e))))
    assertTrue(json, json.contains(""""firstErrorClass":"java.lang.IllegalStateException: \"x\" is null""""))
    // Balanced quotes ⇒ the object still parses. (An escaped quote does not open a string.)
    assertEquals(
      "an odd number of unescaped quotes means the payload is corrupt",
      0,
      Regex("(?<!\\\\)\"").findAll(json).count() % 2,
    )
    // …and the sentence shows exactly the same bytes.
    assertTrue(literalVerdictText(e).contains("""\"x\" is null"""))
  }

  // ══ 6. whose reload the record belongs to ═════════════════════════════════════════════════════

  @Test fun `THE POINT — the previous save's proof is never handed to this request`() {
    val stale = ReloadEvidence(tsMillis = 100L, timing = null, legs = emptyList())
    val fresh = ReloadEvidence(tsMillis = 200L, timing = null, legs = emptyList())
    assertNull("older than the request ⇒ a different edit", reloadEvidenceForRequest(stale, 150L, fastPath = true))
    assertEquals(fresh, reloadEvidenceForRequest(fresh, 150L, fastPath = true))
    assertEquals("recorded exactly at the boundary is this request's", fresh, reloadEvidenceForRequest(fresh, 200L, true))
  }

  @Test fun `a full reload is never given the fast path's record`() {
    // The watcher tries the literal fast path first and falls back to a full Gradle reload when it did
    // not cover the edit, so both can happen inside one save: a fresh fast-path record next to a
    // full-reload outcome is exactly the pair an agent would misread as "my structural edit is live".
    val fresh = ReloadEvidence(tsMillis = 200L, timing = null, legs = emptyList())
    assertNull(reloadEvidenceForRequest(fresh, 150L, fastPath = false))
    assertNull(reloadEvidenceForRequest(null, 150L, fastPath = true))
  }

  // ══ 7. the wiring: the seam a signal like this hides behind ═══════════════════════════════════

  @Test fun `WIRING — the evidence is recorded on EVERY exit, above the aggregate`() {
    // Same rule, and the same reason, as the timing line it sits next to: the saves worth reading a
    // record for are precisely the ones that fall back, so a record written only on the green path
    // would miss them. Above `results` covers all three exits: green, `literal patch incomplete`,
    // and `no reachable literal-patch target`.
    val body = literalPatchBody()
    val recordAt = body.indexOf("lastReloadEvidence = ReloadEvidence(")
    val resultsAt = body.indexOf("val results = pushes.map")
    val allOkAt = body.indexOf("val allOk = results.all")
    assertTrue("the record must be written from runLiteralPatch", recordAt > 0)
    assertTrue("writing it after the aggregate would skip the two red exits", recordAt < resultsAt)
    assertTrue(recordAt < allOkAt)
    val prelude = body.substring(body.indexOf("val pushes = targets.map"), recordAt)
    assertFalse("the record must be unconditional: $prelude", prelude.contains("if ("))
    // …and it must carry the two fields the filter and the loop-timing workflow need. A record
    // stamped `0` is permanently stale to [reloadEvidenceForRequest] (i.e. silently absent), and a
    // `timing = null` would drop the segment numbers the log line still prints beside it.
    assertTrue(
      "the stamp and the segments must reach the record: $body",
      body.contains("lastReloadEvidence = ReloadEvidence( tsMillis = System.currentTimeMillis(), timing = timing,"),
    )
    // The timing record must also be the same object the line is built from, or the two disagree.
    assertTrue(body.contains("val timing = LiteralFastPathTiming("))
    assertTrue(body.contains("log( literalFastPathTimingLine(timing), )"))
  }

  @Test fun `WIRING — every pushed leg appears, and each reports its OWN confirm`() {
    // A leg missing from a per-leg array reads as "not targeted", which is a different and much more
    // damaging claim than "pushed, not confirmable".
    //
    // The iOS half reads its own `leg.confirm` too: the `0x10` reply appends the generation it armed
    // and the runtime answers `0x1F`, so an iOS leg carries its own measurement, and NOT_ASKED is
    // reserved for the legs that genuinely were not asked (a failed push, an older runtime, a batch with
    // no consumer site there). Hard-coding `notAsked()` for the iOS half would silently discard exactly
    // that evidence.
    //
    // Pinned as the whole construction, not as two `contains`: no unit test can drive `runLiteralPatch`
    // (it needs three live sockets), so a leg array that silently drops the iOS half, or reports a push the
    // target refused as accepted, is invisible to every other kind of test here. `pushAccepted` is the
    // target's `0x10` reply, which the leg carries apart from its verdict: an iOS leg failed for a stopped
    // composition (`iosLiteralStoppedLeg`) was accepted, and the MCP renders a false as "the target REFUSED the push".
    assertTrue(
      "the per-leg array must be built from BOTH leg sources, each reporting its own push: " +
        literalPatchBody(),
      literalPatchBody().contains(
        "legs = pushes.map { (label, leg) -> " +
          "ReloadEvidenceLeg( target = label, pushAccepted = leg.pushAccepted, " +
          "keysAccepted = leg.result.reloadedCount, confirm = leg.confirm ?: LiteralPatchEvidence.notAsked(), ) " +
          "} + iosResults.map { (label, leg) -> " +
          "ReloadEvidenceLeg( target = label, pushAccepted = leg.pushAccepted, " +
          "keysAccepted = leg.result.reloadedCount, confirm = leg.confirm ?: LiteralPatchEvidence.notAsked(), ) },",
      ),
    )
    // …and the verdict line must be built from both halves too, or the iOS confirm is measured, paid
    // for on a second socket, and then dropped: the exact defect `LiteralLegPush` exists to prevent.
    assertTrue(
      "every leg's verdict must reach the message: " + literalPatchBody(),
      literalPatchBody().contains("val legVerdicts = (pushes + iosResults).mapNotNull { (label, leg) ->"),
    )
  }

  @Test fun `WIRING — the leg carries the parsed evidence, not a second parse of the same reply`() {
    // Two parsers of one payload is how the same tree damage stays honest in one message shape and
    // goes green in the other. `confirmLiteralPatchRender` returns the record and the sentence is
    // rendered from it; a `literalPatchVerdict(` call at that seam would mean the socket was parsed twice.
    val body = memberBody("private fun confirmLiteralPatchRender(")
    assertTrue(
      "the confirm must yield the record: $body",
      body.contains("private fun confirmLiteralPatchRender(port: Int, generation: Long): LiteralPatchEvidence"),
    )
    assertTrue(body.contains("literalPatchEvidence(String(ByteArray(size)"))
    assertFalse("a second parse of the same reply is the drift this design removes", body.contains("literalPatchVerdict("))
    // The one production caller keeps the failure shapes apart: asked-and-silent is not never-asked.
    // Pinned by source because the branch needs a live socket to reach: a dead confirm that answered
    // `NOT_ASKED` would tell an agent nobody looked, when in fact we looked and the app said nothing.
    assertTrue(body.contains("return@use noConfirmReply(generation)"))
    val silent = memberBody("private fun noConfirmReply(")
    assertTrue("a confirm that WAS asked keeps its own attribution: $silent", silent.contains("attribution = ConfirmAttribution.NO_REPLY,"))
    assertTrue("…and remembers what it asked about: $silent", silent.contains("askedGeneration = generation.takeIf { it >= 0 },"))
    assertTrue(
      "the verdict is derived, never carried beside the facts",
      normalized(pluginSource("HotReloadService.kt"))
        .contains("val verdict: String get() = confirm?.let(::literalVerdictText).orEmpty()"),
    )
  }

  // ── the iOS runtime's own `0x20` body, read by the host's own parser ─────────────────────────────

  /**
   * The exact JSON `LiteralPatchConfirmHandler.buildConfirmJson` emits on the device
   * (`hotswan-ios/interpreter-runtime-native/.../LiteralPatchConfirmHandler.kt`), transcribed here.
   *
   * Transcribed, not imported: `interpreter-runtime-native` is a Kotlin/Native module in a separate
   * Gradle build that this classpath cannot see, so the two halves of the wire can only be joined by a
   * golden, the same discipline every other KN↔JVM mirror in this repo is held to. If the device's
   * builder changes shape, its own `LiteralPatchConfirmHandlerTest` pins the new bytes and this pins
   * what the host would then read; the pair is what makes a drift visible instead of silent.
   */
  private fun iosConfirmBody(generation: Long, patched: Int, observed: Int): String =
    """{"generation":$generation,"settled":true,"literalKeysPatched":$patched,"literalKeysObserved":$observed}"""

  @Test fun `an iOS confirm that nothing read must NOT render as the bare green`() {
    // Screen A read the literal once, the user navigated away, the patch merged into an overlay no live
    // composition reads. `patched = 1` is true and says nothing about the screen; the confirm is what
    // says the rest. If the device's body landed in NOT_MEASURED here, `literalVerdictText` would render
    // `""` and the iOS leg would print the bare green, i.e. the confirm would be inert.
    val evidence = literalPatchEvidence(iosConfirmBody(generation = 4, patched = 1, observed = 0), 4)
    assertEquals(ConfirmAttribution.THIS_RELOAD, evidence.attribution)
    assertEquals(LiteralPatchOutcome.NO_KEYS_READ, evidence.outcome)
    val verdict = literalVerdictText(evidence)
    assertTrue("the user must be told nothing read it: $verdict", verdict.contains("was read while re-composing"))
    assertTrue("…and both of its causes named", verdict.contains("off-screen right now"))
    assertTrue(verdict.contains("never wrapped by the compiler"))
    // Deliberately not amber: `observed == 0` also covers the perfectly healthy off-screen edit, and
    // the Android leg makes exactly this call for exactly this reason. The iOS leg must not diverge.
    assertFalse("an off-screen edit is not a failure on either leg", literalPatchVerdictIsWarning(verdict))
    // …and no invented duration rides along: the KN path measures no settle and reports none.
    assertEquals(null, evidence.settleMs)
  }

  @Test fun `THE CONTROL — an iOS confirm a live composition consumed reads as live`() {
    val evidence = literalPatchEvidence(iosConfirmBody(generation = 4, patched = 2, observed = 2), 4)
    assertEquals(LiteralPatchOutcome.ALL_KEYS_READ, evidence.outcome)
    assertTrue(literalVerdictText(evidence).contains("all 2 read by the running composition"))
    // Partial coverage keeps its own wording rather than collapsing into either extreme.
    assertEquals(
      LiteralPatchOutcome.SOME_KEYS_READ,
      literalPatchEvidence(iosConfirmBody(generation = 4, patched = 3, observed = 1), 4).outcome,
    )
  }

  @Test fun `an iOS confirm about ANOTHER push carries no facts, and a missing record is the timeout`() {
    // Superseded by a newer save: the device answers about the generation it actually holds, verbatim.
    val other = literalPatchEvidence(iosConfirmBody(generation = 6, patched = 1, observed = 0), 5)
    assertEquals(ConfirmAttribution.OTHER_RELOAD, other.attribution)
    assertEquals(LiteralPatchOutcome.NOT_MEASURED, other.outcome)
    assertEquals("", literalVerdictText(other))
    // A warm-restart image behind the port, or a runtime that armed nothing: the device's own
    // "no settle record" body, byte-for-byte what `buildConfirmJson(null)` emits.
    val none = literalPatchEvidence("""{"generation":-1,"settled":false}""", 5)
    assertEquals(ConfirmAttribution.NO_SETTLE_RECORD, none.attribution)
    assertEquals(literalConfirmTimeoutVerdict(), literalVerdictText(none))
  }

  @Test fun `WIRING — the request filter is a function, so it cannot be forgotten at a call site`() {
    // A rule that has to be re-typed at each call site is a rule that gets dropped, and the failure it
    // causes is indistinguishable from success.
    val src = normalized(pluginSource("HotReloadService.kt"))
    assertTrue(
      src.contains("internal fun reloadEvidenceForRequest( evidence: ReloadEvidence?, requestStartMs: Long, fastPath: Boolean, ): ReloadEvidence? = evidence?.takeIf { fastPath && it.tsMillis >= requestStartMs }"),
    )
    // …and the field it filters may not be assignable from outside the reload path.
    assertTrue(src.contains("internal var lastReloadEvidence: ReloadEvidence? = null private set"))
  }

  // ── plumbing ─────────────────────────────────────────────────────────────────────────────────

  /** [ReloadEvidence] around one leg's confirm, for the assertions that only need the serializer. */
  private fun oneLegRecord(confirm: LiteralPatchEvidence): ReloadEvidence =
    ReloadEvidence(1L, null, listOf(ReloadEvidenceLeg("Android", true, 1, confirm)))

  private fun literalPatchBody(): String = memberBody("fun runLiteralPatch(")

  private fun normalized(source: String): String = source.replace(Regex("""\s+"""), " ")

  /** Same idiom (and same reason) as `LiteralFastPathTimingTest`: comments must neither trip nor satisfy a scan. */
  private fun memberBody(signature: String): String {
    val src = pluginSource("HotReloadService.kt")
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(src, from + signature.length)?.range?.first ?: src.length
    return normalized(src.substring(from, to))
  }

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        "src/main/kotlin/com/skydoves/compose/hotswan/$relative",
        "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative",
      )) {
        File(dir, candidate).takeIf { it.isFile }?.let { f ->
          return f.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
