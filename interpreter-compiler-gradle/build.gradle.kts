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
  `java-gradle-plugin`
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

dependencies {
  // `compileOnly`, not `implementation`: at `implementation` this artifact lands in the published POM at
  // runtime scope, and through `kotlin-gradle-plugins-bom`'s constraints it can drag a consumer's whole
  // Kotlin toolchain up to this build's Kotlin version, breaking compiler plugins that do not support it.
  // HotSwan must never move a dimension the user did not ask to move. It is safe at runtime: the supertype
  // `KotlinCompilerPluginSupportPlugin` comes from this artifact, which is always present because the
  // consumer has applied the Kotlin plugin.
  compileOnly(libs.kotlin.gradle.plugin.api)
  // Tests need it on their classpath (they construct `KotlinPlatformType` and friends); a
  // `testImplementation` never reaches the published POM.
  testImplementation(libs.kotlin.gradle.plugin.api)
  // The JVM protocol module carries the op-stream reload wire encoder used by the iOS socket fast path
  // (`Protocol.encodeOpStreamReloadRequest` / `Messages.OpStreamReloadRequest` / `OpStreamCodec`).
  implementation(project(":protocol"))
  compileOnly(libs.agp.gradle)
  // The native-target DSL (`KotlinNativeTarget`, `binaries.framework { }`, `Framework`/`NativeBinary`,
  // `NativeBuildType`) lives in the full Kotlin Gradle plugin, not in `kotlin-gradle-plugin-api`.
  // `compileOnly` like `agp.gradle` above: the classes are referenced only inside the
  // `plugins.withId("org.jetbrains.kotlin.multiplatform")` guard, so the consumer's own Kotlin plugin
  // supplies them at runtime and they are never loaded for an Android-only consumer. The version follows the
  // catalog's `kotlin` version so it matches `kotlin-gradle-plugin-api`.
  compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.asProvider().get()}")
  // ASM for BytecodeExtractor (reads class names from the constant pool, renames Foo_INTERP to Foo) and
  // SuspendLambdaShimRewrite (replaces invokeSuspend/create/invoke bodies with Interpreter.dispatch). Both
  // share `gradle/asm/ClassFileAsmUtils.kt`.
  implementation(libs.asm)
  implementation(libs.asm.tree)
  implementation(libs.asm.commons)

  testImplementation("junit:junit:4.13.2")
}

// `HoistedLambdaBodyShapeTest` compiles a Compose file with the catalog Kotlin and with the newest Kotlin a consumer
// may use (`kotlin-consumer-ceiling`), each in its own process with its own Compose plugin, and checks
// `ClassFileAsmUtils.hoistedLambdaBodyMethods` against what the compiler really emitted. The body names come from
// the Compose plugin and changed in Kotlin 2.5; a missed body renders stale with no message.
val hoistedShapeCatalogCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val hoistedShapeCeilingCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val hoistedShapeCatalogCompose: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}
val hoistedShapeCeilingCompose: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}
val hoistedShapeComposeRuntime: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  val catalog = libs.versions.kotlin.asProvider().get()
  val ceiling = libs.versions.kotlin.consumer.ceiling.get()
  hoistedShapeCatalogCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:$catalog")
  hoistedShapeCatalogCompiler("org.jetbrains.kotlin:kotlin-stdlib:$catalog")
  hoistedShapeCeilingCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:$ceiling")
  hoistedShapeCeilingCompiler("org.jetbrains.kotlin:kotlin-stdlib:$ceiling")
  hoistedShapeCatalogCompose("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:$catalog")
  hoistedShapeCeilingCompose("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:$ceiling")
  hoistedShapeComposeRuntime(libs.compose.runtime)
}

gradlePlugin {
  plugins {
    create("hotSwanCompiler") {
      id = "com.github.skydoves.compose.hotswan.compiler"
      displayName = "Compose HotSwan Compiler Gradle Plugin"
      description = "Wires the Compose HotSwan compiler plugins into Kotlin compilation"
      implementationClass =
        "com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin"
    }
  }
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}

