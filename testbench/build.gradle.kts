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

// ── :testbench: the headless Compose composition host ─────────────────────────────────────────────
//
// Hosts reload fixtures in a headless composition (`Harness`). Separate from `:interpreter-compiler`'s tests because it
// must be compiled with the Compose plugin against the real runtime, which that test classpath must not contain.
plugins {
  alias(libs.plugins.kotlin.jvm)
  // The harness takes `@Composable` lambdas, so its own sources need Compose's lowering. Not the HotSwan plugin: the
  // host must never be a reload subject itself.
  alias(libs.plugins.kotlin.compose)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

// Not published, so the root build's `explicitApi()` + `apiCheck` guard does not apply.

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  // The same Compose runtime the fixture compiles resolve; `api` because harness signatures expose Compose types.
  api(libs.compose.runtime)

  // The runtime this host boots (`installInterpreterBaselineDesktop`, `HotSwanV2Server`).
  implementation(project(":interpreter-runtime-core"))

  testImplementation("junit:junit:4.13.2")
  // `DrivenRecomposerProbeTest` uses `runBlocking`/`launch`; declared explicitly rather than relied on transitively.
  testImplementation(libs.kotlinx.coroutines.core)
}

// No separate `composeTest` source set (unlike `:interpreter-runtime-core`, whose tests need Compose absent): Compose is
// this module's purpose. It reaches `:interpreter-compiler`'s tests only as a classpath property (`testbenchHarness`).

// ── The in-process fast path's compiler plugins, passed as classpath properties ───────────────────────
// A real K2 compile with both plugins in production order runs in this process. The plugins are passed as system
// properties (`pluginClasspaths`), not dependencies: on the runtime classpath, kotlinc's ServiceLoader scan would load
// the Compose plugin into every in-process compile, and `:interpreter-compiler` (compileOnly against the compiler) would
// link against whatever came first. The Compose runtime comes from `java.class.path`, so host and fixture share one copy.
val realComposeCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// The HotSwan compiler plugin under test, as a jar (it carries the `META-INF/services` registration).
val hotswanCompilerPlugin: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

// ── The shipped pusher ───────────────────────────────────────────────────────────────────────────────
// `:interpreter-compiler-gradle` is a Gradle plugin; on the test classpath it would drag `gradleApi()` (and a second
// Kotlin stdlib) into every fixture compile. It is loaded from this property into an isolated loader (`RealPusher`).
val hotswanPusher: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  realComposeCompilerPlugin(
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:${libs.versions.kotlin.asProvider().get()}",
  )
  hotswanCompilerPlugin(project(":interpreter-compiler"))
  hotswanPusher(project(":interpreter-compiler-gradle"))

  // In main scope because the watch loop runs from `main`; it shares no packages with the Compose runtime.
  implementation(libs.kotlin.compiler.embeddable)
}

// The fast path's three properties (`FastPathClasspaths`), added lazily to the tests and the `watch` task.
fun fastPathArgumentProvider(
  composePluginCp: FileCollection,
  hotswanPluginCp: FileCollection,
  dir: File,
): CommandLineArgumentProvider = object : CommandLineArgumentProvider {
  @get:org.gradle.api.tasks.Classpath val pluginCp: FileCollection = composePluginCp

  @get:org.gradle.api.tasks.Classpath val hotswanCp: FileCollection = hotswanPluginCp

  override fun asArguments(): Iterable<String> = listOf(
    "-Dhotswan.testbench.composePluginClasspath=${pluginCp.asPath}",
    "-Dhotswan.testbench.hotswanPluginClasspath=${hotswanCp.asPath}",
    "-Dhotswan.testbench.projectDir=${dir.absolutePath}",
  )
}

// The pusher classpath, for tests only: the watch loop never opens a socket.
fun pusherArgumentProvider(pusherCp: FileCollection): CommandLineArgumentProvider =
  object : CommandLineArgumentProvider {
    @get:org.gradle.api.tasks.Classpath val cp: FileCollection = pusherCp

    override fun asArguments(): Iterable<String> = listOf("-Dhotswan.testbench.pusherClasspath=${cp.asPath}")
  }

tasks.withType<Test>().configureEach {
  jvmArgumentProviders.add(
    fastPathArgumentProvider(realComposeCompilerPlugin, hotswanCompilerPlugin, projectDir),
  )
  jvmArgumentProviders.add(pusherArgumentProvider(hotswanPusher))
  // Passed as a property, so the dependency must be declared for the jar to be built.
  dependsOn(hotswanPusher)
}

