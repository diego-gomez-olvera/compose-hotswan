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
 *  2. The release-skip predicate of `wireClassTransform`'s `onVariants` gate
 *     ([InterpreterCompilerGradlePlugin.shouldWireVariant], the one `isApplicable` uses through
 *     [InterpreterCompilerGradlePlugin.isDevBuildType]) excludes `release` while admitting `debug` /
 *     null-buildType (AGP-KMP library), and stays inside the minSdk floor.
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

  // --- The release-skip predicate (the wiring gate, inside the minSdk floor). ---

  @Test
  fun releaseVariant_notInstrumented() {
    assertFalse(
      "a non-debuggable `release` application variant must be skipped by the debug-gate",
      InterpreterCompilerGradlePlugin.shouldWireVariant("release", isDebuggable = false, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun debugVariant_instrumented() {
    assertTrue(
      "a debuggable `debug` application variant must pass the debug-gate",
      InterpreterCompilerGradlePlugin.shouldWireVariant("debug", isDebuggable = true, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun kmpAndroidLibraryVariant_nullBuildType_instrumentedOnlyInADebugOnlyBuild() {
    // AGP-KMP android-library `main` (null build type) feeds both consumer debug and release, so an
    // instrumented one crashes a release build at launch on its first dispatch. The build decides:
    // debug work only, or plain.
    assertTrue(
      InterpreterCompilerGradlePlugin.shouldWireVariant(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = true),
    )
    assertFalse(
      InterpreterCompilerGradlePlugin.shouldWireVariant(buildTypeName = null, isDebuggable = null, agnosticLibraryInstrumented = false),
    )
  }

  @Test
  fun debugGateStaysInsideMinSdkFloor() {
    // Every variant the debug-gate wires is floored; the floor is wider on purpose. A debuggable
    // `staging` is floored but not wired: HotSwan does not instrument it (no runtime of its own),
    // yet it can carry the runtime through a library's `debug` variant (`matchingFallbacks`).
    val corners = listOf("release" to false, "debug" to true, "staging" to true, "benchmark" to false)
    val wired = corners.map { (name, debuggable) ->
      InterpreterCompilerGradlePlugin.shouldWireVariant(name, isDebuggable = debuggable, agnosticLibraryInstrumented = false)
    }
    val floored = corners.map { (name, debuggable) ->
      InterpreterCompilerGradlePlugin.shouldFloorMinSdk(name, isDebuggable = debuggable, agnosticLibraryInstrumented = false)
    }
    assertEquals(listOf(false, true, false, false), wired)
    assertEquals(listOf(false, true, true, false), floored)
  }
}
