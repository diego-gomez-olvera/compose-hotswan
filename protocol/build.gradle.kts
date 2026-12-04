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
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

dependencies {
  implementation(libs.kotlinx.serialization.json)
  // Used by `ClassCodeDigest`. A real dependency, not `compileOnly`: the Android runtime ships this module, and R8
  // fails an app's build on a referenced class it cannot find.
  implementation(libs.asm)

  testImplementation("junit:junit:4.13.2")
}

val generateVersion by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/source/version/main/kotlin")
  val versionName = project.property("VERSION_NAME") as String
  // Track VERSION_NAME as an input. Otherwise the task is up to date against `outputs.dir` alone,
  // `Version.kt` keeps the version of the first build, and that stale value ships in the runtime
  // artifacts and causes false version-mismatch warnings.
  inputs.property("versionName", versionName)
  outputs.dir(outputDir)
  doLast {
    val dir = outputDir.get().asFile.resolve("com/skydoves/compose/hotswan/protocol")
    dir.mkdirs()
    dir.resolve("Version.kt").writeText(
      """
      |package com.skydoves.compose.hotswan.protocol
      |
      |public object Version {
      |  public const val LIBRARY_VERSION: String = "$versionName"
      |}
      """.trimMargin(),
    )
  }
}

sourceSets {
  main {
    kotlin.srcDir(generateVersion.map { it.outputs.files.singleFile })
  }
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
