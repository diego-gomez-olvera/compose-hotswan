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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.failOnReleaseIosInstrumentationRequested
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosSimHotswanInstrumentationRequested
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.qualifiedTaskPath
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.releaseIosInstrumentationFailureMessage
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.releaseIosInstrumentationWarning
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldExportIosRuntimeForBinary
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldFailReleaseIosInstrumentationAtConfiguration
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldWarnForScheduledReleaseIosLink
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the dev-only build-type gate of the Kotlin/Native (iOS) leg, the strongest gate the KN
 * compilation model admits.
 *
 * Kotlin/Native compiles one build-type-agnostic `main` klib per target that both the Debug and Release
 * framework links consume, so a compilation-level gate cannot distinguish build types; the only
 * per-build-type seam is the framework binary. Pinned here:
 *
 *  1. the per-binary `export` gate ([shouldExportIosRuntimeForBinary]): Debug binaries export the
 *     reload runtime, Release binaries never do (the api dep is compilation-wide by KGP construction);
 *  2. the report-or-fail policy, two pure decisions at two different times: the property
 *     `hotswan.failOnReleaseIosInstrumentation=true` fails at configuration time, unconditionally
 *     ([shouldFailReleaseIosInstrumentationAtConfiguration]); the once-per-project warning fires at
 *     task-graph time, and only when the instrumented Release binary's own link task is scheduled
 *     ([shouldWarnForScheduledReleaseIosLink]), because the standard KMP template configures a Release
 *     binary on every build and sync;
 *  3. the "instrumented" input ([iosSimHotswanInstrumentationRequested]): the union of exactly the five
 *     flags whose passes ride the shared klib, resolved by the same lazy resolvers the attachment sites
 *     use;
 *  4. the messages: actionable, naming real [InterpreterExtension] flags and the property.
 *
 * A live `KotlinNativeTarget`/`Framework` cannot be constructed here (full KGP is `compileOnly`), so the
 * decision logic is pure and asserted directly. [NativeBuildType] ships in `kotlin-gradle-plugin-api`,
 * so the real enum drives these tests.
 */
class IosReleaseBuildTypeGateTest {

  // The exact qualified link-task path shape the production gate computes
  // (`qualifiedTaskPath(project.path, framework.linkTaskName)`) and matches against the graph.
  private val releaseLink = ":shared:linkReleaseFrameworkIosSimulatorArm64"
  private val debugLink = ":shared:linkDebugFrameworkIosSimulatorArm64"

  // ---- 1. the export gate: what can be structurally scoped by build type on KN ----

  @Test fun `DEBUG framework binaries export the reload runtime`() {
    // The dev loop: the Swift host resolves `HotSwanReloadContainerKt...` from the Debug framework's
    // generated header.
    assertTrue(shouldExportIosRuntimeForBinary(NativeBuildType.DEBUG))
  }

  @Test fun `RELEASE framework binaries carry NO export - the runtime stays out of the public surface`() {
    // A Release framework must not carry the reload runtime in its public ObjC header. DEBUG is the only
    // exporting build type, pinned exhaustively so a future NativeBuildType addition defaults to not
    // exporting.
    assertFalse(shouldExportIosRuntimeForBinary(NativeBuildType.RELEASE))
    for (buildType in NativeBuildType.values()) {
      assertEquals(
        "only DEBUG may export the reload runtime (got $buildType)",
        buildType == NativeBuildType.DEBUG,
        shouldExportIosRuntimeForBinary(buildType),
      )
    }
  }

  // ---- 2a. the configuration-time hard gate (fail-fast, task-graph-blind by contract) ----

  @Test fun `the CI hard-gate FAILS at configuration for an instrumented RELEASE binary`() {
    // A release pipeline sets the property to prove an instrumented Release framework cannot even be
    // configured, so the failure must stay at configuration time and must not depend on any task graph.
    assertTrue(
      shouldFailReleaseIosInstrumentationAtConfiguration(
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        failOnReleaseRequested = true,
      ),
    )
  }

  @Test fun `a DEBUG binary NEVER fails the CI hard-gate - the dev loop is never gated`() {
    for (instrumented in listOf(true, false)) {
      assertFalse(
        "DEBUG must never fail (instrumented=$instrumented)",
        shouldFailReleaseIosInstrumentationAtConfiguration(
          binaryBuildType = NativeBuildType.DEBUG,
          instrumentationRequested = instrumented,
          failOnReleaseRequested = true,
        ),
      )
    }
  }

