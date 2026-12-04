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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.dependenciesContainMainInterpreterPlugin
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the **KMP/native platform gate for the pre-Compose "key-wrap" pass**
 * ([InterpreterCompilerGradlePlugin.dependenciesContainMainInterpreterPlugin]).
 *
 * The pre-pass (`interpreter-compiler-pre`) is a second compiler plugin added out-of-band to
 * `kotlin*CompilerPluginClasspath` configurations (it must run before Compose to wrap every
 * `@Composable` call site in `androidx.compose.runtime.key(stableKey) { }`). Attached to every such
 * configuration, under `propagateToSubprojects` it would leak onto a KMP consumer's Kotlin/Native (and
 * JS/Wasm/common) compilations, which the main interpreter plugin is gated out of by
 * `isApplicable`/[InterpreterCompilerGradlePlugin.shouldInstrumentPlatform]. On native the
 * `key(...)`-wrapped IR trips the K/N back-end body lowering with
 * `java.util.NoSuchElementException: List is empty` at framework-link time, failing the framework
 * link for every KMP app.
 *
 * So the pre-pass is attached to a plugin-classpath configuration only if that configuration already
 * carries the main `interpreter-compiler` plugin, which KGP enrols exactly onto the compilations
 * HotSwan instruments (androidJvm and jvm-desktop `main`; never native/js/wasm/common/test). The two
 * travel together, so the pre-pass never reaches a back-end its IR would break, and it is never
 * dropped from the Android/desktop compiles that need it.
 *
 * `apply(Project)` with a live KMP `KotlinCompilation` cannot run in this unit-test JVM (AGP/KGP are
 * `compileOnly`, as [InterpreterDesktopPlatformGateTest] documents), so the decision is a pure
 * companion function asserted against real Gradle [org.gradle.api.artifacts.Dependency] objects built
 * from a [ProjectBuilder] project.
 */
class PrePassPlatformGateTest {

  private val project = ProjectBuilder.builder().build()
  private fun dep(coordinates: String) = project.dependencies.create(coordinates)

  private val composeCompiler = "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:2.3.21"
  private val mainPlugin = "com.github.skydoves.compose.hotswan:interpreter-compiler:2.0.0-beta04"
  private val prePlugin = "com.github.skydoves.compose.hotswan:interpreter-compiler-pre:2.0.0-beta04"

  @Test
  fun `attaches the pre-pass on an instrumented (android or jvm-desktop main) plugin classpath`() {
    // KGP enrolled the main interpreter-compiler plugin here (isApplicable == true), so the
    // pre-pass must ride along, exactly as on the android/desktop plugin classpaths of a real build.
    val instrumented = listOf(dep(composeCompiler), dep(mainPlugin))
    assertTrue(
      "an android/jvm-desktop plugin classpath carrying the main plugin MUST also get the pre-pass",
      dependenciesContainMainInterpreterPlugin(instrumented),
    )
  }

  @Test
  fun `withholds the pre-pass on a native, JS, or Wasm plugin classpath`() {
    // native/js/wasm/common: isApplicable == false, so KGP never adds the main plugin and only the
    // Compose compiler is present. The pre-pass must be withheld: its key-wrapped IR crashes the K/N
    // back-end ("NoSuchElementException: List is empty" at framework link).
    val nativeLikeClasspath = listOf(dep(composeCompiler))
    assertFalse(
      "a native/js/wasm plugin classpath (no main plugin) MUST NOT get the pre-pass",
      dependenciesContainMainInterpreterPlugin(nativeLikeClasspath),
    )
  }

  @Test
  fun `withholds the pre-pass on an empty (e g test) plugin classpath`() {
    assertFalse(dependenciesContainMainInterpreterPlugin(emptyList()))
  }

  @Test
  fun `the gate keys off the MAIN plugin, not the pre-pass artifact itself`() {
    // Defensive: the pre-pass artifact alone must not satisfy the gate (that would make it
    // self-perpetuating across configs). Only the main plugin, KGP's instrumentation signal, gates it.
    val preButNoMain = listOf(dep(composeCompiler), dep(prePlugin))
    assertFalse(
      "pre-pass presence alone must NOT satisfy the gate — only the main plugin gates it",
      dependenciesContainMainInterpreterPlugin(preButNoMain),
    )
  }
}
