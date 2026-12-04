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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for the **iOS-simulator** failure classifier ([resolveIosGradleFailureReason] +
 * [iosFailureRemedyOrEmpty]), the iOS counterpart of [GradleFailureReasonTest]. Same two-tier pattern
 * as Android: the `hotswan-ios: …` reason the iOS task threw is surfaced, then a signature-matched
 * remedy is appended (and never a speculative one).
 *
 * Contract pinned here:
 *  - each known signature → its (and only its) remedy appended;
 *  - a `hotswan-ios:` reason with no known signature → surfaced, no remedy;
 *  - a non-iOS failure (no `hotswan-ios:` line) → falls through to the generic resolver, no iOS remedy;
 *  - the `hotswan-ios: delivered …` success line + a cross-leg `RESTART_REQUIRED` must not be
 *    mis-surfaced as the failure (the multi-leg restart signal survives).
 */
class IosGradleFailureReasonTest {

  /** A realistic `* What went wrong:` block wrapping a thrown `hotswan-ios: …` GradleException. */
  private fun iosFailureOutput(task: String, message: String): String = """
    FAILURE: Build failed with an exception.

    * What went wrong:
    Execution failed for task '$task'.
    > $message

    * Try:
    > Run with --stacktrace option to get the stack trace.
    BUILD FAILED in 4s
  """.trimIndent()

  // ── each signature → its remedy ──

  @Test fun `no simulator UDID failure surfaces the reason and the boot-a-sim remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>` (or " +
        "`-PhotswanIosUdid=<udid1>,<udid2>,…` for several booted simulators).",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("surfaces the hotswan-ios reason verbatim", reason.startsWith("hotswan-ios: no simulator UDID"))
    assertTrue("appends the boot-a-sim remedy", reason.contains("[HotSwan] Boot an iOS simulator and select it"))
    assertTrue("names the iossim device tool window", reason.contains("`iossim:<UDID>`"))
  }

