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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * minSdk-26 auto-floor scoping ([InterpreterCompilerGradlePlugin.shouldFloorMinSdk]).
 *
 * The plugin raises a consumer variant's `minSdk` to 26 (D8 only dexes
 * `:interpreter-runtime`'s polymorphic `MethodHandle.invoke` at min-api 26+) but only for
 * the variants HotSwan instruments, never `release`. This locks that scoping decision so
 * a future refactor can't silently bump a shipped app's `release` minSdk.
 */
class InterpreterMinSdkFloorTest {

  // --- Application modules: the build type's `debuggable` flag is authoritative. ---

  @Test
  fun appDebugBuildType_isDebuggable_floored() {
    assertTrue(
      "a debuggable application build type must be floored",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("debug", isDebuggable = true, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun appReleaseBuildType_notDebuggable_notFloored() {
    assertFalse(
      "a non-debuggable application build type (release) must NOT be floored",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("release", isDebuggable = false, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun customDebuggableBuildType_floored() {
    // e.g. `buildTypes { create("staging") { isDebuggable = true } }`: covered by the
    // flag, not just the literal name "debug". Floored although HotSwan does not instrument or
    // wire it (`shouldWireVariant`): it still carries the runtime when it takes a library's
    // `debug` variant through `matchingFallbacks`, or with `debugOnly = false`, and D8 then
    // needs min-api 26.
    assertTrue(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("staging", isDebuggable = true, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun customNonDebuggableBuildType_notFloored() {
    // A custom non-debuggable type (e.g. `benchmark`/`releaseCandidate`) is release-like
    // and must stay untouched even though its name isn't literally "release".
    assertFalse(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("benchmark", isDebuggable = false, agnosticLibraryInstrumented = false),
    )
  }

  // --- Library modules: the flag is not read (isDebuggable == null), only `debug` is floored. ---

  @Test
  fun libraryDebugBuildType_unknownFlag_flooredByConvention() {
    // A library build type has a flag (AGP's DSL `BuildType` implements `ApplicationBuildType` too), but it is the
    // library's, not the consuming app variant's, so it is not read: isDebuggable == null → name convention.
    assertTrue(
      "a library 'debug' build type must be floored via the name convention",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("debug", isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun libraryReleaseBuildType_unknownFlag_notFloored() {
    assertFalse(
      "a library 'release' build type must NOT be floored even with an unknown flag",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("release", isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun libraryNonDebugBuildType_notFloored() {
    // A library's own `tv` (or `internal`) gets no runtime of its own (`debugImplementation`). Floored to 26, it raised
    // the `minSdk` its consumer must meet, and a non-debuggable app `tv` at 24 failed the manifest merge.
    assertFalse(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("internal", isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  // --- AGP-KMP android-library variant: no build type, one variant for every consumer. ---

  @Test
  fun nullBuildType_kmpAndroidLibrary_flooredWhereInstrumented() {
    assertTrue(
      "an AGP-KMP android-library variant is floored where it is instrumented: without debugOnly, or a debug-only build",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = true),
    )
    assertFalse(
      "a plain build of it may ship that same variant to release, so it keeps the consumer's own minSdk",
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun debuggableFlag_winsOverReleaseName() {
    // Defensive: if a build type were somehow named "release" yet flagged debuggable, the
    // authoritative flag (true) decides; the name is only a fallback when the flag is
    // unknown.
    assertTrue(
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk("release", isDebuggable = true, agnosticLibraryInstrumented = false),
    )
  }
}
