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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.KmpGraphVerdict
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.kmpTaskGraphVerdict
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.onlyDebugWorkRequested
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **What a build was asked for decides whether an Android KMP library is instrumented**
 * ([InterpreterCompilerGradlePlugin.onlyDebugWorkRequested]).
 *
 * An AGP-KMP android library compiles one `main` for every consumer variant, so the classes a debug build
 * instruments are the ones a release build ships, and an instrumented release crashes at launch. The
 * library is instrumented only when every requested task is debug work; every row below is a task list a
 * developer, an IDE or a script in this repo actually sends.
 */
class OnlyDebugWorkRequestedTest {

  private fun row(expected: Boolean, vararg tasks: String) =
    assertEquals("requested ${tasks.toList()}", expected, onlyDebugWorkRequested(tasks.toList()))

  @Test
  fun `debug work only`() {
    row(true, "assembleDebug")
    row(true, ":app:androidApp:assembleDebug")
    row(true, ":app:installDemoDebug")
    row(true, ":app:compileDebugKotlin")
    row(true, ":app:testDebugUnitTest")
    row(true, ":app:connectedDebugAndroidTest")
    row(true, ":app:androidApp:hotReloadDebug")
    // The IDE's reload of an Android KMP library itself, whose only compilation is `main`.
    row(true, ":app:shared:hotReloadMain")
    row(true, ":shared:hotswanReloadJvmMain")
    row(true, ":app:assembleDebug", ":app:installDebug")
    // A task option is not a task, and neither is the value a value-taking option consumes (an IDE gutter run).
    row(true, ":app:hotReloadDebug", "--rerun")
    row(true, ":app:testDebugUnitTest", "--tests", "com.example.FooTest")
    row(true, ":app:testDebugUnitTest", "--tests=com.example.FooTest")
    // A task that builds nothing does not count: `clean assembleDebug` is a common loop.
    row(true, "clean", ":app:androidApp:installDebug")
    // HotSwan's own tasks exist only for an instrumented compilation (the sibling-shape gate runs these).
    row(true, ":app:shared:verifyMainComposableSiblingShape")
    row(true, ":app:shared:extractMainInterpClasses")
    row(true, ":app:shared:rewriteMainSuspendLambdaShims", ":app:shared:packageAndroidMainInterpAssets")
    // Only tasks that build nothing: nothing is packaged, and the sibling-shape gate enumerates with `tasks --all`.
    row(true, "tasks", "--all")
    // A dependency report of a debug classpath shows the debug build.
    row(true, ":app:dependencies", "--configuration", "debugRuntimeClasspath")
    // A flavor whose name contains a `Release` word: the build type is the variant name's last word, so an
    // IDE Run of `preReleaseDebug` is debug work (and its reload instruments the same libraries).
    row(true, ":app:installPreReleaseDebug")
    row(true, ":app:assembleReleaseCandidateDebug")
    row(true, ":app:testPreReleaseDebugUnitTest")
  }

  @Test
  fun `a dependency report shows a release classpath without HotSwan`() {
    // How a user checks a release: it must answer about the release build, so the library compiles plain.
    row(false, ":app:dependencies", "--configuration", "releaseRuntimeClasspath")
    row(false, ":app:dependencyInsight", "--configuration=demoReleaseRuntimeClasspath", "--dependency", "hotswan")
    // Every configuration at once includes release.
    row(false, ":app:dependencies")
    row(false, ":app:androidDependencies")
  }

  @Test
  fun `anything that may produce or publish a non-debug artifact`() {
    row(false, "assembleRelease")
    row(false, ":app:bundleRelease")
    row(false, ":app:assembleDemoRelease")
    row(false, "assemble")
    row(false, "build")
    row(false, ":shared:publishToMavenLocal")
    row(false, ":app:assembleBenchmark")
    row(false, ":app:assembleDebug", ":app:assembleRelease")
    row(false, ":app:hotReloadDebug", ":app:assembleRelease")
    // A flavor whose name contains a `Debug` word is still a release; reading it as debug work would ship
    // the crash.
    row(false, ":app:assembleNoDebugRelease")
    row(false, ":app:bundleDebugToolsRelease")
    // The only AGP 9.4.1 tasks with a `Debug` word after the build type (from `tasks --all`): suffixes.
    row(false, ":app:stripReleaseDebugSymbols")
    row(false, ":app:extractReleaseNativeDebugMetadata")
    row(false, ":app:mergeReleaseNativeDebugMetadata")
  }

