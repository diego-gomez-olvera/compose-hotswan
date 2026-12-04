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
plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.nexus.plugin)
  // Needed for `currentComposer` and `setContent { }` in HotSwanRoot.
  alias(libs.plugins.kotlin.compose)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

// Short git SHA compiled into libhotswan_interp.so so the Kotlin and native halves can be matched; "dev" when
// git is unavailable.
fun gitShortHashOrDev(): String =
  try {
    val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
      .directory(rootDir)
      .redirectErrorStream(true)
      .start()
    val out = process.inputStream.bufferedReader().readText().trim()
    process.waitFor()
    if (process.exitValue() == 0 && out.isNotEmpty()) out else "dev"
  } catch (_: Exception) {
    "dev"
  }

android {
  namespace = "com.skydoves.compose.hotswan.interpreter.runtime"
  // Required transitively by activity-compose 1.12.4.
  compileSdk = 36

  defaultConfig {
    // minSdk 26: invokedynamic and MethodHandle are stable on ART from API 26.
    minSdk = 26
    // Keeps stub classes the interpreter looks up by name from being obfuscated in consumer apps.
    consumerProguardFiles("consumer-rules.pro")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlin {
    compilerOptions {
      jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
      // This shell uses the core's @InternalHotSwanApi symbols.
      optIn.add("com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi")
    }
  }

  buildFeatures {
    compose = true
  }

  // Mockable android.jar returns defaults instead of throwing, so the little `android.util.Log` reachable
  // from these sources does not break unit tests.
  testOptions {
    unitTests {
      isIncludeAndroidResources = false
      isReturnDefaultValues = true
    }
  }

  // Native interpreter (jni/<abi>/libhotswan_interp.so), loaded only with `-Dhotswan.native=shadow`.
  // 32-bit x86 is not built.
  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }
  defaultConfig {
    externalNativeBuild {
      cmake {
        cppFlags += listOf("-std=c++17", "-fvisibility=hidden")
        arguments += "-DHOTSWAN_BUILD_HASH=${"\""}${gitShortHashOrDev()}${"\""}"
        abiFilters += listOf("arm64-v8a", "x86_64", "armeabi-v7a")
      }
    }
    ndk {
      abiFilters += listOf("arm64-v8a", "x86_64", "armeabi-v7a")
    }
  }
  packaging {
    jniLibs {
      // Identical content per build if a consumer also packages it.
      pickFirsts.add("**/libhotswan_interp.so")
    }
  }

  // No fixtures are packaged: this AAR can reach release builds through KMP libraries, and only
  // `setContentInterpreted` reads them (callers supply their own `assets/hotswan-v2-fixtures/`).
}

// Fail the build if this module's own build types enable minify: it would obfuscate class names that
// Interpreter.dispatch looks up by string (consumer-rules.pro keeps only the self-bootstrap entry point).
// `afterEvaluate`, because a lazy `configureEach` would not check build types outside the task graph.
afterEvaluate {
  android.buildTypes.forEach { bt ->
    if (bt.isMinifyEnabled) {
      throw GradleException(
        ":interpreter-runtime buildType '${bt.name}' has isMinifyEnabled=true. " +
          "Minify would obfuscate the class names Interpreter.dispatch looks up by string, and " +
          "consumer-rules.pro keeps only the self-bootstrap entry point. Disable minify for this module.",
      )
    }
  }
}

dependencies {
  // ASM bytecode parser (runs unmodified on ART); `implementation` keeps ASM out of the public ABI.
  implementation(libs.asm)
  implementation(libs.asm.tree)

  // Wire protocol for HotSwanV2Server.
  implementation(project(":protocol"))

  // The portable interpreter core; this AAR is the Android shell on top. `api` so consumers see its public
  // types (Interpreter, InterpreterDispatcher, …).
  api(project(":interpreter-runtime-core"))

  // compileOnly: an `implementation` dependency would upgrade the app's Compose / activity versions through
  // conflict resolution. Every Compose app already provides them.
  compileOnly(libs.compose.runtime)
  compileOnly(libs.androidx.activity.compose)

  // androidx.startup runs HotSwanV2Initializer, so apps need no `Application.onCreate` change.
  implementation(libs.androidx.startup.runtime)

  // JUnit 4 opcode tests; `asm-commons` provides CheckClassAdapter to verify synthetic test bytecode.
  testImplementation("junit:junit:4.13.2")
  testImplementation(libs.asm.commons)
  // The Compose compiler plugin also runs on tests and needs compose-runtime on the test classpath.
  testImplementation(libs.compose.runtime)
}
