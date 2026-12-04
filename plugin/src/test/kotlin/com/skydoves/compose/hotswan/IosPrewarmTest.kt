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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Session-start iOS compiler pre-warm: one throwaway `compileKotlin<Suffix>` at session start, so the
 * first iOS reload takes the warm compiler path instead of the cold one. Pins the three pure pieces
 * behind [HotSwanService.maybePrewarmIosCompiler] / [HotReloadService.runGradlePrewarm]:
 *  - [shouldPrewarmIos]: the firing decision (iOS in the plan, not yet fired, session armed);
 *  - [pickIosPrewarmCompileTask]: deterministic module ranking → `:<module>:compileKotlin<Suffix>`;
 *  - [resolveIosPrewarmCompileTaskIn]: the real-directory-tree resolution (a multi-module KMP project
 *    must resolve `:app:shared:compileKotlinIosSimulatorArm64`; an Android-only project must skip).
 */
class IosPrewarmTest {

  // ── shouldPrewarmIos: fire iff iOS is in the plan, it has not fired yet, and the session is armed. ──

  @Test fun `prewarm fires for an iOS session that just armed and has not fired yet`() {
    assertTrue(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.WATCHING))
  }

  @Test fun `no prewarm for an Android-only or Desktop-only session (iOS not in plan)`() {
    // The point is to hide the Kotlin/Native cold cost; a non-iOS session has nothing to prewarm.
    assertFalse(shouldPrewarmIos(includeIos = false, alreadyFired = false, state = ReloadState.WATCHING))
  }

  @Test fun `no double-fire — once the one-shot guard is set, the same start() cannot prewarm again`() {
    assertFalse(shouldPrewarmIos(includeIos = true, alreadyFired = true, state = ReloadState.WATCHING))
  }

  @Test fun `no prewarm unless the session is armed — a reload in flight always wins`() {
    // IDLE (never started / already stopped) and any transient busy state (a reload already running) must
    // not prewarm, so a prewarm never competes with a real reload.
    assertFalse(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.IDLE))
    assertFalse(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.RELOADING))
    assertFalse(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.COMPILING))
    assertFalse(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.PREPARING))
  }

  @Test fun `a session parked in ERROR still pre-warms when its simulator boots`() {
    // ERROR is a resting state: a failed reload parks there, the session keeps watching, and
    // [isArmedForReload] accepts it everywhere else in the plugin. The connection poll asks on every tick
    // (so a simulator booted mid-session gets its warm path), so keying the pre-warm on WATCHING alone
    // would let one failed reload disable it for the rest of the session.
    assertTrue(shouldPrewarmIos(includeIos = true, alreadyFired = false, state = ReloadState.ERROR))
    // …and acceptance must not leak past the armed set: `isArmedForReload` is WATCHING or ERROR, nothing
    // else, so every state this accepts is one a save would also be accepted in.
    for (state in ReloadState.entries) {
      assertEquals(
        "$state must agree with isArmedForReload",
        isArmedForReload(state),
        shouldPrewarmIos(includeIos = true, alreadyFired = false, state = state),
      )
    }
  }

  // ── pickIosPrewarmCompileTask: deterministic ranking of the enabled iOS-simulator modules. ──

  @Test fun `no iOS-simulator module means no prewarm task (skip gracefully)`() {
    assertNull(pickIosPrewarmCompileTask(emptyList()))
  }

  @Test fun `a single iOS-simulator module resolves its compileKotlin task`() {
    val task = pickIosPrewarmCompileTask(
      listOf(IosPrewarmCandidate(":shared", "IosSimulatorArm64", ownScriptAppliesHotSwan = true)),
    )
    assertEquals(":shared:compileKotlinIosSimulatorArm64", task)
  }

  @Test fun `the compile task name is derived from the candidate's suffix verbatim`() {
    // Pure mapping only: `compileKotlin<Suffix>` from whatever suffix the candidate carries.
    // [resolveIosReloadTaskSuffix] resolves only `IosSimulatorArm64` (the Gradle plugin registers no
    // reload leg for iosX64), so an iosX64-only module yields no candidate and is never prewarmed; this
    // test pins the name derivation itself.
    val task = pickIosPrewarmCompileTask(
      listOf(IosPrewarmCandidate(":shared", "IosX64", ownScriptAppliesHotSwan = true)),
    )
    assertEquals(":shared:compileKotlinIosX64", task)
  }

  @Test fun `among several iOS modules, the one whose OWN script applies the plugin wins (the shared module)`() {
    // A typical KMP shape: :app:shared applies hotswan directly; :app:ui-components and :core inherit it
    // via app-module propagation. The shared module is what the user edits, so prewarm its compile task.
    val task = pickIosPrewarmCompileTask(
      listOf(
        IosPrewarmCandidate(":core", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
        IosPrewarmCandidate(":app:ui-components", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
        IosPrewarmCandidate(":app:shared", "IosSimulatorArm64", ownScriptAppliesHotSwan = true),
      ),
    )
    assertEquals(":app:shared:compileKotlinIosSimulatorArm64", task)
  }

  @Test fun `with no own-plugin module, a shared-named module is preferred, then the shallowest path`() {
    // Pure app-propagation project (every library is clean). Tie-break by the `shared` name, then by depth.
    val sharedNamed = pickIosPrewarmCompileTask(
      listOf(
        IosPrewarmCandidate(":core", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
        IosPrewarmCandidate(":feature:shared", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
      ),
    )
    assertEquals(":feature:shared:compileKotlinIosSimulatorArm64", sharedNamed)

    val shallowest = pickIosPrewarmCompileTask(
      listOf(
        IosPrewarmCandidate(":feature:home:impl", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
        IosPrewarmCandidate(":common", "IosSimulatorArm64", ownScriptAppliesHotSwan = false),
      ),
    )
    assertEquals(":common:compileKotlinIosSimulatorArm64", shallowest)
  }

  @Test fun `the pick is STABLE regardless of input order (no flaky prewarm target)`() {
    val a = IosPrewarmCandidate(":app:shared", "IosSimulatorArm64", ownScriptAppliesHotSwan = true)
    val b = IosPrewarmCandidate(":core", "IosSimulatorArm64", ownScriptAppliesHotSwan = false)
    val c = IosPrewarmCandidate(":app:ui-components", "IosSimulatorArm64", ownScriptAppliesHotSwan = false)
    assertEquals(pickIosPrewarmCompileTask(listOf(a, b, c)), pickIosPrewarmCompileTask(listOf(c, b, a)))
  }

  // ── resolveIosPrewarmCompileTaskIn: real-directory-tree resolution (no changed file at session start). ──

  @get:Rule
  val tmp = TemporaryFolder()

  private fun write(rel: String, content: String): File {
    val f = File(tmp.root, rel)
    f.parentFile.mkdirs()
    f.writeText(content)
    return f
  }

  /** A real multi-module KMP shape: `:app:shared` applies hotswan + owns iosSimulatorArm64;
   *  `:app:ui-components` and `:core` also own an iOS-sim target but inherit hotswan via app propagation. */
  private fun nestedKmpShape() {
    write("settings.gradle.kts", """
      rootProject.name = "ExampleApp"
      include(":core")
      include(":app:shared")
      include(":app:ui-components")
      include(":app:androidApp")
    """.trimIndent())
    write("app/androidApp/build.gradle.kts", """
      plugins {
        alias(libs.plugins.androidApplication)
        alias(libs.plugins.hotswan.compiler)
      }
      android { namespace = "com.example.app" }
    """.trimIndent())
    write("app/shared/build.gradle.kts", """
      plugins {
        alias(libs.plugins.kotlinMultiplatform)
        alias(libs.plugins.hotswan.compiler)
      }
      kotlin {
        androidLibrary { namespace = "com.example.app" }
        jvm()
        listOf(iosArm64(), iosSimulatorArm64()).forEach { it.binaries.framework { baseName = "shared" } }
      }
    """.trimIndent())
    write("app/ui-components/build.gradle.kts", """
      plugins { alias(libs.plugins.kotlinMultiplatform) }
      kotlin { jvm(); iosSimulatorArm64() }
    """.trimIndent())
    write("core/build.gradle.kts", """
      plugins { alias(libs.plugins.kotlinMultiplatform) }
      kotlin { jvm(); iosSimulatorArm64() }
    """.trimIndent())
  }

  @Test fun `nested KMP shape resolves the shared module's iosSimulatorArm64 compile task`() {
    nestedKmpShape()
    assertEquals(
      ":app:shared:compileKotlinIosSimulatorArm64",
      resolveIosPrewarmCompileTaskIn(tmp.root),
    )
  }

  @Test fun `an Android-only project (no iOS-simulator target anywhere) SKIPS the prewarm (null)`() {
    write("settings.gradle.kts", "rootProject.name = \"x\"\ninclude(\":app\")")
    write("app/build.gradle.kts", """
      plugins {
        alias(libs.plugins.androidApplication)
        alias(libs.plugins.hotswan.compiler)
      }
      android { namespace = "com.example" }
      kotlin { androidTarget() }
    """.trimIndent())
    assertNull(resolveIosPrewarmCompileTaskIn(tmp.root))
  }

  @Test fun `an iOS module that is NOT hot-reload-enabled is skipped (no plugin, no propagation)`() {
    // A shared module with an iOS-sim target but no hotswan anywhere in the project: nothing to prewarm
    // (its compile would not carry the interpreter wrappers), so skip.
    write("settings.gradle.kts", "rootProject.name = \"x\"\ninclude(\":shared\")")
    write("shared/build.gradle.kts", """
      plugins { alias(libs.plugins.kotlinMultiplatform) }
      kotlin { jvm(); iosSimulatorArm64() }
    """.trimIndent())
    assertNull(resolveIosPrewarmCompileTaskIn(tmp.root))
  }

  @Test fun `a clean shared module is picked up via app-module propagation (library build script has no plugin line)`() {
    // The propagation shape: only the app module applies hotswan; the shared library is clean but still a
    // valid target because the Gradle plugin auto-propagates. The prewarm must still resolve its compile task.
    write("settings.gradle.kts", """
      rootProject.name = "prop"
      include(":app")
      include(":shared")
    """.trimIndent())
    write("app/build.gradle.kts", """
      plugins {
        alias(libs.plugins.androidApplication)
        alias(libs.plugins.hotswan.compiler)
      }
      android { namespace = "com.example" }
    """.trimIndent())
    write("shared/build.gradle.kts", """
      plugins { alias(libs.plugins.kotlinMultiplatform) }
      kotlin { jvm(); iosSimulatorArm64() }
    """.trimIndent())
    assertEquals(":shared:compileKotlinIosSimulatorArm64", resolveIosPrewarmCompileTaskIn(tmp.root))
  }

  @Test fun `a stale build-output build script is not matched (walk skips the build dir)`() {
    // Only an Android app + a leftover `build/` dir that happens to contain an iOS-sim build script. The
    // walk must skip `build/`, so this project skips (else a phantom module would be prewarmed).
    write("settings.gradle.kts", "rootProject.name = \"x\"\ninclude(\":app\")")
    write("app/build.gradle.kts", """
      plugins {
        alias(libs.plugins.androidApplication)
        alias(libs.plugins.hotswan.compiler)
      }
      android { namespace = "com.example" }
    """.trimIndent())
    write("build/tmp/build.gradle.kts", "kotlin { iosSimulatorArm64() }")
    assertNull(resolveIosPrewarmCompileTaskIn(tmp.root))
  }
}
