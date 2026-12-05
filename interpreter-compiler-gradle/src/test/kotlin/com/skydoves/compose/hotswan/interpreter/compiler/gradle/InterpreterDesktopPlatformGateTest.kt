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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.compilationTaskSuffix
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldInstrumentPlatform
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the platform gate that decides which compilations HotSwan instruments
 * ([InterpreterCompilerGradlePlugin.shouldInstrumentPlatform], the pure core of `isApplicable`).
 *
 * The full `isApplicable(KotlinCompilation)` cannot run in this module's unit-test JVM (AGP is
 * `compileOnly`, and a live `KotlinCompilation` is not constructible; the limitation
 * [InterpreterDebugOnlyTest] documents), so the decision logic is a pure function asserted directly.
 * Two invariants: (1) JVM desktop is admitted, gated by the one desktop decision
 * ([InterpreterCompilerGradlePlugin.instrumentsDesktop]); (2) the Android `androidJvm`
 * behaviour is unaffected, and every other KMP target stays rejected.
 */
class InterpreterDesktopPlatformGateTest {

  // helper: android defaults (debugOnly on, desktop on, no KMP-library plugin)
  private fun gate(
    platform: KotlinPlatformType,
    name: String,
    targetName: String = platform.name.lowercase(),
    debugOnly: Boolean = true,
    instrumentsDesktop: Boolean = true,
    kmpLib: Boolean = false,
    onlyDebugWork: Boolean = true,
    profileable: Boolean = false,
    buildTypeVerdict: Boolean? = null,
  ) = shouldInstrumentPlatform(platform, name, targetName, debugOnly, instrumentsDesktop, kmpLib, onlyDebugWork, profileable, buildTypeVerdict)

  // ---- JVM desktop ----

  @Test fun `jvm main is instrumented when the desktop decision says so`() {
    assertTrue("Compose-Desktop main compilation must be instrumented", gate(KotlinPlatformType.jvm, "main"))
  }

  @Test fun `jvm main is skipped when the desktop decision is off`() {
    assertFalse(
      "a packaging build, or `desktopEnabled.set(false)`, must compile the JVM target plain",
      gate(KotlinPlatformType.jvm, "main", instrumentsDesktop = false),
    )
  }

  @Test fun `jvm test compilations are never instrumented`() {
    assertFalse(gate(KotlinPlatformType.jvm, "test"))
    assertFalse(gate(KotlinPlatformType.jvm, "jvmtest"))
    assertFalse(gate(KotlinPlatformType.jvm, "desktoptest"))
  }

  @Test fun `jvm ignores the android debugOnly gate (no debug-release split on a jvm target)`() {
    // debugOnly=true (the default) must not suppress desktop `main` the way it suppresses an
    // android `release`: a desktop dev build is the whole point.
    assertTrue(gate(KotlinPlatformType.jvm, "main", debugOnly = true))
  }

  @Test fun `jvm only admits the production main compilation`() {
    assertFalse("only `main` on a jvm target is a production compilation", gate(KotlinPlatformType.jvm, "bench"))
  }

  // ---- Android (androidJvm): unaffected by the desktop gate ----

  @Test fun `androidJvm debug is instrumented, release is not (debugOnly on)`() {
    assertTrue(gate(KotlinPlatformType.androidJvm, "debug"))
    assertTrue(gate(KotlinPlatformType.androidJvm, "flavordebug"))
    assertFalse(gate(KotlinPlatformType.androidJvm, "release"))
    assertFalse(gate(KotlinPlatformType.androidJvm, "flavorrelease"))
  }

  @Test fun `androidJvm release is instrumented when debugOnly is off`() {
    assertTrue(
      "a deliberate all-variants build (-Photswan.debugOnly=false) instruments release too",
      gate(KotlinPlatformType.androidJvm, "release", debugOnly = false),
    )
  }

  @Test fun `androidJvm KMP-library main is admitted only with the KMP-library plugin`() {
    assertTrue(
      "the build-type-agnostic AGP-KMP-library `main` (targetName android) is admitted in a debug-only build",
      gate(KotlinPlatformType.androidJvm, "main", targetName = "android", kmpLib = true),
    )
    assertFalse(
      "a plain-android `main`-named compilation without the KMP-library plugin must not slip through",
      gate(KotlinPlatformType.androidJvm, "main", targetName = "android", kmpLib = false),
    )
  }

  @Test fun `androidJvm KMP-library main compiles plain in any build not asked for debug work only`() {
    // Its classes are the ones every consumer variant gets: instrumented in a release-producing build,
    // they would crash the release at launch.
    assertFalse(gate(KotlinPlatformType.androidJvm, "main", targetName = "android", kmpLib = true, onlyDebugWork = false))
    // A variant compilation is decided by its own name.
    assertTrue(gate(KotlinPlatformType.androidJvm, "debug", onlyDebugWork = false))
    assertFalse(gate(KotlinPlatformType.androidJvm, "release", onlyDebugWork = true))
    // `debugOnly = false` is the deliberate all-variants build: still everything.
    assertTrue(
      gate(KotlinPlatformType.androidJvm, "main", targetName = "android", kmpLib = true, debugOnly = false, onlyDebugWork = false),
    )
  }