  @Test fun `no app bundle id failure surfaces the reason and the bundle-id remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: no app bundle id — pass `-PhotswanIosBundleId=<id>`, set `hotswan.iosBundleId`.",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotswan-ios: no app bundle id"))
    assertTrue("names the Settings knob", reason.contains("Settings → Tools → Compose HotSwan → iOS Bundle ID"))
    assertTrue("names the extension knob", reason.contains("iosBundleId.set"))
    assertTrue("names the .xcodeproj auto-detect", reason.contains(".xcodeproj"))
  }

  @Test fun `app-container failure surfaces the reason and the boot-and-install remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-1` " +
        "— is the simulator booted and the app installed?",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertTrue("names the offending simulator", reason.contains("`SIM-1`"))
    assertTrue(
      "appends the boot-and-install remedy",
      reason.contains("[HotSwan] The simulator must be booted AND the app installed/launched"),
    )
  }

  @Test fun `linked-framework-not-found failure surfaces the reason and the KN-link remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: linked framework not found at /build/bin/.../hotswanreload7.framework — did " +
        "`linkHotswanReloadDebugFramework<Target>` run?",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotswan-ios: linked framework not found"))
    assertTrue(reason.contains("[HotSwan] The iOS build failed"))
  }

  @Test fun `stub-framework generation failure surfaces the reason and the xcode-select remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanGenerateIosStubsIosSimulatorArm64",
      "hotswan-ios: failed to generate stub framework `FirebaseMessaging` (clang exit 1).",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotswan-ios: failed to generate stub framework"))
    assertTrue(reason.contains("[HotSwan] Xcode command-line tools are required"))
    assertTrue(reason.contains("xcode-select --install"))
  }

  // ── a hotswan-ios reason with no known signature → surfaced, but no remedy ──

  @Test fun `an unknown hotswan-ios failure is surfaced verbatim with no remedy`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: some brand-new failure mode we have no specific hint for yet.",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("still surfaces the hotswan-ios reason", reason.startsWith("hotswan-ios: some brand-new failure mode"))
    assertFalse("no speculative remedy for an unknown signature", reason.contains("[HotSwan]"))
  }

  // ── a non-iOS failure falls through to the generic resolver (no iOS remedy) ──

  @Test fun `a non-iOS compile error falls through to the generic reason with no iOS remedy`() {
    val output = """
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:compileKotlinIosSimulatorArm64'.
      > Compilation error. See log for more details

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    // identical to what the generic resolver would produce: no hotswan-ios line present.
    assertEquals(resolveGradleFailureReason(output, 1), reason)
    assertTrue(reason.contains("Compilation error"))
    assertFalse(reason.contains("[HotSwan] Boot an iOS simulator"))
  }

  @Test fun `a block-less JVM-launch failure still routes through the generic JDK path`() {
    // No hotswan-ios line at all ⇒ the iOS classifier defers to the generic resolver, so the
    // JDK-mismatch tail + remedy still apply even on an iOS-involved invocation.
    val output = "ERROR: JAVA_HOME is set to an invalid directory: /nonexistent/jdk"
    val reason = resolveIosGradleFailureReason(output, 1)
    assertEquals(resolveGradleFailureReason(output, 1), reason)
    assertTrue(reason.contains("JAVA_HOME is set to an invalid directory"))
    assertTrue(reason.contains("[HotSwan] This looks like a JDK mismatch"))
  }

  // ── regression guards: success + cross-leg signals must not be mis-surfaced ──

  @Test fun `a cross-leg RESTART_REQUIRED keeps precedence over a delivered iOS leg (multi-leg restart survives)`() {
    // Multi-leg Android+iOS under `--continue`: the iOS leg delivered, the Android leg latched
    // RESTART_REQUIRED. The classifier must not surface the delivery line (which would drop the
    // restart signal the caller keys off): RESTART_REQUIRED must win.
    val output = """
      hotswan-ios: delivered hotswanreload7.framework → /data/Documents (udid=SIM-1, bundle=com.x.app)
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:hotReloadDebug'.
      > hotReload: server replied RESTART_REQUIRED — relaunch the app. reason: superclass changed

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("RESTART_REQUIRED wins", reason.startsWith("hotReload: server replied RESTART_REQUIRED"))
    assertTrue("the restart detector still fires", isRestartRequiredMessage(reason))
    assertFalse("must not mis-surface the delivered success line", reason.contains("delivered"))
  }

  @Test fun `a partial multi-sim failure skips the delivered line and surfaces the failing sim`() {
    // Delivered to SIM-1, then failed resolving SIM-2's container (multi-sim, no `--continue` needed:
    // one task, sequential per-sim delivery). The `delivered` success line must be skipped so the
    // actual failure is what surfaces.
    val output = """
      hotswan-ios: delivered hotswanreload9.framework → /data/Documents (udid=SIM-1, bundle=com.x.app)
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:hotswanReloadIosSimulatorArm64'.
      > hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-2` — is the simulator booted and the app installed?

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("surfaces the failing sim, not the delivered one", reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertTrue(reason.contains("`SIM-2`"))
    assertTrue(reason.contains("[HotSwan] The simulator must be booted AND the app installed/launched"))
  }

  // ── the link-free fast path's success / fallback lines must not be surfaced as the failure ──

  @Test fun `a socket-reloaded fast-path success line is never surfaced as the failure reason (Bug 1)`() {
    // Multi-leg under `--continue`: the iOS fast leg socket-reloaded (success, exit 0) while the Android leg
    // failed to compile. The classifier must fall through to the Android failure, not pick the iOS success.
    val output = """
      hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertEquals(resolveGradleFailureReason(output, 1), reason)
    assertFalse("must not surface the instant-reload success line", reason.contains("instantly"))
    assertTrue(reason.contains("Compilation error"))
  }

  @Test fun `a fast-path-unavailable fallback line is never surfaced as the failure reason (Bug 1)`() {
    val output = """
      hotswan-ios: instant reload unavailable (connection refused) — falling back to the full reload
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertEquals(resolveGradleFailureReason(output, 1), reason)
    assertFalse("must not surface the fallback line", reason.contains("instant reload unavailable"))
    assertTrue(reason.contains("Compilation error"))
  }

  @Test fun `a partial multi-sim reload skips the socket-reloaded line and surfaces the failing sim (Bug 1)`() {
    // sim-1 socket-reloaded (fast path, success); sim-2's container could not be resolved. The success line
    // must be skipped so the real failure surfaces, proving the exclusion doesn't swallow a genuine error.
    val output = """
      hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:hotswanReloadIosSimulatorArm64Fast'.
      > hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-2` — is the simulator booted and the app installed?

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("surfaces the failing sim, not the socket-reloaded one", reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertTrue(reason.contains("`SIM-2`"))
    assertFalse(reason.contains("instantly"))
    assertTrue("the app-container remedy still appends", reason.contains("[HotSwan] The simulator must be booted AND the app installed/launched"))
  }

  // ── honesty signals: the four `quiet` lines are exit-0 diagnostics, never the failure
  //    reason; surfacing one on a `--continue` multi-leg exit≠0 would mask the failing leg. ──

  @Test fun `the promoted honesty-signal lines are never surfaced as the failure reason`() {
    val signals = listOf(
      "hotswan-ios: instant reload rejected (device declined the update) — doing the full reload instead.",
      "hotswan-ios: instant reload not applicable (app not reachable (no reload connection yet)) — doing the full reload instead.",
      "hotswan-ios: the app declined 2 of 5 pushed update(s), none of them part of your edit: [com.x.Chart] — those composables keep their built-in version; editing one falls back to the full reload.",
      "hotswan-ios: delivery NOT consumed — hotswanreload7.framework was delivered but NOTHING WILL LOAD IT, so the edit stays stale.",
      "hotswan-ios: note — op-stream/registrar ID PARITY BROKEN: 1 of 56 emitted id(s) are not registered…",
    )
    for (signal in signals) {
      val output = """
        $signal
        FAILURE: Build failed with an exception.

        * What went wrong:
        Execution failed for task ':app:compileDebugKotlin'.
        > Compilation error. See log for more details

        * Try:
        > Run with --stacktrace option to get the stack trace.
      """.trimIndent()
      val reason = resolveIosGradleFailureReason(output, 1)
      assertEquals(
        "the diagnostic must be excluded so the real failure surfaces: $signal",
        resolveGradleFailureReason(output, 1),
        reason,
      )
      assertTrue("the real failing leg must surface", reason.contains("Compilation error"))
    }
  }

  @Test fun `a genuine hotswan-ios failure still surfaces past the excluded honesty signals`() {
    // The exclusions must not swallow a real error printed alongside them.
    val output = """
      hotswan-ios: instant reload rejected (device declined the update) — doing the full reload instead.
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:hotswanReloadIosSimulatorArm64'.
      > hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-2` — is the simulator booted and the app installed?
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertFalse(reason.contains("instant reload rejected"))
  }

  // ── informational heads are not failure reasons ──
  //
  //  - the capability handshake is the literal first statement of `HotReloadIosTask.deliver()` and
  //    therefore precedes every iOS failure in the output, and this resolver takes the first matching
  //    line, so it would displace the real `hotswan-ios:` cause of every iOS failure;
  //  - the latched-revert head reports that a previous reload was reverted on device and that this run
  //    is doing the full reload instead (the correct recovery, still running in this task).

  @Test fun `the capability handshake is never surfaced as the failure reason`() {
    // The handshake precedes the throw, so a real iOS failure sits below it in the same output. Picking
    // the first `hotswan-ios:` line would report `hotswan-ios: markers=1` as the cause.
    val output = """
      ${IosOutcomeMarkers.CAPABILITY}
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:hotswanReloadIosSimulatorArm64'.
      > hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-2` — is the simulator booted and the app installed?
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertFalse("the capability marker must never BE the reason, got: $reason", reason.contains("markers="))
    assertTrue("the real iOS cause must surface", reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertTrue("…with its remedy", reason.contains("[HotSwan] The simulator must be booted AND the app installed/launched"))
  }

  @Test fun `a future capability generation is excluded too`() {
    // The IDE accepts any generation >= 1, so the exclusion must be generation-agnostic: a `markers=2`
    // plugin must not re-open the hole the `markers=1` exclusion closes.
    val output = """
      ${IosOutcomeMarkers.CAPABILITY_PREFIX}2
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertEquals(resolveGradleFailureReason(output, 1), reason)
    assertTrue(reason.contains("Compilation error"))
  }

  @Test fun `the latched-revert head is never surfaced as the failure reason`() {
    // Built from the real constant plus the real tail, so the exclusion and the head can never drift.
    val head = "${IosOutcomeMarkers.LATCHED_REVERT} on device (restart required: HotSwan: the reload of " +
      "the composable with funKey=27181 was applied and then REVERTED on device — its interpreted body " +
      "wrote a different slot sequence than the compiled one.) — doing the full reload instead."
    val output = """
      $head
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:compileDebugKotlin'.
      > Compilation error. See log for more details

      * Try:
      > Run with --stacktrace option to get the stack trace.
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertEquals(
      "the informational revert head must be excluded so the real failure surfaces",
      resolveGradleFailureReason(output, 1),
      reason,
    )
    assertFalse("must not surface the revert head", reason.contains("REVERTED"))
    assertTrue("the real failing leg must surface", reason.contains("Compilation error"))
  }

  @Test fun `the borrowed-topology note never displaces the real cause (literal head)`() {
    // Deliberately not derived from `NEVER_A_FAILURE_REASON`: the list-driven test iterates the list
    // itself, so deleting an entry simply stops testing it. The head is spelled out here so the
    // exclusion cannot be removed without this going red.
    //
    // `IosBorrowedTopology.kt` emits this at `logger.quiet` on a run that is applying the edit (a leaf
    // module's delta built inside the app module's topology), and it is printed before any later throw
    // in the same task: the handshake's displacement profile exactly.
    val output = """
      hotswan-ios: this module has no klib topology of its own, so its reload delta is being built in :app:shared's — the topology the running app was actually linked against. If it stops applying, rebuild :app:shared once.
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:ui-components:hotswanReloadIosSimulatorArm64'.
      > hotswan-ios: linked framework not found at /x — did `linkHotswanReloadDebugFrameworkIosSimulatorArm64` run?
    """.trimIndent()
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(
      "the borrowed-topology note must not be picked as the failure reason, got: $reason",
      reason.startsWith("hotswan-ios: linked framework not found"),
    )
    assertFalse(
      "a note about which module lent the closure is not a reason to fix anything",
      reason.contains("no klib topology of its own"),
    )
  }

  @Test fun `every head declared informational is excluded, and a genuine failure still wins`() {
    // Drift guard over the whole list: each entry, rendered as a line, must be skipped in favour of the
    // real cause below it. Uses the real constants, so adding a head without excluding it fails here.
    for (head in IosOutcomeMarkers.NEVER_A_FAILURE_REASON) {
      val output = """
        $head some trailing detail — and more
        FAILURE: Build failed with an exception.

        * What went wrong:
        Execution failed for task ':shared:hotswanReloadIosSimulatorArm64'.
        > hotswan-ios: linked framework not found at /x — did `linkHotswanReloadDebugFrameworkIosSimulatorArm64` run?
      """.trimIndent()
      val reason = resolveIosGradleFailureReason(output, 1)
      assertTrue(
        "`$head` must not be picked as the failure reason, got: $reason",
        reason.startsWith("hotswan-ios: linked framework not found"),
      )
    }
  }

  @Test fun `every excluded head matches the Gradle plugin's emitted text (cross-module drift pin)`() {
    // `:plugin` cannot depend on `:interpreter-compiler-gradle`, so these heads are duplicated literals.
    // A charset mismatch in one copy would silently break an entry with nothing failing, so pin the two
    // copies together against the real source: every excluded head must literally occur in the task that
    // emits it. An exclusion whose head no longer exists is dead code that hides nothing and, worse,
    // says nothing when the live head drifts out from under it.
    val code = HotReloadIosTaskSource.read() + IosBorrowedTopologySource.read()
    val pinned = IosOutcomeMarkers.NEVER_A_FAILURE_REASON - IosOutcomeMarkers.DEAD_HEADS
    assertTrue("the pin must cover more than the dead entries", pinned.size >= 12)
    for (head in pinned) {
      assertTrue(
        "`$head` is excluded by `resolveIosGradleFailureReason` but no longer occurs in " +
          "the Gradle plugin's emitting sources (HotReloadIosTask.kt / IosBorrowedTopology.kt) — " +
          "the emitted head was renamed and the exclusion is now dead. " +
          "Update BOTH sides, or move the head to `IosOutcomeMarkers.DEAD_HEADS` if it is deliberately " +
          "retired.",
        code.contains(head),
      )
    }
  }

  @Test fun `neither capability handshake is echoed to the user's tool-window log`() {
    // Both handshakes are machine-only (they let the parser tell a silent run from an old plugin). An
    // echo filter that knew only the Android one would let the iOS twin, printed once per reload task,
    // become a noise line on every save.
    assertFalse("Android handshake must stay machine-only", shouldEchoGradleLine(HotReloadOutcomeMarkers.CAPABILITY))
    assertFalse("iOS handshake must stay machine-only", shouldEchoGradleLine(IosOutcomeMarkers.CAPABILITY))
    assertFalse("…for any generation", shouldEchoGradleLine("${IosOutcomeMarkers.CAPABILITY_PREFIX}2"))
    // …and everything the user does need still echoes live: that live echo is what lets a fast Android
    // leg's result appear while a slow iOS link is still running.
    assertTrue(shouldEchoGradleLine("hotReload: applied 3 class(es)"))
    assertTrue(shouldEchoGradleLine("hotswan-ios: reloaded HotswanReload instantly (1 update(s))"))
    assertTrue(shouldEchoGradleLine("hotswan-ios: delivery NOT consumed — nothing will load it"))
    assertTrue(shouldEchoGradleLine("[HotSwan] some diagnostic"))
    assertFalse("unrelated Gradle chatter is not echoed", shouldEchoGradleLine("> Task :app:compileDebugKotlin"))
  }

  // ── iosFailureRemedyOrEmpty unit behaviour ──

  @Test fun `iosFailureRemedyOrEmpty is empty without a known signature and non-empty with each`() {
    assertEquals("", iosFailureRemedyOrEmpty("just some unrelated build output\nBUILD FAILED"))
    assertEquals("", iosFailureRemedyOrEmpty("hotswan-ios: delivered foo.framework → /x"))
    // The link-free fast path's success / fallback lines are not failure signatures either.
    assertEquals("", iosFailureRemedyOrEmpty("hotswan-ios: reloaded HotswanReload instantly (1 update(s))"))
    assertEquals("", iosFailureRemedyOrEmpty("hotswan-ios: instant reload unavailable (x) — falling back"))
    assertTrue(iosFailureRemedyOrEmpty("hotswan-ios: no simulator UDID").contains("Boot an iOS simulator"))
    assertTrue(iosFailureRemedyOrEmpty("hotswan-ios: no app bundle id").contains("iOS Bundle ID"))
    assertTrue(
      iosFailureRemedyOrEmpty("hotswan-ios: could not resolve the app container").contains("must be booted AND the app installed"),
    )
    assertTrue(iosFailureRemedyOrEmpty("hotswan-ios: linked framework not found").contains("The iOS build failed"))
    assertTrue(iosFailureRemedyOrEmpty("hotswan-ios: failed to generate stub framework").contains("xcode-select --install"))
  }

  @Test fun `every remedy is prefixed with the HotSwan tag on its own blank line`() {
    for (sig in listOf(
      "hotswan-ios: no simulator UDID",
      "hotswan-ios: no app bundle id",
      "hotswan-ios: could not resolve the app container",
      "hotswan-ios: linked framework not found",
      "hotswan-ios: failed to generate stub framework",
    )) {
      assertTrue("remedy for `$sig` must start with the HotSwan tag", iosFailureRemedyOrEmpty(sig).startsWith("\n\n[HotSwan] "))
    }
  }

  // ── stale Kotlin/Native incremental-compilation cache (reads as "HotSwan is broken") ──

  /**
   * The verbatim shape seen on `linkHotswanReloadDebugFrameworkIosSimulatorArm64` in a project with
   * `kotlin.incremental.native=true`. There is no `hotswan-ios:` line (the KN compiler dies before the
   * hotswan task body runs), so this exercises the deferral to the generic resolver, which is where the
   * remedy has to live for this signature to be reachable at all.
   */
  private val staleNativeIcCacheOutput: String = """
    FAILURE: Build failed with an exception.

    * What went wrong:
    Execution failed for task ':shared:linkHotswanReloadDebugFrameworkIosSimulatorArm64'.
    > java.lang.AssertionError: Lowering ReturnsInsertion: phases [Autobox, Coroutines, Enums] are required, but not satisfied
    > Failed to build cache for /Users/x/app/shared/build/classes/kotlin/iosSimulatorArm64/main/klib/shared

    * Try:
    > Run with --stacktrace option to get the stack trace.
    BUILD FAILED in 21s
  """.trimIndent()

  @Test fun `a stale Kotlin-Native IC cache is explained instead of dumped as a raw compiler assertion`() {
    val reason = resolveIosGradleFailureReason(staleNativeIcCacheOutput, 1)
    // The raw cause is still shown (never hidden) …
    assertTrue("keeps the raw compiler error", reason.contains("are required, but not satisfied"))
    // … but it is not the whole story: shown alone, it reads as "HotSwan is broken".
    assertTrue("names the real cause in plain language", reason.contains("[HotSwan] This looks like a Kotlin/Native compilation-CACHE failure"))
    assertTrue("says it is not a hot reload failure", reason.contains("rather than a hot reload failure"))
    assertTrue("gives the IC remedy", reason.contains("-Pkotlin.incremental.native=false"))
    assertTrue("names the cache directory to delete", reason.contains("kotlin-native-ic-cache"))
    assertTrue("stays honest about the not-the-cache case", reason.contains("survives a cache-free"))
  }

  @Test fun `the remedy hedges rather than promising the users code is innocent`() {
    // HotSwan's own Stage-2 lambda hoisting can corrupt a klib and surface the same CacheBuilder line
    // (ComposableThunkInjector.rebuiltBodyIsLinkable documents exactly that), so blaming an IC cache
    // first can misdiagnose. The wording must match jdkMismatchRemedyOrEmpty's "This looks like …"
    // register and must not assert innocence.
    val reason = nativeIncrementalCacheRemedyOrEmpty(staleNativeIcCacheOutput)
    assertTrue("must hedge the diagnosis", reason.contains("This looks like"))
    assertFalse("must not promise the user's code is fine", reason.contains("Your code is most likely fine"))
  }

  @Test fun `the remedy offers cacheKind=none for the auto-cache, where the IC flag is a no-op`() {
    // KGP passes -Xauto-cache-from whenever cacheKind != NONE && !optimized, independent of
    // kotlin.incremental.native. So `Failed to build cache for` also fires with IC already off, and
    // telling the user only about the IC flag would send them in a circle.
    val reason = nativeIncrementalCacheRemedyOrEmpty("Failed to build cache for /x/klib/shared")
    assertTrue("offers the auto-cache off switch", reason.contains("-Pkotlin.native.cacheKind=none"))
    assertTrue("explains why the IC flag can be a no-op", reason.contains("auto-cache"))
  }

  @Test fun `the IC-cache remedy also reaches the generic resolver path (non-iOS-classified invocations)`() {
    // resolveIosGradleFailureReason only runs when `iosInvolved`; the KN link failure must be
    // explained on the plain path too, since that is the function the iOS one delegates to.
    assertEquals(
      resolveGradleFailureReason(staleNativeIcCacheOutput, 1),
      resolveIosGradleFailureReason(staleNativeIcCacheOutput, 1),
    )
    assertTrue(resolveGradleFailureReason(staleNativeIcCacheOutput, 1).contains("kotlin-native-ic-cache"))
  }

  @Test fun `the CacheBuilder line alone is enough — it has exactly one emitter in the toolchain`() {
    // backend.konan.CacheBuilder.tryBuildingLibraryCache is the only thing that prints this, so it is
    // self-identifying as Kotlin/Native and needs no corroboration.
    assertTrue(nativeIncrementalCacheRemedyOrEmpty("Failed to build cache for /x").startsWith("\n\n[HotSwan] "))
  }

  @Test fun `the lowering assertion needs a Kotlin-Native co-signal, because JVM-JS-Wasm share that phase infra`() {
    val assertionOnly =
      "e: Lowering ReturnsInsertion: phases [Autobox, Coroutines, Enums] are required, but not satisfied"
    // `are required, but not satisfied` is built by the shared config.phaser.NamedCompilerPhase, which
    // the JVM backend links too, and this helper is appended on the non-iOS path as well. Without a KN
    // marker we must stay silent rather than hand an Android failure Kotlin/Native advice.
    assertEquals(
      "a bare lowering assertion with no KN context must NOT get native cache advice",
      "",
      nativeIncrementalCacheRemedyOrEmpty(assertionOnly),
    )
    val androidOnly = resolveGradleFailureReason(
      "Execution failed for task ':app:compileDebugKotlin'.\n$assertionOnly",
      1,
    )
    assertFalse(
      "an Android-only reload failure must never be told to clear a Kotlin/Native cache: $androidOnly",
      androidOnly.contains("Kotlin/Native compilation-CACHE"),
    )
    // With any KN context marker it fires.
    for (marker in listOf("klib", "konan", "kotlin-native", "cinterop")) {
      assertTrue(
        "`$marker` must qualify as Kotlin/Native context",
        nativeIncrementalCacheRemedyOrEmpty("$assertionOnly\n  while linking /path/$marker/shared").contains("[HotSwan]"),
      )
    }
  }

  @Test fun `the IC-cache remedy never fires on unrelated failures (zero speculative advice)`() {
    // The whole point of the two-tier pattern: no signature ⇒ no hint. These are the failures the
    // other classifiers own, and none of them may grow a cache remedy.
    for (unrelated in listOf(
      "Compilation error. See log for more details",
      "ERROR: JAVA_HOME is set to an invalid directory: /nonexistent/jdk",
      "hotswan-ios: no simulator UDID",
      "hotswan-ios: linked framework not found",
      "> Could not find com.example:foo:1.0.",
      "hotReload: server replied RESTART_REQUIRED — relaunch the app.",
    )) {
      assertEquals("must stay silent for: $unrelated", "", nativeIncrementalCacheRemedyOrEmpty(unrelated))
    }
    // And an ordinary iOS failure keeps exactly its own remedy, with no cache text appended.
    val udid = resolveIosGradleFailureReason(
      iosFailureOutput(":shared:hotswanReloadIosSimulatorArm64", "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<udid>`."),
      1,
    )
    assertFalse("no cache advice on an unrelated iOS failure", udid.contains("kotlin-native-ic-cache"))
  }

  // ═══════════════════════════════════════════════════════════════════════════════════════════════
  // The iOS reason must not swallow the other leg's cause.
  //
  // Exclusion 2 of this resolver only defers to the generic one for a `hotReload:` server message. A
  // mixed Android+iOS reload under `--continue` whose Android leg dies of an ordinary compile error
  // prints no such message, so a reason built from the `hotswan-ios:` line alone would drop the Android
  // cause, the one the user actually has to fix. Attribution is per failure block, the same block-scoped
  // rule `routeRestartRequired` uses, because under `--continue` (+ parallel) a leftmost text match
  // attributes by print order.
  // ═══════════════════════════════════════════════════════════════════════════════════════════════

  private fun twoBlocks(first: Pair<String, String>, second: Pair<String, String>): String = """
    FAILURE: Build failed with an exception.

    * What went wrong:
    Execution failed for task '${first.first}'.
    > ${first.second}

    * Try:
    > Run with --stacktrace option to get the stack trace.

    * What went wrong:
    Execution failed for task '${second.first}'.
    > ${second.second}

    * Try:
    > Run with --stacktrace option to get the stack trace.
    BUILD FAILED in 9s
  """.trimIndent()

  @Test fun `a mixed failing reload surfaces the iOS reason AND the android cause`() {
    val output = twoBlocks(
      ":shared:hotswanReloadIosSimulatorArm64" to "hotswan-ios: could not resolve the app container",
      ":app:compileDebugKotlin" to "Compilation error. See log for more details",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue("the iOS reason still leads", reason.startsWith("hotswan-ios: could not resolve the app container"))
    assertTrue("its own remedy is still appended", reason.contains("[HotSwan] The simulator must be booted"))
    assertTrue("the ANDROID task is named", reason.contains(":app:compileDebugKotlin"))
    assertTrue("and its cause survives", reason.contains("Compilation error. See log for more details"))
  }

  @Test fun `the iOS block order does not matter — the android cause survives either way`() {
    val androidFirst = twoBlocks(
      ":app:compileDebugKotlin" to "e: Foo.kt:12:5 Unresolved reference: bar",
      ":shared:hotswanReloadIosSimulatorArm64" to "hotswan-ios: linked framework not found",
    )
    val reason = resolveIosGradleFailureReason(androidFirst, 1)
    assertTrue(reason.startsWith("hotswan-ios: linked framework not found"))
    assertTrue(reason.contains("Unresolved reference: bar"))
  }

  @Test fun `a single-leg iOS failure appends NOTHING — that path is byte-for-byte unchanged`() {
    val output = iosFailureOutput(
      ":shared:hotswanReloadIosSimulatorArm64",
      "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<udid>`.",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertFalse("no other-leg note when only the iOS leg failed", reason.contains("ALSO failed"))
  }

  @Test fun `both iOS tasks (fast and full) count as the iOS leg, not as 'another task'`() {
    val output = twoBlocks(
      ":shared:hotswanReloadIosSimulatorArm64Fast" to "hotswan-ios: could not resolve the app container",
      ":shared:hotswanReloadIosSimulatorArm64" to "hotswan-ios: linked framework not found",
    )
    assertFalse(resolveIosGradleFailureReason(output, 1).contains("ALSO failed"))
  }

  @Test fun `Gradle boilerplate is never mistaken for the other leg's cause`() {
    val output = twoBlocks(
      ":shared:hotswanReloadIosSimulatorArm64" to "hotswan-ios: linked framework not found",
      ":app:hotReloadDebug" to "hotReload: push failed",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.contains(":app:hotReloadDebug — hotReload: push failed"))
    assertFalse("`> Run with --stacktrace` is not a cause", reason.contains("Run with --stacktrace option to get"))
  }

  @Test fun `the cross-leg RESTART_REQUIRED precedence is untouched by the new note`() {
    // Exclusion 2: a server message still wins outright, so the restart signal reaches the router.
    val output = twoBlocks(
      ":shared:hotswanReloadIosSimulatorArm64" to "hotswan-ios: linked framework not found",
      ":app:hotReloadDebug" to "hotReload: server replied RESTART_REQUIRED — relaunch the app.",
    )
    val reason = resolveIosGradleFailureReason(output, 1)
    assertTrue(reason.startsWith("hotReload: server replied RESTART_REQUIRED"))
  }

  @Test fun `nonIosFailureCausesOrEmpty is empty for outputs with no failure block at all`() {
    assertEquals("", nonIosFailureCausesOrEmpty(""))
    assertEquals("", nonIosFailureCausesOrEmpty("BUILD SUCCESSFUL in 2s"))
  }

  @Test fun `a JDK failure that also mentions the cache gets both remedies, JDK first`() {
    // Defensive: the two classifiers are independent and must compose without clobbering each other.
    val output = "ERROR: JAVA_HOME is not set\nFailed to build cache for /x/klib/shared"
    val reason = resolveGradleFailureReason(output, 1)
    val jdkAt = reason.indexOf("[HotSwan] This looks like a JDK mismatch")
    val cacheAt = reason.indexOf("[HotSwan] This looks like a Kotlin/Native compilation-CACHE failure")
    assertTrue("JDK remedy present", jdkAt >= 0)
    assertTrue("cache remedy present", cacheAt >= 0)
    assertTrue("JDK remedy keeps its existing first position", jdkAt < cacheAt)
  }
}

/**
 * Reads `HotReloadIosTask.kt` (the Gradle-plugin source that emits the `hotswan-ios:` heads) off disk,
 * so a `:plugin` test can pin an IDE-side constant against the text actually logged. `:plugin` cannot
 * depend on `:interpreter-compiler-gradle`, so the heads are duplicated literals and this is the only
 * mechanical link between the two copies. Mirrors `HotReloadIosSignalContractTest.iosTaskSource()` on the
 * other side (same upward walk from `user.dir`, same hard failure when the file is gone: a pin that
 * silently skips is a false green).
 */
private object HotReloadIosTaskSource {

  private const val REL: String =
    "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
      "gradle/HotReloadIosTask.kt"

  fun read(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      java.io.File(dir, REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError(
      "HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")} — the cross-module " +
        "head pin cannot run, and an unrunnable pin is a false green.",
    )
  }
}

/**
 * The second Gradle-plugin source that emits a `hotswan-ios:` head: the borrowed-topology note.
 * Split from [HotReloadIosTaskSource] rather than folded into it so a missing file names which one is
 * gone: both are read by the drift pin, and a pin that cannot say what it failed to read is a pin that
 * gets deleted rather than fixed.
 */
private object IosBorrowedTopologySource {

  private const val REL: String =
    "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
      "gradle/IosBorrowedTopology.kt"

  fun read(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      java.io.File(dir, REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError(
      "IosBorrowedTopology.kt not found from user.dir=${System.getProperty("user.dir")} — the " +
        "borrowed-topology head cannot be pinned, and an unrunnable pin is a false green.",
    )
  }
}
