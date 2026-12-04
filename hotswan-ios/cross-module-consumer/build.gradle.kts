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
// Cross-module exit testbed: `:interpreter-testbed`'s interpreter drives `RemoteBadge`, compiled and registered
// in this module through the shared `HotSwanExitRegistry`. macosArm64 runs headless; iosSimulatorArm64 is the
// real target.
plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    macosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // Compose runtime only; RemoteBadge does its own remember.
            implementation(compose.runtime)
            // The shipping runtime and markers (interpreter-testbed's dependency is not re-exported).
            implementation(project(":interpreter-runtime-compose"))
            // The fixtures the cross-module test drives.
            implementation(project(":interpreter-testbed"))
            // `OpStream`, to build the reload stream that targets REMOTE_BADGE_ID.
            implementation(project(":interpreter-runtime-native"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
    }
}

// ── Wire interpreter-compiler onto `main` so this module's compilation fills `registerConsumerExits`
// (tests declare no thunks). The version is the root build's `VERSION_NAME`; see `hotswanRootVersion`.
val hotswanMain = "com.github.skydoves.compose.hotswan:interpreter-compiler:${rootProject.extra["hotswanRootVersion"]}"
val mainId = "com.github.skydoves.compose.hotswan.compiler"
val composeId = "androidx.compose.compiler.plugins.kotlin"

dependencies {
    "kotlinCompilerPluginClasspathMacosArm64Main"(hotswanMain)
    "kotlinCompilerPluginClasspathIosSimulatorArm64Main"(hotswanMain)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name == "compileKotlinMacosArm64" || name == "compileKotlinIosSimulatorArm64") {
        compilerOptions.freeCompilerArgs.addAll(
            // injectReloadAdapter fills `registerConsumerExits` and writes the exit-registrars.json manifest;
            // runs after Compose lowering.
            "-P", "plugin:$mainId:injectReloadAdapter=true",
            "-Xcompiler-plugin-order=$composeId>$mainId",
        )
    }
}
