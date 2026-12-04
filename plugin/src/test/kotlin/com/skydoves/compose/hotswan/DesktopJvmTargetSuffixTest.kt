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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A plain `kotlin("jvm")` Compose Desktop module must be targetable.
 *
 * Matching only a literal KMP `jvm()` target block would drop a non-KMP Compose Desktop module (the
 * shape most Desktop-only apps use) from every reload and tell the user to "declare `jvm()` there",
 * advice that cannot be followed for this shape. The Gradle side instruments such a module
 * (`shouldInstrumentPlatform`: `KotlinPlatformType.jvm -> instrumentsDesktop && compilationName == "main"`)
 * and registers `hotswanReload<compilationTaskSuffix>`. The `kotlin("jvm")` plugin's target name is
 * the empty string, so `compilationTaskSuffix(jvm, "", "main")` = `Main`, giving
 * `:<module>:hotswanReloadMain`.
 *
 * The suffix is produced only when the module's own build script applies the HotSwan compiler
 * plugin: propagation never reaches a non-AGP module, so without a literal apply the
 * `hotswanReloadMain` task does not exist and emitting it kills the whole invocation at task-graph
 * time. The fixtures below therefore carry a HotSwan apply, and their bare counterparts are pinned
 * as `null` in `DesktopTaskExistenceTest`.
 */
class DesktopJvmTargetSuffixTest {

  /** The one-line apply that makes the plain-JVM branch legal (any accepted spelling works). */
  private val hotswan = """id("com.github.skydoves.compose.hotswan.compiler")"""

  @Test fun `the kotlin-jvm plugin's target name is the empty string`() {
    assertEquals("", KOTLIN_JVM_PLUGIN_TARGET_NAME)
  }

  @Test fun `plain kotlin-jvm resolves to Main`() {
    val script = """
      plugins {
        kotlin("jvm")
        id("org.jetbrains.compose")
        id("com.github.skydoves.compose.hotswan.compiler")
      }
      dependencies { implementation(compose.desktop.currentOs) }
    """.trimIndent()
    assertEquals("Main", resolveDesktopReloadTaskSuffix(script))
  }

  @Test fun `the kotlin-jvm plugin id spelling resolves to Main`() {
    assertEquals("Main", resolveDesktopReloadTaskSuffix("""plugins { id("org.jetbrains.kotlin.jvm")
      $hotswan }"""))
    assertEquals(
      "Main",
      resolveDesktopReloadTaskSuffix("""plugins { id("org.jetbrains.kotlin.jvm") version "2.3.21"
        $hotswan }"""),
    )
    // Groovy DSL, single quotes, no parentheses.
    assertEquals(
      "Main",
      resolveDesktopReloadTaskSuffix(
        "plugins {\n  id 'org.jetbrains.kotlin.jvm'\n  id 'com.github.skydoves.compose.hotswan.compiler'\n}",
      ),
    )
  }

  @Test fun `the version-catalog alias spellings resolve to Main`() {
    assertEquals("Main", resolveDesktopReloadTaskSuffix("plugins { alias(libs.plugins.kotlinJvm)\n$hotswan }"))
    assertEquals("Main", resolveDesktopReloadTaskSuffix("plugins { alias(libs.plugins.kotlin.jvm)\n$hotswan }"))
    assertEquals(
      "Main",
      resolveDesktopReloadTaskSuffix("plugins { alias(libs.plugins.jetbrainsKotlinJvm)\n$hotswan }"),
    )
  }

  @Test fun `KMP wins over a kotlin-jvm mention anywhere in the script`() {
    // A KMP module's real target must never be mistaken for the plain-JVM shape: its target name is
    // never empty, so `Main` would be the wrong task name.
    val script = """
      plugins {
        kotlin("multiplatform")
        // kotlin("jvm") // migrated away from this
      }
      kotlin {
        androidTarget()
        jvm("desktop")
      }
    """.trimIndent()
    assertEquals("DesktopMain", resolveDesktopReloadTaskSuffix(script))
  }

  @Test fun `KMP plain jvm() still wins when kotlin-jvm appears in a live plugins block`() {
    val script = """
      plugins { kotlin("multiplatform"); kotlin("jvm") }
      kotlin { jvm() }
    """.trimIndent()
    assertEquals("JvmMain", resolveDesktopReloadTaskSuffix(script))
  }

  @Test fun `a multiplatform module with NO literal jvm() target stays null (never guesses Main)`() {
    // The jvm() target comes from a convention plugin; `Main` would be wrong, so drop the leg and let
    // the caller warn (that warning is non-green when a desktop app is actually up).
    assertNull(resolveDesktopReloadTaskSuffix("plugins { kotlin(\"multiplatform\") }\nkotlin { androidTarget() }"))
    assertNull(resolveDesktopReloadTaskSuffix("plugins { alias(libs.plugins.kotlinMultiplatform) }"))
  }

  @Test fun `a COMMENTED-OUT kotlin-jvm does not resolve (mirrors the commented jvm() rule)`() {
    assertNull(resolveDesktopReloadTaskSuffix("// kotlin(\"jvm\")\nplugins { id(\"com.android.library\") }"))
    assertNull(resolveDesktopReloadTaskSuffix("/* plugins { kotlin(\"jvm\") } */"))
  }

  @Test fun `an android-only module is still skipped`() {
    val script = """
      plugins {
        id("com.android.application")
        id("org.jetbrains.kotlin.android")
      }
      android { namespace = "com.x" }
    """.trimIndent()
    assertNull("`kotlin.android` must never look like `kotlin.jvm`", resolveDesktopReloadTaskSuffix(script))
    assertNull(resolveDesktopReloadTaskSuffix("kotlin {\n  jvmToolchain(17)\n  androidTarget()\n}"))
    assertNull(resolveDesktopReloadTaskSuffix(""))
  }

  @Test fun `the resolved suffix composes into the task the Gradle plugin really registers`() {
    val plainJvmWithHotSwan = "plugins {\n  kotlin(\"jvm\")\n  $hotswan\n}"
    assertEquals(
      ":desktopApp:hotswanReloadMain",
      ":desktopApp:$DESKTOP_HOT_RELOAD_TASK_PREFIX${resolveDesktopReloadTaskSuffix(plainJvmWithHotSwan)}",
    )
    assertEquals(
      ":app:shared:hotswanReloadDesktopMain",
      ":app:shared:$DESKTOP_HOT_RELOAD_TASK_PREFIX${resolveDesktopReloadTaskSuffix("kotlin { jvm(\"desktop\") }")}",
    )
  }
}