  @Test
  fun `anything it cannot read compiles plain`() {
    // No task at all: an IDE sync, a bare `./gradlew`.
    row(false)
    // An abbreviation Gradle expands to assembleDebug; a wrong `false` costs a reported plain debug app, a
    // wrong `true` would package a crashing release, which the task graph then refuses.
    row(false, "aD")
    row(false, ":app:shared:compileAndroidMain")
    // `Debug` must be a word of the name, not the start of a longer one.
    row(false, "attachDebugger")
    // An option value HotSwan does not know to skip reads as a task, and is not debug work.
    row(false, ":app:testDebugUnitTest", "--unknown-option", "value")
  }

  private fun verdict(
    debuggable: Boolean,
    scheduled: Set<String>,
    instrumented: List<String> = emptyList(),
    plain: List<String> = emptyList(),
    appPath: String = ":app",
    variant: String = if (debuggable) "debug" else "release",
  ) = kmpTaskGraphVerdict(appPath, variant, debuggable, scheduled, instrumented, plain, listOf("requested"))

  @Test
  fun `the task graph refuses a release packaged with instrumented libraries`() {
    val refused = verdict(false, setOf(":app:packageRelease"), instrumented = listOf(":shared"))
    assertTrue(refused is KmpGraphVerdict.Refuse)
    val message = (refused as KmpGraphVerdict.Refuse).message
    assertTrue(message, message.contains("refusing to package `release`") && message.contains("Run :app:packageRelease in its own build"))
    // Every way AGP produces the variant goes through one of these.
    for (task in listOf(":app:packageReleaseBundle", ":app:bundleRelease", ":app:installRelease")) {
      assertTrue(task, verdict(false, setOf(task), instrumented = listOf(":shared")) is KmpGraphVerdict.Refuse)
    }
    // An app that is the root project: its tasks are `:packageRelease`, not `::packageRelease`.
    assertTrue(verdict(false, setOf(":packageRelease"), instrumented = listOf(":shared"), appPath = ":") is KmpGraphVerdict.Refuse)
    // A non-debuggable variant whose name says Debug keeps reading as debug work: the remedy names the way out.
    val misnamed = verdict(false, setOf(":app:packageMinifiedDebug"), instrumented = listOf(":shared"), variant = "minifiedDebug")
    assertTrue((misnamed as KmpGraphVerdict.Refuse).message, misnamed.message.contains("-Photswan.dispatchRewriteEnabled=false"))
  }

  @Test
  fun `the task graph refuses a reload that cannot reach a plain library and reports a plain debug app`() {
    val reload = verdict(true, setOf(":app:hotReloadDebug", ":app:packageDebug"), plain = listOf(":shared"))
    assertTrue((reload as KmpGraphVerdict.Refuse).message, reload.message.contains("refusing :app:hotReloadDebug"))
    val packaged = verdict(true, setOf(":app:installDebug"), plain = listOf(":shared"))
    assertTrue((packaged as KmpGraphVerdict.Warn).message, packaged.message.contains("`:app:installDebug`"))
    // A debuggable variant not named Debug: installing it alone would read the same way, so say what does work.
    val staging = verdict(true, setOf(":app:installStaging"), plain = listOf(":shared"), variant = "staging")
    assertTrue((staging as KmpGraphVerdict.Warn).message, staging.message.contains("`installDebug`") && !staging.message.contains("installStaging`"))
    // A flavor with a `Release` word: its own install reads as debug work, so it is the remedy.
    val preRelease = verdict(true, setOf(":app:installPreReleaseDebug"), plain = listOf(":shared"), variant = "preReleaseDebug")
    assertTrue((preRelease as KmpGraphVerdict.Warn).message, preRelease.message.contains("`:app:installPreReleaseDebug`"))
  }

  @Test
  fun `the task graph passes everything else`() {
    assertSame(KmpGraphVerdict.Pass, verdict(false, setOf(":app:packageRelease")))
    assertSame(KmpGraphVerdict.Pass, verdict(false, setOf(":app:packageDebug"), instrumented = listOf(":shared")))
    assertSame(KmpGraphVerdict.Pass, verdict(true, setOf(":app:packageDebug"), instrumented = listOf(":shared")))
    assertSame(KmpGraphVerdict.Pass, verdict(true, setOf(":app:compileDebugKotlin"), plain = listOf(":shared")))
    assertSame(KmpGraphVerdict.Pass, verdict(true, setOf(":app:packageDebug")))
  }
}
