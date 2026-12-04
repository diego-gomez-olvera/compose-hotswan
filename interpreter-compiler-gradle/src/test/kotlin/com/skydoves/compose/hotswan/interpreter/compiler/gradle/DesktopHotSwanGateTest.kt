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

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.logging.LogLevel
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * **The real plugin on a Compose Desktop module, per requested task list.** Tests of the pure classifier alone
 * stay green when a call site stops consulting the decision.
 *
 * Drives the real [InterpreterCompilerGradlePlugin.apply] (its runtime auto-add) and the real
 * [InterpreterCompilerGradlePlugin.isApplicable] for a `jvm` `main` compilation, on a project carrying this
 * module's fake Compose plugin and a `jvmMainImplementation` configuration, with a real
 * `startParameter.taskNames`.
 */
class DesktopHotSwanGateTest {

  private class Outcome(val instrumentsMain: Boolean, val runtimeConfigs: List<String>)

  private fun desktopBuild(tasks: List<String>, gradleProperties: String? = null): Outcome {
    val dir = kotlin.io.path.createTempDirectory("desktop-gate").toFile().apply { deleteOnExit() }
    gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
    val app = ProjectBuilder.builder().withName("composeApp").withProjectDir(dir).build()
    app.gradle.startParameter.setTaskNames(tasks)
    app.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
    app.configurations.create("jvmMainImplementation")
    InterpreterCompilerGradlePlugin().apply(app)
    (app as ProjectInternal).evaluate()
    val instruments = InterpreterCompilerGradlePlugin().isApplicable(jvmMain(app))
    val runtimeConfigs = app.configurations
      .filter { c -> c.dependencies.any { it.name == "interpreter-runtime-core" } }
      .map { it.name }
    return Outcome(instruments, runtimeConfigs)
  }

  private fun jvmMain(project: Project): KotlinCompilation<*> {
    val loader = javaClass.classLoader
    val target = Proxy.newProxyInstance(loader, arrayOf(KotlinTarget::class.java)) { _, m, args ->
      when (m.name) {
        "getPlatformType" -> KotlinPlatformType.jvm
        "getName", "getTargetName" -> "jvm"
        "getProject" -> project
        "toString" -> "target(jvm)"
        "hashCode" -> 1
        "equals" -> args?.get(0) === this
        else -> throw UnsupportedOperationException(m.name)
      }
    } as KotlinTarget
    return Proxy.newProxyInstance(loader, arrayOf(KotlinCompilation::class.java)) { _, m, args ->
      when (m.name) {
        "getTarget" -> target
        "getCompilationName", "getName" -> "main"
        "getProject" -> project
        "toString" -> "compilation(main)"
        "hashCode" -> 2
        "equals" -> args?.get(0) === this
        else -> throw UnsupportedOperationException(m.name)
      }
    } as KotlinCompilation<*>
  }

  /**
   * The runtime stays on the classpath so a `main()` calling `installInterpreterBaselineDesktop()` still compiles;
   * nothing dispatches into it from plain classes.
   */
  @Test
  fun `a packaging build compiles the JVM target plain and keeps the runtime`() {
    val lists = listOf(
      listOf(":composeApp:createDistributable"),
      listOf(":composeApp:packageDmg"),
      listOf("build"),
      listOf(":composeApp:runShadow"),
      listOf(":composeApp:shadowJar"),
      listOf(":composeApp:jpackage"),
      listOf(":composeApp:jvmRunHot", "build"),
    )
    for (tasks in lists) {
      val o = desktopBuild(tasks)
      assertFalse("instrumented in $tasks", o.instrumentsMain)
      assertEquals("runtime in $tasks", listOf("jvmMainImplementation"), o.runtimeConfigs)
    }
  }

  @Test
  fun `a run instruments the JVM target and adds the runtime`() {
    val lists = listOf(
      listOf(":composeApp:run"),
      listOf(":composeApp:jvmRun", "-DmainClass=repro.MainKt"),
      listOf(":composeApp:hotswanReloadJvmMain"),
      listOf(":composeApp:jvmRunHot"),
      listOf(":composeApp:reload"),
      listOf(":composeApp:hotRunJvmAsync", "--stdout", "build/hot/stdout.txt", "--stderr", "build/hot/stderr.txt"),
    )
    for (tasks in lists) {
      val o = desktopBuild(tasks)
      assertTrue("not instrumented in $tasks", o.instrumentsMain)
      assertEquals(listOf("jvmMainImplementation"), o.runtimeConfigs)
    }
  }

