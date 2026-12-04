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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * File→module routing with the library→app fallback.
 *
 * Proves:
 *  - a library-module edit (`:core:designsystem`, which has no usable
 *    `hotReload<V>` task) falls back to the app module's path (whose
 *    `hotReload<V>` aggregates propagated subprojects' changed facades);
 *  - an app-module edit resolves to the app module itself, with no
 *    fallback;
 *  - a non-plugin / no-app project still returns `null`.
 */
class ResolveHotReloadModuleGradlePathTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private fun write(rel: String, content: String): File {
    val f = File(tmp.root, rel)
    f.parentFile.mkdirs()
    f.writeText(content)
    return f
  }

  /**
   * A real convention-plugin shape: `:app` applies AGP via a **build-logic
   * convention plugin** (a custom plugin id, not
   * `alias(libs.plugins.android.application)` / `id("com.android.application")`)
   * and `alias(libs.plugins.hotswan.compiler)`; libraries are clean. The real
   * `:app` build file has zero `com.android.application` text, so a fixture
   * using the alias would give false confidence in `isApplicationModuleDir`.
   */
  private fun conventionPluginProject() {
    write("settings.gradle.kts", """
      rootProject.name = "example"
      include(":app")
      include(":core:designsystem")
      include(":feature:home")
    """.trimIndent())
    // The convention plugin chain: id -> implementationClass -> apply("com.android.application").
    write("build-logic/convention/build.gradle.kts", """
      plugins { `kotlin-dsl` }
      gradlePlugin {
        plugins {
          register("androidApplication") {
            id = "example.convention.android.application"
            implementationClass = "AndroidApplicationConventionPlugin"
          }
          register("androidLibrary") {
            id = "example.convention.android.library"
            implementationClass = "AndroidLibraryConventionPlugin"
          }
        }
      }
    """.trimIndent())
    write(
      "build-logic/convention/src/main/kotlin/AndroidApplicationConventionPlugin.kt",
      """
      import org.gradle.api.Plugin
      import org.gradle.api.Project
      class AndroidApplicationConventionPlugin : Plugin<Project> {
        override fun apply(target: Project) {
          with(target) {
            with(pluginManager) {
              apply("com.android.application")
            }
          }
        }
      }
      """.trimIndent(),
    )
    write(
      "build-logic/convention/src/main/kotlin/AndroidLibraryConventionPlugin.kt",
      """
      import org.gradle.api.Plugin
      import org.gradle.api.Project
      class AndroidLibraryConventionPlugin : Plugin<Project> {
        override fun apply(target: Project) {
          target.pluginManager.apply("com.android.library")
        }
      }
      """.trimIndent(),
    )
    write("app/build.gradle.kts", """
      plugins {
        id("example.convention.android.application")
        id("example.convention.android.application.compose")
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    // Library modules: clean (the plugin propagates at Gradle config time);
    // they apply AGP via a library convention plugin too, and must not be
    // mistaken for the application module.
    write("core/designsystem/build.gradle.kts", """
      plugins { id("example.convention.android.library") }
    """.trimIndent())
    write("feature/home/build.gradle.kts", """
      plugins { id("example.convention.android.library") }
    """.trimIndent())
  }

  @Test fun `convention-plugin project - library edit falls back to the convention-AGP app`() {
    conventionPluginProject()
    val designSystemFile = write(
      "core/designsystem/src/main/kotlin/com/x/theme/ProbeColor.kt",
      "val ProbeBg = 0",
    )
    assertEquals(
      ":app",
      resolveHotReloadModuleGradlePath(tmp.root, designSystemFile.absolutePath),
    )
  }

  @Test fun `convention-plugin project - another library edit also falls back to the app`() {
    conventionPluginProject()
    val homeFile = write(
      "feature/home/src/main/kotlin/com/x/home/HomeScreen.kt",
      "fun Home() {}",
    )
    assertEquals(":app", resolveHotReloadModuleGradlePath(tmp.root, homeFile.absolutePath))
  }

  @Test fun `convention-plugin project - app edit resolves to app itself - zero regression`() {
    conventionPluginProject()
    val appFile = write(
      "app/src/main/kotlin/com/x/MainActivity.kt",
      "class MainActivity",
    )
    assertEquals(":app", resolveHotReloadModuleGradlePath(tmp.root, appFile.absolutePath))
  }

  /**
   * A nested KMP shape: the Android app is the nested module `:app:androidApp`
   * (dir `app/androidApp`), a sibling of the `:app:shared` / `:app:ui-components`
   * KMP libraries, not a root `app`/`app-*` child. Scanning only direct root
   * children named `app`/`app-*` would never find `app/androidApp`, and the
   * fallback would return null.
   */
  private fun nestedKmpProject() {
    write("settings.gradle.kts", """
      rootProject.name = "example-kmp"
      include(":core")
      include(":app:shared")
      include(":app:ui-components")
      include(":app:androidApp")
    """.trimIndent())
    // androidApp applies AGP via the libs alias + hotswan.compiler.
    write("app/androidApp/build.gradle.kts", """
      plugins {
        alias(libs.plugins.androidApplication)
        alias(libs.plugins.composeMultiplatform)
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    // KMP library siblings under app/: clean, and must not be picked as the app.
    write("app/shared/build.gradle.kts", """
      plugins { alias(libs.plugins.androidMultiplatformLibrary) }
    """.trimIndent())
    write("app/ui-components/build.gradle.kts", """
      plugins { alias(libs.plugins.androidMultiplatformLibrary) }
    """.trimIndent())
    write("core/build.gradle.kts", """
      plugins { alias(libs.plugins.androidMultiplatformLibrary) }
    """.trimIndent())
  }

  @Test fun `nested KMP - library edit routes to nested app androidApp`() {
    nestedKmpProject()
    val sharedFile = write(
      "app/shared/src/commonMain/kotlin/com/x/Theme.kt",
      "val ProbeBg = 0",
    )
    assertEquals(
      ":app:androidApp",
      resolveHotReloadModuleGradlePath(tmp.root, sharedFile.absolutePath),
    )
  }

  @Test fun `nested KMP - Desktop reload of a shared edit targets shared itself, not the app`() {
    // Desktop-KMP: Android routes a `:app:shared` edit to `:app:androidApp` (cross-module aggregation),
    // but the JVM-desktop task `hotswanReloadJvmMain` lives on `:app:shared` (the `jvm()`-target module).
    // `preferOwningModule` must return `:app:shared`, or the plugin runs
    // `:app:androidApp:hotswanReloadJvmMain`, which doesn't exist.
    nestedKmpProject()
    val sharedFile = write(
      "app/shared/src/commonMain/kotlin/com/x/Theme.kt",
      "val ProbeBg = 0",
    )
    assertEquals(
      ":app:shared",
      resolveHotReloadModuleGradlePath(tmp.root, sharedFile.absolutePath, preferOwningModule = true),
    )
  }

  @Test fun `nested KMP - simultaneous Android+Desktop resolves DISTINCT per-leg modules`() {
    // Locks the simultaneous-reload wiring (runForFiles/run): the same shared edit must yield a
    // different module per leg: Android to the app (`:app:androidApp:hotReload<V>`), Desktop to the
    // owning `jvm()` module (`:app:shared:hotswanReloadJvmMain`). Reusing one set for both legs gives
    // `:app:androidApp:hotswanReloadJvmMain` not found. Guards against a future "simplification" that
    // collapses the two resolutions back into one.
    nestedKmpProject()
    val sharedFile = write(
      "app/shared/src/commonMain/kotlin/com/x/Theme.kt",
      "val ProbeBg = 0",
    )
    val androidLeg = resolveHotReloadModuleGradlePath(tmp.root, sharedFile.absolutePath, preferOwningModule = false)
    val desktopLeg = resolveHotReloadModuleGradlePath(tmp.root, sharedFile.absolutePath, preferOwningModule = true)
    assertEquals(":app:androidApp", androidLeg)
    assertEquals(":app:shared", desktopLeg)
    assertNotEquals("the two legs must target different modules for a KMP shared edit", androidLeg, desktopLeg)
  }

  @Test fun `nested KMP - core library edit routes to nested app androidApp`() {
    nestedKmpProject()
    val coreFile = write(
      "core/src/commonMain/kotlin/com/x/Api.kt",
      "fun api() {}",
    )
    assertEquals(
      ":app:androidApp",
      resolveHotReloadModuleGradlePath(tmp.root, coreFile.absolutePath),
    )
  }

  @Test fun `nested KMP - androidApp edit resolves to itself - zero regression`() {
    nestedKmpProject()
    val appFile = write(
      "app/androidApp/src/androidMain/kotlin/com/x/MainActivity.kt",
      "class MainActivity",
    )
    assertEquals(
      ":app:androidApp",
      resolveHotReloadModuleGradlePath(tmp.root, appFile.absolutePath),
    )
  }

  @Test fun `app module that applies the plugin directly by id is detected`() {
    write("settings.gradle.kts", "include(\":app\")\ninclude(\":core:ui\")")
    write("app/build.gradle.kts", """
      plugins {
        id("com.android.application")
        id("com.github.skydoves.compose.hotswan.compiler")
      }
    """.trimIndent())
    write("core/ui/build.gradle.kts", "plugins { id(\"com.android.library\") }")
    val libFile = write("core/ui/src/main/kotlin/A.kt", "val a = 1")
    assertEquals(":app", resolveHotReloadModuleGradlePath(tmp.root, libFile.absolutePath))
  }

  /**
   * #29: the reporter's layout, where a custom `includeModule("feature/a")` registers `:feature-a`
   * for directory `feature/a`. Only Gradle's model knows that; the IDE hands it in as [gradlePathOf] after sync.
   */
  private fun customHelperProject() {
    write("settings.gradle.kts", """
      fun includeModule(path: String) {
        val name = ":" + path.replace("/", "-")
        include(name)
        project(name).projectDir = file(path)
      }
      include(":apps:androidApp")
      includeModule("feature/a")
    """.trimIndent())
    write("apps/androidApp/build.gradle.kts", """
      plugins {
        id("com.android.application")
        id("com.github.skydoves.compose.hotswan.compiler")
      }
    """.trimIndent())
    write("feature/a/build.gradle.kts", """plugins { id("com.android.library") }""")
  }

  @Test fun `custom include helper - the synced model's path is used, never a directory guess`() {
    customHelperProject()
    val edit = write("feature/a/src/main/kotlin/a/Screen.kt", "val x = 0")
    val model = mapOf(
      File(tmp.root, "feature/a").canonicalPath to ":feature-a",
      File(tmp.root, "apps/androidApp").canonicalPath to ":apps:androidApp",
    )
    val fromModel: (File) -> String? = { model[it.canonicalPath] }
    assertEquals(
      "an Android edit still routes to the app",
      ":apps:androidApp",
      resolveHotReloadModuleGradlePath(tmp.root, edit.absolutePath, gradlePathOf = fromModel),
    )
    assertEquals(
      "a per-module leg gets the module's real path",
      ":feature-a",
      resolveHotReloadModuleGradlePath(tmp.root, edit.absolutePath, preferOwningModule = true, gradlePathOf = fromModel),
    )
    // Without a model (not synced yet) the scan declines rather than inventing `:feature/a`.
    val noModel = resolveHotReloadModuleGradlePath(tmp.root, edit.absolutePath, preferOwningModule = true)
    assertTrue("never a path Gradle cannot name: $noModel", noModel == null || '/' !in noModel)
  }

  @Test fun `no plugin anywhere - returns null`() {
    write("settings.gradle.kts", "include(\":core:designsystem\")")
    write("core/designsystem/build.gradle.kts", "plugins { id(\"com.android.library\") }")
    val f = write("core/designsystem/src/main/kotlin/A.kt", "val a = 1")
    assertNull(resolveHotReloadModuleGradlePath(tmp.root, f.absolutePath))
  }

  @Test fun `library opening with no app module keeps the owning library path (legacy status quo)`() {
    // A stand-alone library that itself applies the plugin (per-module opt-in), no
    // app dir present: must not return null; it keeps the owning path.
    write("settings.gradle.kts", "include(\":designsystem\")")
    write("designsystem/build.gradle.kts", """
      plugins {
        id("com.android.library")
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    val f = write("designsystem/src/main/kotlin/A.kt", "val a = 1")
    assertEquals(":designsystem", resolveHotReloadModuleGradlePath(tmp.root, f.absolutePath))
  }

  @Test fun `app-shaped dir name app-android still detected as fallback target`() {
    write("settings.gradle.kts", """
      include(":app-android")
      include(":core:designsystem")
    """.trimIndent())
    write("app-android/build.gradle.kts", """
      plugins {
        alias(libs.plugins.android.application)
        alias(libs.plugins.hotswan.compiler)
      }
    """.trimIndent())
    write("core/designsystem/build.gradle.kts", "plugins { id(\"com.android.library\") }")
    val libFile = write("core/designsystem/src/main/kotlin/A.kt", "val a = 1")
    assertEquals(":app-android", resolveHotReloadModuleGradlePath(tmp.root, libFile.absolutePath))
  }
}
