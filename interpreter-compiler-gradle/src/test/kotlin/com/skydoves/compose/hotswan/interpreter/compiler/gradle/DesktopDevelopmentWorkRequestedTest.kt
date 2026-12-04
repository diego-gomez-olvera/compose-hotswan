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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.desktopDevelopmentWorkRequested
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.desktopPlainRunWarning
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.desktopTaskGraphRefusal
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.isolatedScheduledTaskNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **What a build was asked for decides whether a `jvm()` target is instrumented**
 * ([InterpreterCompilerGradlePlugin.desktopDevelopmentWorkRequested]).
 *
 * A JVM target compiles one `main` for running the app and for every artifact made from it, so the classes a
 * `run` instruments are the ones `createDistributable` would ship: dispatch stubs, the interpreter and a
 * listening reload server inside a distributed app. The target is instrumented only when every requested
 * task is development work; every row is a task list a developer, an IDE or HotSwan itself sends.
 */
class DesktopDevelopmentWorkRequestedTest {

  private fun row(expected: Boolean, vararg tasks: String) =
    assertEquals("requested ${tasks.toList()}", expected, desktopDevelopmentWorkRequested(tasks.toList()))

  @Test
  fun `running the app from Gradle or the IDE`() {
    // Compose Desktop's `run`, from the command line or the Gradle tool window.
    row(true, "run")
    row(true, ":app:run")
    // KGP's per-target run task, which the IDE gutter of a KMP `jvm()` main uses. Its main class travels as a
    // system property, which Gradle parses out before `taskNames`; the row only pins that an option is skipped.
    row(true, ":composeApp:jvmRun")
    row(true, ":composeApp:jvmRun", "-DmainClass=repro.MainKt")
    row(true, ":composeApp:desktopRun")
    // KGP's `jvm { binaries { executable { } } }` run task, and a hand-written JavaExec named the same way.
    row(true, ":composeApp:runJvm")
    row(true, ":desktopApp:runDesktop")
    // The IDE's Application run of a plain Kotlin/JVM module, delegated to Gradle as `<main class>.main()`.
    row(true, ":app:repro.MainKt.main()")
    // Compose Hot Reload's launch tasks, with the options its tasks declare.
    row(true, ":composeApp:hotRunJvm")
    row(true, ":composeApp:hotRunDesktop")
    row(true, ":composeApp:hotRunJvm", "--mainClass", "com.example.MainKt")
    row(true, ":composeApp:hotRunJvm", "--autoReload")
    row(true, ":composeApp:hotDevJvm", "--className", "com.example.PreviewKt", "--funName", "Preview")
    // `hotRunJvmAsync` takes a path after `--stdout` / `--stderr`; read as a task name, the path is not development work.
    row(true, ":composeApp:hotRunJvmAsync", "--stdout", "build/hot/stdout.txt", "--stderr", "build/hot/stderr.txt")
    row(true, ":composeApp:hotRunJvmAsync", "--stdout=build/hot/stdout.txt")
    // Compose Hot Reload's `reload`, sent to an app `hotRunJvm` started.
    row(true, "reload")
    row(true, ":composeApp:reload")
    // A `Run` word anywhere in the name: a custom launch task.
    row(true, ":composeApp:jvmRunHot")
    row(true, ":desktopApp:desktopRunWithAgent")
    // Program arguments and a debugger: options of the run task, and the value `--args` consumes.
    row(true, ":app:run", "--args=--verbose")
    row(true, ":app:run", "--args", "--verbose two")
    row(true, ":app:run", "--debug-jvm")
  }

  @Test
  fun `building the classes a run uses`() {
    // What the IDE builds for a run, and the compile steps a developer asks for directly.
    row(true, "classes")
    row(true, ":composeApp:jvmMainClasses")
    row(true, ":composeApp:desktopMainClasses")
    row(true, ":composeApp:compileKotlinJvm")
    row(true, ":composeApp:compileKotlinDesktop")
    row(true, ":app:compileKotlin")
    row(true, ":app:compileJava")
    row(true, ":composeApp:jvmProcessResources")
    row(true, ":app:processResources")
  }

