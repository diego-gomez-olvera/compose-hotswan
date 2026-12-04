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
// Exit testbed whose thunks (`UiText`, `UiColumn`) emit real compose.ui layout nodes, checked by a Compose UI
// test (`runComposeUiTest`) on the simulator. iosSimulatorArm64 and iosArm64 only: compose.foundation and
// ui-test are not published for macosArm64.
plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    iosSimulatorArm64()
    iosArm64()

    sourceSets {
        commonMain.dependencies {
            // UiText does its own remember.
            implementation(compose.runtime)
            // BasicText and Column (BasicText keeps the dependency surface minimal and theme-free).
            implementation(compose.foundation)
            // The shipping runtime and markers (interpreter-testbed's dependency is not re-exported).
            implementation(project(":interpreter-runtime-compose"))
            // The fixtures the UI test drives (GreetingV3 / TwoArg).
            implementation(project(":interpreter-testbed"))
            // `OpStream`, to build the reload stream by hand.
            implementation(project(":interpreter-runtime-native"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // `runComposeUiTest` / `onNodeWithText` / `assertExists`.
            @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
            implementation(compose.uiTest)
            // Snapshot.withMutableSnapshot to bump the reload nudge.
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
    }
}

// ── Wire interpreter-compiler onto `main` so this module's compilation fills `registerUiExits` (tests
// declare no thunks). The version is the root build's `VERSION_NAME`; see `hotswanRootVersion`.
val hotswanMain = "com.github.skydoves.compose.hotswan:interpreter-compiler:${rootProject.extra["hotswanRootVersion"]}"
val mainId = "com.github.skydoves.compose.hotswan.compiler"
val composeId = "androidx.compose.compiler.plugins.kotlin"

dependencies {
    "kotlinCompilerPluginClasspathIosSimulatorArm64Main"(hotswanMain)
    "kotlinCompilerPluginClasspathIosArm64Main"(hotswanMain)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name == "compileKotlinIosSimulatorArm64" || name == "compileKotlinIosArm64") {
        compilerOptions.freeCompilerArgs.addAll(
            // injectReloadAdapter fills `registerUiExits` and writes the exit-registrars.json manifest; runs
            // after Compose lowering, so the thunks already carry `$composer`.
            "-P", "plugin:$mainId:injectReloadAdapter=true",
            "-Xcompiler-plugin-order=$composeId>$mainId",
        )
    }
}
