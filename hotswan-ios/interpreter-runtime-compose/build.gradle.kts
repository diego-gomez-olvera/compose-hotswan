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
// The Compose-coupled half of the iOS/Kotlin-Native hot-reload runtime: the registries, the interpreter, the
// HotSwanBlocks adapter, SlotKeyDiffer, funKey and the reload markers (@ComposableThunk, @Reloadable,
// @HotSwanExitRegistrarFn) that the `hotswan-ios` shell links to run a reload. It has no @ComposableThunk targets
// of its own, so it does not apply the `interpreter-compiler` plugin: each plugin-applied app fills its own
// registrar.
//
// Every declaration keeps package `com.skydoves.compose.hotswan.reload`: the interpreter-compiler hardcodes
// those fqNames (ComposableThunk, HotSwanExitRegistrarFn, HotSwanExitRegistry, ...).
//
// macosArm64 is the headless test target; iosSimulatorArm64 and iosArm64 are what the shell ships on.
plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.vanniktech.maven.publish")
}

kotlin {
    macosArm64()
    iosSimulatorArm64()
    iosArm64()

    sourceSets {
        commonMain.dependencies {
            // Only the Compose runtime (no compose.ui/UIKit), so the macosArm64 target stays valid.
            //
            // compileOnly for the same reason as `hotswan-ios`'s Compose dependencies: a published
            // `implementation` enters the consumer's conflict resolution, where the higher version wins, and
            // would silently move the consumer's Compose Multiplatform version (see `hotswan-ios/build.gradle.kts`).
            // Every consumer is a Compose app and resolves compose.runtime itself.
            compileOnly(compose.runtime)
            // Supplies `OpStream`, the data type the interpreter executes and `HotSwanBlocks.install` takes.
            // Not exported: a consumer that builds op-streams by hand adds its own dependency.
            implementation(project(":interpreter-runtime-native"))
        }
    }
}
