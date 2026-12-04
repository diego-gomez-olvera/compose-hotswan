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
import org.junit.Test

/**
 * Never emit a desktop reload task the module never registered, and tell an Android-only module
 * apart from an unknown one.
 *
 * [resolveDesktopReloadTaskSuffix] must not answer `Main` for every script matching a Kotlin-JVM
 * plugin spelling. HotSwan's `propagateToSubprojects` only reaches `com.android.library` /
 * AGP-KMP-library + Compose subprojects (non-AGP modules never trigger its callback), so a
 * plain-JVM module that does not apply the plugin itself has no `hotswanReloadMain` task. Emitting
 * one fails at task-graph construction, which `--continue` cannot mitigate, so it kills the healthy
 * Android leg too.
 *
 * A common KMP layout has a desktop module of exactly that shape (`alias(libs.plugins.kotlinJvm)` plus
 * Compose, no HotSwan apply), as in the fixture below.
 */
class DesktopTaskExistenceTest {

  /** A plain-JVM desktop module that depends on the shared KMP module and does not apply HotSwan. */
  private val sampleDesktopApp = """
    plugins {
        alias(libs.plugins.kotlinJvm)
        alias(libs.plugins.composeCompiler)
        alias(libs.plugins.composeMultiplatform)
    }

    dependencies {
        implementation(project(":shared"))
        implementation(compose.desktop.currentOs)
    }
  """.trimIndent()

  // ── the plain-JVM branch requires a literal HotSwan apply ─────────────────────────────

  @Test fun `a KMP sample's plain-JVM desktopApp must NOT get a task it never registered`() {
    assertNull(
      "propagation never reaches a non-AGP module, so `:app:desktopApp:hotswanReloadMain` does not " +
        "exist — emitting it fails at task-graph construction and kills the android leg with it",
      resolveDesktopReloadTaskSuffix(sampleDesktopApp),
    )
  }

  @Test fun `the same module WITH a hotswan apply resolves normally`() {
    val withHotSwan = sampleDesktopApp.replace(
      "alias(libs.plugins.composeMultiplatform)",
      "alias(libs.plugins.composeMultiplatform)\n    alias(libs.plugins.hotswan.compiler)",
    )
    assertTrue("the fixture must still hold the line the apply is added after", withHotSwan != sampleDesktopApp)
    assertEquals("Main", resolveDesktopReloadTaskSuffix(withHotSwan))
  }

  @Test fun `every accepted hotswan spelling unlocks the plain-JVM branch`() {
    fun plainJvm(apply: String) = "plugins {\n  kotlin(\"jvm\")\n  $apply\n}"
    assertEquals("Main", resolveDesktopReloadTaskSuffix(plainJvm("""id("com.github.skydoves.compose.hotswan.compiler")""")))
    assertEquals("Main", resolveDesktopReloadTaskSuffix(plainJvm("alias(libs.plugins.hotswan.compiler)")))
    assertEquals("Main", resolveDesktopReloadTaskSuffix(plainJvm("""id("com.github.skydoves.compose.hotswan.v2.interpreter-compiler")""")))
    // The configuration block can only be written in a module that applies the plugin.
    assertEquals(
      "Main",
      resolveDesktopReloadTaskSuffix("plugins { kotlin(\"jvm\") }\nhotSwanCompiler {\n  enabled = true\n}"),
    )
  }

  @Test fun `a plain-JVM module without hotswan stays null in every spelling`() {
    assertNull(resolveDesktopReloadTaskSuffix("""plugins { kotlin("jvm") }"""))
    assertNull(resolveDesktopReloadTaskSuffix("""plugins { id("org.jetbrains.kotlin.jvm") }"""))
    assertNull(resolveDesktopReloadTaskSuffix("plugins {\n  id 'org.jetbrains.kotlin.jvm'\n}"))
    assertNull(resolveDesktopReloadTaskSuffix("plugins { alias(libs.plugins.kotlinJvm) }"))
  }