  @Test
  fun `HotSwan's own tasks`() {
    // The IDE's desktop reload, alone and next to an Android one in the same invocation.
    row(true, ":composeApp:hotswanReloadJvmMain")
    row(true, ":app:androidApp:hotReloadDebug", ":composeApp:hotswanReloadJvmMain", "--continue")
    row(true, ":composeApp:hotswanReloadJvmMain", "--rerun")
    row(true, ":composeApp:verifyJvmMainComposableSiblingShape")
    row(true, ":composeApp:extractJvmMainInterpClasses")
    // A HotSwan task whose name starts with `package` is still HotSwan's.
    row(true, ":composeApp:packageJvmMainInterpAssets")
  }

  @Test
  fun `Android debug work next to a desktop run`() {
    row(true, ":app:androidApp:installDebug")
    row(true, ":app:androidApp:assembleDebug", ":desktopApp:run")
    row(true, ":app:androidApp:installPreReleaseDebug", ":desktopApp:jvmRun")
    row(true, ":app:compileDebugKotlin")
    // A name cannot tell a custom task from an Android one: what it schedules is checked by the task graph.
    row(true, "distributeDebug")
  }

  @Test
  fun `tasks that build nothing do not count`() {
    row(true, "clean", "run")
    row(true, "clean", ":composeApp:jvmRun")
    // A build of only those packages nothing; `tasks --all` must still list HotSwan's tasks.
    row(true, "tasks", "--all")
    row(true, "clean")
  }

  @Test
  fun `packaging, publishing and the release build type`() {
    row(false, "createDistributable")
    row(false, ":composeApp:createDistributable")
    row(false, "createReleaseDistributable")
    row(false, "runDistributable")
    row(false, "runReleaseDistributable")
    row(false, "runRelease")
    row(false, "packageDmg")
    row(false, "packageDistributionForCurrentOS")
    row(false, "packageUberJarForCurrentOS")
    row(false, "packageReleaseDmg")
    row(false, "packageReleaseUberJarForCurrentOS")
    row(false, "proguardReleaseJars")
    row(false, "notarizeDmg")
    row(false, "notarizeReleaseDmg")
    row(false, "publish")
    row(false, ":shared:publishToMavenLocal")
    row(false, ":shared:publishJvmPublicationToMavenLocal")
    row(false, "publishAllPublicationsToMavenCentralRepository")
    row(false, "jar")
    row(false, ":composeApp:jvmJar")
    row(false, ":composeApp:desktopJar")
    row(false, "assemble")
    row(false, "build")
    row(false, ":app:assembleRelease")
    row(false, ":app:compileReleaseKotlin")
    // A `Run` word does not override a production word.
    row(false, ":composeApp:jvmRunRelease")
    row(false, ":composeApp:jvmRunDistributable")
    // Shadow runs a fat jar it builds; jlink and jpackage build runtime images and installers.
    row(false, "runShadow")
    row(false, ":app:runShadow")
    row(false, ":app:shadowJar")
    row(false, ":app:shadowDistZip")
    row(false, "jlink")
    row(false, "jpackage")
    row(false, "jpackageImage")
    // Android tasks that package or publish, whatever build type they name.
    row(false, ":app:packageDebug")
    row(false, ":shared:publishAndroidDebugPublicationToMavenLocal")
  }

  @Test
  fun `tests and verification`() {
    row(false, "check")
    row(false, "test")
    row(false, ":composeApp:jvmTest")
    row(false, ":composeApp:desktopTest")
    row(false, "allTests")
    row(false, "testClasses")
    row(false, ":composeApp:jvmTestClasses")
    row(false, ":composeApp:compileTestKotlinJvm")
    row(false, ":composeApp:jvmTestProcessResources")
    row(false, ":app:processTestResources")
    row(false, ":app:compileTestJava")
    row(false, ":app:testDebugUnitTest")
    row(false, ":app:connectedDebugAndroidTest")
  }

  @Test
  fun `one task that is not development work decides for the whole build`() {
    row(false, "run", "packageDmg")
    row(false, ":composeApp:jvmRun", ":composeApp:createDistributable")
    row(false, ":composeApp:hotswanReloadJvmMain", ":composeApp:createDistributable")
    row(false, ":app:androidApp:assembleDebug", ":desktopApp:packageDmg")
    row(false, ":app:androidApp:installDebug", ":app:androidApp:assembleRelease")
    row(false, "build", "run")
    row(false, "run", "jvmTest")
    row(false, ":composeApp:jvmRunHot", "build")
    row(false, "run", "runShadow")
    row(false, "reload", "check")
  }

