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
// :interpreter-compiler: the Kotlin compiler plugin of the interpreter track (FIR declaration phase and
// IR generation extension). The compiler plugin API is internal, so this compiles against
// kotlin-compiler-embeddable (compileOnly) and runs on the consumer's Kotlin compiler classpath.
plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

dependencies {
  compileOnly(libs.kotlin.compiler.embeddable)

  // Tests drive the IR generation extension in-process through the embeddable K2 compiler over small
  // sources and inspect the emitted `.class` bytes. Test scope only, never published.
  testImplementation(libs.kotlin.compiler.embeddable)
  testImplementation("junit:junit:4.13.2")

  // ConsumerFloorLinkageTest reads class files without loading them: loading would resolve against
  // the newer compiler already on the test classpath, which is what the test must look past.
  testImplementation(libs.asm.tree)
}

// ── The Kotlin 2.3.x consumer floor, as a resolvable artifact ──────────────────────────────────
// This module compiles against `kotlin-compiler-embeddable:<libs.versions.kotlin>` but is loaded into
// whatever kotlinc the consumer runs, including 2.3.x. An ordinary build never checks that, and the
// first symptom would be a NoSuchFieldError in a user's build. `ConsumerFloorLinkageTest` resolves
// every Kotlin compiler symbol these modules reference against the floor compiler.
val consumerFloorCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// The newest Kotlin a consumer may use, scanned the same way: a symbol Kotlin removed after the version this module
// compiles against fails there just as an older one fails on the floor.
val consumerCeilingCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// Two more lines a consumer may run, scanned the same way: 2.3.20, the oldest the README promises
// (`ConsumerKotlinFloor.MIN_LINKABLE_KOTLIN_VERSION`), and 2.4.0, the first of the 2.4.x it promises.
val consumerLinkableFloorCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val consumerFirst24Compiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// Every other module whose jar is loaded into a consumer's kotlinc (`-pre` ships on the same
// compiler-plugin classpath). Test scope only; there is no production edge between these modules.
val consumerFloorScanTargets: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  consumerFloorCompiler(
    "org.jetbrains.kotlin:kotlin-compiler-embeddable:" +
      libs.versions.kotlin.consumer.floor.get(),
  )
  consumerFloorCompiler(
    "org.jetbrains.kotlin:kotlin-stdlib:" + libs.versions.kotlin.consumer.floor.get(),
  )
  consumerCeilingCompiler(
    "org.jetbrains.kotlin:kotlin-compiler-embeddable:" +
      libs.versions.kotlin.consumer.ceiling.get(),
  )
  consumerCeilingCompiler(
    "org.jetbrains.kotlin:kotlin-stdlib:" + libs.versions.kotlin.consumer.ceiling.get(),
  )
  for ((configuration, version) in listOf(consumerLinkableFloorCompiler to "2.3.20", consumerFirst24Compiler to "2.4.0")) {
    configuration("org.jetbrains.kotlin:kotlin-compiler-embeddable:$version")
    configuration("org.jetbrains.kotlin:kotlin-stdlib:$version")
  }
  consumerFloorScanTargets(project(":interpreter-compiler-pre"))
}

tasks.named<Test>("test") {
  val floorJars = consumerFloorCompiler.incoming.files
  val ceilingJars = consumerCeilingCompiler.incoming.files
  val linkableFloorJars = consumerLinkableFloorCompiler.incoming.files
  val first24Jars = consumerFirst24Compiler.incoming.files
  val scanJars = consumerFloorScanTargets.incoming.files
  inputs.files(floorJars).withPropertyName("consumerFloorCompiler")
  inputs.files(ceilingJars).withPropertyName("consumerCeilingCompiler")
  inputs.files(linkableFloorJars).withPropertyName("consumerLinkableFloorCompiler")
  inputs.files(first24Jars).withPropertyName("consumerFirst24Compiler")
  inputs.files(scanJars).withPropertyName("consumerFloorScanTargets")
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        "-Dhotswan.floorCompilerJars=" + floorJars.files.joinToString(File.pathSeparator),
        "-Dhotswan.ceilingCompilerJars=" + ceilingJars.files.joinToString(File.pathSeparator),
        "-Dhotswan.linkableFloorCompilerJars=" + linkableFloorJars.files.joinToString(File.pathSeparator),
        "-Dhotswan.first24CompilerJars=" + first24Jars.files.joinToString(File.pathSeparator),
        "-Dhotswan.floorScanJars=" + scanJars.files.joinToString(File.pathSeparator),
      )
    },
  )
}