  @Test fun `a RELEASE binary with every pass opted out never fails - even under the CI property`() {
    // A consumer who stripped HotSwan (all five flags off) has nothing riding the Release link: the
    // property gates instrumented release frameworks, it does not ban release frameworks.
    assertFalse(
      shouldFailReleaseIosInstrumentationAtConfiguration(
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = false,
        failOnReleaseRequested = true,
      ),
    )
  }

  @Test fun `without the CI property nothing fails at configuration - the WARN half owns reporting`() {
    // There is no configuration-time warning: an instrumented Release binary that is merely configured
    // produces nothing at configuration time unless the property demands a failure.
    assertFalse(
      shouldFailReleaseIosInstrumentationAtConfiguration(
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        failOnReleaseRequested = false,
      ),
    )
  }

  // ---- 2b. the task-graph-time warning trigger (a scheduled link, not configuration) ----

  @Test fun `the warn fires when the instrumented RELEASE binary's own link task is scheduled`() {
    assertTrue(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(":shared:compileKotlinIosSimulatorArm64", releaseLink),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        alreadyReported = false,
      ),
    )
  }

  @Test fun `a merely CONFIGURED release binary never warns - only a scheduled link does`() {
    // The standard KMP template eagerly creates Debug and Release framework binaries, so every build
    // and IDE sync configures a Release binary most consumers never link. A scheduled graph without the
    // release link (here: the plain debug dev loop) must stay silent.
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(":shared:compileKotlinIosSimulatorArm64", debugLink),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        alreadyReported = false,
      ),
    )
    // ...and an empty graph (configuration-only builds, e.g. an IDE sync) is silent too.
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = emptySet(),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        alreadyReported = false,
      ),
    )
  }

  @Test fun `the warn keys on the EXACT qualified task path - another module's release link does not trigger`() {
    // Path-exactness: `:other` linking Release must not warn for `:shared`'s binary (and vice versa);
    // membership is on the full `<project>:<linkTaskName>` path, never a bare-name substring.
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(":other:linkReleaseFrameworkIosSimulatorArm64"),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        alreadyReported = false,
      ),
    )
  }

  @Test fun `the warn is once per project - the dedup marker silences later sightings`() {
    // A project routinely schedules several release links in one build (per-target frameworks,
    // XCFramework slices): one warning per project, not one per binary.
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(releaseLink),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = true,
        alreadyReported = true,
      ),
    )
  }

  @Test fun `a DEBUG binary never warns and a stripped consumer never warns - even with the link scheduled`() {
    // DEBUG scheduled link = the dev loop working as designed; instrumentation opted out = nothing
    // rides the Release link. Neither may warn, whatever the graph says.
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(debugLink),
        releaseLinkTaskPath = debugLink,
        binaryBuildType = NativeBuildType.DEBUG,
        instrumentationRequested = true,
        alreadyReported = false,
      ),
    )
    assertFalse(
      shouldWarnForScheduledReleaseIosLink(
        scheduledTaskPaths = setOf(releaseLink),
        releaseLinkTaskPath = releaseLink,
        binaryBuildType = NativeBuildType.RELEASE,
        instrumentationRequested = false,
        alreadyReported = false,
      ),
    )
  }

  @Test fun `qualifiedTaskPath builds the graph-comparable absolute path - root project included`() {
    // Must match `TaskExecutionGraph.allTasks`' `Task.path` shape exactly, or the membership test
    // compares apples to oranges: sub-project prefix, nested path, and the root `:` special case
    // (`::task` would never match anything).
    assertEquals(releaseLink, qualifiedTaskPath(":shared", "linkReleaseFrameworkIosSimulatorArm64"))
    assertEquals(
      ":app:shared:linkReleaseFrameworkIosSimulatorArm64",
      qualifiedTaskPath(":app:shared", "linkReleaseFrameworkIosSimulatorArm64"),
    )
    assertEquals(
      ":linkReleaseFrameworkIosSimulatorArm64",
      qualifiedTaskPath(":", "linkReleaseFrameworkIosSimulatorArm64"),
    )
  }

  // ---- 3. the property parse (raw Gradle-property value to "fail requested?") ----

  @Test fun `failOnReleaseIosInstrumentation is OFF by default - absent blank and garbage stay warn-only`() {
    // Typo-safe: a mistyped value must never hard-fail a build the user did not ask to gate (the same
    // parse rule as `iosReloadFastLinkEnabled`, in the opposite polarity: there garbage keeps a default
    // on, here garbage keeps the soft default).
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = null))
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = ""))
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = "false"))
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = "yes"))
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = "ture"))
    assertFalse(failOnReleaseIosInstrumentationRequested(rawProperty = "1"))
  }

  @Test fun `failOnReleaseIosInstrumentation fails ONLY on an explicit true - case and whitespace insensitive`() {
    assertTrue(failOnReleaseIosInstrumentationRequested(rawProperty = "true"))
    assertTrue(failOnReleaseIosInstrumentationRequested(rawProperty = "TRUE"))
    assertTrue(failOnReleaseIosInstrumentationRequested(rawProperty = " true "))
  }

  @Test fun `the property and the dedup marker keep their documented ids`() {
    // The docs reference `-Photswan.failOnReleaseIosInstrumentation=true`; renaming breaks the hard gate
    // silently (the property would simply never be read). The marker key is the
    // cross-classloader dedup contract (same store as the apply-once guard).
    assertEquals("hotswan.failOnReleaseIosInstrumentation", PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION)
    assertEquals(
      "com.skydoves.compose.hotswan.compiler.releaseIosInstrumentationReported",
      RELEASE_IOS_INSTRUMENTATION_REPORTED_KEY,
    )
  }

  // ---- 4. what counts as "instrumented" (the union of the five pass resolvers) ----

  /**
   * A project + extension mirroring [InterpreterCompilerGradlePlugin]'s `apply()` convention seeding
   * for the five gate inputs (absent `-Photswan.*` properties): `literalPatching`/`iosPromoteRemember`
   * default on, `injectM0Prologue` default off, and the two 3-state adapter flags left value-less so
   * the iOS-sim effective default (on) applies: the state of a plugin-applied module with no consumer
   * opt-outs.
   */
  private fun projectWithPluginConventions(): Pair<Project, InterpreterExtension> {
    val project = ProjectBuilder.builder().build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    ext.literalPatching.convention(true)
    ext.iosPromoteRemember.convention(true)
    ext.injectM0Prologue.convention(false)
    return project to ext
  }

  private fun stripAllFive(ext: InterpreterExtension) {
    ext.injectM0Prologue.set(false)
    ext.injectReloadAdapter.set(false)
    ext.reloadAdapterBlanket.set(false)
    ext.literalPatching.set(false)
    ext.iosPromoteRemember.set(false)
  }

  @Test fun `instrumentation is requested by DEFAULT - the iOS-sim build is instrumented by default`() {
    // The default iOS-sim build is instrumented, so the default project must be gate-visible; a silent
    // default here would make the whole gate a no-op for exactly the consumers it exists for.
    val (project, _) = projectWithPluginConventions()
    assertTrue(iosSimHotswanInstrumentationRequested(project))
    // An edge-case project without the extension resolves the same defaults (adapter/blanket/promote
    // effectively on), never a silent "not instrumented" claim.
    assertTrue(iosSimHotswanInstrumentationRequested(ProjectBuilder.builder().build()))
  }

  @Test fun `opting out all five flags reports NOT instrumented - the strip remedy provably silences the gate`() {
    // The warn/fail messages tell the user to set exactly these five flags false; this pins that the
    // remedy actually works (remedy and resolver in lockstep: five flags in, five disjuncts out).
    val (project, ext) = projectWithPluginConventions()
    stripAllFive(ext)
    assertFalse(iosSimHotswanInstrumentationRequested(project))
  }

  @Test fun `each pass alone re-arms the gate`() {
    // Every disjunct is load-bearing: any single pass left on still puts instrumented IR in the shared
    // klib, so any single flag flipped back on must re-arm the gate.
    val reEnable = mapOf<String, (InterpreterExtension) -> Unit>(
      "injectM0Prologue" to { it.injectM0Prologue.set(true) },
      "injectReloadAdapter" to { it.injectReloadAdapter.set(true) },
      "reloadAdapterBlanket" to { it.reloadAdapterBlanket.set(true) },
      "literalPatching" to { it.literalPatching.set(true) },
      "iosPromoteRemember" to { it.iosPromoteRemember.set(true) },
    )
    for ((flag, enable) in reEnable) {
      val (project, ext) = projectWithPluginConventions()
      stripAllFive(ext)
      enable(ext)
      assertTrue("$flag alone must count as instrumentation", iosSimHotswanInstrumentationRequested(project))
    }
  }

  @Test fun `emitOpStreamManifest does NOT count as instrumentation`() {
    // The manifest pass is read-only (byte-identical bytecode; it only adds a build artifact), so
    // it puts nothing in a Release binary and must not trigger the gate.
    val (project, ext) = projectWithPluginConventions()
    stripAllFive(ext)
    ext.emitOpStreamManifest.set(true)
    assertFalse(iosSimHotswanInstrumentationRequested(project))
  }

  // ---- 5. the messages: actionable, naming real flags ----

  @Test fun `the warning names the binary, states the scheduled-link trigger, the KN constraint and the Android contrast`() {
    val warning = releaseIosInstrumentationWarning(":shared", "iosSimulatorArm64", "releaseFramework")
    // It must be unmistakably about this binary...
    assertTrue(warning.contains("releaseFramework"))
    assertTrue(warning.contains("iosSimulatorArm64"))
    assertTrue(warning.contains(":shared"))
    // ...state its trigger: this build is about to link the Release binary, not merely configure it...
    assertTrue(warning.contains("scheduled to LINK"))
    assertFalse("it must not claim that merely configuring the binary triggers it", warning.contains("is configured on"))
    // ...state the policy, the constraint, and the asymmetry (the "why can't you just strip it from
    // release like Android does" answer, in the message itself)...
    assertTrue(warning.contains("DEVELOPMENT-ONLY"))
    assertTrue(warning.contains("build-type-agnostic 'main' klib"))
    assertTrue(warning.contains("unlike Android"))
    // ...state what is structurally clean, including the Swift-side consequence of the export gate...
    assertTrue(warning.contains("DEBUG framework binaries ONLY"))
    assertTrue(warning.contains("#if DEBUG"))
    // ...and state the emission contract: once per project and only for an actually scheduled link.
    assertTrue(warning.contains("once per project"))
    assertTrue(warning.contains("only when a Release framework link task is actually scheduled"))
  }

  @Test fun `the warning's strip remedy names the five REAL InterpreterExtension flags and the CI property`() {
    val warning = releaseIosInstrumentationWarning(":shared", "iosSimulatorArm64", "releaseFramework")
    // Compile-time existence pin: the flags the remedy tells the user to set must be settable; a
    // rename of any of these properties without updating the message would orphan the remedy.
    val (_, ext) = projectWithPluginConventions()
    stripAllFive(ext)
    // The message must name each one verbatim, in `hotSwanCompiler { ... }` form.
    assertTrue(warning.contains("hotSwanCompiler {"))
    for (flag in listOf(
      "injectM0Prologue.set(false)",
      "injectReloadAdapter.set(false)",
      "reloadAdapterBlanket.set(false)",
      "literalPatching.set(false)",
      "iosPromoteRemember.set(false)",
    )) {
      assertTrue("warning must carry the remedy line `$flag`", warning.contains(flag))
    }
    // And the hard-gate upgrade path must be discoverable from the warning itself.
    assertTrue(warning.contains("-P$PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION=true"))
  }

  @Test fun `the failure message is self-explaining - names its trigger, the constraint and every way out`() {
    val failure = releaseIosInstrumentationFailureMessage(":shared", "iosSimulatorArm64", "releaseFramework")
    // A build log must explain itself: the property that made this fatal comes first...
    assertTrue(failure.contains("$PROP_FAIL_ON_RELEASE_IOS_INSTRUMENTATION=true"))
    // ...the offending binary is named...
    assertTrue(failure.contains("releaseFramework"))
    assertTrue(failure.contains("iosSimulatorArm64"))
    assertTrue(failure.contains(":shared"))
    // ...the KN constraint is stated (why HotSwan cannot just exclude release)...
    assertTrue(failure.contains("ONE shared 'main' compilation"))
    // ...and every way out is actionable: the full strip remedy, not applying the plugin, or downgrading.
    for (flag in listOf(
      "injectM0Prologue.set(false)",
      "injectReloadAdapter.set(false)",
      "reloadAdapterBlanket.set(false)",
      "literalPatching.set(false)",
      "iosPromoteRemember.set(false)",
    )) {
      assertTrue("failure must carry the remedy line `$flag`", failure.contains(flag))
    }
    assertTrue(failure.contains("downgrade"))
  }
}