  @Test
  fun `anything it cannot read compiles plain`() {
    // No task at all: an IDE sync, a bare `./gradlew`.
    row(false)
    // An abbreviation Gradle expands to `createDistributable`.
    row(false, "cD")
    // A dependency report shows what a distribution gets.
    row(false, ":composeApp:dependencies", "--configuration", "jvmRuntimeClasspath")
    row(false, ":composeApp:dependencies")
    // An option value HotSwan does not know to skip reads as a task, and is not development work.
    row(false, "run", "--unknown-option", "value")
    row(false, "prepareKotlinIdeaImport")
  }

  // ── the task graph: what the build schedules decides, whatever it was asked for ───────────────────

  private fun refusal(vararg scheduled: String) =
    desktopTaskGraphRefusal("project ':composeApp'", scheduled.toList(), listOf("distributeDebug"))

  @Test
  fun `the task graph refuses a distribution an instrumented build schedules`() {
    // `tasks.register("distributeDebug") { dependsOn("createDistributable") }`.
    val alias = refusal("distributeDebug", "createDistributable", "jvmJar", "compileKotlinJvm")
    assertTrue("$alias", alias != null && alias.contains("refusing to run [createDistributable]") && alias.contains("project ':composeApp'"))
    for (task in listOf(
      "createReleaseDistributable", "createRuntimeImage", "runDistributable", "runReleaseDistributable",
      "packageDmg", "packageReleaseMsi", "packageDistributionForCurrentOS", "packageUberJarForCurrentOS",
      "proguardReleaseJars", "notarizeDmg", "notarizeReleaseDmg",
      "publish", "publishToMavenLocal", "publishJvmPublicationToMavenLocal",
      "distZip", "distTar", "installDist", "assembleDist", "jvmDistZip", "installJvmDist", "shadowDistZip", "installShadowDist",
      "shadowJar", "jlink", "jpackage", "jpackageImage", "jpackageInstaller",
    )) {
      assertTrue(task, refusal("jvmRun", task) != null)
    }
  }

  @Test
  fun `the task graph passes what a run, a reload and an Android debug build schedule`() {
    // Recorded from `./gradlew run` and `./gradlew :hotswanReloadJvmMain` on a Compose Desktop app.
    val run = arrayOf(
      "assembleJvmMainResources", "checkJvmMainComposeLibrariesCompatibility", "compileJvmMainJava", "compileKotlinJvm",
      "convertXmlValueResourcesForJvmMain", "copyNonXmlValueResourcesForJvmMain", "extractJvmMainInterpClasses",
      "generateComposeResClass", "jvmJar", "jvmMainClasses", "jvmProcessResources", "packageJvmMainInterpAssets",
      "prepareAppResources", "prepareComposeResourcesTaskForJvmMain", "processJvmMainResources",
      "restoreJvmMainNestedInterpClasses", "rewriteJvmMainSuspendLambdaShims", "run",
    )
    val reload = arrayOf(
      "compileKotlinJvm",
      "extractJvmMainInterpClasses",
      "hotswanReloadJvmMain",
      "rewriteJvmMainSuspendLambdaShims",
      "verifyJvmMainComposableSiblingShape",
    )
    val androidDebug = arrayOf(
      "assembleDebug",
      "installDebug",
      "packageDebug",
      "compileDebugKotlin",
      "mergeDebugResources",
      "bundleDebugClassesToRuntimeJar",
      "dexBuilderDebug",
    )
    assertNull(refusal(*run))
    assertNull(refusal(*reload))
    assertNull(refusal(*androidDebug))
  }

  // ── the warning: a plain build that runs the app says so ──────────────────────────────────────────

  private fun warning(vararg tasks: String) = desktopPlainRunWarning("project ':composeApp'", tasks.toList())

