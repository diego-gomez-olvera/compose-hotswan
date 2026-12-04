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
 * **Mixed-leg strictness** for [composeReloadResult] / [composeMixedLegReloadResult].
 *
 * Routing the whole combined stdout of an iOS-involved invocation through the lenient [parseReloadResult]
 * would make a simultaneous Android+iOS reload lose the Android marker-strictness a pure Android reload
 * has (the capability handshake's "exit 0 + no outcome marker ⇒ red"): a save whose `hotReload` task
 * never ran (excluded/renamed task, version skew) would read green just because the iOS leg rode along
 * in the same Gradle invocation.
 *
 * Pinned here: the Android/Desktop verdict comes from the strict [parseReloadOutcome] over the same
 * output, the iOS verdict from [parseIosLegSignals] (delivered / instant / fast-miss / unconsumed /
 * declined), and the merge (i) always carries `iosFastMissed` for the phase-2 fallback, (ii) never lets
 * an iOS success round an Android/Desktop red up to green, (iii) leaves pure-iOS and single-leg
 * invocations unchanged (routing tests below).
 */
class ComposeMixedLegReloadResultTest {

  private val capability = "hotReload: markers=1\n"
  private val iosDelivered =
    "hotswan-ios: delivered hotswanreload7.framework → /Users/x/…/Documents (udid=SIM-1, bundle=com.x)\n"
  private val iosInstant = "hotswan-ios: reloaded HotswanReload instantly (2 update(s), no rebuild needed)\n"
  private val iosFastMiss =
    "hotswan-ios: instant reload unavailable (connection refused) — falling back to the full reload\n"
  private val iosUnconsumed = "hotswan-ios: delivery NOT consumed — hotswanreload7.framework was " +
    "delivered but NOTHING WILL LOAD IT, so the edit stays stale."

  private fun mixed(output: String, exit: Int = 0, why: String = "") =
    composeReloadResult(
      output, exit, why, multiLeg = true,
      iosInvolved = true, androidInvolved = true, desktopInvolved = false,
    )

  // ────────────────────────── routing (single-leg behavior preserved) ──────────────────────────

  @Test fun `android-only routes through the strict parser (marker silence stays red)`() {
    val r = composeReloadResult(
      capability, 0, "", multiLeg = false,
      iosInvolved = false, androidInvolved = true, desktopInvolved = false,
    )
    assertFalse("capability announced + no marker = the silent-green hole → red", r.ok)
    assertTrue(r.message.contains("NO outcome marker"))
  }

  @Test fun `pure iOS keeps the lenient path - no capability handshake can arrive, so no marker strictness`() {
    // A pure-iOS invocation runs no Android/Desktop HotReloadTask, so no `hotReload:` marker family can
    // ever be printed. The strict rule would be a guaranteed false red: the lenient parse must stay.
    val r = composeReloadResult(
      iosDelivered, 0, "", multiLeg = false,
      iosInvolved = true, androidInvolved = false, desktopInvolved = false,
    )
    assertTrue(r.ok)
    assertEquals("reloaded (iOS framework)", r.message)
  }

  @Test fun `pure iOS empty output stays the legacy lenient green`() {
    val r = composeReloadResult(
      "", 0, "", multiLeg = false,
      iosInvolved = true, androidInvolved = false, desktopInvolved = false,
    )
    assertTrue(r.ok)
    assertEquals("reloaded (0 class(es))", r.message)
  }

  // ────────────────────────── (ii) the strictness leak itself ──────────────────────────

  @Test fun `android marker-silence stays RED when iOS rides along and delivers`() {
    // Capability announced, the Android task never pushed (no marker), the iOS leg delivered. A lenient
    // routing would report a clean iOS green, silently masking that the Android half of the edit never
    // reached the device. Both truths must survive: red overall, iOS success named.
    val r = mixed(capability + iosDelivered)
    assertFalse("the android leg printed NO marker under an announced capability → not green", r.ok)
    assertTrue(r.message.startsWith("partial reload — iOS framework applied, but the Android/Desktop leg:"))
    assertTrue("the strict reason must survive the merge", r.message.contains("NO outcome marker"))
    assertEquals("iOS applied → the graph built → non-null (recovery must not fire)", 0, r.reloadedCount)
  }

  @Test fun `android marker-silence stays RED when iOS rides along with only a fast-miss`() {
    val r = mixed(capability + iosFastMiss)
    assertFalse(r.ok)
    assertTrue(r.message.contains("NO outcome marker"))
    assertTrue("the miss must still arm the phase-2 fallback", r.iosFastMissed)
  }

  @Test fun `legacy gradle plugin (no capability) keeps the lenient android green + the iOS delivery`() {
    // Old Gradle plugin + new IDE: benign outcomes are warn-level (invisible under -q) and no handshake
    // arrives, so strictness must not apply (that false red is exactly what the handshake exists to avoid).
    val r = mixed(iosDelivered)
    assertTrue(r.ok)
    assertEquals(0, r.reloadedCount)
    assertEquals("reloaded (iOS framework)", r.message)
  }

  // ────────────────────────── (i) fast-miss preserved + both truths ──────────────────────────

  @Test fun `android applied + iOS fast miss keeps both truths`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n" + iosFastMiss
    val r = mixed(out)
    assertTrue("the android classes really applied", r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue("the miss must arm the phase-2 full reload", r.iosFastMissed)
    assertEquals("the missed fast leg is not a delivery", "reloaded (2 class(es))", r.message)
  }

  @Test fun `android applied + iOS delivered is a green naming both`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n" + iosDelivered
    val r = mixed(out)
    assertTrue(r.ok)
    assertEquals(2, r.reloadedCount)
    assertEquals("reloaded (2 class(es) + iOS framework)", r.message)
    assertFalse(r.iosFastMissed)
  }

  @Test fun `multi-leg counts are the strict MAX, never the lenient SUM`() {
    // Each leg applies the same edit to its own runtime: the strict parser's MAX is the honest number
    // (summing 2+2 would give a fictitious 4).
    val out = capability + "hotReload: applied — reloadedCount=2\n" +
      "hotReload: applied — reloadedCount=2\n" + iosDelivered
    val r = mixed(out)
    assertTrue(r.ok)
    assertEquals(2, r.reloadedCount)
  }

  @Test fun `strict partial notes AND the iOS declined note both survive the merge`() {
    val declined = "hotswan-ios: the app declined 1 of 3 pushed update(s), none of them part of your " +
      "edit: [com.x.Chart] — those composables keep their built-in version; editing one falls back to " +
      "the full reload."
    val out = capability + "hotReload: applied — reloadedCount=2\n" +
      "hotReload: partial — reinstall for: com.x.Bar\n" + iosInstant + declined + "\n"
    val r = mixed(out)
    assertTrue(r.ok)
    // The head names the installed-update count the socket leg reported.
    assertEquals(
      "reloaded (2 class(es) + iOS instant reload (2 update(s))) — partial: reinstall for: com.x.Bar | $declined",
      r.message,
    )
    assertTrue("the amber state is structured now, not derived from the word 'partial'", r.partial)
  }

  @Test fun `an iOS render check beside applied android classes keeps the android green as a partial`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n" + iosInstant +
      "hotswan-ios: render check — the update(s) were installed, but the app did not answer the render confirm\n"
    val r = mixed(out)
    assertTrue(r.ok)
    assertTrue(r.partial)
    assertEquals(
      "reloaded (2 class(es) + iOS instant reload (2 update(s))) — partial: the update(s) were installed, but the " +
        "app did not answer the render confirm",
      r.message,
    )
  }

  // ───────── mixed-leg honesty for a silent / no-op iOS leg ───────────────────────────────────────────

  @Test fun `a markers-capable iOS leg that reported NOTHING is noted, never inverted to a red`() {
    // The Android leg genuinely applied; inverting it would be a false red. But a plain green hides a
    // stale simulator, so it becomes an appended note + the structured amber bit.
    val out = capability + "hotReload: applied — reloadedCount=2\n" + "hotswan-ios: markers=1\n"
    val r = mixed(out)
    assertTrue("the android classes really are live", r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue(r.partial)
    assertTrue(r.message.contains("the iOS leg reported NO outcome"))
    assertEquals("partial_reinstall", ReloadOutcome.fromResult(r, fastPath = false).health)
  }

  @Test fun `without the iOS capability line, a silent iOS leg keeps the clean green (version skew)`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n"
    val r = mixed(out)
    assertTrue(r.ok)
    assertFalse(r.partial)
    assertEquals("reloaded (2 class(es))", r.message)
  }

  @Test fun `an iOS instant reload that installed 0 updates is amber, not a clean green`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n" +
      "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed)\n"
    val r = mixed(out)
    assertTrue("the android half is live", r.ok)
    assertTrue(r.partial)
    assertTrue(r.message.contains("0 update(s)"))
  }

  @Test fun `android nothing-applied is NOT masked by an iOS delivery`() {
    // Skipping the nothing-applied gate whenever iosDelivered would silently round a stale Android edit
    // up to a clean iOS green. It is a red partial naming both.
    val out = capability + "hotReload: nothing-applied — reinstall the APK to pick up: com.x.Foo\n" + iosDelivered
    val r = mixed(out)
    assertFalse(r.ok)
    assertTrue(r.message.startsWith("partial reload — iOS framework applied, but the Android/Desktop leg:"))
    assertTrue(r.message.contains("nothing applied"))
  }

  // ────────────────────────── unconsumed delivery (signal d) in the mixed merge ──────────────────────────

  @Test fun `unconsumed delivery turns a mixed green into a red partial naming the stale iOS edit`() {
    val out = capability + "hotReload: applied — reloadedCount=2\n" + iosDelivered + iosUnconsumed + "\n"
    val r = mixed(out)
    assertFalse("delivered-but-unconsumed is a stale edit, never a success", r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — 2 class(es) applied, but the iOS delivery was NOT consumed:"))
    assertTrue(r.message.contains("NOTHING WILL LOAD IT"))
  }

  @Test fun `unconsumed delivery with no android classes is the stale outcome itself`() {
    val out = capability + "hotReload: applied — reloadedCount=0\n" + iosDelivered + iosUnconsumed + "\n"
    val r = mixed(out)
    assertFalse(r.ok)
    assertTrue(r.nothingApplied)
    assertEquals(0, r.reloadedCount)
    assertEquals(iosUnconsumed, r.message)
  }

  // ────────────────────────── exit != 0 reconciliation (recovery contract) ──────────────────────────

  @Test fun `exit 1 with android applied and iOS delivered is a partial naming both`() {
    val out = "hotReload: applied — reloadedCount=2\n" + iosDelivered + "FAILURE\n"
    val r = mixed(out, exit = 1, why = "hotReload: server replied FAILED — …")
    assertFalse(r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — 2 class(es) + iOS framework applied, but a leg FAILED:"))
    // No unconsumed-delivery report in this output → nothing may be appended (the other half of the
    // overlap case below).
    assertFalse(r.message.contains("; also:"))
  }

  @Test fun `exit 1 partial ALSO surfaces an unconsumed iOS delivery instead of dropping it`() {
    // The rare `--continue` overlap: the Android leg applied, another leg failed (exit != 0), and the iOS
    // full delivery landed with nothing consuming it (signal (d), exit-0 on its own leg). Dropping the
    // staleness report here would name the applied classes and the failed leg while silently hiding that
    // the iOS edit is also stale. One appended sentence keeps every truth.
    val out = "hotReload: applied — reloadedCount=2\n" + iosDelivered + iosUnconsumed + "\nFAILURE\n"
    val r = mixed(out, exit = 1, why = "Execution failed for task ':desktopApp:hotswanReloadMain'.")
    assertFalse(r.ok)
    assertEquals(2, r.reloadedCount)
    assertTrue(r.message.startsWith("partial reload — 2 class(es) applied, but a leg FAILED:"))
    assertTrue(
      "the unconsumed-delivery report must be appended, not dropped",
      r.message.contains("; also: $iosUnconsumed"),
    )
    // [parseIosLegSignals] forces `applied=false` when the report is present: the head must not
    // count the stale delivery as an applied iOS framework.
    assertFalse(r.message.contains("iOS framework applied"))
  }

  @Test fun `exit 1 with NOTHING applied keeps reloadedCount null so ambiguous-variant recovery still fires`() {
    val why = "hotReload<Variant> is ambiguous in project ':app' — Candidates are: hotReloadDemoDebug, hotReloadProdDebug"
    val r = mixed("$why\n", exit = 1, why = why)
    assertFalse(r.ok)
    assertNull("no leg ran → null count → recovery triggers (and re-runs ALL legs)", r.reloadedCount)
    assertEquals(why, r.message)
  }
}