  @Test
  fun `desktopEnabled false never instruments`() {
    val o = desktopBuild(listOf(":composeApp:run"), gradleProperties = "hotswan.desktopEnabled=false\n")
    assertFalse(o.instrumentsMain)
    assertEquals(emptyList<String>(), o.runtimeConfigs)
  }

  /**
   * While `desktopEnabled`, every task list resolves the runtime, IDE sync (no task) included, so instrumented classes
   * always find it and code that calls it compiles in every build.
   */
  @Test
  fun `the runtime is on the classpath for every task list`() {
    val lists = listOf(
      listOf(":composeApp:createDistributable"),
      listOf(":composeApp:run"),
      listOf("clean", ":composeApp:jvmRun"),
      listOf(":composeApp:jvmRun", ":composeApp:packageDmg"),
      listOf(":composeApp:jvmTest"),
      listOf(":app:androidApp:installDebug", ":composeApp:run"),
      listOf("cD"),
      emptyList(),
      listOf("tasks", "--all"),
    )
    val disagreements = lists.mapNotNull { tasks ->
      val o = desktopBuild(tasks)
      if (o.runtimeConfigs != listOf("jvmMainImplementation")) {
        "$tasks: instrumented=${o.instrumentsMain} runtime=${o.runtimeConfigs}"
      } else {
        null
      }
    }
    assertEquals(emptyList<String>(), disagreements)
  }

  // ── the warning: what a plain build that runs the app prints ───────────────────────────────────

  /**
   * A Kotlin/JVM module (fake `org.jetbrains.kotlin.jvm`, so the plugin sees a JVM target) evaluated under [tasks];
   * returns every line HotSwan logged at [level] or above, each as `[LEVEL] [category] message`.
   */
  private fun jvmModuleLog(tasks: List<String>, level: LogLevel, gradleProperties: String? = null): List<String> {
    val dir = kotlin.io.path.createTempDirectory("desktop-gate-log").toFile().apply { deleteOnExit() }
    gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
    val app = ProjectBuilder.builder().withName("composeApp").withProjectDir(dir).build()
    app.gradle.startParameter.setTaskNames(tasks)
    app.pluginManager.apply("org.jetbrains.kotlin.jvm")
    app.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
    app.configurations.create("implementation")
    return QuietLogCapture.capture(level) {
      InterpreterCompilerGradlePlugin().apply(app)
      (app as ProjectInternal).evaluate()
    }.filter { "[HotSwan v2]" in it && "compiles its JVM target without HotSwan" in it }
  }

  @Test
  fun `a plain build that runs the app warns once, naming the tasks and the remedy`() {
    val cases = listOf(
      listOf("build", ":composeApp:run") to listOf("`build`", "`./gradlew :composeApp:run` alone"),
      listOf(":composeApp:jvmRun", ":composeApp:jvmTest") to listOf("`:composeApp:jvmTest`", "`./gradlew :composeApp:jvmRun` alone"),
      listOf("run", "check") to listOf("`check`", "`./gradlew run` alone"),
      listOf(":composeApp:run", ":composeApp:packageDmg") to listOf("`:composeApp:packageDmg`", "`./gradlew :composeApp:run` alone"),
      listOf(":composeApp:jvmRunHot", "build") to listOf("`build`", "`./gradlew :composeApp:jvmRunHot` alone"),
      listOf(":composeApp:runShadow") to listOf("`:composeApp:runShadow`", "Run in the IDE"),
    )
    for ((tasks, mentions) in cases) {
      val lines = jvmModuleLog(tasks, LogLevel.LIFECYCLE)
      assertEquals("one warning for $tasks: $lines", 1, lines.size)
      val line = lines.single()
      assertTrue("not at warn level for $tasks: $line", line.startsWith("[WARN]"))
      assertTrue(line, "project 'composeApp'" in line && "saves will not reach an app built this way" in line)
      for (mention in mentions) assertTrue("$tasks must mention $mention: $line", mention in line)
    }
  }

