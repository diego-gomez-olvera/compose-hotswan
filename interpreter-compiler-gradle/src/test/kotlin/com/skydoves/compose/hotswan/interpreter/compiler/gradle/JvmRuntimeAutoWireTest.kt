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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.jvmRuntimeConfigCandidates
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldAddAndroidRuntime
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldAddJvmRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the **runtime auto-add gates**.
 *
 * Applying HotSwan is supposed to be the whole setup: a consumer should never have to discover
 * which artifact belongs on which configuration. Two module shapes need explicit handling.
 *
 *  1. A non-KMP `kotlin("jvm")` Compose Desktop module is instrumented and must receive the JVM
 *     runtime. Knowing only KMP's per-source-set configuration names would leave it compiled with
 *     dispatch call sites and nothing on the classpath to resolve them at runtime, silently.
 *  2. The Android branch must not run on such a module. `:interpreter-runtime` is an AAR, so on a
 *     pure-JVM module it would either add an AAR to a JVM classpath (`debugOnly = false`, which
 *     matches plain `implementation`) or, on the default `debugOnly = true` path, match nothing and
 *     warn that an Android artifact should be declared by hand.
 *
 * The decisions are pure functions because this module's unit-test JVM cannot run the plugin's
 * `apply()` (AGP is `compileOnly` and absent from the test runtime classpath), the same harness
 * limitation `InterpreterDebugOnlyTest` documents.
 */
class JvmRuntimeAutoWireTest {

  // --- The JVM core candidates: shape (1). ---

  @Test
  fun plainKotlinJvmModule_fallsBackToPlainImplementation() {
    val candidates = jvmRuntimeConfigCandidates(isPlainKotlinJvm = true)
    assertTrue(
      "a non-KMP kotlin(\"jvm\") module routes deps through `implementation`; without it in the " +
        "candidate list the module is instrumented and gets no interpreter at all",
      candidates.contains("implementation"),
    )
  }

  @Test
  fun plainKotlinJvmModule_prefersKmpNamesOverTheFallback() {
    val candidates = jvmRuntimeConfigCandidates(isPlainKotlinJvm = true)
    assertEquals(
      "the KMP source-set configurations must still be tried first, so a module that has both " +
        "shapes keeps landing on the jvm target's own configuration",
      listOf("jvmMainImplementation", "desktopMainImplementation", "implementation"),
      candidates,
    )
  }

  @Test
  fun nonPlainModule_neverFallsBackToImplementation() {
    val candidates = jvmRuntimeConfigCandidates(isPlainKotlinJvm = false)
    assertEquals(
      listOf("jvmMainImplementation", "desktopMainImplementation"),
      candidates,
    )
    assertFalse(
      "`implementation` must never be a candidate for a KMP or Android module: that configuration " +
        "carries the AAR there, and the pure-JVM core jar does not belong on it",
      candidates.contains("implementation"),
    )
  }

  // --- The Android AAR gate: shape (2). ---

  @Test
  fun androidRuntime_isNotAddedToANonAndroidModule() {
    assertFalse(
      "`:interpreter-runtime` is an AAR — a pure Kotlin/JVM Compose Desktop module must never be " +
        "offered it, by dependency or by warning",
      shouldAddAndroidRuntime(needsRuntime = true, isAndroidModule = false, alreadyDeclared = false),
    )
  }

  @Test
  fun androidRuntime_isStillAddedToAnAndroidModule() {
    assertTrue(
      "every Android module keeps its auto-added runtime",
      shouldAddAndroidRuntime(needsRuntime = true, isAndroidModule = true, alreadyDeclared = false),
    )
  }

  @Test
  fun androidRuntime_respectsTheExistingSkips() {
    assertFalse(
      "a module that already declares the runtime must not get a second node for the published GAV",
      shouldAddAndroidRuntime(needsRuntime = true, isAndroidModule = true, alreadyDeclared = true),
    )
    assertFalse(
      "nothing is rewritten when the plugin is a near no-op, so nothing is needed",
      shouldAddAndroidRuntime(needsRuntime = false, isAndroidModule = true, alreadyDeclared = false),
    )
  }

  // --- The JVM core gate. ---

  @Test
  fun jvmRuntime_respectsItsGates() {
    assertTrue(
      shouldAddJvmRuntime(needsRuntime = true, desktopEnabled = true, alreadyDeclared = false),
    )
    assertFalse(
      "`desktopEnabled = false` is the opt-out and must not carry the runtime",
      shouldAddJvmRuntime(needsRuntime = true, desktopEnabled = false, alreadyDeclared = false),
    )
    assertFalse(
      "an in-repo sample depending on project(\":interpreter-runtime-core\") must not get a GAV too",
      shouldAddJvmRuntime(needsRuntime = true, desktopEnabled = true, alreadyDeclared = true),
    )
    assertFalse(
      shouldAddJvmRuntime(needsRuntime = false, desktopEnabled = true, alreadyDeclared = false),
    )
  }
}