  /** The warning names every task that made the build plain and a remedy that instruments it. */
  private fun warns(blocking: List<String>, remedy: String, vararg tasks: String) {
    val text = warning(*tasks)
    assertNotNull("no warning for ${tasks.toList()}", text)
    text!!
    for (task in blocking) assertTrue("${tasks.toList()} must name `$task`: $text", "`$task`" in text)
    assertTrue("${tasks.toList()} must give the remedy $remedy: $text", remedy in text)
    assertTrue(text, "project ':composeApp'" in text && "saves will not reach an app built this way" in text)
  }

  @Test
  fun `a run next to a task that is not development work warns`() {
    warns(listOf("build"), "`./gradlew run` alone", "build", "run")
    warns(listOf(":composeApp:jvmTest"), "`./gradlew :composeApp:jvmRun` alone", ":composeApp:jvmRun", ":composeApp:jvmTest")
    warns(listOf("check"), "`./gradlew run` alone", "run", "check")
    warns(listOf(":composeApp:packageDmg"), "`./gradlew :composeApp:run` alone", ":composeApp:run", ":composeApp:packageDmg")
    warns(listOf("build"), "`./gradlew :composeApp:jvmRunHot` alone", ":composeApp:jvmRunHot", "build")
    warns(listOf("build", "jvmTest"), "`./gradlew run` alone", "clean", "build", "run", "jvmTest")
    // A run that is not development work itself: no requested run would instrument, so the remedy is generic.
    warns(listOf(":app:runShadow"), "its run task alone", ":app:runShadow")
    warns(listOf("runShadow"), "`./gradlew run` alone", "run", "runShadow")
    // The IDE's run of a main class, and Compose Hot Reload's dev run, start the app too.
    warns(listOf("build"), "its run task alone", ":app:repro.MainKt.main()", "build")
    warns(listOf("jvmTest"), "`./gradlew :composeApp:hotDevJvm` alone", ":composeApp:hotDevJvm", "jvmTest")
    // An option value HotSwan does not know to skip is named, which shows the developer what was misread.
    warns(listOf("value"), "`./gradlew run` alone", "run", "--unknown-option", "value")
  }

  @Test
  fun `a plain build that runs nothing a save could reach stays quiet`() {
    for (tasks in listOf(
      listOf("build"),
      listOf("check"),
      listOf(":composeApp:jvmTest"),
      listOf(":composeApp:createDistributable"),
      listOf(":composeApp:packageDmg"),
      listOf("shadowJar"),
      listOf("jpackage"),
      // Runs of a release or a distribution are expected to be plain.
      listOf(":composeApp:runDistributable"),
      listOf(":composeApp:runRelease"),
      listOf(":composeApp:runReleaseDistributable"),
      listOf("runDistributable", "build"),
      emptyList(),
      listOf("cD"),
      listOf(":composeApp:dependencies", "--configuration", "jvmRuntimeClasspath"),
      // Development work alone is instrumented, so there is nothing to warn about.
      listOf("run"),
      listOf("clean", ":composeApp:jvmRun"),
      listOf(":composeApp:jvmRunHot"),
      listOf(":composeApp:hotRunJvmAsync", "--stdout", "out.txt", "--stderr", "err.txt"),
    )) {
      assertNull("warned for $tasks", desktopPlainRunWarning("project ':composeApp'", tasks))
    }
  }

  /**
   * Under isolated projects the refusal cannot read the tasks other projects scheduled, so it judges the requested
   * names. An option's value is not a task: `run --args publish` is a development run, and reading `publish` as a
   * scheduled task refused it. This module's own scheduled tasks still count, so a packaging task reached as a
   * dependency is still caught.
   */
  @Test
  fun `under isolated projects an option value is not a scheduled task, an own packaging task is`() {
    val asRun = isolatedScheduledTaskNames(listOf(":desktopApp:run", "--args", "publish"), ownScheduled = listOf("run", "jvmJar"))
    assertEquals(listOf("run", "jvmJar"), asRun)
    assertNull(desktopTaskGraphRefusal("project ':desktopApp'", asRun, listOf(":desktopApp:run", "--args", "publish")))

    val reached = isolatedScheduledTaskNames(listOf("release"), ownScheduled = listOf("jvmJar", "packageDmg"))
    assertNotNull(
      "a packaging task of this module, reached as a dependency, is still refused",
      desktopTaskGraphRefusal("project ':desktopApp'", reached, listOf("release")),
    )
  }
}