// Generates a VERSION constant from the root `VERSION_NAME` so the compiler-plugin classpath and
// interpreter-runtime coordinates this plugin requests at apply time always match the version it was
// published at.
val generateBuildConfig by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/source/buildconfig/main/kotlin")
  val versionName = project.property("VERSION_NAME") as String
  // `versionName` is an input so a VERSION_NAME bump re-runs the task. Without it an incremental build after a
  // version change would ship a stale `HotswanBuildConfig.VERSION` and request the old artifacts at apply time.
  inputs.property("versionName", versionName)
  // The newest Kotlin verified with HotSwan, for `ConsumerKotlinFloor`'s newer-than-verified notice.
  val newestVerifiedKotlin = libs.versions.kotlin.consumer.ceiling.get()
  inputs.property("newestVerifiedKotlin", newestVerifiedKotlin)
  outputs.dir(outputDir)
  doLast {
    val dir = outputDir.get().asFile
      .resolve("com/skydoves/compose/hotswan/interpreter/compiler/gradle")
    dir.mkdirs()
    dir.resolve("HotswanBuildConfig.kt").writeText(
      """
      |package com.skydoves.compose.hotswan.interpreter.compiler.gradle
      |
      |internal object HotswanBuildConfig {
      |  const val VERSION: String = "$versionName"
      |  const val NEWEST_VERIFIED_KOTLIN: String = "$newestVerifiedKotlin"
      |}
      """.trimMargin(),
    )
  }
}

sourceSets {
  main {
    kotlin.srcDir(generateBuildConfig.map { it.outputs.files.singleFile })
  }
}

// Some tests read files Gradle cannot infer as inputs (the `hotswan-ios` build's Kotlin line, this build's
// version, the release workflow, and runtime sources). They are declared below; otherwise the test task stays
// UP-TO-DATE after one of them changes and the tests silently stop checking anything.
tasks.named<Test>("test") {
  val hoistedShape = mapOf(
    "catalogCompiler" to hoistedShapeCatalogCompiler,
    "ceilingCompiler" to hoistedShapeCeilingCompiler,
    "catalogCompose" to hoistedShapeCatalogCompose,
    "ceilingCompose" to hoistedShapeCeilingCompose,
    "composeRuntime" to hoistedShapeComposeRuntime,
  )
  hoistedShape.forEach { (name, files) -> inputs.files(files).withPropertyName("hoistedShape.$name") }
  val ceilingVersion = libs.versions.kotlin.consumer.ceiling.get()
  inputs.property("hoistedShape.ceilingVersion", ceilingVersion)
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      hoistedShape.map { (name, files) -> "-Dhotswan.test.hoistedShape.$name=${files.asPath}" } +
        "-Dhotswan.test.hoistedShape.ceilingVersion=$ceilingVersion"
    },
  )

  // Start each run with an empty worker temp dir: ProjectBuilder tests without `withProjectDir` leave a
  // `gradle<N>projectDir` behind, and the accumulated directories slow down every tree walk (e.g. spotless).
  val workerTemp = temporaryDir.resolve("work")
  doFirst { workerTemp.deleteRecursively() }

  // `TriggerTruthTest` reads its scenarios and expected statuses from this table at run time.
  inputs.file(rootProject.layout.projectDirectory.file("testdata/trigger-scenarios.tsv"))
    .withPropertyName("triggerScenarioTable")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  // `PropagationTargetShapeTest` replays this table, shared with the settings plugin's tests.
  inputs.file(rootProject.layout.projectDirectory.file("testdata/compose-library-shapes.txt"))
    .withPropertyName("composeLibraryShapes")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  inputs.files(
    rootProject.layout.projectDirectory.file("hotswan-ios/gradle.properties"),
    rootProject.layout.projectDirectory.file("gradle.properties"),
    rootProject.layout.projectDirectory.file(".github/workflows/publish.yml"),
    // `ConsumerKotlinFloorTest` checks the baked-in newest verified Kotlin against the catalog.
    rootProject.layout.projectDirectory.file("gradle/libs.versions.toml"),
  ).withPropertyName("iosRuntimeMatrixLockstepSources")
    .withPathSensitivity(PathSensitivity.RELATIVE)

  // Runtime sources tests open by path: `IosDeliveryAckTest` pins the container's ack name and the port
  // file's `image=` prefix; `IosReloadHealthPollTest` pins that the save loop publishes the unsaveable-state
  // level.
  inputs.files(
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadableRoot.kt",
    ),
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeliveryVerdict.kt",
    ),
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadServer.kt",
    ),
    // `IosDeviceProbeTest` pins the KN server's loopback-only bind, which the device probe's "a reply proves
    // the connection arrived on 127.0.0.1" reasoning depends on.
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/interpreter-runtime-native/src/appleMain/kotlin/com/skydoves/compose/hotswan/" +
        "reload/HotSwanIosSocketServer.kt",
    ),
  ).withPropertyName("iosRuntimeSourcesPinnedByTests")
    .withPathSensitivity(PathSensitivity.RELATIVE)
}
