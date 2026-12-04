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
pluginManagement {
  // The fixtures that apply the HotSwan compiler plugin declare it without a version and get this build's
  // own VERSION_NAME, so they always verify the plugin the working tree builds. HotSwan artifacts resolve
  // from mavenLocal only: if VERSION_NAME were also on Maven Central, the fixtures would otherwise check that
  // release and could never fail on the working tree.
  val hotswanPluginVersion = providers.gradleProperty("VERSION_NAME").get()
  repositories {
    exclusiveContent {
      forRepository { mavenLocal() }
      filter { includeGroupAndSubgroups("com.github.skydoves.compose.hotswan") }
    }
    gradlePluginPortal()
    mavenCentral()
    google()
  }
  resolutionStrategy {
    eachPlugin {
      if (requested.id.id == "com.github.skydoves.compose.hotswan.compiler") {
        useVersion(hotswanPluginVersion)
      }
    }
  }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
  repositories {
    // The compiler plugin and runtime the fixtures pull in; see pluginManagement above.
    exclusiveContent {
      forRepository { mavenLocal() }
      filter { includeGroupAndSubgroups("com.github.skydoves.compose.hotswan") }
    }
    mavenCentral()
    google()
  }
}

rootProject.name = "compose-hotswan"

include(":plugin")
include(":protocol")
include(":preview")
// :mcp-server builds a fat jar with com.gradleup.shadow (requires Gradle 9+).
include(":mcp-server")
include(":cli")
include(":interpreter-runtime")
// Platform-neutral interpreter core (pure `kotlin("jvm")`), shared by the Android AAR and a desktop JVM shell.
include(":interpreter-runtime-core")
// Kotlin compiler plugin for the interpreter.
include(":interpreter-compiler")
// Pre-Compose IR pass: wraps @Composable call sites in `key(stableKey) { … }` so `invalidateGroupsWithKey`
// has stable scope identities.
include(":interpreter-compiler-pre")
// Gradle plugin that wires :interpreter-compiler into a consumer's compilation.
include(":interpreter-compiler-gradle")
// Settings plugin that applies it to every Compose library, for builds where one project may not configure another.
include(":interpreter-settings-gradle")
// rewrite-canary and suspend-coverage apply the compiler plugin from mavenLocal, so they cannot be configured
// before it is published there; the release pipeline first publishes with `-Photswan.skipPluginFixtures=true`.
val includePluginFixtures =
  providers.gradleProperty("hotswan.skipPluginFixtures").orNull != "true"
// Applies the compiler plugin to a tiny library for `javap -c` checks of the rewritten bytecode.
if (includePluginFixtures) include(":interpreter-fixtures:rewrite-canary")
// Suspend lambdas and functions covering the coroutine-shim rewrite matrix, checked by
// `verify<V>SuspendShimRewrite`.
if (includePluginFixtures) include(":interpreter-fixtures:suspend-coverage")
// Headless Compose composition host used by tests; never published. `:interpreter-compiler`'s tests resolve it
// through a system property, so their own classpath stays free of Compose.
include(":testbench")

// Runs the same composition host as an instrumentation test on real ART (no Activity, no window); kept out of
// `:interpreter-runtime`, which is published and carries an NDK build. Never published.
include(":testbench-android")