  @Test fun `nothing on Android is instrumented in a profileable build, whose debug variant is not debuggable`() {
    // Android Studio's low-overhead profiling: `android.profilingMode=profileable`, and AGP packages the debug
    // build type non-debuggable, so the runtime never starts in that process.
    assertFalse(gate(KotlinPlatformType.androidJvm, "debug", profileable = true))
    assertFalse(gate(KotlinPlatformType.androidJvm, "main", targetName = "android", kmpLib = true, profileable = true))
    // The deliberate all-variants build stays everything; the desktop leg has no such mode.
    assertTrue(gate(KotlinPlatformType.androidJvm, "debug", debugOnly = false, profileable = true))
    assertTrue(gate(KotlinPlatformType.jvm, "main", profileable = true))
  }

  @Test fun `androidJvm test compilations are never instrumented`() {
    assertFalse(gate(KotlinPlatformType.androidJvm, "debugunittest"))
    assertFalse(gate(KotlinPlatformType.androidJvm, "debugandroidtest"))
  }

  // ---- Every other KMP target is rejected (dispatch symbol absent there) ----

  @Test fun `native js wasm common are never instrumented`() {
    for (name in listOf("main", "debug")) {
      assertFalse("native must reject", gate(KotlinPlatformType.native, name))
      assertFalse("js must reject", gate(KotlinPlatformType.js, name))
      assertFalse("wasm must reject", gate(KotlinPlatformType.wasm, name))
      assertFalse("common must reject", gate(KotlinPlatformType.common, name))
    }
  }

  // ---- The `desktopEnabled` extension contract (mirrors debugOnly) ----

  private fun newExtension(): InterpreterExtension =
    ProjectBuilder.builder().build().objects.newInstance(InterpreterExtension::class.java)

  @Test fun `desktopEnabled is exposed and defaults true under its convention`() {
    val ext = newExtension()
    ext.desktopEnabled.convention(true) // apply() seeds this; emulated here (AGP can't load in test JVM)
    assertTrue("desktop instrumentation must default ON", ext.desktopEnabled.get())
  }

  @Test fun `desktopEnabled is overridable`() {
    val ext = newExtension()
    ext.desktopEnabled.convention(true)
    ext.desktopEnabled.set(false)
    assertFalse("a consumer `desktopEnabled.set(false)` must win over the convention", ext.desktopEnabled.get())
  }

  // ---- compilationTaskSuffix (the task-id disambiguation that unblocks a KMP android+jvm module) ----

  @Test fun `android suffixes are unchanged (compilation name only)`() {
    assertEquals("Main", compilationTaskSuffix(KotlinPlatformType.androidJvm, "android", "main"))
    assertEquals("Debug", compilationTaskSuffix(KotlinPlatformType.androidJvm, "android", "debug"))
    assertEquals("FlavorRelease", compilationTaskSuffix(KotlinPlatformType.androidJvm, "android", "flavorRelease"))
  }

  @Test fun `jvm suffix is prefixed with the target name`() {
    assertEquals("JvmMain", compilationTaskSuffix(KotlinPlatformType.jvm, "jvm", "main"))
    // a custom-named desktop target (`jvm("desktop")`) disambiguates by that name.
    assertEquals("DesktopMain", compilationTaskSuffix(KotlinPlatformType.jvm, "desktop", "main"))
  }

  @Test fun `android main and jvm main yield DIFFERENT suffixes (the collision fix)`() {
    // Both compilations are named "main" in a KMP androidLibrary+jvm module; the suffixes must differ
    // so `extract<S>InterpClasses` / `hotReload<S>` don't collide (a DuplicateTaskException otherwise).
    val android = compilationTaskSuffix(KotlinPlatformType.androidJvm, "android", "main")
    val jvm = compilationTaskSuffix(KotlinPlatformType.jvm, "jvm", "main")
    assertNotEquals("android and jvm `main` must map to distinct task-id suffixes", android, jvm)
  }

  @Test fun `jvm interp output-dir key differs from android's compilation-name key (dir collision fix)`() {
    // The per-compilation extract/rewrite output dirs (`hotswan-v2/interp/<key>`, `interp-coroutine/…`)
    // are keyed by the compilation name for Android (`main`) but by the unique task suffix for jvm. A
    // KMP androidTarget+jvm module names both main compilations "main", so keying jvm by the raw name
    // too would make the two platforms' tasks write to the same dir (`interp/main`): they clobber each
    // other, and Gradle fails the jvm package task with an undeclared-dependency error on the android
    // extract task. Android's key stays the raw name; jvm's becomes the suffix.
    val androidDirKey = "main" // androidTarget main compilation → dir keyed by the compilation name
    val jvmDirKey = compilationTaskSuffix(KotlinPlatformType.jvm, "jvm", "main") // jvm → keyed by suffix
    assertEquals("JvmMain", jvmDirKey)
    assertNotEquals("jvm interp dir must not collide with android's interp/main", androidDirKey, jvmDirKey)
  }
}
