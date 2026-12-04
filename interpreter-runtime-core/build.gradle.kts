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

// The platform-neutral interpreter core, shared by `:interpreter-runtime` (the Android AAR shell)
// and the desktop shell, so the same interpreter runs on ART and on Compose Desktop's JVM.
//
// Pure `kotlin("jvm")` with no `android.*` compile references. Compose is reached by reflection,
// except for the snapshot invalidation seams (`SnapshotLiteralInvalidationSignal`,
// `SnapshotCodeInvalidationSignal`), which name a few Compose types against a `compileOnly`
// dependency and are created inside `runCatching`, so a process without Compose still starts.
plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    // Symbols that are public only for the platform shells are marked @InternalHotSwanApi; opting
    // the whole module in keeps its own use silent while outside consumers are warned. The desktop
    // bootstrap also uses the @HotSwanV2PoCApi marker.
    optIn.add("com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi")
    optIn.add("com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2PoCApi")
  }
}

// The only Java sources are the two package-private continuation bridges, so `javadoc` would abort
// with "No public or protected classes found to document". The published API docs come from Dokka,
// so this task must not fail the build.
tasks.withType<Javadoc>().configureEach {
  isFailOnError = false
  (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
}

dependencies {
  // ASM runs unmodified on both ART and HotSpot. `asm-tree` is `api` because `InterpretedClass`
  // exposes `ClassNode`/`MethodNode` in its public signature.
  api(libs.asm.tree)
  implementation(libs.asm)

  // Reload wire format; HotSwanV2Server reads and writes it.
  api(project(":protocol"))

  // `compileOnly`, like `:interpreter-runtime`: only the snapshot invalidation seams name Compose
  // types, and the app always brings its own Compose, so nothing is added to the published POM.
  // `isTransitive = false` keeps kotlinx-coroutines, androidx.collection and the annotation
  // artifacts off the compile classpath, so a stray `import kotlinx.coroutines.…` is a compile
  // error here rather than a runtime NoClassDefFoundError in an app.
  compileOnly(libs.compose.runtime) { isTransitive = false }

  testImplementation("junit:junit:4.13.2")
  testImplementation(libs.asm.commons)
}

// ── `composeTest`: the suite that runs with a real androidx.compose.runtime ────────────────────
//
// The snapshot invalidation seams can only be tested against Compose's own read tracking, so those
// tests need Compose on their runtime classpath. It cannot go on the default `test` classpath: some
// tests there (`OwnInvalidationFailureTest`, `LiteralPatchHonestyTest`) depend on
// `RecomposerInvalidator.invalidateAllPreservingState` failing because the Recomposer is absent,
// which is how they exercise "our own invalidation threw". `RecomposerInvalidator` also caches its
// Compose reflection per process, so a per-test classloader would leak; a separate source set is the
// isolation that holds. Run both suites (`check` depends on this one).
val composeTest: SourceSet by sourceSets.creating {
  compileClasspath += sourceSets["main"].output + sourceSets["test"].output
  runtimeClasspath += sourceSets["main"].output + sourceSets["test"].output
}

configurations["composeTestImplementation"].extendsFrom(configurations["testImplementation"])

// Let this source set see `internal` declarations in `main` and `test` (Gradle sets this up only
// for `test`), so the seams can stay `internal`.
kotlin.target.compilations.named("composeTest") {
  associateWith(kotlin.target.compilations.getByName("main"))
  associateWith(kotlin.target.compilations.getByName("test"))
}

dependencies {
  "composeTestImplementation"(libs.compose.runtime)
}

val composeTestTask = tasks.register<Test>("composeTest") {
  description = "Runs the literal-invalidation seam tests against a real androidx.compose.runtime."
  group = "verification"
  testClassesDirs = composeTest.output.classesDirs
  classpath = composeTest.runtimeClasspath
  useJUnit()
}

tasks.named("check") { dependsOn(composeTestTask) }
