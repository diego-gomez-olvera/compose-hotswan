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
// Interpreter testbed for the Kotlin/Native hot-reload path, driving the shipping runtime.
// macosArm64 runs headless; iosSimulatorArm64 runs on the simulator.
plugins {
    kotlin("multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    macosArm64()
    iosSimulatorArm64()
    // Not a test target: needed because `:ui-consumer` (iosArm64) depends on this module.
    iosArm64()

    sourceSets {
        commonMain.dependencies {
            // Compose runtime only, so the headless tests need no windowing.
            implementation(compose.runtime)
            // The shipping Compose-coupled runtime these fixtures and tests exercise.
            implementation(project(":interpreter-runtime-compose"))
            // The transport runtime; the testbed injects `HotSwanBlocks::install`, as an app does.
            implementation(project(":interpreter-runtime-native"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
    }
}

// ── funKey prologue injection ─────────────────────────────────────────────────────────────────────
// Wires `interpreter-compiler` directly, reproducing the Gradle plugin's `registerM0ProloguePass` arguments
// (the full plugin needs AGP types). The version is the root build's `VERSION_NAME`
// (see `hotswanRootVersion` in hotswan-ios/build.gradle.kts).
val hotswanMain = "com.github.skydoves.compose.hotswan:interpreter-compiler:${rootProject.extra["hotswanRootVersion"]}"
val mainId = "com.github.skydoves.compose.hotswan.compiler"
val composeId = "androidx.compose.compiler.plugins.kotlin"

dependencies {
    "kotlinCompilerPluginClasspathMacosArm64Main"(hotswanMain)
    "kotlinCompilerPluginClasspathIosSimulatorArm64Main"(hotswanMain)
    "kotlinCompilerPluginClasspathIosArm64Main"(hotswanMain)
    // Test compilations use blanket mode (see below) without affecting the marker-gated `main` fixtures.
    "kotlinCompilerPluginClasspathMacosArm64Test"(hotswanMain)
    "kotlinCompilerPluginClasspathIosSimulatorArm64Test"(hotswanMain)
    "kotlinCompilerPluginClasspathIosArm64Test"(hotswanMain)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name == "compileKotlinMacosArm64" || name == "compileKotlinIosSimulatorArm64" ||
        name == "compileKotlinIosArm64"
    ) {
        compilerOptions.freeCompilerArgs.addAll(
            // Main compilation, marker-gated, run after Compose lowering. Blanket mode stays off, because it
            // would change the hand-written fixtures' paths. Matches `nativeHotReloadCompilerArgs(m0, m1)`.
            "-P", "plugin:$mainId:injectM0Prologue=true",
            "-P", "plugin:$mainId:injectReloadAdapter=true",
            "-Xcompiler-plugin-order=$composeId>$mainId",
        )
    }
    if (name == "compileTestKotlinMacosArm64" || name == "compileTestKotlinIosSimulatorArm64" ||
        name == "compileTestKotlinIosArm64"
    ) {
        compilerOptions.freeCompilerArgs.addAll(
            // Test compilation in blanket mode: the plain `BlanketGreeting` is transformed while the
            // hand-written `HandWrittenAdapterGreeting` is excluded. Matches
            // `nativeHotReloadCompilerArgs(reloadAdapterBlanket=true)`.
            "-P", "plugin:$mainId:reloadAdapterBlanket=true",
            "-Xcompiler-plugin-order=$composeId>$mainId",
        )
    }
}

// ── Parity leg output ──────────────────────────────────────────────────────────────────────────────
// `ParityLegTest` (macosArm64Test only, so it stays headless) writes `parity-leg.tsv` for `:testbench` to
// merge. Kotlin/Native tests cannot assume a working directory, so the destination is passed as an
// environment variable; when it is absent the test prints instead of writing.
tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    environment("HOTSWAN_PARITY_OUT", layout.buildDirectory.dir("parity").get().asFile.absolutePath)
}
