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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.crossModuleLegFor
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Desktop leg's cross-module payload.
 *
 * `hotswanReload<Jvm>Main` must gather the interp output of every instrumented `jvm()` module, not only its own. Each
 * module publishes its mirror as an artifact ([CrossModuleArtifacts.publish]) and the pushing module resolves every
 * module's ([wireDesktopCrossModuleAggregation]). On the KMP shape a Compose Desktop app typically has (a thin `jvm()`
 * app module over `feature:*` / `core:*` / a shared module), a payload limited to the pushing module could not contain
 * the user's edit.
 *
 * These are behavioural tests of the production wiring: they publish what `applyToCompilation` publishes and assert on
 * what Gradle resolves for a real [HotReloadTask], its dependencies and its `classDirs`. A test that re-implemented the
 * filter would not prove the channel is connected.
 *
 * KGP is `compileOnly` in this module's test JVM, so the one thing not exercised here is `applyToCompilation` choosing
 * the [CrossModuleLeg] from a live `KotlinPlatformType`; section 4 pins that decision as a table instead.
 */
class DesktopCrossModuleAggregationTest {

  @get:Rule val tmp = TemporaryFolder()

  /** A root + N children, as the plugin sees a real multi-module build. */
  private fun build(vararg childNames: String, properties: String? = null): Pair<Project, List<Project>> {
    val dir = tmp.newFolder()
    properties?.let { File(dir, "gradle.properties").writeText(it) }
    val root = ProjectBuilder.builder().withProjectDir(dir).withName("root").build()
    val children = childNames.map { ProjectBuilder.builder().withParent(root).withName(it).build() }
    return root to children
  }

  private fun Project.hotReloadTask(name: String): HotReloadTask =
    tasks.register(name, HotReloadTask::class.java).get()

  /**
   * Publishes what `applyToCompilation` publishes for one compilation of [leg]. A KMP module's `jvm()` and
   * `androidTarget()` compilations are both named `main`, so the target name keeps their configurations apart.
   */
  private fun Project.contribute(leg: CrossModuleLeg): Provider<Directory> {
    val target = if (leg == CrossModuleLeg.JVM) "jvm" else "android"
    val extract: TaskProvider<BytecodeExtractorTask> =
      tasks.register("extract${target.replaceFirstChar { it.uppercase() }}MainInterpClasses", BytecodeExtractorTask::class.java)
    val mirror = layout.buildDirectory.dir("hotswan-v2/interp-crossmodule/${target}Main")
    CrossModuleArtifacts.publish(this, leg, target, "main", extract, mirror)
    return mirror
  }

  private fun HotReloadTask.dependencyPaths(): Set<String> = taskDependencies.getDependencies(this).map { it.path }.toSet()

  private fun Provider<Directory>.file(): File = get().asFile

  private fun wire(pusher: Project, task: HotReloadTask) = wireDesktopCrossModuleAggregation(
    project = pusher,
    task = task,
    classpathName = "runtimeClasspath",
    testClasspathName = "testRuntimeClasspath",
  )

  // ── 1. the payload ──────────────────────────────────────────────────────────────────────────────

