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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [parseReloadResult], the pure classifier that reconciles a (possibly multi-leg
 * Android+Desktop+iOS) `hotReload` Gradle invocation's combined stdout into one Result.
 *
 * Two guarantees under test:
 *  1. The single-leg path (`multiLeg=false, iosInvolved=false`) keeps its exact messages.
 *  2. The multi-leg rules: `--continue` partial-success surfacing (a failed leg must not mask another
 *     leg's success), cross-leg attribution (a nothing-applied leg must not mask another leg's applied
 *     count), the iOS success token, and, critically, that an ambiguous-variant failure keeps
 *     `reloadedCount = null` so the caller's recovery still fires.
 */
class ParseReloadResultTest {

  // ────────────────────────── single-leg (zero-regression) ──────────────────────────

  @Test fun `single-leg android success is byte-identical`() {
    val r = parseReloadResult("> Task :app:hotReloadDebug\nhotReload: applied — reloadedCount=3\n", 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
    assertEquals(3, r.reloadedCount)
    assertEquals("reloaded (3 class(es))", r.message)
    assertFalse(r.nothingApplied)
  }

  @Test fun `single-leg android nothing-applied is byte-identical`() {
    val r = parseReloadResult("hotReload: nothing-applied — reinstall the APK to pick up: com.x.Foo\n", 0, "", multiLeg = false, iosInvolved = false)
    assertFalse(r.ok)
    assertEquals(0, r.reloadedCount)
    assertTrue(r.nothingApplied)
    assertEquals("nothing applied — reinstall the APK to pick up: com.x.Foo", r.message)
  }

  @Test fun `single-leg android partial keeps success plus the reinstall hint`() {
    val out = "hotReload: applied — reloadedCount=2\nhotReload: partial — reinstall for: com.x.Bar\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
    assertEquals(2, r.reloadedCount)
    assertEquals("reloaded (2 class(es)) — partial: reinstall for: com.x.Bar", r.message)
  }

  @Test fun `single-leg failure keeps reloadedCount null (recovery-safe) and the reason`() {
    val r = parseReloadResult("FAILURE: build failed\n", 1, "compile error in Foo.kt", multiLeg = false, iosInvolved = false)
    assertFalse(r.ok)
    assertNull("null reloadedCount is what the ambiguous-variant recovery keys on", r.reloadedCount)
    assertEquals("compile error in Foo.kt", r.message)
  }

  @Test fun `empty output on success reports zero classes (pre-existing fallback)`() {
    val r = parseReloadResult("", 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
    assertEquals(0, r.reloadedCount)
    assertEquals("reloaded (0 class(es))", r.message)
  }

  // ────────────────────────── multi-leg partial (a failed leg must not mask a success) ──────────────────────────

  @Test fun `multi-leg android applied but iOS leg failed is a PARTIAL, not a masked total failure`() {
    // exit != 0 (iOS threw) must not discard the Android leg's real reloadedCount and report a pure
    // failure: the Android success surfaces and the failed leg is named.
    val out = "hotReload: applied — reloadedCount=1\nhotswan-ios: could not resolve the app container …\n"
    val why = "hotswan-ios: could not resolve the app container for bundle com.x — is the simulator booted?"
    val r = parseReloadResult(out, 1, why, multiLeg = true, iosInvolved = true)
    assertFalse("a leg failed → not a clean green", r.ok)
    assertEquals("the Android success is preserved, not masked", 1, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — 1 class(es) applied, but a leg FAILED:"))
    assertTrue(r.message.contains("simulator booted"))
  }

  @Test fun `multi-leg iOS delivered but android leg failed is a PARTIAL naming the iOS success`() {
    val out = "hotswan-ios: delivered hotswanreload7.framework → /Users/x/…/Documents\nFAILURE\n"
    val r = parseReloadResult(out, 1, "hotReload: server replied FAILED — …", multiLeg = true, iosInvolved = true)
    assertFalse(r.ok)
    assertEquals("iOS delivered → non-null count (0 classes but a framework)", 0, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — iOS framework applied, but a leg FAILED:"))
  }

  @Test fun `multi-leg failure with NOTHING applied keeps reloadedCount null so recovery still fires`() {
    // Critical: an ambiguous-variant failure fails at task-graph-build (no leg runs → no applied lines). Even
    // though multiLeg=true, reloadedCount must stay null, or the caller skips the ambiguous-variant recovery.
    val why = "hotReload<Variant> is ambiguous in project ':app' — Candidates are: hotReloadDemoDebug, hotReloadProdDebug"
    val r = parseReloadResult("$why\n", 1, why, multiLeg = true, iosInvolved = true)
    assertFalse(r.ok)
    assertNull("no leg applied → null count → recovery triggers", r.reloadedCount)
    assertEquals(why, r.message)
  }

  // ────────────────────────── cross-leg attribution (exit == 0) ──────────────────────────

  @Test fun `a nothing-applied leg must NOT mask another leg's applied count`() {
    // Android leg was all-R-skip (nothing-applied) while the Desktop leg applied 4 classes. Taking the
    // first nothing-applied match would report "nothing applied", masking Desktop's real success.
    val out = "hotReload: nothing-applied — reinstall for: com.x.R\nhotReload: applied — reloadedCount=4\n"
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = false)
    assertTrue("some leg applied → overall success", r.ok)
    assertFalse("must NOT be reported as nothing-applied", r.nothingApplied)
    assertEquals(4, r.reloadedCount)
    assertEquals("reloaded (4 class(es))", r.message)
  }

  @Test fun `single-leg multi-module - one module nothing-applied, another applied - reports applied`() {
    // Rare 2-Android-module reload (multiLeg=false): module A all-R-skipped (nothing-applied), module B
    // applied 2. Returning the first nothing-applied would mask B; this reports B's success. Deliberate
    // (see parseReloadResult KDoc), pinned so it isn't "fixed" back.
    val out = "hotReload: nothing-applied — reinstall for: com.a.R\nhotReload: applied — reloadedCount=2\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
    assertFalse(r.nothingApplied)
    assertEquals(2, r.reloadedCount)
    assertEquals("reloaded (2 class(es))", r.message)
  }

  @Test fun `android and desktop applied counts are SUMMED`() {
    val out = "hotReload: applied — reloadedCount=2\nhotReload: applied — reloadedCount=3\n"
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = false)
    assertTrue(r.ok)
    assertEquals(5, r.reloadedCount)
    assertEquals("reloaded (5 class(es))", r.message)
  }

  // ────────────────────────── iOS success token ──────────────────────────

  @Test fun `iOS-only success reports the delivered framework, not misleading 0 classes`() {
    val out = "hotswan-ios: delivered hotswanreload5.framework → /Users/x/Library/…/Documents (udid=…, bundle=com.x)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(0, r.reloadedCount)
    assertEquals("reloaded (iOS framework)", r.message)
  }

  @Test fun `3-way full success names classes AND the iOS framework`() {
    val out = buildString {
      append("hotReload: applied — reloadedCount=2\n")           // android
      append("hotReload: applied — reloadedCount=1\n")           // desktop
      append("hotswan-ios: delivered hotswanreload9.framework → /…/Documents\n") // ios
    }
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(3, r.reloadedCount)
    // A warm-restart delivery carries no update count, so the head is unchanged.
    assertEquals("reloaded (3 class(es) + iOS framework)", r.message)
  }

  @Test fun `iosInvolved=false must NOT false-match a hotswan-ios line`() {
    // Defensive: an Android/Desktop-only invocation must never treat a stray `hotswan-ios:` substring as an
    // iOS delivery (the leg wasn't even requested). Gated on iosInvolved.
    val out = "hotswan-ios: delivered x.framework → /…\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
    assertEquals(0, r.reloadedCount)
    assertEquals("reloaded (0 class(es))", r.message)
  }

  @Test fun `a single-leg iOS failure (multiLeg=false) is a plain failure, not a partial`() {
    // iOS-only reload that throws: no other leg exists, so it's a total failure with null count, not a
    // "partial" (partial only makes sense when >1 leg was requested).
    val r = parseReloadResult("FAILURE\n", 1, "hotswan-ios: no simulator UDID — …", multiLeg = false, iosInvolved = true)
    assertFalse(r.ok)
    assertNull(r.reloadedCount)
    assertEquals("hotswan-ios: no simulator UDID — …", r.message)
  }

  // ────────────────────────── iOS fast-first: socket success + iosFastMissed ──────────────────────────

  @Test fun `iOS-only socket-reloaded (link-free fast path) reports the framework, not 0 classes (Bug 1)`() {
    // The fast path logs `reloaded … via socket`, not `delivered`, and must still count as an
    // iOS-framework success rather than "reloaded (0 class(es))".
    val out = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(0, r.reloadedCount)
    // The head names the installed-update count the task printed: `(1 update(s))` vs `(0 update(s))` is
    // the difference between "the edit is on screen" and "nothing reached the screen", and both would
    // otherwise read "iOS framework".
    assertEquals("reloaded (iOS instant reload (1 update(s)))", r.message)
    assertFalse("a socket success is NOT a fast miss", r.iosFastMissed)
  }

  @Test fun `3-way full success with iOS socket-reloaded names classes AND the framework (Bug 1)`() {
    val out = buildString {
      append("hotReload: applied — reloadedCount=2\n")
      append("hotReload: applied — reloadedCount=1\n")
      append("hotswan-ios: reloaded HotswanReload instantly (3 update(s), no rebuild needed)\n")
    }
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(3, r.reloadedCount)
    // The socket leg does report a count, so the head names it.
    assertEquals("reloaded (3 class(es) + iOS instant reload (3 update(s)))", r.message)
    assertFalse(r.iosFastMissed)
  }

  @Test fun `iOS fast-path unavailable sets iosFastMissed and is NOT counted as a delivery`() {
    // `fast-path unavailable` (exit 0) means the socket reload did not happen: it must set the internal
    // iosFastMissed flag (so run() fires the phase-2 full fallback) and must not be mis-read as an iOS
    // framework delivery. Phase-1 `ok` here is internal-only (run() always returns the phase-2 merge).
    val out = "hotswan-ios: instant reload unavailable (connection refused) — falling back to the full reload\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("must flag the miss for the phase-2 fallback", r.iosFastMissed)
    assertFalse("a miss is NOT an iOS framework success", r.message.contains("iOS framework"))
    assertEquals("reloaded (0 class(es))", r.message)
  }

  @Test fun `android applied plus iOS fast-path unavailable keeps the android success AND flags the miss`() {
    val out = "hotReload: applied — reloadedCount=2\n" +
      "hotswan-ios: instant reload unavailable (edit not instant-reloadable yet) — falling back to the full reload\n"
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue(r.iosFastMissed)
    assertEquals("the iOS fast leg is not a delivery, so only the classes are named", "reloaded (2 class(es))", r.message)
  }

  @Test fun `iosInvolved=false must NOT set iosFastMissed on a stray fast-path-unavailable line`() {
    val out = "hotswan-ios: instant reload unavailable (x) — falling back to the full reload\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = false)
    assertFalse(r.iosFastMissed)
  }

  // ────────── honesty signals: delivered-but-unconsumed + incidental declines ──────────

  @Test fun `delivered-but-unconsumed must NOT read as an iOS delivery success`() {
    // The full task really did log `delivered …` (the copy happened), but the report right after it says
    // no reload container will ever load the payload, so the edit is stale. The report's distinct head
    // (`delivery NOT consumed`, deliberately not starting with `hotswan-ios: delivered`) must win over the
    // delivered line: red, nothing applied, and the report text is the outcome the user sees.
    val report = "hotswan-ios: delivery NOT consumed — hotswanreload7.framework was delivered but " +
      "NOTHING WILL LOAD IT, so the edit stays stale. No HotSwan reload container is hosting 'com.x'…"
    val out = "hotswan-ios: delivered hotswanreload7.framework → /…/Documents (udid=…, bundle=com.x)\n" +
      report + "\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertFalse("an unconsumed delivery is a stale edit, never a green", r.ok)
    assertTrue("the edit did NOT take effect", r.nothingApplied)
    assertEquals("graph built + tasks ran → non-null count (recovery must not fire)", 0, r.reloadedCount)
    assertEquals("the report text is the outcome line", report, r.message)
    assertFalse("must not read as a delivery", r.message.startsWith("reloaded"))
  }

  @Test fun `unconsumed delivery after android classes applied is a PARTIAL naming both truths`() {
    val report = "hotswan-ios: delivery NOT consumed — hotswanreload7.framework was delivered but " +
      "NOTHING WILL LOAD IT, so the edit stays stale."
    val out = "hotReload: applied — reloadedCount=3\n" +
      "hotswan-ios: delivered hotswanreload7.framework → /…/Documents\n$report\n"
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = true)
    assertFalse(r.ok)
    assertEquals("the android success is preserved", 3, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — 3 class(es) applied, but the iOS delivery was NOT consumed:"))
    assertTrue(r.message.contains("NOTHING WILL LOAD IT"))
  }

  @Test fun `incidental declines fold into the outcome line as a partial, keeping the success`() {
    // The instant reload applied everything the edit needed, but the app declined unrelated update(s): a
    // real latent coverage hole. ok stays true (the edit is live) but the tool-window outcome line itself
    // must carry the decline through the `partial:` channel (amber), not stay a clean green.
    val declined = "hotswan-ios: the app declined 2 of 5 pushed update(s), none of them part of your " +
      "edit: [com.x.Chart, com.x.Legend] — those composables keep their built-in version; editing one " +
      "falls back to the full reload."
    val out = "hotswan-ios: reloaded HotswanReload instantly (3 update(s), no rebuild needed)\n$declined\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("nothing the edit needed was declined → still a success", r.ok)
    assertEquals("reloaded (iOS instant reload (3 update(s))) — partial: $declined", r.message)
  }

  @Test fun `a clean instant reload stays a clean green (no declined line, no partial note)`() {
    val out = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertFalse("a clean reload is not a partial", r.partial)
    assertEquals("reloaded (iOS instant reload (1 update(s)))", r.message)
  }

  // ───────────────── the device's render verdict decides amber vs green ─────────────────

  @Test fun `a render check folds into the outcome as an amber partial, in the device's words`() {
    val sentence = "the app installed 1 update(s) and its composition did NOT re-run any of them within 1500ms, " +
      "so your edit is not on screen — that composable is not being displayed (navigate to it), or the app's " +
      "main thread is not running"
    val out = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)\n" +
      "hotswan-ios: render check — $sentence\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("the edit was installed, so this is not a failure", r.ok)
    assertTrue("…and not a clean green either", r.partial)
    assertEquals("reloaded (iOS instant reload (1 update(s))) — partial: $sentence", r.message)
  }

  @Test fun `a render verdict printed as a note stays a clean green`() {
    val out = "hotswan-ios: reloaded HotswanReload instantly (2 update(s), no rebuild needed)\n" +
      "hotswan-ios: note — the app's composition re-ran the new body for all 2 installed update(s) — the " +
      "device's own proof the code executed (it is not a proof about pixels)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertFalse(r.partial)
    assertEquals("reloaded (iOS instant reload (2 update(s)))", r.message)
  }

  @Test fun `a render check survives a mangled separator, and two simulators saying the same say it once`() {
    val out = "hotswan-ios: reloaded A instantly (1 update(s), no rebuild needed) (udid=SIM-1, bundle=b)\n" +
      "hotswan-ios: render check ? nothing answered\n" +
      "hotswan-ios: reloaded A instantly (1 update(s), no rebuild needed) (udid=SIM-2, bundle=b)\n" +
      "hotswan-ios: render check — nothing answered\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertTrue(r.partial)
    assertTrue(r.message, r.message.endsWith(" — partial: nothing answered"))
  }

  @Test fun `the simulator's own output for an ungated install is amber`() {
    // Verbatim simulator output: the edit landed at 36 dp, and nothing on the device had verified it.
    val out = """
      hotswan-ios: markers=1
      hotswan-ios: note — the session overlay vouched for 1 changed declaration(s) this gate would otherwise have refused: [com.example.app.screens.Stay()]. They are already live on this device from an earlier push in THIS app launch, so the fast path did not need to carry them again. Without that record this reload would have taken the full leg
      hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed) (udid=AAAAAAAA-0000-4000-8000-000000000001, bundle=com.example.app) route=instant
      hotswan-ios: render check — the app installed 1 update(s) and ran 1 of them without a safety gate — those composables were first reloaded while off screen, so the app kept no original to check them against and nothing verified what they did. Restart the app to get that check back for them
    """.trimIndent() + "\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertTrue(r.partial)
    assertEquals(
      "reloaded (iOS instant reload (1 update(s))) — partial: the app installed 1 update(s) and ran 1 of them " +
        "without a safety gate — those composables were first reloaded while off screen, so the app kept no " +
        "original to check them against and nothing verified what they did. Restart the app to get that check " +
        "back for them",
      r.message,
    )
  }

  @Test fun `the render check is never picked as a failure reason`() {
    assertTrue(IosOutcomeMarkers.NEVER_A_FAILURE_REASON.contains(IosOutcomeMarkers.RENDER_CHECK))
  }

  // ───────────────── the installed-update count is read ─────────────────

  @Test fun `an accepted instant reload that installed ZERO updates is NOT a green`() {
    // `reloaded … instantly (0 update(s))` over a stale screen is the exact green lie the Gradle side's
    // promote-with-retry machinery exists to remove, and the IDE must read the count to keep it closed.
    // Same shape as the unconsumed-delivery outcome: the edit did not take effect.
    val out = "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertFalse("accepted-but-installed-nothing is not a success", r.ok)
    assertTrue("the edit did NOT reach the screen", r.nothingApplied)
    assertEquals("the graph built → non-null count, so recovery must not fire", 0, r.reloadedCount)
    assertTrue(r.message.contains("installed 0 update(s)"))
    assertEquals("nothing_applied", ReloadOutcome.fromResult(r, fastPath = false).health)
  }

  @Test fun `zero iOS updates alongside applied android classes keeps the android green as a PARTIAL`() {
    // The Android half really did apply; inverting it would be a false red. The simulator half is still
    // stale, so it rides the `partial:` channel (amber health), never silence.
    val out = "hotReload: applied — reloadedCount=4\n" +
      "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed)\n"
    val r = parseReloadResult(out, 0, "", multiLeg = true, iosInvolved = true)
    assertTrue("the android classes are live", r.ok)
    assertEquals(4, r.reloadedCount)
    assertTrue("structured amber, not just prose", r.partial)
    assertTrue(r.message.contains("0 update(s)"))
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(r, fastPath = false).health)
  }