  @Test fun `the KMP branch is NOT gated on a hotswan apply (propagation does reach those)`() {
    // A KMP/Compose library gets the plugin from `propagateToSubprojects`, so its task exists even
    // though its own build script is clean, and that must not change.
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix("kotlin {\n  androidTarget()\n  jvm(\"desktop\")\n}"))
    assertEquals("JvmMain", resolveDesktopReloadTaskSuffix("""plugins { kotlin("multiplatform") }
      kotlin { jvm() }"""))
  }

  // ── `apply false` is a declaration, not an apply ──────────────────────────────────────

  @Test fun `a trailing apply false never counts as applying the kotlin-jvm plugin`() {
    // The usual root build script shape: the "declare versions in the root, apply per module"
    // convention.
    assertFalse(buildScriptAppliesKotlinJvmPlugin("plugins {\n  alias(libs.plugins.kotlinJvm) apply false\n}"))
    assertFalse(buildScriptAppliesKotlinJvmPlugin("""plugins { kotlin("jvm") apply false }"""))
    assertFalse(
      buildScriptAppliesKotlinJvmPlugin("""plugins { id("org.jetbrains.kotlin.jvm") version "2.3.21" apply false }"""),
    )
    assertFalse(buildScriptAppliesKotlinJvmPlugin("plugins {\n  id 'org.jetbrains.kotlin.jvm' apply false\n}"))
    // …and a real apply on another line of the same block still counts.
    assertTrue(
      buildScriptAppliesKotlinJvmPlugin(
        "plugins {\n  alias(libs.plugins.androidLibrary) apply false\n  kotlin(\"jvm\")\n}",
      ),
    )
  }

  @Test fun `an apply-false root script therefore resolves to no desktop task`() {
    assertNull(
      resolveDesktopReloadTaskSuffix(
        """
        plugins {
            alias(libs.plugins.kotlinJvm) apply false
            alias(libs.plugins.hotswan.compiler) apply false
        }
        """.trimIndent(),
      ),
    )
  }

  // ── the alias accessor must end in jvm, not merely contain it ─────────────────────────

  @Test fun `an accessor that merely CONTAINS jvm is not the kotlin-jvm plugin`() {
    assertFalse(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.kotlinJvmToolchain) }"))
    assertFalse(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.myJvmConventions) }"))
    assertFalse(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.jvmWrapper) }"))
    // The genuine spellings all still match.
    assertTrue(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.kotlinJvm) }"))
    assertTrue(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.kotlin.jvm) }"))
    assertTrue(buildScriptAppliesKotlinJvmPlugin("plugins { alias(libs.plugins.jetbrainsKotlinJvm) }"))
    assertTrue(buildScriptAppliesKotlinJvmPlugin("""plugins { kotlin("jvm") }"""))
    assertTrue(buildScriptAppliesKotlinJvmPlugin("""plugins { id("org.jetbrains.kotlin.jvm") }"""))
    // Groovy DSL, single quotes, no parentheses (the shape that must keep working).
    assertTrue(buildScriptAppliesKotlinJvmPlugin("plugins {\n  id 'org.jetbrains.kotlin.jvm'\n}"))
  }

  @Test fun `a commented-out apply never counts`() {
    assertFalse(buildScriptAppliesKotlinJvmPlugin("// kotlin(\"jvm\")"))
    assertFalse(buildScriptAppliesKotlinJvmPlugin("/*\nplugins { kotlin(\"jvm\") }\n*/"))
  }

  // ── isAndroidOnlyModuleScript ────────────────────────────────────────────────────────

  @Test fun `an android application module with no jvm target is android-only`() {
    val script = """
      plugins {
        id("com.android.application")
        id("org.jetbrains.kotlin.android")
        alias(libs.plugins.hotswan.compiler)
      }
      android { namespace = "com.x" }
    """.trimIndent()
    assertTrue(isAndroidOnlyModuleScript(script))
    assertNull("…and it still has no desktop task", resolveDesktopReloadTaskSuffix(script))
  }

  @Test fun `the version-catalog android aliases are recognised`() {
    assertTrue(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.androidApplication) }"))
    assertTrue(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.android.application) }"))
    assertTrue(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.androidLibrary) }"))
    assertTrue(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.android.library) }"))
    assertTrue(isAndroidOnlyModuleScript("""plugins { id("com.android.kotlin.multiplatform.library") }"""))
    assertTrue(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.androidMultiplatformLibrary) }"))
  }

  @Test fun `a KMP sample's shared module is NOT claimed android-only (it is multiplatform)`() {
    // A shared KMP module: an AGP-KMP-library module that does apply kotlinMultiplatform,
    // so the KMP guard fires and the conservative warning wording is kept. A multiplatform module's
    // `jvm()` target can be contributed invisibly by a convention plugin, the case that wording is
    // reserved for.
    val script = """
      plugins {
          alias(libs.plugins.kotlinMultiplatform)
          alias(libs.plugins.androidMultiplatformLibrary)
          alias(libs.plugins.composeCompiler)
          alias(libs.plugins.composeMultiplatform)
          alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent()
    assertFalse(isAndroidOnlyModuleScript(script))
    assertNull("no literal jvm() target here either — the caller must warn, not guess", resolveDesktopReloadTaskSuffix(script))
  }

  @Test fun `a module with a jvm target is NEVER android-only`() {
    assertFalse(isAndroidOnlyModuleScript("plugins { id(\"com.android.library\") }\nkotlin { jvm(\"desktop\") }"))
    assertFalse(
      isAndroidOnlyModuleScript("plugins {\n  id(\"com.android.library\")\n  kotlin(\"jvm\")\n}"),
    )
  }

  @Test fun `a KMP module is never CLAIMED android-only — its jvm target may be invisible here`() {
    // The case the warning wording is reserved for: a convention plugin can add
    // `jvm()` with no trace in this script, so the desktop app may well hold that module's code.
    assertFalse(
      isAndroidOnlyModuleScript(
        """
        plugins {
          alias(libs.plugins.kotlinMultiplatform)
          alias(libs.plugins.androidLibrary)
        }
        kotlin { androidTarget() }
        """.trimIndent(),
      ),
    )
  }

  @Test fun `a module with no android plugin at all is not android-only`() {
    assertFalse(isAndroidOnlyModuleScript(""))
    assertFalse(isAndroidOnlyModuleScript("plugins { kotlin(\"jvm\") }"))
    assertFalse(isAndroidOnlyModuleScript("plugins { alias(libs.plugins.composeMultiplatform) }"))
    // A commented-out android plugin must not make a module look Android-only.
    assertFalse(isAndroidOnlyModuleScript("// id(\"com.android.application\")"))
  }

  @Test fun `scriptAppliesHotSwan matches the file-based twin it was extracted from`() {
    assertTrue(scriptAppliesHotSwan("""plugins { id("com.github.skydoves.compose.hotswan.compiler") }"""))
    assertTrue(scriptAppliesHotSwan("plugins { alias(libs.plugins.hotswan.compiler) }"))
    assertTrue(scriptAppliesHotSwan("hotSwanCompiler {\n  literalPatching.set(true)\n}"))
    assertTrue(scriptAppliesHotSwan("interpreter {\n  enabled = true\n}"))
    assertFalse(scriptAppliesHotSwan("plugins { kotlin(\"jvm\") }"))
  }
}
