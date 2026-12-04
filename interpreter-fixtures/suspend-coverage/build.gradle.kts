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
// Suspend-shim coverage fixture (see SuspendShapes.kt). With `dispatchRewriteEnabled=true` the coroutine-impl
// bodies are rewritten to `Interpreter.dispatch(...)` and `verify<V>SuspendShimRewrite` (wired into `check`)
// asserts the shim shape. Never published or consumed; a build-time gate fixture only.
//
plugins {
  alias(libs.plugins.android.library)
  // Required by the compiler plugin's BuildPipelineGuard, though this module has no @Composable code.
  alias(libs.plugins.kotlin.compose)
  // No version: settings.gradle.kts binds it to VERSION_NAME, so the gate checks this build's plugin.
  id("com.github.skydoves.compose.hotswan.compiler")
}

android {
  namespace = "com.skydoves.compose.hotswan.interpreter.fixtures.suspendcoverage"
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

hotSwanCompiler {
  dispatchRewriteEnabled.set(true)
}

dependencies {
  implementation(libs.compose.runtime)
  // Makes the emitted `Interpreter.dispatch` target resolvable.
  implementation(project(":interpreter-runtime"))
  // No kotlinx-coroutines: only stdlib coroutine primitives, so the subclasses are exactly what K2 emits.
}