  // ───────── a zero the Gradle side proved is nothing to do is not the zero-update red ─────────

  private fun zeroLine(udid: String, route: String) =
    "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed) " +
      "(udid=$udid, bundle=com.example.app) route=$route\n"

  @Test fun `a zero the task proved is nothing to do reads as nothing to reload, not a red`() {
    // A comment-only save: no declaration iOS compiles moved, and the app runs the build the baseline describes.
    val r = parseReloadResult(zeroLine("SIM-A", "noop"), 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("the screen already shows the source", r.ok)
    assertFalse(r.nothingApplied)
    assertEquals(IOS_NOTHING_TO_RELOAD, r.message)
  }

  @Test fun `an UNPROVEN zero keeps the zero-update red, exactly as the task prints it`() {
    val r = parseReloadResult(zeroLine("SIM-A", "instant"), 0, "", multiLeg = false, iosInvolved = true)
    assertFalse(r.ok)
    assertTrue(r.nothingApplied)
    assertTrue(r.message.contains("installed 0 update(s)"))
  }

  @Test fun `one simulator's proof does not speak for another simulator's unproven zero`() {
    // Two simulators that disagree are the per-simulator partial: SIM-A is current, SIM-B may not be.
    val r = parseReloadResult(zeroLine("SIM-A", "noop") + zeroLine("SIM-B", "instant"), 0, "", multiLeg = false, iosInvolved = true)
    assertFalse("SIM-B may be showing an old build", r.ok)
    assertTrue(r.partial)
    assertTrue(r.message, r.message.contains("NOT on 1 (SIM-B)"))
  }

  @Test fun `a proven no-op beside another simulator's real update is that update's green`() {
    val out = "hotswan-ios: reloaded HotswanReload instantly (3 update(s), no rebuild needed) " +
      "(udid=SIM-A, bundle=com.example.app) route=instant\n" + zeroLine("SIM-B", "noop")
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertFalse("no simulator is stale, so there is nothing to caveat", r.partial)
    assertFalse(r.message.contains("did NOT reach"))
  }

  @Test fun `a proven no-op beside applied android classes is a clean green, not the zero-update amber`() {
    val r = parseReloadResult("hotReload: applied — reloadedCount=4\n" + zeroLine("SIM-A", "noop"), 0, "", multiLeg = true, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals(4, r.reloadedCount)
    assertFalse("the iOS half is current, so it is not a partial", r.partial)
  }

  @Test fun `the simulator verdicts count a proven no-op as live`() {
    val sims = parseIosSimVerdicts(zeroLine("SIM-A", "noop") + zeroLine("SIM-B", "instant"))
    assertEquals(listOf("SIM-A"), sims.live)
    assertEquals(listOf("SIM-B"), sims.stale)
  }

  // ───────── exit 0 + a markers-capable leg that said nothing ─────────

  @Test fun `a markers-capable iOS run that printed NO outcome is refused, not synthesized into a green`() {
    val r = parseReloadResult("hotswan-ios: markers=1\n", 0, "", multiLeg = false, iosInvolved = true)
    assertFalse("silence from a leg that promised to speak is not a success", r.ok)
    assertTrue(r.nothingApplied)
    assertEquals("the task ran → non-null count (recovery must not fire)", 0, r.reloadedCount)
    assertTrue(r.message.contains("printed NO outcome line"))
  }

  @Test fun `a FUTURE marker generation still counts as capable (superset contract)`() {
    val r = parseReloadResult("hotswan-ios: markers=2\n", 0, "", multiLeg = false, iosInvolved = true)
    assertFalse(r.ok)
  }

  @Test fun `WITHOUT the capability line, silence keeps the legacy green byte-for-byte (version skew)`() {
    // Users pin the Gradle plugin per project and update the IDE plugin independently, so a newer IDE
    // plugin with an older Gradle plugin is the common case: strictness there would be a red on every save.
    val r = parseReloadResult("", 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals("reloaded (0 class(es))", r.message)
  }

  @Test fun `a markers-capable run that DID report an outcome is unaffected`() {
    val out = "hotswan-ios: markers=1\nhotswan-ios: delivered hotswanreload3.framework → /…/Documents\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue(r.ok)
    assertEquals("reloaded (iOS framework)", r.message)
  }

  @Test fun `a markers-capable FAST MISS is an outcome, not silence (phase 2 must still fire)`() {
    val out = "hotswan-ios: markers=1\n" +
      "hotswan-ios: instant reload unavailable (edit not instant-reloadable yet) — falling back\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("the phase-2 fallback is keyed on this and must not be lost", r.iosFastMissed)
    assertTrue("inverting it here would break mergeIosFallback's `first.ok && iosFull.ok`", r.ok)
  }

  @Test fun `the capability line is ignored when the iOS leg was not part of this invocation`() {
    val r = parseReloadResult("hotswan-ios: markers=1\n", 0, "", multiLeg = false, iosInvolved = false)
    assertTrue(r.ok)
  }

  // ───────── the fast-miss detector matches both spellings ─────────

  @Test fun `the PRE-RENAME fast-path-unavailable spelling still fires the phase-2 fallback`() {
    // `resolveIosGradleFailureReason` defends against both spellings; a detector that knew only the new
    // one would miss an older Gradle plugin's line silently: no phase 2, no reload, green message.
    val out = "hotswan-ios: fast-path unavailable (connection refused) — falling back to the full reload\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertTrue("both spellings must be recognized", r.iosFastMissed)
  }

  // ───────── the iOS marker contract (the strings the Gradle task must print, verbatim) ─────────

  /**
   * The IDE cannot depend on `:interpreter-compiler-gradle`, so every `hotswan-ios:` head is duplicated
   * in [IosOutcomeMarkers] and pinned here, the same arrangement `DesktopMarkerContractTest` pins
   * for the `hotReload:` family. A rename on either side without the other is a silent no-op reload, so
   * the literals are asserted rather than derived.
   */
  @Test fun `the iOS marker literals are pinned on both sides`() {
    assertEquals("hotswan-ios: delivered", IosOutcomeMarkers.DELIVERED)
    assertEquals("hotswan-ios: reloaded", IosOutcomeMarkers.RELOADED)
    assertEquals("hotswan-ios: delivery NOT consumed", IosOutcomeMarkers.UNCONSUMED)
    assertEquals("hotswan-ios: the app declined", IosOutcomeMarkers.DECLINED)
    assertEquals("hotswan-ios: markers=1", IosOutcomeMarkers.CAPABILITY)
    assertEquals("hotswan-ios: markers=", IosOutcomeMarkers.CAPABILITY_PREFIX)
    assertTrue(
      "the capability line must be an instance of its own generation-agnostic prefix",
      IosOutcomeMarkers.CAPABILITY.startsWith(IosOutcomeMarkers.CAPABILITY_PREFIX),
    )
    assertEquals(
      "every terminal outcome head participates in the strictness gate",
      listOf(IosOutcomeMarkers.DELIVERED, IosOutcomeMarkers.RELOADED, IosOutcomeMarkers.UNCONSUMED),
      IosOutcomeMarkers.OUTCOME_HEADS,
    )
    // Pure ASCII: a charset round-trip can mangle a non-ASCII separator into `?`/U+FFFD, so these heads
    // avoid the whole class by construction.
    for (marker in IosOutcomeMarkers.OUTCOME_HEADS + IosOutcomeMarkers.CAPABILITY) {
      assertTrue("must stay ASCII: $marker", marker.all { it.code < 128 })
    }
  }

  @Test fun `an unrelated hotswan-ios line containing 'unavailable' is NOT a fast miss`() {
    // The stub generator logs `(xcrun unavailable?)`: a build failure, not a fast-path miss. A bare
    // `hotswan-ios:.*unavailable` match would fire phase 2 for it.
    val out = "hotswan-ios: could not resolve the iOS-simulator SDK frameworks dir (xcrun unavailable?) — x\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)
    assertFalse(r.iosFastMissed)
  }

  @Test fun `iosInvolved=false ignores stray unconsumed and declined lines`() {
    val out = "hotReload: applied — reloadedCount=1\n" +
      "hotswan-ios: delivery NOT consumed — x.framework was delivered but NOTHING WILL LOAD IT\n" +
      "hotswan-ios: the app declined 1 of 1 pushed update(s)…\n"
    val r = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = false)
    assertTrue("the iOS leg wasn't requested — its heads must be inert", r.ok)
    assertEquals("reloaded (1 class(es))", r.message)
  }

  // ────────────────────────── mergeIosFallback (iOS fast-first phase-2 merge) ──────────────────────────

  @Test fun `merge — android applied in phase 1 plus iOS full delivered in phase 2 is a merged success`() {
    val first = HotReloadService.Result(true, 3, "reloaded (3 class(es))", iosFastMissed = true)
    val iosFull = HotReloadService.Result(true, 0, "reloaded (iOS framework)")
    val m = mergeIosFallback(first, iosFull)
    assertTrue(m.ok)
    assertEquals(3, m.reloadedCount)
    assertEquals("reloaded (3 class(es) + iOS via full reload)", m.message)
  }

  @Test fun `merge — iOS-only fast miss then full delivered tracks the iOS success`() {
    // iOS-only reload: phase 1 had no Android/Desktop work (count 0, ok=true), just the missed fast leg.
    val first = HotReloadService.Result(true, 0, "reloaded (0 class(es))", iosFastMissed = true)
    val iosFull = HotReloadService.Result(true, 0, "reloaded (iOS framework)")
    val m = mergeIosFallback(first, iosFull)
    assertTrue(m.ok)
    assertEquals(0, m.reloadedCount)
    assertEquals("reloaded (iOS via full reload)", m.message)
  }

  @Test fun `merge — phase-2 iOS full failure after android applied is a partial naming the iOS failure`() {
    val first = HotReloadService.Result(true, 2, "reloaded (2 class(es))", iosFastMissed = true)
    val iosFull = HotReloadService.Result(false, null, "hotswan-ios: could not resolve the app container … booted?")
    val m = mergeIosFallback(first, iosFull)
    assertFalse(m.ok)
    assertEquals("the android classes still applied in phase 1", 2, m.reloadedCount)
    assertTrue(
      m.message.startsWith("partial reload — 2 class(es) applied, but the iOS full reload FAILED:"),
    )
    assertTrue(m.message.contains("could not resolve the app container"))
  }

  @Test fun `merge — iOS-only fast miss then full failure surfaces the iOS failure`() {
    val first = HotReloadService.Result(true, 0, "reloaded (0 class(es))", iosFastMissed = true)
    val iosFull = HotReloadService.Result(false, null, "hotswan-ios: no simulator UDID — …")
    val m = mergeIosFallback(first, iosFull)
    assertFalse(m.ok)
    assertNull(m.reloadedCount)
    assertEquals("hotswan-ios: no simulator UDID — …", m.message)
  }

  @Test fun `merge — a phase-1 leg failure with iOS full success is a partial naming the phase-1 failure`() {
    // Compound edge: the Android leg failed to compile while the iOS fast leg missed; the iOS full fallback
    // then succeeded. Overall not ok (Android is broken), but the iOS reload is surfaced honestly.
    val first = HotReloadService.Result(false, null, "compile error in Foo.kt", iosFastMissed = true)
    val iosFull = HotReloadService.Result(true, 0, "reloaded (iOS framework)")
    val m = mergeIosFallback(first, iosFull)
    assertFalse(m.ok)
    assertTrue(m.message.startsWith("iOS reloaded (full reload), but another leg FAILED:"))
    assertTrue(m.message.contains("compile error in Foo.kt"))
  }

  @Test fun `merge — nothingApplied propagates only when the iOS full leg also failed`() {
    val firstNothing = HotReloadService.Result(
      false, 0, "nothing applied — reinstall for com.x.R", nothingApplied = true, iosFastMissed = true,
    )
    // iOS full succeeded ⇒ the overall reload is not "nothing applied" (iOS applied).
    assertFalse(
      mergeIosFallback(firstNothing, HotReloadService.Result(true, 0, "reloaded (iOS framework)")).nothingApplied,
    )
    // iOS full also failed ⇒ genuinely nothing applied.
    assertTrue(
      mergeIosFallback(firstNothing, HotReloadService.Result(false, null, "hotswan-ios: no simulator UDID")).nothingApplied,
    )
  }

  // ────────────────────────── buildRestartResult (multi-leg restart) ──────────────────────────

  @Test fun `single-leg android RESTART_REQUIRED message is byte-identical (zero regression)`() {
    val r = buildRestartResult("Foo superclass changed", androidInvolved = true, multiLeg = false)
    assertFalse(r.ok)
    assertNull(r.reloadedCount)
    assertTrue(r.restartRequired)
    assertEquals("restart required — app relaunched (reason: Foo superclass changed)", r.message)
  }

  @Test fun `multi-leg android RESTART_REQUIRED appends a leg-agnostic manual-restart hint`() {
    // Leg-agnostic: a multi-leg reload could be Android+iOS (no Desktop), so the hint must not name "Desktop".
    val r = buildRestartResult("Foo iface changed", androidInvolved = true, multiLeg = true)
    assertTrue(r.restartRequired)
    assertEquals(
      "restart required — app relaunched (reason: Foo iface changed) " +
        "(other legs with a schema change may need a manual restart/rebuild)",
      r.message,
    )
  }

  @Test fun `non-android RESTART_REQUIRED does NOT relaunch android and tells the user to restart Desktop`() {
    // Desktop/iOS-only reload latched RESTART_REQUIRED → must not imply an Android relaunch.
    val r = buildRestartResult("Bar superclass changed", androidInvolved = false, multiLeg = true)
    assertFalse(r.ok)
    assertNull(r.reloadedCount)
    assertTrue(r.restartRequired)
    assertEquals("restart required — restart the Desktop app manually (reason: Bar superclass changed)", r.message)
  }

  @Test fun `a trailing route token does not move the verdict an older line produced`() {
    // The Gradle side appends ` route=instant` / ` route=delta` to the success line so the two tiers can
    // be told apart (they share the head). Every reader keys on the head, and none anchors at the end of
    // the line, so the verdict must be identical with and without the token.
    val plain = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed) (udid=U1, bundle=b)\n"
    val routed = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed) (udid=U1, bundle=b) " +
      "route=delta\n"
    val a = parseReloadResult(plain, 0, "", multiLeg = false, iosInvolved = true)
    val b = parseReloadResult(routed, 0, "", multiLeg = false, iosInvolved = true)
    assertEquals(a, b)
    assertTrue(b.ok)
    assertEquals("reloaded (iOS instant reload (1 update(s)))", b.message)
  }
}
