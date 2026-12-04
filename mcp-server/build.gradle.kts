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
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.shadow)
  application
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

application {
  mainClass.set("com.skydoves.compose.hotswan.mcp.MainKt")
}

dependencies {
  implementation("io.modelcontextprotocol:kotlin-sdk:0.9.0")
  implementation("org.slf4j:slf4j-nop:2.0.16")
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)

  // Tests use plain JUnit 4, the repository convention (`:plugin` / `:protocol`).
  testImplementation("junit:junit:4.13.2")
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
  archiveBaseName.set("hotswan-mcp-server")
  archiveClassifier.set("")
  mergeServiceFiles()
  // Shadow 9 does not dedupe identical entries coming from several dependency jars, and duplicate zip
  // entries make JetBrains Marketplace reject the archive.
  duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