  /**
   * `:app-desktop` pushes; `:feature-debug` holds the edited screen. `classDirs` must contain the sibling's mirror,
   * or the push carries only the app module's own classes and reports `nothing-applied`.
   */
  @Test
  fun `a desktop push carries a sibling module's changed-class mirror`() {
    val (_, children) = build("app-desktop", "feature-debug")
    val (appDesktop, featureDebug) = children
    val siblingMirror = featureDebug.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "the edited module's interp-crossmodule mirror must be in the push payload. An empty set here makes the push " +
        "report `nothing-applied` — got ${task.classDirs.files}",
      siblingMirror.file() in task.classDirs.files,
    )
  }

  /**
   * The payload is only half of it: invoking only `:app-desktop:hotswanReloadJvmMain` must also recompile and
   * re-extract the edited sibling, so the user never has to compile it by hand first.
   */
  @Test
  fun `a sibling's extract task is a dependency of the desktop push`() {
    val (_, children) = build("app-desktop", "feature-debug")
    val (appDesktop, featureDebug) = children
    featureDebug.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "the reload invocation alone must rebuild the edited module — got ${task.dependencyPaths()}",
      ":feature-debug:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  /**
   * Promotion advances a module's committed fingerprint from the mirrors named in
   * [HotReloadTask.crossModuleFingerprintDirs] after a confirmed push. If that set could ever differ from the one that
   * contributed bytes, a module's fingerprint would advance for classes that never shipped.
   */
  @Test
  fun `the bytes and the fingerprint dirs are the same set`() {
    val (_, children) = build("app-desktop", "feature-debug", "core-ui")
    val (appDesktop, featureDebug, coreUi) = children
    featureDebug.contribute(CrossModuleLeg.JVM)
    coreUi.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertEquals(2, task.classDirs.files.size)
    assertEquals(
      "a fingerprint may only be promoted for a mirror that actually shipped",
      task.crossModuleFingerprintDirs.files,
      task.classDirs.files,
    )
  }

  // ── 2. the two legs must never mix ──────────────────────────────────────────────────────────────

  /**
   * A KMP library's `androidTarget()` compilation is also named `main`, so without the leg Dalvik-targeted bytecode
   * could reach a HotSpot reload. Each leg is its own channel, and this is the test that says so.
   */
  @Test
  fun `a desktop push is never handed an android-leg mirror`() {
    val (_, children) = build("app-desktop", "shared")
    val (appDesktop, shared) = children
    val androidMirror = shared.contribute(CrossModuleLeg.ANDROID)
    val jvmMirror = shared.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertEquals("the jvm mirror and nothing else", setOf(jvmMirror.file()), task.classDirs.files)
    assertFalse(
      "ART bytecode in a HotSpot push is the failure the leg exists to prevent — got ${task.classDirs.files}",
      androidMirror.file() in task.classDirs.files,
    )
  }

  /** The mirror-image guarantee: an Android push gathering a dual-target library sees only its android mirror. */
  @Test
  fun `an android push is never handed a jvm-leg mirror`() {
    val (_, children) = build("app", "shared")
    val (app, shared) = children
    val androidMirror = shared.contribute(CrossModuleLeg.ANDROID)
    val jvmMirror = shared.contribute(CrossModuleLeg.JVM)

    val task = app.hotReloadTask("hotReloadDebug")
    wireAndroidCrossModuleAggregation(app, task, "debug", listOf("noSuchClasspath"))

    assertEquals("the android leg's gather sees the android mirror only", setOf(androidMirror.file()), task.classDirs.files)
    assertFalse("HotSpot bytecode must never reach an ART reload", jvmMirror.file() in task.classDirs.files)
  }

  // ── 3. scope of the gather ──────────────────────────────────────────────────────────────────────

  /**
   * The pushing module's own mirror is excluded. Its classes already ship unfiltered through the full `interp/` and
   * `interp-coroutine/` dirs, and its own mirror is wired separately as [HotReloadTask.appOwnFingerprintDir]. Seeing it
   * here too would put the same class in the payload under two different thinning rules.
   */
  @Test
  fun `the pushing module never aggregates its own mirror`() {
    val (_, children) = build("app-desktop", "feature-debug")
    val (appDesktop, featureDebug) = children
    val ownMirror = appDesktop.contribute(CrossModuleLeg.JVM)
    featureDebug.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertFalse("own mirror ships via appOwnFingerprintDir, not here", ownMirror.file() in task.classDirs.files)
  }

  /**
   * Why the gather is not filtered by the pusher's dependency graph. An app module may declare
   *
   * ```kotlin
   * if (includeDebugFeature) implementation(project(":feature:debug"))
   * // includeDebugFeature = project.isAnyTaskRequested("run", "hotRunJvm", …)
   * ```
   *
   * The running app was launched by `run` and holds `:feature:debug`; the reload invocation requests
   * `hotswanReloadJvmMain`, so during it `:feature:debug` is not a dependency of `:app-desktop` at all. The graph a
   * reload invocation sees is not the graph the running app was built from, so the gather is build-wide, and
   * over-inclusion (bounded: an untouched sibling contributes zero changed classes) is preferred to a silent stale.
   */
  @Test
  fun `a sibling outside this module's declared dependencies is still gathered`() {
    val (_, children) = build("app-desktop", "feature-debug")
    val (appDesktop, featureDebug) = children
    val debugMirror = featureDebug.contribute(CrossModuleLeg.JVM)

    assertTrue(
      "precondition: `:app-desktop` declares no dependency at all, as during a reload invocation",
      appDesktop.configurations.none { it.dependencies.isNotEmpty() },
    )

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue("the edit must still reach the running app — got ${task.classDirs.files}", debugMirror.file() in task.classDirs.files)
  }

  /** A build with no other instrumented jvm module wires nothing. */
  @Test
  fun `a lone jvm module aggregates nothing`() {
    val (_, children) = build("app-desktop")
    val appDesktop = children.single()
    appDesktop.contribute(CrossModuleLeg.JVM)
    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertEquals(emptySet<File>(), task.classDirs.files)
    assertEquals(emptySet<File>(), task.crossModuleFingerprintDirs.files)
  }

  /**
   * Dependency resolution knows a project by its group and name. With one `group` for every project, `:a:impl` and
   * `:b:impl` are one module to it, and a single graph holding both resolved `:b:impl` as `:a:impl`: its mirror never
   * arrived. The build-wide scope keeps such projects in separate graphs, so both arrive.
   */
  @Test
  fun `two modules with the same group and name both reach a build-wide push`() {
    val (root, children) = build("app-desktop", "a", "b")
    val (appDesktop, a, b) = children
    val aImpl = ProjectBuilder.builder().withParent(a).withName("impl").build()
    val bImpl = ProjectBuilder.builder().withParent(b).withName("impl").build()
    listOf(root, appDesktop, a, b, aImpl, bImpl).forEach { it.group = "com.example" }
    val aMirror = aImpl.contribute(CrossModuleLeg.JVM)
    val bMirror = bImpl.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertEquals(setOf(aMirror.file(), bMirror.file()), task.classDirs.files)
    assertTrue(":b:impl's extract runs too — got ${task.dependencyPaths()}", ":b:impl:extractJvmMainInterpClasses" in task.dependencyPaths())
  }

  @Test
  fun `the build-wide scope never puts two projects with the same name in one graph`() {
    assertEquals(
      listOf(listOf(":a:impl", ":core", ":b:api"), listOf(":b:impl"), listOf(":c:impl")),
      CrossModuleArtifacts.partitionByName(listOf(":a:impl", ":core", ":b:impl", ":b:api", ":c:impl")),
    )
  }

  // ── 4. the producer's decision ──────────────────────────────────────────────────────────────────

  /**
   * Which [CrossModuleLeg] (if any) `applyToCompilation` publishes for each platform. `jvm` maps to `JVM`, `androidJvm`
   * to Android, and platforms with no `.class` push leg publish nothing.
   */
  @Test
  fun `the leg is chosen from the platform type`() {
    assertEquals(CrossModuleLeg.ANDROID, crossModuleLegFor(KotlinPlatformType.androidJvm))
    assertEquals("a jvm compilation publishes the desktop leg", CrossModuleLeg.JVM, crossModuleLegFor(KotlinPlatformType.jvm))
    listOf(KotlinPlatformType.js, KotlinPlatformType.wasm, KotlinPlatformType.native, KotlinPlatformType.common).forEach {
      assertEquals("$it has no .class push leg", null, crossModuleLegFor(it))
    }
  }

  // -- 5. the source policy: the live registration must be the one calling this --------------------

  /**
   * Behaviour cannot see this. Every test above calls the wiring directly, so all of them stay green if the plugin
   * never calls it at all. A source scan is the only assertion that can observe code that never runs.
   *
   * Both ends are pinned: the producer (`applyToCompilation` publishing the mirror, and the test edges the scope needs,
   * for the leg [crossModuleLegFor] decides) and the consumer (the jvm branch of the reload-task registration).
   */
  @Test
  fun `the live registration wires both ends of the desktop channel`() {
    val code = sourceOf("InterpreterCompilerGradlePlugin.kt")

    assertTrue(
      "the reload-task registration must call `wireDesktopCrossModuleAggregation` for a jvm compilation with its own " +
        "classpaths, or `hotswanReload<Jvm>Main` pushes its own module and nothing else",
      code.contains("classpathName = kotlinCompilation.runtimeDependencyConfigurationName,") &&
        code.contains("testClasspathName = testClasspathNameOf(kotlinCompilation),"),
    )
    assertTrue("…and only for a jvm compilation", code.contains("if (isJvmDesktop) {"))
    assertTrue("the mirror must carry the leg the platform decided, not a hardcoded one", code.contains("leg = mirrorLeg,"))
    assertTrue(
      "a jvm module must publish its test edges, the only signal separating a test-support module from one whose " +
        "production edge is merely switched off during this invocation; without them the desktop scope is inert",
      code.contains("CrossModuleArtifacts.publishTestEdges(project, testClasspathNameOf(kotlinCompilation))"),
    )
    assertEquals(
      "`crossModuleLegFor` must be called from the one place that publishes a mirror",
      listOf("InterpreterCompilerGradlePlugin.kt"),
      productionCallersOf("crossModuleLegFor"),
    )
    assertEquals(
      "`wireDesktopCrossModuleAggregation` must be invoked from the live task registration",
      listOf("InterpreterCompilerGradlePlugin.kt"),
      productionCallersOf("wireDesktopCrossModuleAggregation"),
    )
  }

  // ── 6. the scope: the test-only sink exclusion ──────────────────────────────────────────────────

  /**
   * A root + N evaluated `java-library` children. Resolution decides the scope, and an unevaluated project without
   * `java-library` has no classpath to resolve, which would silently take every test in this section down the
   * "undetermined, so aggregate everything" branch and make it vacuous.
   */
  private fun resolvableBuild(vararg childNames: String, properties: String? = null): Pair<Project, List<Project>> {
    val (root, children) = build(*childNames, properties = properties)
    children.forEach { it.pluginManager.apply("java-library") }
    return root to children
  }

  private fun evaluate(vararg projects: Project) =
    projects.forEach { (it as ProjectInternal).evaluate() }

  private fun Project.dependsOnProject(configuration: String, path: String) =
    dependencies.add(configuration, dependencies.project(mapOf("path" to path)))

  /**
   * What `applyToCompilation` publishes for one `jvm()` module, test edges included, with `java-library`'s
   * configuration names standing in for KGP's (KGP is `compileOnly` on this test JVM): the mirror copies the attributes
   * of `runtimeElements`, the test edges read `testRuntimeClasspath`.
   */
  private fun Project.contributeScoped(): Provider<Directory> {
    val extract: TaskProvider<BytecodeExtractorTask> =
      tasks.register("extractJvmMainInterpClasses", BytecodeExtractorTask::class.java)
    val mirror = layout.buildDirectory.dir("hotswan-v2/interp-crossmodule/jvmMain")
    CrossModuleArtifacts.publish(this, CrossModuleLeg.JVM, "", "main", extract, mirror)
    CrossModuleArtifacts.publishTestEdges(this, "testRuntimeClasspath")
    return mirror
  }

  /**
   * The test-only sink and the counter-case, in one build, because real builds contain both.
   *
   * `:test-utils` is test support: a feature's tests declare it, it is a consumer of the modules it helps test, and
   * nothing the app ships depends on it. Aggregating it would pull its compile tasks into the reload, and such a module
   * may not even compile for the JVM target.
   *
   * `:feature-debug` is the module the same rule must not touch: the app module declares it behind
   * `if (project.isAnyTaskRequested("run", ...))`, so the running app holds its classes while the reload invocation
   * sees no edge at all. Both are modules nothing depends on; only a test classpath separates them.
   */
  @Test
  fun `a test-only sink is dropped while a module with no edges at all is kept`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "test-utils", "feature-debug")
    val (appDesktop, feature, testUtils, featureDebug) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    testUtils.dependsOnProject("implementation", ":feature")
    evaluate(appDesktop, feature, testUtils, featureDebug)
    listOf(appDesktop, feature, testUtils, featureDebug).forEach { it.contributeScoped() }

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)
    val dependencies = task.dependencyPaths()

    assertFalse(
      "a module only the TESTS reach must never be compiled by a desktop reload — got $dependencies",
      ":test-utils:extractJvmMainInterpClasses" in dependencies,
    )
    assertTrue(
      "THE COUNTER-CASE: a conditionally-declared module has NO edges during a reload invocation, and the running app " +
        "is holding its classes. Got $dependencies",
      ":feature-debug:extractJvmMainInterpClasses" in dependencies,
    )
    assertTrue("an ordinary production sibling is untouched — got $dependencies", ":feature:extractJvmMainInterpClasses" in dependencies)
  }

  /** The same scope on the payload, and the payload agreeing with the dependencies. */
  @Test
  fun `a test-only sink contributes no classes and no fingerprints`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "test-utils")
    val (appDesktop, feature, testUtils) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    evaluate(appDesktop, feature, testUtils)
    appDesktop.contributeScoped()
    val featureMirror = feature.contributeScoped()
    val testUtilsMirror = testUtils.contributeScoped()

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue("the production sibling still ships — got ${task.classDirs.files}", featureMirror.file() in task.classDirs.files)
    assertFalse("a test-only sink must not ship bytes — got ${task.classDirs.files}", testUtilsMirror.file() in task.classDirs.files)
    assertEquals(
      "bytes and fingerprint dirs must stay the same set, or a fingerprint is promoted for a class that never shipped",
      task.classDirs.files,
      task.crossModuleFingerprintDirs.files,
    )
    assertFalse(
      "…and the dependencies agree with the payload: an excluded module is not rebuilt either",
      ":test-utils:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  /**
   * The reason this leg cannot use the Android leg's filter, asserted rather than commented.
   *
   * Desktop has no app module: `HotReloadService` routes an edit to the module that owns the file, so a design-system
   * edit pushes from that leaf module, whose own closure is tiny next to the app's. A pusher-keyed filter like
   * [wireAndroidCrossModuleAggregation]'s would leave that push aggregating nothing. [desktopTestOnlyProjectPaths] is
   * keyed on the whole build instead, so who pushes cannot change the answer.
   */
  @Test
  fun `a leaf pusher still aggregates every production sibling`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "designsystem", "test-utils")
    val (appDesktop, feature, designsystem, testUtils) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("implementation", ":designsystem")
    feature.dependsOnProject("testImplementation", ":test-utils")
    evaluate(appDesktop, feature, designsystem, testUtils)
    listOf(appDesktop, feature, designsystem, testUtils).forEach { it.contributeScoped() }

    assertEquals(
      "precondition: the leaf's own classpath holds no other project, which is what makes a pusher-keyed filter fatal",
      mapOf(":designsystem" to emptySet<String>()),
      projectEdges(designsystem.configurations.getByName("runtimeClasspath").incoming.resolutionResult.root, "", skipRoot = false),
    )

    val task = designsystem.hotReloadTask("hotswanReloadJvmMain")
    wire(designsystem, task)
    val dependencies = task.dependencyPaths()

    assertTrue(
      "the app module's own changed classes must still reach the running app when a LEAF pushes — got $dependencies",
      ":app-desktop:extractJvmMainInterpClasses" in dependencies,
    )
    assertTrue("…and every production sibling with it — got $dependencies", ":feature:extractJvmMainInterpClasses" in dependencies)
    assertFalse(
      "…while the test-only sink is still excluded, because the rule is not keyed on the pusher — got $dependencies",
      ":test-utils:extractJvmMainInterpClasses" in dependencies,
    )
  }

  /**
   * The application module is a candidate by construction, and only the "voucher must be production-used" conjunct
   * saves it. Without it, one ordinary line (`:e2e` testing the app) would drop `:app-desktop` from every other module's
   * push. `:e2e` is not production-used, so it vouches for nothing; `:feature` is, so it still vouches for
   * `:test-utils`. Both halves in one fixture, because a rule that protected the app by weakening itself would pass the
   * first assertion and fail the second.
   */
  @Test
  fun `a test-only harness cannot vouch away the application module`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "test-utils", "e2e")
    val (appDesktop, feature, testUtils, e2e) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    e2e.dependsOnProject("testImplementation", ":app-desktop")
    evaluate(appDesktop, feature, testUtils, e2e)
    listOf(appDesktop, feature, testUtils, e2e).forEach { it.contributeScoped() }

    val task = feature.hotReloadTask("hotswanReloadJvmMain")
    wire(feature, task)
    val dependencies = task.dependencyPaths()

    assertTrue(
      "an :e2e module that nothing ships must never be evidence that the APP is test-support — got $dependencies",
      ":app-desktop:extractJvmMainInterpClasses" in dependencies,
    )
    assertFalse(
      "…and the rule must still work: :feature IS production-used, so its tests vouch for :test-utils — got $dependencies",
      ":test-utils:extractJvmMainInterpClasses" in dependencies,
    )
  }

  /**
   * A dropped module's own production closure still counts toward `prod`: a module whose only production edge comes
   * from a test-support module (`:helper-only` below) is kept.
   */
  @Test
  fun `a module reached only through a dropped module's production closure is still kept`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "test-utils", "helper-only")
    val (appDesktop, feature, testUtils, helperOnly) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    testUtils.dependsOnProject("implementation", ":helper-only")
    evaluate(appDesktop, feature, testUtils, helperOnly)
    listOf(appDesktop, feature, testUtils, helperOnly).forEach { it.contributeScoped() }

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)
    val dependencies = task.dependencyPaths()

    assertFalse("precondition: :test-utils is still the dropped one — got $dependencies", ":test-utils:extractJvmMainInterpClasses" in dependencies)
    assertTrue(
      "a module whose only production edge comes FROM the dropped module must survive — got $dependencies",
      ":helper-only:extractJvmMainInterpClasses" in dependencies,
    )
  }

  /**
   * The production graph must be read off each module's RUNTIME variant: an `implementation` edge exists only there.
   * `:core` is reached in production only through `:feature`'s `implementation`, and `:feature`'s tests also name it;
   * a graph that took the api variant would lose the production edge and drop a module the running app loads. Pins
   * that the graph's request repeats the pusher classpath's Usage and Category.
   */
  @Test
  fun `a module reached only through an implementation edge is production, not test-only`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "core")
    val (appDesktop, feature, core) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("implementation", ":core")
    feature.dependsOnProject("testImplementation", ":core")
    evaluate(appDesktop, feature, core)
    listOf(appDesktop, feature, core).forEach { it.contributeScoped() }

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "an implementation dependency is production code the running app loads — got ${task.dependencyPaths()}",
      ":core:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  /** A module that production code reaches anywhere is kept, even when tests reach it too. */
  @Test
  fun `a module both production and tests depend on stays in scope`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "shared")
    val (appDesktop, feature, shared) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("implementation", ":shared")
    feature.dependsOnProject("testImplementation", ":shared")
    evaluate(appDesktop, feature, shared)
    listOf(appDesktop, feature, shared).forEach { it.contributeScoped() }

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "a test edge must never outvote a production edge — got ${task.dependencyPaths()}",
      ":shared:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  /**
   * An undetermined production closure disables the whole rule, not just that module's row. A missing closure can only
   * shrink `prod`, which grows the dropped set: the one direction that could drop a module the running app loads.
   * `:odd` publishes a mirror but has no production variant the pusher can resolve, so its edges are unknown.
   */
  @Test
  fun `an undetermined production closure degrades to aggregating every module`() {
    val (root, children) = resolvableBuild("app-desktop", "feature", "test-utils")
    val (appDesktop, feature, testUtils) = children
    val odd = ProjectBuilder.builder().withParent(root).withName("odd").build()
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    evaluate(appDesktop, feature, testUtils, odd)
    listOf(appDesktop, feature, testUtils).forEach { it.contributeScoped() }
    odd.contribute(CrossModuleLeg.JVM)

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "an undetermined closure must not silently empty the payload — got ${task.dependencyPaths()}",
      ":test-utils:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  /** The rule itself, on hand-built edges: nothing to classify, an unresolved entry, and a transitive test reach. */
  @Test
  fun `the rule invents no exclusion and treats an unresolved entry as undetermined`() {
    assertEquals(emptySet<String>(), desktopTestOnlyProjectPaths(emptySet(), emptyMap(), emptyMap()))
    val edges = mapOf(":app" to setOf(":feature"), ":feature" to emptySet(), ":test-utils" to setOf(":fixtures"), ":fixtures" to emptySet())
    val tests = mapOf(":feature" to setOf(":test-utils"))
    assertEquals(
      "`:fixtures` is reached by a production edge (of the dropped `:test-utils`), and every entry's production " +
        "closure counts toward `prod`, so only `:test-utils` goes",
      setOf(":test-utils"),
      desktopTestOnlyProjectPaths(setOf(":app", ":feature", ":test-utils", ":fixtures"), edges, tests),
    )
    assertEquals(
      "a non-entry test-support module still vouches for the entry its production edge reaches",
      setOf(":fixtures"),
      desktopTestOnlyProjectPaths(setOf(":app", ":feature", ":fixtures"), edges, tests),
    )
    assertEquals(
      "an entry with no resolved edges at all makes the whole answer undetermined",
      emptySet<String>(),
      desktopTestOnlyProjectPaths(setOf(":app", ":feature", ":test-utils", ":unresolved"), edges, tests),
    )
    assertEquals(
      "`:app` is a candidate (nothing production-depends on it) and no test vouches against it",
      emptySet<String>(),
      desktopTestOnlyProjectPaths(setOf(":app", ":feature"), edges, emptyMap()),
    )
  }

  /**
   * The partitions keep same-coordinate projects apart among the direct dependencies only. `:feature` sits in the first
   * graph next to `:a:impl` and depends on `:b:impl`, so that graph resolves `:feature -> :b:impl` as `:a:impl`; read as
   * is, `:b:impl` is reached by `:feature`'s tests and by no production edge, and a module the app loads is dropped. A
   * leaf pushes, so its own classpath cannot repair the edge.
   */
  @Test
  fun `a transitive same-coordinate merge leaves the scope undetermined, never a dropped module`() {
    val (root, children) = resolvableBuild("app-desktop", "feature", "designsystem", "a", "b")
    val (appDesktop, feature, designsystem, a, b) = children
    val aImpl = ProjectBuilder.builder().withParent(a).withName("impl").build()
    val bImpl = ProjectBuilder.builder().withParent(b).withName("impl").build()
    listOf(aImpl, bImpl).forEach { it.pluginManager.apply("java-library") }
    (listOf(root, aImpl, bImpl) + children).forEach { it.group = "com.example" }
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("implementation", ":b:impl")
    feature.dependsOnProject("testImplementation", ":b:impl")
    evaluate(appDesktop, feature, designsystem, a, b, aImpl, bImpl)
    listOf(appDesktop, feature, designsystem, aImpl, bImpl).forEach { it.contributeScoped() }

    val task = designsystem.hotReloadTask("hotswanReloadJvmMain")
    wire(designsystem, task)
    val dependencies = task.dependencyPaths()

    val production = designsystem.configurations.getByName("hotswanDesktopProductionGraph").incoming.resolutionResult.root
    assertTrue(
      "precondition: the first production graph merged the twins, or this test proves nothing",
      runCatching { checkNoMergedProjects(production) }.isFailure,
    )
    assertTrue("a module the app loads through :feature must stay in scope, got $dependencies", ":b:impl:extractJvmMainInterpClasses" in dependencies)
  }

  /**
   * Under isolated projects without the settings plugin the build's projects cannot be listed: the scope falls back to
   * the pusher's own classpath, and the reload task carries the note that says why everything else is out of reach.
   */
  @Test
  fun `under isolated projects without the settings plugin the desktop push takes its classpath and the note`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "other", properties = "${IsolatedProjects.DISCOVERY_PROPERTY}=true\n")
    val (appDesktop, feature, other) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    evaluate(appDesktop, feature, other)
    val featureMirror = feature.contributeScoped()
    val otherMirror = other.contributeScoped()

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertEquals(LateModulesNote.isolatedProjects(HotswanBuildConfig.VERSION), task.handOffNote.get())
    assertTrue("the declared dependency still ships, got ${task.classDirs.files}", featureMirror.file() in task.classDirs.files)
    assertFalse("a module off the classpath cannot be listed, got ${task.classDirs.files}", otherMirror.file() in task.classDirs.files)
  }

  /** The kill switch restores aggregate-everything through the same property as the Android leg's. */
  @Test
  fun `the kill switch restores the aggregate-everything scope`() {
    val (_, children) = resolvableBuild("app-desktop", "feature", "test-utils", properties = "$PROP_CROSS_MODULE_SCOPE=all\n")
    val (appDesktop, feature, testUtils) = children
    appDesktop.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    evaluate(appDesktop, feature, testUtils)
    listOf(appDesktop, feature, testUtils).forEach { it.contributeScoped() }

    val task = appDesktop.hotReloadTask("hotswanReloadJvmMain")
    wire(appDesktop, task)

    assertTrue(
      "with the switch on, a test-only sink is aggregated as in the unscoped wiring — got ${task.dependencyPaths()}",
      ":test-utils:extractJvmMainInterpClasses" in task.dependencyPaths(),
    )
  }

  // -- source access (same helpers as AppIdentityWiringTest) --------------------------------------

  private fun productionCallersOf(function: String): List<String> =
    mainSources()
      .filter { f -> Regex("(?<!fun )" + Regex.escape(function) + "\\(").containsMatchIn(sourceOf(f.name)) }
      .map { it.name }
      .sorted()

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

  /**
   * One file's statements, comments stripped, because the KDocs above name every symbol these scans
   * look for and would otherwise make each of them vacuous. Fails on a missing file, since a skipped
   * policy check is indistinguishable from a passing one.
   */
  private fun sourceOf(fileName: String): String {
    val source = File(mainSourceDir(), fileName)
    assertNotNull("$fileName not found in ${mainSourceDir()}", source.takeIf { it.isFile })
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
