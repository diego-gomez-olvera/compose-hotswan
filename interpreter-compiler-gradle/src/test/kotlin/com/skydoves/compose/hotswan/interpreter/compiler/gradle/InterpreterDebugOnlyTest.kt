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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the **debug-only gating** contract: HotSwan is a development-only tool, and a `release` build
 * must carry zero HotSwan.
 *
 * Two halves:
 *  1. The `hotSwanCompiler` extension exposes `debugOnly`, defaulting to `true` (and the
 *     `-Photswan.debugOnly` Gradle property seeds it), applied as a convention in
 *     [InterpreterCompilerGradlePlugin.apply].
 *  2. The very same predicate the `release`-skip reuses ([InterpreterCompilerGradlePlugin.
 *     shouldFloorMinSdk]) excludes `release` while admitting `debug` / debuggable / null-
 *     buildType (AGP-KMP library). This is what `wireClassTransform`'s `onVariants` gate and
 *     `isApplicable` (via its `name.contains("debug")` branch) lean on to keep release clean.
 *
 * The extension is instantiated directly via `objects.newInstance(...)` (it imports only Gradle
 * types, no AGP). The full plugin's `apply()` cannot run in this module's unit-test JVM because AGP
 * (`com.android.build.api.dsl.CommonExtension`, referenced by the plugin) is a `compileOnly`
 * dependency, absent from the test runtime classpath. So this asserts the extension contract and
 * the pure release-skip predicate, which together cover the gating behavior.
 */
class InterpreterDebugOnlyTest {

  private fun newExtension(): InterpreterExtension =
    ProjectBuilder.builder().build().objects.newInstance(InterpreterExtension::class.java)

  @Test
  fun debugOnly_isExposedAndDefaultsTrueWhenConvention() {
    // The extension exposes a real `Property<Boolean>`; `apply()` sets `convention(true)`, which
    // cannot run here without AGP on the test classpath, so this emulates that convention to lock the
    // intended default the plugin applies.
    val ext = newExtension()
    ext.debugOnly.convention(true)
    assertTrue(
      "HotSwan is dev-only — `debugOnly` must default to true so release carries zero hotswan",
      ext.debugOnly.get(),
    )
  }

  @Test
  fun debugOnly_isOverridable() {
    val ext = newExtension()
    ext.debugOnly.convention(true)
    ext.debugOnly.set(false)
    assertFalse("a consumer `debugOnly.set(false)` must win over the convention", ext.debugOnly.get())
  }

  // --- The reused release-skip predicate (shared with the minSdk floor). ---

  @Test
  fun releaseVariant_notInstrumented() {
    assertFalse(
      "a non-debuggable `release` application variant must be skipped by the debug-gate",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("release", isDebuggable = false, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun debugVariant_instrumented() {
    assertTrue(
      "a debuggable `debug` application variant must pass the debug-gate",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("debug", isDebuggable = true, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun kmpAndroidLibraryVariant_nullBuildType_instrumentedOnlyInADebugOnlyBuild() {
    // AGP-KMP android-library `main` (null build type) feeds both consumer debug and release, so an
    // instrumented one crashes a release build at launch on its first dispatch. The build decides:
    // debug work only, or plain.
    assertTrue(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = true),
    )
    assertFalse(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun debugGateMatchesMinSdkFloorScoping() {
    // The debug-gate and the minSdk-26 floor must share scoping so they never disagree (both
    // are `shouldFloorMinSdk`). Spot-check the four corners.
    assertEquals(false, InterpreterCompilerGradlePlugin.shouldFloorMinSdk("release", isDebuggable = false, agnosticLibraryInstrumented = false))
    assertEquals(true, InterpreterCompilerGradlePlugin.shouldFloorMinSdk("debug", isDebuggable = true, agnosticLibraryInstrumented = false))
    assertEquals(true, InterpreterCompilerGradlePlugin.shouldFloorMinSdk("staging", isDebuggable = true, agnosticLibraryInstrumented = false))
    assertEquals(false, InterpreterCompilerGradlePlugin.shouldFloorMinSdk("benchmark", isDebuggable = false, agnosticLibraryInstrumented = false))
  }
}
