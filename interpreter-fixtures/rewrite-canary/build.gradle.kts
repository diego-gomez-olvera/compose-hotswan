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
//
// Verification fixture for the dispatch rewrite. Applies the compiler plugin to a tiny Android library with
// a non-@Composable function and @Composable functions, so `javap -c` can inspect the rewritten bytecode
// (see Canary.kt and CanaryHolder.kt for what each declaration should produce).
//
// Never published and never an interpreter-runtime dependency; a build-time artifact only.
//
plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.compose)
  // No version on purpose: settings.gradle.kts binds this id to VERSION_NAME, so the gate verifies the
  // plugin this build produced. A hardcoded release would resolve from Maven Central and the gate could
  // never fail.
  id("com.github.skydoves.compose.hotswan.compiler")
}

android {
  namespace = "com.skydoves.compose.hotswan.interpreter.fixtures.canary"
  compileSdk = 36

  defaultConfig {
    minSdk = 26
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
  }
}

// The canary opts in to the in-place dispatch rewrite, which is off by default (see
// InterpreterExtension.dispatchRewriteEnabled), because its purpose is checking the rewritten bytecode with
// `javap -c`. `greet()` is never invoked at runtime, so the "class not registered" failure cannot occur.
hotSwanCompiler {
  dispatchRewriteEnabled.set(true)
}

dependencies {
  implementation(libs.compose.runtime)
  // Provides the `Interpreter.dispatch` symbol the IR rewrite emits as its INVOKESTATIC target. The Gradle
  // plugin's `applyToCompilation` adds the compiler plugin to kotlinCompilerPluginClasspath; this only makes
  // the runtime symbol resolvable during IR symbol lookup.
  implementation(project(":interpreter-runtime"))
}