  /**
   * Packaging, tests or `build` alone, and a run of a release or a distribution, are expected to be plain: the
   * explanation stays at info, so a default build prints nothing and `--info` still says why.
   */
  @Test
  fun `a plain build that runs nothing a save could reach keeps the info line`() {
    val lists = listOf(
      listOf("build"),
      listOf(":composeApp:jvmTest"),
      listOf(":composeApp:createDistributable"),
      listOf(":composeApp:packageDmg"),
      listOf(":composeApp:runDistributable"),
      listOf(":composeApp:runRelease"),
      emptyList(),
    )
    for (tasks in lists) {
      assertEquals("printed by default for $tasks", emptyList<String>(), jvmModuleLog(tasks, LogLevel.LIFECYCLE))
      val info = jvmModuleLog(tasks, LogLevel.INFO)
      assertEquals("one explanation for $tasks: $info", 1, info.size)
      assertTrue("not at info level for $tasks: $info", info.single().startsWith("[INFO]"))
    }
  }

  @Test
  fun `an instrumented build and desktopEnabled false print no explanation`() {
    for (tasks in listOf(listOf(":composeApp:run"), listOf(":composeApp:jvmRunHot"), listOf("clean", ":composeApp:jvmRun"))) {
      assertEquals("explained an instrumented $tasks", emptyList<String>(), jvmModuleLog(tasks, LogLevel.INFO))
    }
    val off = jvmModuleLog(listOf("build", ":composeApp:run"), LogLevel.INFO, gradleProperties = "hotswan.desktopEnabled=false\n")
    assertEquals("explained a build with desktopEnabled=false", emptyList<String>(), off)
  }

  // ── the source policy: every site acts on the one decision ─────────────────────────────────────

  /**
   * The task-name classifier is called from the one decision and nowhere else, and the `jvm` `main` compilation
   * ([InterpreterCompilerGradlePlugin.isApplicable]) asks that decision. `desktopEnabled` is read by the decision, by
   * the condition of the line that explains a plain build, and by the runtime auto-add, which instruments nothing.
   */
  @Test
  fun `every site acts on the one decision`() {
    val classifierCalls = mainSources().associate { f ->
      f.name to Regex("(?<!fun )desktopDevelopmentWorkRequested\\(([^)]*)").findAll(statements(f)).map { it.groupValues[1] }.toList()
    }.filterValues { it.isNotEmpty() }
    assertEquals(mapOf("InterpreterCompilerGradlePlugin.kt" to listOf("requestedTaskNames(project.gradle")), classifierCalls)

    val decisionCalls = mainSources().associate { f ->
      f.name to Regex("(?<!fun )instrumentsDesktop\\(([^)]*)\\)").findAll(statements(f)).map { it.value }.toList()
    }.filterValues { it.isNotEmpty() }
    assertEquals(
      mapOf(
        "InterpreterCompilerGradlePlugin.kt" to
          listOf("instrumentsDesktop(target)", "instrumentsDesktop(kotlinCompilation.target.project)"),
      ),
      decisionCalls,
    )

    val plugin = statements(File(mainSourceDir(), "InterpreterCompilerGradlePlugin.kt"))
    for (site in listOf(
      "      val instrumentsDesktop = instrumentsDesktop(target)\n",
      "      if (shouldAddJvmRuntime(\n          needsRuntime,\n          extension.desktopEnabled.get(),\n",
      "      instrumentsDesktop = instrumentsDesktop(kotlinCompilation.target.project),\n",
      "        KotlinPlatformType.jvm -> instrumentsDesktop && compilationName == \"main\"\n",
    )) {
      assertTrue("missing site: $site", plugin.contains(site))
    }

    val desktopEnabledReads = mainSources().flatMap { f ->
      statements(f).lines().filter { "desktopEnabled.get()" in it }.map { "${f.name}: ${it.trim()}" }
    }
    assertEquals(
      listOf(
        "InterpreterCompilerGradlePlugin.kt: if (!instrumentsDesktop && extension.desktopEnabled.get() && hasJvmTarget) {",
        "InterpreterCompilerGradlePlugin.kt: extension.desktopEnabled.get(),",
        "InterpreterCompilerGradlePlugin.kt: project.extensions.getByType(InterpreterExtension::class.java).desktopEnabled.get() &&",
      ),
      desktopEnabledReads,
    )
  }

