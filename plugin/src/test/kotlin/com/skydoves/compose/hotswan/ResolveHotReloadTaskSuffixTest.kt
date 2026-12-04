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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flavor-aware `hotReload<Variant>` task-name resolution
 * ([resolveHotReloadTaskSuffix] / [parseProductFlavors]).
 *
 * A flavored application module must resolve to `hotReload<Flavor><BuildType>`
 * (otherwise Gradle fails with `:app-android:hotReloadDebug is ambiguous …
 * 'hotReloadDevDebug', 'hotReloadProdDebug'`), while a non-flavored app
 * (`:app`) and an AGP-KMP nested app (`:app:androidApp` → `Main`) keep their
 * plain suffix.
 */
class ResolveHotReloadTaskSuffixTest {

  // A flavored `:app-android` shape (single `network` dimension, `dev` is
  // `isDefault = true`, `prod` is not). Trimmed but representative.
  private val flavoredAppAndroid = """
    android {
      flavorDimensions += "network"
      productFlavors {
        create("dev") {
          isDefault = true
          applicationIdSuffix = ".dev"
          dimension = "network"
          buildConfigField(type = "Boolean", name = "USE_PRODUCTION_API", value = "false")
        }
        create("prod") {
          dimension = "network"
          buildConfigField(type = "Boolean", name = "USE_PRODUCTION_API", value = "true")
        }
      }
      buildTypes { release { isMinifyEnabled = true } }
    }
  """.trimIndent()

  // A plain `:app`: only build types (debug/release + benchmark/nonMinified),
  // no productFlavors block at all.
  private val plainApp = """
    android {
      buildTypes {
        debug { }
        release { isMinifyEnabled = true }
        create("benchmark") { initWith(buildTypes.getByName("release")) }
      }
    }
  """.trimIndent()

