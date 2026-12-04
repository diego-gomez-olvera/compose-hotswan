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
// :interpreter-compiler-pre: the IR compiler plugin that runs before Compose's IR lowering. Among its passes,
// `CallSiteKeyInjector` wraps `@Composable` call sites in `key(stableKey) { ... }` so Compose lowers them to movable
// groups whose identity survives body edits (a handle for `invalidateGroupsWithKey`, now that `@FunctionKeyMeta` is no
// longer emitted on every composable). It is a separate plugin from :interpreter-compiler because its extension must
// run before Compose's. Compile-only against `kotlin-compiler-embeddable`; consumers receive it through
// `compilerPlugin(...)` (`InterpreterCompilerGradlePlugin.applyToCompilation`).
plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

dependencies {
  compileOnly(libs.kotlin.compiler.embeddable)

  // Tests drive the real plugin through an in-process K2 compile, so the compiler must be on the test runtime
  // classpath (it is `compileOnly` for publishing).
  testImplementation(libs.kotlin.compiler.embeddable)
  // Compose symbols come from the hand-written `composestubs` test sources (package `androidx.compose.runtime`).
  // Do not add the real compose.runtime here: with both present the fixtures bind to the other declarations and the
  // OpStream* tests stop emitting manifests. `RealComposePreK2Compiler` loads the real runtime separately (below).
  testImplementation("junit:junit:4.13.2")
  // `Kotlin23xConsumerAbiTest` reads the shipped plugin bytecode and re-derives every compiler-API member it uses.
  testImplementation(libs.asm)
  testImplementation(libs.asm.tree)
}

// ── Kotlin 2.3.x consumer ABI gate (see `Kotlin23xConsumerAbiTest`) ───────────────────────────────
// Built against 2.4.21 but loaded by 2.3.x consumers' compilers, so every `org.jetbrains.kotlin` member the plugin
// classes reference must resolve in a real 2.3.21 jar with a matching descriptor. Members that moved (such as
// `ExtensionStorage.registerExtension`) are reached reflectively, which this scan cannot see by design.
val kotlin23xCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  kotlin23xCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.3.21")
}

// ── Real Compose plugin test harness (see `RealComposePreK2Compiler`) ─────────────────────────────
// For shapes the stubs cannot express, such as a compiler-synthesized `ComposableFunction0` whose `invoke` is
// `@Composable` (a FIR type kind from `ComposableFunctionTypeKindExtension`).
val realComposeCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val realComposeRuntime: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// The Compose plugin of the newest Kotlin a consumer may use, for `ComposeStrongSkippingCeilingTest`.
val ceilingComposeCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

dependencies {
  realComposeCompilerPlugin(
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:${libs.versions.kotlin.asProvider().get()}",
  )
  realComposeRuntime(libs.compose.runtime)
  ceilingComposeCompilerPlugin(
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:" +
      libs.versions.kotlin.consumer.ceiling.get(),
  )
}

// The other shipped compiler plugin, scanned by the same ABI gate. Non-transitive: only HotSwan's own bytecode.
val abiScanTargets: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

dependencies {
  abiScanTargets(project(":interpreter-compiler"))
}

/** Scratch roots this module's tests write to; `TestScratchRootsTest` keeps the list in sync with the test sources. */
val testScratchRoots = listOf(
  "addressable-subject-class",
  "entry-shape-test",
  "entry-wrap-test",
  "memo-slot-model",
  "op-stream-manifest-test",
  "op-stream-producer-cfn-test",
  "op-stream-producer-generic-test",
  "op-stream-producer-reorder-test",
  "op-stream-producer-scoped-test",
  "op-stream-producer-test",
  "op-stream-receiver-frame-test",
  "producer-diagnosis-parity",
  "promoter-test",
  "slot-shape-oracle",
  "typed-saveable-test",
)

tasks.withType<Test>().configureEach {
  // Start every run with empty scratch roots. Nothing else removes them, and spotless walks every file left there.
  val scratch = testScratchRoots.map { layout.buildDirectory.dir(it).get().asFile }
  doFirst { scratch.forEach { it.deleteRecursively() } }
  val composePluginCp: FileCollection = realComposeCompilerPlugin
  val composeRuntimeCp: FileCollection = realComposeRuntime
  val ceilingComposePluginCp: FileCollection = ceilingComposeCompilerPlugin
  val kotlin23xCp: FileCollection = kotlin23xCompiler
  // Both shipped plugin artifacts: this module's own classes and :interpreter-compiler's jar.
  val abiScanCp: FileCollection = files(sourceSets["main"].output.classesDirs) + abiScanTargets
  jvmArgumentProviders.add(
    object : CommandLineArgumentProvider {
      @get:org.gradle.api.tasks.Classpath val pluginCp: FileCollection = composePluginCp

      @get:org.gradle.api.tasks.Classpath val runtimeCp: FileCollection = composeRuntimeCp

      @get:org.gradle.api.tasks.Classpath val ceilingPluginCp: FileCollection = ceilingComposePluginCp

      @get:org.gradle.api.tasks.Classpath val kotlin23xJars: FileCollection = kotlin23xCp

      @get:org.gradle.api.tasks.Classpath val abiScanJars: FileCollection = abiScanCp

      override fun asArguments(): Iterable<String> = listOf(
        "-Dhotswan.test.composePluginClasspath=${pluginCp.asPath}",
        "-Dhotswan.test.composeRuntimeClasspath=${runtimeCp.asPath}",
        "-Dhotswan.test.ceilingComposePluginClasspath=${ceilingPluginCp.asPath}",
        "-Dhotswan.test.kotlin23xCompiler=${kotlin23xJars.asPath}",
        "-Dhotswan.test.abiScanTargets=${abiScanJars.asPath}",
      )
    },
  )}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}