  /**
   * **The task-graph refusal, pinned verbatim.** The graph cannot be built in this JVM, so the glue between Gradle
   * and the pure [InterpreterCompilerGradlePlugin.desktopTaskGraphRefusal] is compared as text: every module whose
   * `jvm()` `main` the decision instruments registers it, it reads every scheduled task (the requested ones under
   * isolated projects, which forbids reading other projects' tasks), and its refusal fails the build.
   */
  @Test
  fun `the task-graph refusal is registered for every instrumented JVM target and fails the build`() {
    val plugin = statements(File(mainSourceDir(), "InterpreterCompilerGradlePlugin.kt"))
    assertTrue(
      "every instrumented module with a jvm target must register the check",
      plugin.contains("      if (instrumentsDesktop && hasJvmTarget) refuseDesktopDistributionInTaskGraph(target)\n"),
    )
    val check = """
      |    private fun refuseDesktopDistributionInTaskGraph(project: Project) {
      |      val module = project.displayName
      |      val requested = requestedTaskNames(project.gradle)
      |      val isolated = IsolatedProjects.active(project)
      |      val projectPath = project.path
      |      project.gradle.taskGraph.whenReady { graph ->
      |        val scheduled = if (isolated) {
      |          isolatedScheduledTaskNames(
      |            requested = requested,
      |            ownScheduled = project.tasks.names.filter { graph.hasTask(qualifiedTaskPath(projectPath, it)) },
      |          )
      |        } else {
      |          graph.allTasks.map { it.name }
      |        }
      |        desktopTaskGraphRefusal(module, scheduled, requested)?.let { throw GradleException(it) }
      |      }
      |    }
      |
    """.trimMargin()
    assertTrue("the check must read the whole graph and throw its refusal, as pinned", plugin.contains(check))
  }

  /**
   * The desktop baseline packaging, the restored nested classes and every per-compilation task are wired inside
   * `applyToCompilation`, which KGP calls only for a compilation `isApplicable` admitted (`SubpluginEnvironment`
   * filters on it first). Wiring them anywhere else would put the baseline into a plain build.
   */
  @Test
  fun `the desktop baseline is wired only for a compilation isApplicable admitted`() {
    val plugin = statements(File(mainSourceDir(), "InterpreterCompilerGradlePlugin.kt"))
    val start = plugin.indexOf("  override fun applyToCompilation(")
    val end = plugin.indexOf("  override fun isApplicable(")
    assertTrue("applyToCompilation must precede isApplicable", start in 0 until end)
    val body = plugin.substring(start, end)
    val markers = listOf("\"hotswan-v2/jvm-resources/", "resources.srcDir(", "output.classesDirs.from(", "PackageInterpAssetsTaskJvm::class.java")
    for (marker in markers) {
      assertTrue("$marker must be wired in applyToCompilation", marker in body)
      val elsewhere = mainSources().sumOf { f ->
        val text = statements(f)
        val outside = if (f.name == "InterpreterCompilerGradlePlugin.kt") text.removeRange(start, end) else text
        Regex(Regex.escape(marker)).findAll(outside).count()
      }
      assertEquals("$marker wired outside applyToCompilation", 0, elsewhere)
    }
  }

  private fun mainSourceDir(): File {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isDirectory }?.let { return it }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isDirectory }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("main source dir not found from user.dir=${System.getProperty("user.dir")}")
  }

  private fun mainSources(): List<File> =
    mainSourceDir().listFiles { f: File -> f.isFile && f.name.endsWith(".kt") }!!.sortedBy { it.name }

  /** One file's statements, comments stripped (the KDocs name these calls); hard-fails on a missing file. */
  private fun statements(source: File): String {
    assertNotNull("${source.name} not found", source.takeIf { it.isFile })
    return buildString {
      for (raw in source.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }
}

/** Stands in for the Kotlin/JVM plugin, which HotSwan only checks for by id. */
internal class FakeKotlinJvmPlugin : Plugin<Project> {
  override fun apply(target: Project) = Unit
}
