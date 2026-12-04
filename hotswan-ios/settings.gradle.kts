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
rootProject.name = "interpreter-runtime-ios"

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("android")
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        gradlePluginPortal()
        mavenCentral()
    }
    // Plugin versions for this build. The Kotlin version is a build axis: a klib built with a newer Kotlin
    // is refused by older compilers, so the runtime is published once per line and `hotswanIosKotlinVersion`
    // selects the line (see build.gradle.kts). Compose Multiplatform's own klibs are readable by every line.
    // This separate build cannot read the root catalog, so keep shared versions in sync by hand.
    val kotlinVersion = providers.gradleProperty("hotswanIosKotlinVersion").get()
    plugins {
        kotlin("multiplatform") version kotlinVersion
        // The oldest verified line, not the newest: Compose is compile-only in the runtime, so a klib built against
        // 1.11.0 links in apps on 1.11 and 1.12, while one built against 1.12 could reference symbols 1.11 lacks.
        id("org.jetbrains.compose") version "1.11.0"
        id("org.jetbrains.kotlin.plugin.compose") version kotlinVersion
        // For iosTest's `@Serializable` fixtures.
        kotlin("plugin.serialization") version kotlinVersion
        // Maven Central publishing.
        id("com.vanniktech.maven.publish") version "0.37.0"
        // Licence headers; same version as the root catalog.
        id("com.diffplug.spotless") version "6.21.0"
        // klib ABI guard; same version as the root catalog.
        id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.1"
    }
}

dependencyResolutionManagement {
    repositories {
        // The root build's compiler plugins for the fixture modules, from mavenLocal only, so a released
        // version on Maven Central can never stand in for the working tree.
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeGroup("com.github.skydoves.compose.hotswan") }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("android")
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

// Testbed for the Kotlin/Native hot-reload path.
include(":interpreter-testbed")

// Transport runtime: reload socket, codecs and handlers.
include(":interpreter-runtime-native")

// Compose-coupled runtime (registry, interpreter, exit registry). Its package must match the fqNames the
// compiler resolves.
include(":interpreter-runtime-compose")

// Cross-module exit testbed.
include(":cross-module-consumer")

// Exit testbed with real compose.ui layout nodes (simulator and device targets only).
include(":ui-consumer")