// ── `./gradlew :testbench:watch`: the headless reload loop ─────────────────────────────────────────
// Keeps one composition alive, recompiles the `.kt` files under `testbench/fixtures` on save, installs the delta and
// prints the tree diff.
// Never up to date, since a long-lived watcher must always run.
val watch by tasks.registering(JavaExec::class) {
  group = "verification"
  description = "Headless hot-reload dev loop: watches testbench/fixtures and prints the tree diff per save. " +
    "Options: --args=\"MyRoot\" for a different root composable; " +
    "-Dhotswan.testbench.fixtures=<dir> to drive an UNTRACKED directory instead of the checked-in one " +
    "(the shipped fixtures are tracked and spotless-managed, so editing them dirties the working tree)."
  mainClass.set("com.skydoves.compose.hotswan.testbench.fastpath.WatchKt")
  classpath = sourceSets["main"].runtimeClasspath
  standardInput = System.`in`
  outputs.upToDateWhen { false }
  // Passed as properties, so the dependencies must be declared for the jars to be built.
  dependsOn(realComposeCompilerPlugin, hotswanCompilerPlugin)
  jvmArgumentProviders.add(
    fastPathArgumentProvider(realComposeCompilerPlugin, hotswanCompilerPlugin, projectDir),
  )
}

// ── The Android parity leg's build-time half ─────────────────────────────────────────────────────────
// A device cannot run kotlinc, so fixtures are compiled here with `InProcessCompiler` and dexed; `:testbench-android`
// packages them as androidTest assets.
fun androidSdkDir(): File? {
  val fromProps = rootProject.file("local.properties").takeIf { it.isFile }?.let { f ->
    f.readLines().firstOrNull { it.startsWith("sdk.dir=") }?.removePrefix("sdk.dir=")?.trim()
  }
  val raw = fromProps
    ?: System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: return null
  return File(raw).takeIf { it.isDirectory }
}

// The newest installed build-tools and platform: a developer-only task should not fail on a pinned version.
fun newestUnder(dir: File, leaf: String): File? = dir.listFiles()
  ?.filter { it.isDirectory }
  ?.sortedBy { it.name }
  ?.map { File(it, leaf) }
  ?.lastOrNull { it.exists() }

val parityFixturesDir: File = layout.buildDirectory.dir("parity-fixtures").get().asFile

val bakeParityFixtures by tasks.registering(JavaExec::class) {
  group = "verification"
  description = "Compiles + dexes the shape corpus for the Android parity leg (needs an Android SDK)."
  mainClass.set("com.skydoves.compose.hotswan.testbench.parity.AndroidFixtureBaker")
  classpath = sourceSets["main"].runtimeClasspath
  argumentProviders.add(CommandLineArgumentProvider { listOf(parityFixturesDir.absolutePath) })
  outputs.dir(parityFixturesDir)
  dependsOn(realComposeCompilerPlugin, hotswanCompilerPlugin, hotswanPusher)
  jvmArgumentProviders.add(
    fastPathArgumentProvider(realComposeCompilerPlugin, hotswanCompilerPlugin, projectDir),
  )
  // The baker also runs `ProductPhaseProbe` through the shipped pusher; without it every shape reads UNPROBED and the
  // Android leg can never report `WRONG`.
  jvmArgumentProviders.add(pusherArgumentProvider(hotswanPusher))
  doFirst {
    val sdk = androidSdkDir() ?: throw GradleException(
      "no Android SDK: set `sdk.dir` in local.properties or ANDROID_HOME. The Android parity leg " +
        "dexes its fixtures on the host, so it needs `build-tools/*/d8` and a platform android.jar.",
    )
    val d8 = newestUnder(File(sdk, "build-tools"), "d8")
      ?: throw GradleException("no `d8` under $sdk/build-tools")
    val jar = newestUnder(File(sdk, "platforms"), "android.jar")
      ?: throw GradleException("no `android.jar` under $sdk/platforms")
    systemProperty("hotswan.testbench.d8", d8.absolutePath)
    systemProperty("hotswan.testbench.androidJar", jar.absolutePath)
  }
}

// ── Collect the iOS leg's report from the separate `hotswan-ios` build ─────────────────────────────
// Run `cd hotswan-ios && ./gradlew :interpreter-testbed:macosArm64Test` first. A missing file is fine: the matrix shows
// an absent leg as a column of dashes.
val collectIosParityLegReport by tasks.registering(Copy::class) {
  group = "verification"
  description = "Copies the iOS leg's parity report out of the separate hotswan-ios build."
  from(rootProject.file("hotswan-ios/interpreter-testbed/build/parity")) { include("parity-leg.tsv") }
  into(layout.buildDirectory.dir("parity/ios"))
}

// ── The parity matrix generator: writes `build/parity-matrix.md`; a missing leg is a hole, never a pass ──────
val parityMatrix by tasks.registering(JavaExec::class) {
  group = "verification"
  description = "Merges the per-leg parity reports into build/parity-matrix.md."
  mainClass.set("com.skydoves.compose.hotswan.testbench.parity.ParityMatrixMain")
  classpath = sourceSets["main"].runtimeClasspath
  argumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        layout.buildDirectory.dir("parity").get().asFile.absolutePath,
        rootProject.file("build/parity-matrix.md").absolutePath,
      )
    },
  )
  outputs.upToDateWhen { false }
  dependsOn(collectIosParityLegReport)
  // Depends on the desktop leg's test so its report is never stale.
  dependsOn(tasks.named("test"))
}
