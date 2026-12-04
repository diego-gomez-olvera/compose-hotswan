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

// ── :testbench-android ──────────────────────────────────────────────────────────────────────────────
// Boots the composition host inside an instrumentation process (real ART and `DexClassLoader`, no Activity
// or window). A separate module so `:interpreter-runtime`, which is published and has an NDK build, gains no
// test surface. Never published.
plugins {
  alias(libs.plugins.android.library)
  // The probe composes here; the HotSwan compiler plugin is not applied (this module hosts reloads, it is
  // not their subject).
  alias(libs.plugins.kotlin.compose)
}

// AGP derives the test APK id as `<namespace>.test`; named once for the `adb pull` path below.
val androidTestAppId = "com.skydoves.compose.hotswan.testbench.android.test"

android {
  namespace = "com.skydoves.compose.hotswan.testbench.android"
  compileSdk = 36

  defaultConfig {
    // Same floor as `:interpreter-runtime`.
    minSdk = 26
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
  }

  kotlin {
    compilerOptions {
      jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
  }

  // The baked fixture corpus is packaged into the test APK. The cast to the new DSL is required under AGP
  // 9.2, where the script accessor's legacy `sourceSets` type makes `named(...)` throw a ClassCastException.
  (this as com.android.build.api.dsl.LibraryExtension).sourceSets.named("androidTest") {
    // A `File`, not a `Provider` (AGP 9 refuses providers here); the producing task is wired below.
    assets.srcDir(rootProject.file("testbench/build/parity-fixtures"))
  }

  // Instrumentation only.
  testOptions {
    unitTests {
      isIncludeAndroidResources = false
    }
  }
}

dependencies {
  // The same harness and oracles as the desktop leg. `kotlin-compiler-embeddable` is excluded: it cannot run
  // on ART and would bloat the test APK (fixtures are compiled on the host by `AndroidFixtureBaker`).
  androidTestImplementation(project(":testbench")) {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-compiler-embeddable")
  }
  androidTestImplementation(libs.compose.runtime)
  // Needed at compile time: the probe boots the shipped `HotSwanV2Server`.
  androidTestImplementation(project(":interpreter-runtime-core"))
  androidTestImplementation("junit:junit:4.13.2")
  androidTestImplementation("androidx.test:runner:1.7.0")
}

// Every task that reads the assets directory (asset merging, lint) must depend on the fixture bake, or Gradle
// 9 fails with an implicit-dependency error.
afterEvaluate {
  tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) || it.name.lowercase().contains("lint")
  }.configureEach {
    dependsOn(":testbench:bakeParityFixtures")
  }
}

// ── Pull the leg report ─────────────────────────────────────────────────────────────────────────────
// `connectedDebugAndroidTest` is not part of `check` (it needs a device); run it, then pull its report for
// `:testbench:parityMatrix`.
val pullParityLegReport by tasks.registering(Copy::class) {
  group = "verification"
  description = "Runs the Android parity leg on a connected device and collects its report."
  dependsOn("connectedDebugAndroidTest")
  // AGP has already pulled the test's additional output, the only channel that survives the test APK's
  // uninstall.
  from(layout.buildDirectory.dir("outputs/connected_android_test_additional_output/debugAndroidTest/connected")) {
    include("**/parity-leg.tsv")
    // Flatten: the device directory is not part of the leg's identity.
    eachFile { path = name }
    includeEmptyDirs = false
  }
  into(rootProject.file("testbench/build/parity/android"))
  doLast {
    val out = File(rootProject.file("testbench/build/parity/android"), "parity-leg.tsv")
    check(out.isFile) {
      "the Android leg ran but left no report at ${out.absolutePath}. A missing report is printed by " +
        "`ParityMatrixMain` as a column of `—`, which reads as `this leg is not wired up yet` — so this " +
        "fails loudly instead."
    }
    logger.lifecycle("[parity] android leg report -> ${out.absolutePath}")
  }
}
