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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveEmitOpStreamManifest
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveInjectM1Adapter
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.effectiveReloadAdapterBlanket
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.emitOpStreamManifestEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.injectReloadAdapterEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.isIosSimulatorReloadTarget
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.reloadAdapterBlanketEnabled
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the iOS simulator default for the KN op-stream interpreter path: `injectReloadAdapter`,
 * `reloadAdapterBlanket` and `emitOpStreamManifest` are on by default for an iOS simulator native
 * target and off everywhere else, and an explicit `false` (`hotSwanCompiler { <flag>.set(false) }` or
 * `-Photswan.<flag>=false`) still wins.
 *
 * `apply(Project)` with a live `KotlinNativeTarget` cannot run in this unit-test JVM (AGP/KGP are
 * `compileOnly`, as [IosSimulatorReloadGateTest] documents), so the per-target resolvers are pure
 * `(Project, isIosSim)` functions tested directly, with conventions seeded as
 * [InterpreterCompilerGradlePlugin.apply] seeds them (3-state, so an unset flag reads `orNull == null`).
 * The `isIosSim = false` leg returns the existing `*Enabled` resolver verbatim, which keeps device,
 * macOS, other native and Android/JVM targets on their default-off behaviour.
 */
class IosSimulatorInterpreterDefaultTest {

  /**
   * A fresh project whose `hotSwanCompiler` extension seeds the three flags' conventions as
   * [InterpreterCompilerGradlePlugin.apply] does: a Gradle-property-backed provider with no
   * `.orElse(false)`. With no `-Photswan.<flag>` set in this JVM each flag's `orNull` is `null`, the
   * unset state the iOS simulator default keys off.
   */
  private fun projectWithExtension(): Pair<Project, InterpreterExtension> {
    val project = ProjectBuilder.builder().build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    ext.injectReloadAdapter.convention(
      project.providers.gradleProperty("hotswan.injectReloadAdapter").map { it.toBoolean() },
    )
    ext.reloadAdapterBlanket.convention(
      project.providers.gradleProperty("hotswan.reloadAdapterBlanket").map { it.toBoolean() },
    )
    ext.emitOpStreamManifest.convention(
      project.providers.gradleProperty("hotswan.emitOpStreamManifest").map { it.toBoolean() },
    )
    return project to ext
  }

  // ---- 1. iOS simulator: on by default with no property set (the plugin applied alone) ----

  @Test fun `iOS-simulator gets M1 adapter, blanket and manifest ON with no property set`() {
    val (project, _) = projectWithExtension()
    assertTrue("injectReloadAdapter must default ON for iOS-sim", effectiveInjectM1Adapter(project, isIosSim = true))
    assertTrue("reloadAdapterBlanket must default ON for iOS-sim", effectiveReloadAdapterBlanket(project, isIosSim = true))
    assertTrue("emitOpStreamManifest must default ON for iOS-sim", effectiveEmitOpStreamManifest(project, isIosSim = true))
  }

  // ---- 2. Real device (iosArm64) and macos: off with no property set (release-safe) ----

  @Test fun `iosArm64 device and macos targets stay OFF with no property set`() {
    val (project, _) = projectWithExtension()
    // The reload gate rejects the physical-device target and every non-iOS-sim native target, so isIosSim=false.
    assertFalse("iosArm64 is the DEVICE target — not a reload target", isIosSimulatorReloadTarget(KotlinPlatformType.native, "iosArm64"))
    assertFalse("macosArm64 has no iOS-sim container", isIosSimulatorReloadTarget(KotlinPlatformType.native, "macosArm64"))
    // ...so all three resolvers stay off for them.
    assertFalse(effectiveInjectM1Adapter(project, isIosSim = false))
    assertFalse(effectiveReloadAdapterBlanket(project, isIosSim = false))
    assertFalse(effectiveEmitOpStreamManifest(project, isIosSim = false))
  }

  // ---- 3. explicit .set(false) (extension channel) overrides the iOS-sim default-on ----

  @Test fun `an explicit extension set false turns it OFF even on iOS-simulator`() {
    val (project, ext) = projectWithExtension()
    ext.injectReloadAdapter.set(false)
    ext.reloadAdapterBlanket.set(false)
    ext.emitOpStreamManifest.set(false)
    assertFalse("consumer opt-out must win over the iOS-sim default", effectiveInjectM1Adapter(project, isIosSim = true))
    assertFalse(effectiveReloadAdapterBlanket(project, isIosSim = true))
    assertFalse(effectiveEmitOpStreamManifest(project, isIosSim = true))
  }

  // ---- 3b. the `-Photswan.<flag>=false` Gradle-property channel also overrides ----