// ── Real Compose compiler plugin test harness (see `RealComposeK2Compiler`) ───────────────────────
// Fixtures compiled against hand-written stubs cannot see what Compose's own lowerings insert (notably
// `ComposerLambdaMemoization`, which rewrites a capturing lambda into `remember(caps) { <lambda> }`
// with the wrapped lambda's source offsets), so these tests load the real plugin.
//
// Both configurations are resolved by Gradle (versions stay catalog-pinned) and passed to the test JVM
// as system properties. They are not `testImplementation` on purpose: the Compose compiler plugin
// embeds its own relocated compiler classes, which would shadow `kotlin-compiler-embeddable` inside
// the in-process compiler.
val realComposeCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val realComposeRuntime: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// ── `:testbench`, the headless Compose harness, delivered the same way ───────────────────────────
// A fixture is source compiled at test time, so it reaches the harness class the same way it reaches
// `androidx.compose.runtime`: as a resolved classpath passed as a system property, read back by
// `RealComposeK2Compiler.testbenchJars()` and handed to both `compile(extraClasspath = ...)` and
// `classLoaderFor(extraClasspath = ...)`.
//
// Not `testImplementation`, for the reason above and because this module's tests must keep a
// Compose-free test classpath while `:testbench` has `api(compose-runtime)`.
//
// `isTransitive = false`: the fixture needs only the harness class, and `realComposeRuntime` already
// supplies Compose. Resolving transitively would put `:interpreter-runtime-core`, `:protocol` and asm
// on the fixture's compile classpath, which other tests' assertions depend on.
val testbenchHarness: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

// The same harness on the newest Kotlin a consumer may use (`RealComposeK2Compiler.compile(ceiling = true)`).
// That compiler cannot share the test JVM with the catalog one, so it runs in its own process over
// `consumerCeilingCompiler` (above), with the Compose plugin of the same version. Compose changes what it emits
// between Kotlin lines (2.5 builds a hoisted lambda in its getter, not in `<clinit>`), and only a real compile on
// that line shows it.
val ceilingComposeCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  realComposeCompilerPlugin(
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:${libs.versions.kotlin.asProvider().get()}",
  )
  realComposeRuntime(libs.compose.runtime)
  testbenchHarness(project(":testbench"))
  ceilingComposeCompilerPlugin(
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:" +
      libs.versions.kotlin.consumer.ceiling.get(),
  )
}

tasks.withType<Test>().configureEach {
  val composePluginCp: FileCollection = realComposeCompilerPlugin
  val composeRuntimeCp: FileCollection = realComposeRuntime
  val testbenchCp: FileCollection = testbenchHarness
  val ceilingComposePluginCp: FileCollection = ceilingComposeCompilerPlugin
  val ceilingVersion = libs.versions.kotlin.consumer.ceiling.get()
  inputs.property("ceilingKotlinVersion", ceilingVersion)
  jvmArgumentProviders.add(
    object : CommandLineArgumentProvider {
      @get:org.gradle.api.tasks.Classpath val pluginCp: FileCollection = composePluginCp

      @get:org.gradle.api.tasks.Classpath val runtimeCp: FileCollection = composeRuntimeCp

      @get:org.gradle.api.tasks.Classpath val benchCp: FileCollection = testbenchCp

      @get:org.gradle.api.tasks.Classpath val ceilingPluginCp: FileCollection = ceilingComposePluginCp

      override fun asArguments(): Iterable<String> = listOf(
        "-Dhotswan.test.composePluginClasspath=${pluginCp.asPath}",
        "-Dhotswan.test.composeRuntimeClasspath=${runtimeCp.asPath}",
        "-Dhotswan.test.testbenchClasspath=${benchCp.asPath}",
        "-Dhotswan.test.ceilingComposePluginClasspath=${ceilingPluginCp.asPath}",
        "-Dhotswan.test.ceilingKotlinVersion=$ceilingVersion",
      )
    },
  )
}

// ── The IDE-side literal-patch mirror, compiled into this module's tests ──────────────────────────
// `LiteralWrapTransformer` decides which constants become patchable; `LiteralPatchRules` (`:plugin`)
// restates that decision over text so the IDE never offers a key no wrapper backs. `:plugin` is an
// IntelliJ plugin and cannot be a dependency here, so `RealComposeLiteralWrapParityTest` compiles the
// mirror's single pure-stdlib source file into the test source set and diffs it against the keys the
// real compile emitted. Copying only that file keeps the IntelliJ-dependent analyzer package out.
val literalPatchMirrorRoot: Provider<Directory> =
  layout.buildDirectory.dir("generated/literal-patch-mirror")

val copyLiteralPatchRulesMirror by tasks.registering(Copy::class) {
  description = "Stages :plugin's LiteralPatchRules.kt for the literal-wrap parity oracle."
  from(
    rootProject.file(
      "plugin/src/main/kotlin/com/skydoves/compose/hotswan/analyzer/LiteralPatchRules.kt",
    ),
  )
  into(literalPatchMirrorRoot.map { it.dir("com/skydoves/compose/hotswan/analyzer") })
}

kotlin.sourceSets.named("test") { kotlin.srcDir(literalPatchMirrorRoot) }

tasks.named("compileTestKotlin") { dependsOn(copyLiteralPatchRulesMirror) }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}
