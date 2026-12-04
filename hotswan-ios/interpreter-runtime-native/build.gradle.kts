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
// interpreter-runtime-native: the pure-transport half of the iOS (Kotlin/Native) hot-reload runtime: the
// reload socket server, wire codecs, handlers and the `OpStream` data type. It has no Compose, interpreter
// or registry dependency (the `install` step is injected by the consumer), so it is plain Kotlin plus
// `platform.posix` and needs neither the Compose plugin nor the `interpreter-compiler` plugin. The
// compiler-coupled registry, interpreter and EXIT dispatch live in `:interpreter-runtime-compose`. The iOS
// counterpart of the JVM `interpreter-runtime-core`.
plugins {
    kotlin("multiplatform")
    id("com.vanniktech.maven.publish")
}

kotlin {
    // macosArm64 is the fast headless test target; iosSimulatorArm64 and iosArm64 are the simulator and
    // device targets the shipping `hotswan-ios` runtime depends on.
    macosArm64()
    iosSimulatorArm64()
    iosArm64()

    sourceSets {
        // `:macosArm64Test` runs the codec's golden-byte test headlessly: it decodes the same byte vector the
        // JVM `:protocol` suite encodes, proving both ends agree byte for byte.
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