  @Test fun `a convention resolved to false (the -P opt-out) turns it OFF even on iOS-simulator`() {
    val project = ProjectBuilder.builder().build()
    val ext = project.extensions.create(InterpreterExtension.EXTENSION_NAME, InterpreterExtension::class.java)
    // `-Photswan.injectReloadAdapter=false` resolves the seeding convention to `false` (no explicit `.set`),
    // so `orNull` is `false`, indistinguishable from an explicit `.set(false)`; both are honoured opt-outs.
    ext.injectReloadAdapter.convention(project.provider { false })
    ext.reloadAdapterBlanket.convention(project.provider { false })
    ext.emitOpStreamManifest.convention(project.provider { false })
    assertFalse(effectiveInjectM1Adapter(project, isIosSim = true))
    assertFalse(effectiveReloadAdapterBlanket(project, isIosSim = true))
    assertFalse(effectiveEmitOpStreamManifest(project, isIosSim = true))
  }

  // ---- 4. explicit .set(true) turns it on for all targets (an explicit opt-in wins everywhere) ----

  @Test fun `an explicit set true turns it ON for non-iOS targets too`() {
    val (project, ext) = projectWithExtension()
    ext.injectReloadAdapter.set(true)
    ext.reloadAdapterBlanket.set(true)
    ext.emitOpStreamManifest.set(true)
    assertTrue(effectiveInjectM1Adapter(project, isIosSim = false))
    assertTrue(effectiveReloadAdapterBlanket(project, isIosSim = false))
    assertTrue(effectiveEmitOpStreamManifest(project, isIosSim = false))
  }

  // ---- 5. Release safety: the non-iOS-sim effective value equals the existing *Enabled resolver ----

  @Test fun `non-iOS-sim effective values equal the pre-existing Enabled resolvers across unset, true and false`() {
    // unset: both are off.
    projectWithExtension().let { (project, _) ->
      assertEquals(injectReloadAdapterEnabled(project), effectiveInjectM1Adapter(project, isIosSim = false))
      assertEquals(reloadAdapterBlanketEnabled(project), effectiveReloadAdapterBlanket(project, isIosSim = false))
      assertEquals(emitOpStreamManifestEnabled(project), effectiveEmitOpStreamManifest(project, isIosSim = false))
      assertFalse("unset non-iOS-sim must stay OFF", effectiveInjectM1Adapter(project, isIosSim = false))
    }
    // explicit true: both are on.
    projectWithExtension().let { (project, ext) ->
      ext.injectReloadAdapter.set(true)
      ext.reloadAdapterBlanket.set(true)
      ext.emitOpStreamManifest.set(true)
      assertEquals(injectReloadAdapterEnabled(project), effectiveInjectM1Adapter(project, isIosSim = false))
      assertEquals(reloadAdapterBlanketEnabled(project), effectiveReloadAdapterBlanket(project, isIosSim = false))
      assertEquals(emitOpStreamManifestEnabled(project), effectiveEmitOpStreamManifest(project, isIosSim = false))
    }
    // explicit false: both are off.
    projectWithExtension().let { (project, ext) ->
      ext.injectReloadAdapter.set(false)
      ext.reloadAdapterBlanket.set(false)
      ext.emitOpStreamManifest.set(false)
      assertEquals(injectReloadAdapterEnabled(project), effectiveInjectM1Adapter(project, isIosSim = false))
      assertEquals(reloadAdapterBlanketEnabled(project), effectiveReloadAdapterBlanket(project, isIosSim = false))
      assertEquals(emitOpStreamManifestEnabled(project), effectiveEmitOpStreamManifest(project, isIosSim = false))
    }
  }

  // ---- 6. non-native (jvm/android) targets are unaffected (never an iOS-sim reload target) ----

  @Test fun `jvm and android targets are never iOS-sim reload targets so the default-on never applies`() {
    val (project, _) = projectWithExtension()
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.jvm, "main"))
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.androidJvm, "debug"))
    // even a non-native target confusingly named like an iOS-sim target is rejected (platformType must be native).
    assertFalse(isIosSimulatorReloadTarget(KotlinPlatformType.androidJvm, "iosSimulatorArm64"))
    // With the isIosSim=false those platforms resolve to, all three flags stay off by default.
    assertFalse(effectiveInjectM1Adapter(project, isIosSim = false))
    assertFalse(effectiveReloadAdapterBlanket(project, isIosSim = false))
    assertFalse(effectiveEmitOpStreamManifest(project, isIosSim = false))
  }

  // ---- 7. extension absent: iOS-sim still on, non-iOS still off (never silently wrong either way) ----

  @Test fun `with the extension absent the iOS-sim default is still ON and non-iOS still OFF`() {
    val project = ProjectBuilder.builder().build() // no hotSwanCompiler extension created
    assertTrue(effectiveInjectM1Adapter(project, isIosSim = true))
    assertTrue(effectiveReloadAdapterBlanket(project, isIosSim = true))
    assertTrue(effectiveEmitOpStreamManifest(project, isIosSim = true))
    assertFalse(effectiveInjectM1Adapter(project, isIosSim = false))
    assertFalse(effectiveReloadAdapterBlanket(project, isIosSim = false))
    assertFalse(effectiveEmitOpStreamManifest(project, isIosSim = false))
  }
}