  @Test fun `flavored app-android resolves to hotReloadDevDebug (default flavor)`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("DevDebug"), r)
  }

  @Test fun `non-flavored app stays hotReloadDebug - zero regression`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = plainApp,
      isAgpKmpLibrary = false,
      explicitVariant = "",
      buildTypeCap = "Debug",
      modulePath = ":app",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("Debug"), r)
  }

  @Test fun `AGP-KMP nested app stays Main - zero regression`() {
    val r = resolveHotReloadTaskSuffix(
      // even if the script somehow had flavors, the AGP-KMP flag wins (its only
      // Android compilation is `main`).
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = true,
      explicitVariant = "",
      buildTypeCap = "Debug",
      modulePath = ":app:androidApp",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("Main"), r)
  }

  @Test fun `explicit concrete variant prodDebug passes verbatim (exact match)`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "prodDebug",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("ProdDebug"), r)
  }

  // The user set the natural flavor name `dev`; emitting `hotReloadDev` fails
  // with `task 'hotReloadDev' is ambiguous … 'hotReloadDevDebug',
  // 'hotReloadDevRelease'`. Resolution must pick the Debug variant.
  @Test fun `explicit flavor-only 'dev' resolves to DevDebug`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "dev",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("DevDebug"), r)
  }

  @Test fun `explicit flavor-only 'prod' resolves to ProdDebug`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "prod",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("ProdDebug"), r)
  }

  @Test fun `explicit concrete variant devRelease passes verbatim (exact match)`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "devRelease",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("DevRelease"), r)
  }

  @Test fun `explicit bare build type 'debug' on flavored module - default flavor`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "debug",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    // dev is `isDefault = true` → debug build type combines with it.
    assertEquals(HotReloadTaskSuffix.Resolved("DevDebug"), r)
  }

  @Test fun `explicit unresolvable variant yields actionable error naming real candidates`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "qaStaging",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertTrue(r is HotReloadTaskSuffix.Ambiguous)
    val msg = (r as HotReloadTaskSuffix.Ambiguous).message
    assertTrue(msg.contains("qaStaging"))
    assertTrue(msg.contains("devDebug"))
    assertTrue(msg.contains("devRelease"))
    assertTrue(msg.contains("prodDebug"))
    assertTrue(msg.contains("prodRelease"))
    assertTrue(msg.contains(":app-android"))
    assertTrue(msg.contains("Build variant"))
    assertTrue(msg.contains("auto-detect"))
  }

  @Test fun `explicit bare build type on non-flavored app stays plain build type`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = plainApp,
      isAgpKmpLibrary = false,
      explicitVariant = "debug",
      buildTypeCap = "Debug",
      modulePath = ":app",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("Debug"), r)
  }

  @Test fun `explicit override on AGP-KMP - main resolves, unreadable script honored verbatim`() {
    // `main` against an AGP-KMP lib → Main.
    assertEquals(
      HotReloadTaskSuffix.Resolved("Main"),
      resolveHotReloadTaskSuffix(
        buildScriptText = "",
        isAgpKmpLibrary = true,
        explicitVariant = "main",
        buildTypeCap = "Debug",
        modulePath = ":app:shared",
      ),
    )
    // Non-`main` explicit on AGP-KMP → verbatim escape hatch (unusual shape).
    assertEquals(
      HotReloadTaskSuffix.Resolved("FreeRelease"),
      resolveHotReloadTaskSuffix(
        buildScriptText = "",
        isAgpKmpLibrary = true,
        explicitVariant = "freeRelease",
        buildTypeCap = "Debug",
        modulePath = ":app:shared",
      ),
    )
  }

  @Test fun `explicit override with unreadable script is honored verbatim (escape hatch)`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = "", // unreadable → cannot validate; preserve escape hatch
      isAgpKmpLibrary = false,
      explicitVariant = "devFreeDebug",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("DevFreeDebug"), r)
  }

  @Test fun `parseBuildTypes always includes debug and release plus declared extras`() {
    val bts = parseBuildTypes(plainApp)
    assertTrue(bts.contains("debug"))
    assertTrue(bts.contains("release"))
    assertTrue(bts.contains("benchmark"))
  }

  @Test fun `enumerateVariants flavors x buildTypes is flavor-major`() {
    val v = enumerateVariants(
      flavors = listOf(ProductFlavorDecl("dev", true), ProductFlavorDecl("prod", false)),
      buildTypes = listOf("debug", "release"),
      defaultBuildTypeCap = "Debug",
    )
    assertEquals(listOf("DevDebug", "DevRelease", "ProdDebug", "ProdRelease"), v)
  }

  @Test fun `single flavor with no isDefault is picked unambiguously`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = """
        android {
          productFlavors {
            create("staging") { dimension = "env" }
          }
        }
      """.trimIndent(),
      isAgpKmpLibrary = false,
      explicitVariant = "",
      buildTypeCap = "Debug",
      modulePath = ":app",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("StagingDebug"), r)
  }

  @Test fun `multi-flavor with no isDefault yields actionable ambiguous error`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = """
        android {
          productFlavors {
            create("dev") { dimension = "network" }
            create("prod") { dimension = "network" }
          }
        }
      """.trimIndent(),
      isAgpKmpLibrary = false,
      explicitVariant = "",
      buildTypeCap = "Debug",
      modulePath = ":app-android",
    )
    assertTrue(r is HotReloadTaskSuffix.Ambiguous)
    val msg = (r as HotReloadTaskSuffix.Ambiguous).message
    // Names the candidate variants and the disambiguation setting, not the
    // raw ambiguous Gradle failure.
    assertTrue(msg.contains("devDebug"))
    assertTrue(msg.contains("prodDebug"))
    assertTrue(msg.contains("Build variant"))
    assertTrue(msg.contains(":app-android"))
  }

  @Test fun `bare-identifier flavor DSL (no create()) is parsed`() {
    val flavors = parseProductFlavors(
      """
      android {
        productFlavors {
          dev {
            isDefault = true
          }
          prod { }
        }
      }
      """.trimIndent(),
    )
    assertEquals(listOf("dev", "prod"), flavors.map { it.name })
    assertEquals(true, flavors.first { it.name == "dev" }.isDefault)
    assertEquals(false, flavors.first { it.name == "prod" }.isDefault)
  }

  @Test fun `isDefault set(true) form is detected`() {
    val flavors = parseProductFlavors(
      """
      productFlavors {
        create("dev") { isDefault.set(true) }
        create("prod") { }
      }
      """.trimIndent(),
    )
    assertEquals(true, flavors.first { it.name == "dev" }.isDefault)
  }

  @Test fun `no productFlavors block yields empty (build-type-only path)`() {
    assertEquals(emptyList<ProductFlavorDecl>(), parseProductFlavors(plainApp))
  }

  @Test fun `release build type combines with default flavor`() {
    val r = resolveHotReloadTaskSuffix(
      buildScriptText = flavoredAppAndroid,
      isAgpKmpLibrary = false,
      explicitVariant = "",
      buildTypeCap = "Release",
      modulePath = ":app-android",
    )
    assertEquals(HotReloadTaskSuffix.Resolved("DevRelease"), r)
  }
}
