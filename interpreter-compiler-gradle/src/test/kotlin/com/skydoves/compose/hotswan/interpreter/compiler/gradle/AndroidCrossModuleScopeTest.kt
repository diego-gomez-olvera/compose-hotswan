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

import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Android reload's scope: the app's `hotReload<V>` aggregates the mirrors of the modules on the app's runtime
 * classpath ([CrossModuleArtifacts.onClasspath]), not every instrumented module in the build.
 *
 * Taking every module made a module that merely existed in the build a compile dependency of the reload. A
 * test-support module the app does not ship (and which may not even compile) would then break hot reload on an app
 * whose `assemble` is green.
 *
 * The project shape reproduced here: `:app → :feature` (production), `:feature → :test-utils` (test only),
 * `:test-utils → :feature` (a test-support module is a consumer of the modules it helps test).
 * [theConfigTimeWalkCannotExpressThisScopeButTheResolvedGraphCan] shows why the module set has to come from
 * resolution and not from [collectDependencyProjectPaths], which this shape defeats.
 *
 * The mirrors arrive as artifacts, so these tests publish them the way `applyToCompilation` does and assert on what
 * Gradle resolves: the task's dependencies and its `classDirs`.
 */
class AndroidCrossModuleScopeTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * A root + N `java-library` children, evaluated: resolution is the whole point here, and an unevaluated
   * project contributes neither dependencies nor a resolvable classpath.
   */
  private fun build(vararg childNames: String, properties: String? = null): Pair<Project, List<Project>> {
    val dir = tmp.newFolder()
    properties?.let { File(dir, "gradle.properties").writeText(it) }
    val root = ProjectBuilder.builder().withProjectDir(dir).withName("root").build()
    val children = childNames.map { ProjectBuilder.builder().withParent(root).withName(it).build() }
    children.forEach { it.pluginManager.apply("java-library") }
    return root to children
  }

  private fun evaluate(vararg projects: Project) =
    projects.forEach { (it as ProjectInternal).evaluate() }

  private fun Project.dependsOnProject(configuration: String, path: String) =
    dependencies.add(configuration, dependencies.project(mapOf("path" to path)))

  private fun Project.hotReloadTask(name: String): HotReloadTask =
    tasks.register(name, HotReloadTask::class.java).get()

  /** What `applyToCompilation` publishes for one instrumented compilation. */
  private fun Project.contribute(compilationName: String = "main"): Provider<Directory> {
    val extract: TaskProvider<BytecodeExtractorTask> =
      tasks.register("extractInterpClasses${compilationName.replaceFirstChar { it.uppercase() }}", BytecodeExtractorTask::class.java)
    val mirror = layout.buildDirectory.dir("hotswan-v2/interp-crossmodule/$compilationName")
    CrossModuleArtifacts.publish(
      project = this,
      leg = CrossModuleLeg.ANDROID,
      targetName = "",
      compilationName = compilationName,
      extractTask = extract,
      mirror = mirror,
    )
    return mirror
  }

  private fun HotReloadTask.dependencyTasks(): Set<String> = taskDependencies.getDependencies(this).map { it.path }.toSet()

  private fun Provider<Directory>.file(): File = get().asFile

  /** `java-library`'s runtime-then-compile classpath, the shape the plugin passes for a variant. */
  private val classpaths = listOf("runtimeClasspath", "compileClasspath")

  private fun wire(app: Project, task: HotReloadTask, classpathNames: List<String> = classpaths) =
    wireAndroidCrossModuleAggregation(
      project = app,
      task = task,
      compilationName = "devDebug",
      classpathConfigurationNames = classpathNames,
    )

  // ── 1. the graph-shape assertion ────────────────────────────────────────────────────────────────

  /**
   * A reload must not compile a module outside the app's closure.
   *
   * `:test-utils` is in the build, carries the plugin (it is an ordinary Compose library as far as Gradle
   * can tell) and has published its mirror, and the app must still never depend on it, because nothing
   * the app ships uses it.
   */
  @Test
  fun `a module outside the app's closure is not a dependency of the reload`() {
    val (_, children) = build("app", "feature", "test-utils")
    val (app, feature, testUtils) = children
    app.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    testUtils.dependsOnProject("implementation", ":feature")
    evaluate(app, feature, testUtils)
    feature.contribute()
    testUtils.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    val dependencies = task.dependencyTasks()

    assertTrue(
      "the app's OWN dependency must still be rebuilt by the reload invocation alone — got $dependencies",
      ":feature:extractInterpClassesMain" in dependencies,
    )
    assertFalse(
      "a test-support module the app does not use must never be compiled by a reload. Such an edge can pull a " +
        "whole test-support tree into the graph and make hot reload impossible on an app that assembles fine. " +
        "Got $dependencies",
      ":test-utils:extractInterpClassesMain" in dependencies,
    )
  }

  /** The same scope, on the payload: an out-of-closure module contributes no bytes either. */
  @Test
  fun `a module outside the app's closure contributes no classes and no fingerprints`() {
    val (_, children) = build("app", "feature", "test-utils")
    val (app, feature, testUtils) = children
    app.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    evaluate(app, feature, testUtils)
    val featureMirror = feature.contribute()
    val testUtilsMirror = testUtils.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)

    assertTrue(
      "the in-closure module still ships its changed-class mirror — got ${task.classDirs.files}",
      featureMirror.file() in task.classDirs.files,
    )
    assertFalse(
      "an out-of-closure module must not ship bytes — got ${task.classDirs.files}",
      testUtilsMirror.file() in task.classDirs.files,
    )
    assertEquals(
      "bytes and fingerprint dirs must stay the same set, or the cross-module filter promotes a fingerprint for a class " +
        "that never shipped",
      task.classDirs.files,
      task.crossModuleFingerprintDirs.files,
    )
  }

  /**
   * A transitive production dependency is in scope. The closure is the app's whole runtime graph, not its
   * direct dependencies: `:app → :feature → :design` must all reload.
   */
  @Test
  fun `a transitive production dependency stays in scope`() {
    val (_, children) = build("app", "feature", "design")
    val (app, feature, design) = children
    app.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("api", ":design")
    evaluate(app, feature, design)
    feature.contribute()
    design.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    val dependencies = task.dependencyTasks()

    assertTrue("depth-1 — got $dependencies", ":feature:extractInterpClassesMain" in dependencies)
    assertTrue("depth-2 — got $dependencies", ":design:extractInterpClassesMain" in dependencies)
  }

  /**
   * Each library publishes one mirror per variant, and the app must get the one AGP would pick for it. The mirrors
   * copy the attributes of the library's own runtime elements and the view copies the app classpath's, so the
   * matching is the library matching itself; without the copy, debug and release are ambiguous and lenient
   * resolution turns that into no module at all.
   */
  @Test
  fun `the app gets the variant of a library its own build type selects`() {
    val buildType = Attribute.of("test.buildType", String::class.java)
    val (_, children) = build("app", "feature")
    val (app, feature) = children
    for (bt in listOf("debug", "release")) {
      feature.configurations.create("${bt}RuntimeElements") { c ->
        c.isCanBeConsumed = true
        c.isCanBeResolved = false
        c.attributes.attribute(Usage.USAGE_ATTRIBUTE, feature.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        c.attributes.attribute(buildType, bt)
      }
    }
    val debugClasspath = app.configurations.create("debugRuntimeClasspath") { c ->
      c.isCanBeConsumed = false
      c.isCanBeResolved = true
      c.attributes.attribute(Usage.USAGE_ATTRIBUTE, app.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
      c.attributes.attribute(buildType, "debug")
    }
    app.dependencies.add(debugClasspath.name, app.dependencies.project(mapOf("path" to ":feature")))
    evaluate(app, feature)
    val debugMirror = feature.contribute("debug")
    val releaseMirror = feature.contribute("release")

    val task = app.hotReloadTask("hotReloadDebug")
    wire(app, task, listOf("debugRuntimeClasspath"))

    assertEquals("exactly the debug mirror — got ${task.classDirs.files}", setOf(debugMirror.file()), task.classDirs.files)
    assertFalse(releaseMirror.file() in task.classDirs.files)
    assertTrue(":feature:extractInterpClassesDebug" in task.dependencyTasks())
  }

  // ── 2. why resolution, and not the config-time walk ─────────────────────────────────────────────

  /**
   * The scope is resolved, not walked: a walk over declared dependencies of every configuration reaches
   * `:test-utils` through `:feature`'s test configuration, while a runtime classpath never extends a test
   * configuration, so the resolved scope is test-free by construction rather than by a heuristic over
   * configuration names.
   */
  @Test
  fun `the scope comes from resolution, which a test configuration never reaches`() {
    val (_, children) = build("app", "feature", "test-utils")
    val (app, feature, testUtils) = children
    app.dependsOnProject("implementation", ":feature")
    feature.dependsOnProject("testImplementation", ":test-utils")
    testUtils.dependsOnProject("implementation", ":feature")
    evaluate(app, feature, testUtils)
    val featureMirror = feature.contribute()
    testUtils.contribute()
    assertTrue(
      "arrange: a declared-dependency walk would reach :test-utils",
      feature.configurations.any { c -> c.dependencies.any { it is org.gradle.api.artifacts.ProjectDependency && it.path == ":test-utils" } },
    )

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    assertEquals("the resolved scope is the production dependency and nothing else", setOf(featureMirror.file()), task.classDirs.files)
  }

  /**
   * `compileOnly(project(…))` is out of scope on purpose: the running app cannot load those classes, so a
   * reload has no reason to compile that module. Runtime is consulted before compile for exactly this.
   */
  @Test
  fun `the scope is the runtime classpath, not the compile classpath`() {
    val (_, children) = build("app", "shipped", "compile-only")
    val (app, shipped, compileOnly) = children
    app.dependsOnProject("implementation", ":shipped")
    app.dependsOnProject("compileOnly", ":compile-only")
    evaluate(app, shipped, compileOnly)
    val shippedMirror = shipped.contribute()
    compileOnly.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    assertEquals(setOf(shippedMirror.file()), task.classDirs.files)
  }

  // ── 3. lenient, fail-safe, kill switch ──────────────────────────────────────────────────────────

  /**
   * A module without HotSwan is on most classpaths (a `:core:model` without Compose). It has no mirror variant, and
   * that must cost nothing: the other modules still arrive.
   */
  @Test
  fun `a module without HotSwan on the classpath is skipped, not a failure`() {
    val (_, children) = build("app", "feature", "model")
    val (app, feature, model) = children
    app.dependsOnProject("implementation", ":feature")
    app.dependsOnProject("implementation", ":model")
    evaluate(app, feature, model)
    val featureMirror = feature.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    assertEquals(setOf(featureMirror.file()), task.classDirs.files)
  }

  /**
   * Lenient resolution must only forgive "this module has no HotSwan variant", and must report an ambiguity, which it
   * would otherwise turn into a module that silently never reloads. Checked against the exceptions Gradle itself
   * raises, in both scopes: reselection on a classpath leaves a module without the variant out with no failure at
   * all, while the build-wide scope reports it as a failure the classifier must forgive.
   */
  @Test
  fun `only a missing HotSwan variant is forgiven, an ambiguous one is not`() {
    val (_, children) = build("app", "plain", "ambiguous")
    val (app, plain, ambiguous) = children
    app.dependsOnProject("implementation", ":plain")
    app.dependsOnProject("implementation", ":ambiguous")
    evaluate(app, plain, ambiguous)
    for (bt in listOf("debug", "release")) {
      ambiguous.configurations.create("hotswanCrossModule$bt") { c ->
        c.isCanBeConsumed = true
        c.isCanBeResolved = false
        c.attributes.attribute(Usage.USAGE_ATTRIBUTE, ambiguous.objects.named(Usage::class.java, CrossModuleArtifacts.USAGE_NAME))
        c.attributes.attribute(Category.CATEGORY_ATTRIBUTE, ambiguous.objects.named(Category::class.java, CrossModuleArtifacts.CATEGORY_NAME))
        c.attributes.attribute(CrossModuleArtifacts.CHANNEL_ATTRIBUTE, CrossModuleArtifacts.Channel.ANDROID_MIRROR.value)
        c.outgoing.artifact(ambiguous.layout.buildDirectory.dir(bt))
      }
    }
    val hotswan: (org.gradle.api.attributes.AttributeContainer) -> Unit = {
      it.attribute(Usage.USAGE_ATTRIBUTE, app.objects.named(Usage::class.java, CrossModuleArtifacts.USAGE_NAME))
      it.attribute(Category.CATEGORY_ATTRIBUTE, app.objects.named(Category::class.java, CrossModuleArtifacts.CATEGORY_NAME))
      it.attribute(CrossModuleArtifacts.CHANNEL_ATTRIBUTE, CrossModuleArtifacts.Channel.ANDROID_MIRROR.value)
    }
    val onClasspath = app.configurations.getByName("runtimeClasspath").incoming.artifactView { v ->
      v.withVariantReselection()
      v.lenient(true)
      v.attributes(hotswan)
    }.artifacts.failures
    assertEquals("reselection fails only the ambiguous module — got $onClasspath", 1, onClasspath.size)
    assertFalse("an ambiguity must be reported", CrossModuleArtifacts.isNoHotSwanVariant(onClasspath.single()))

    val everyProject = app.configurations.create("everyProject") { c ->
      c.isCanBeConsumed = false
      c.isCanBeResolved = true
      hotswan(c.attributes)
      listOf(":plain", ":ambiguous").forEach { c.dependencies.add(app.dependencies.project(mapOf("path" to it))) }
    }
    val buildWideView = everyProject.incoming.artifactView { it.lenient(true) }.artifacts
    val buildWide = buildWideView.failures
    val selected = buildWideView.artifacts.map { "${it.variant.displayName} ${it.file.name}" }
    val graph = everyProject.incoming.resolutionResult.root.dependencies.map { d ->
      d.toString() + " -> " + ((d as? org.gradle.api.artifacts.result.ResolvedDependencyResult)?.resolvedVariant?.displayName ?: "unresolved")
    }
    assertEquals("build-wide fails both — got $buildWide; selected $selected; graph $graph", 2, buildWide.size)
    val forgiven = buildWide.filter(CrossModuleArtifacts::isNoHotSwanVariant)
    assertEquals("only :plain's missing variant is forgiven — got ${buildWide.map { it.causes() }}", 1, forgiven.size)
    assertTrue(forgiven.single().causes(), ":plain" in forgiven.single().causes())
  }

  private fun Throwable.causes(): String =
    generateSequence(this) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message?.lineSequence()?.first()}" }

  /**
   * A module without HotSwan must hand a build-wide reload nothing, neither bytes nor tasks to run. Gradle treats an
   * attribute a variant does not declare as compatible, so each guard gets a module only it can stop:
   *  - `:docs` declares a Category but no Usage. Requested by Usage alone (a `java-library` answered that way with its
   *    `mainSourceElements`, source folders and all), it matches; the Category request refuses it, and without that
   *    refusal its task would run as part of every reload.
   *  - `:odd` declares neither, only an unrelated attribute, so no attribute request can refuse it; only the filter on
   *    [CrossModuleArtifacts.CHANNEL_ATTRIBUTE] keeps its files out of the payload.
   */
  @Test
  fun `a module without HotSwan hands a build-wide reload nothing`() {
    val (root, children) = build("app", "feature", "plain", "odd")
    val (app, feature, plain, odd) = children
    // No `java-library` here: its own `mainSourceElements` also declares no Usage and would make the match ambiguous,
    // hiding what the Category request is for.
    val docs = ProjectBuilder.builder().withParent(root).withName("docs").build()
    val docsTask = docs.tasks.register("writeDocs")
    docs.configurations.create("docsElements") { c ->
      c.isCanBeConsumed = true
      c.isCanBeResolved = false
      c.attributes.attribute(Category.CATEGORY_ATTRIBUTE, docs.objects.named(Category::class.java, Category.DOCUMENTATION))
      c.outgoing.artifact(docs.layout.buildDirectory.dir("docs")) { it.builtBy(docsTask) }
    }
    odd.configurations.create("oddElements") { c ->
      c.isCanBeConsumed = true
      c.isCanBeResolved = false
      c.attributes.attribute(Attribute.of("test.unrelated", String::class.java), "x")
      c.outgoing.artifact(odd.layout.buildDirectory.dir("odd"))
    }
    evaluate(app, feature, plain, docs, odd)
    val featureMirror = feature.contribute()

    val mirrors = CrossModuleArtifacts.buildWide(
      project = app,
      configurationName = "everyMirror",
      paths = listOf(":", ":app", ":feature", ":plain", ":docs", ":odd"),
      attributeSource = null,
      channel = CrossModuleArtifacts.Channel.ANDROID_MIRROR,
    )
    assertEquals("only HotSwan's mirror ships", setOf(featureMirror.file()), mirrors.files)
    val task = app.hotReloadTask("hotReloadDevDebug")
    task.classDirs.from(mirrors)
    assertFalse(
      "a module's unrelated variant must not make the reload run its tasks — got ${task.dependencyTasks()}",
      ":docs:writeDocs" in task.dependencyTasks(),
    )
  }

  /**
   * Without a resolvable classpath the scope is build-wide, and that direction is deliberate: under-inclusion is a
   * silently stale reload, over-inclusion only costs time.
   */
  @Test
  fun `without a resolvable classpath every module is aggregated`() {
    val (_, children) = build("app", "feature")
    val (app, feature) = children
    evaluate(app, feature)
    feature.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task, listOf("noSuchConfiguration"))
    assertTrue(
      "an undetermined scope must not silently empty the payload — got ${task.dependencyTasks()}",
      ":feature:extractInterpClassesMain" in task.dependencyTasks(),
    )
  }

  // ── 4. included builds: the invariant that is not free ──────────────────────────────────────────

  /**
   * `buildTreePath - projectPath`, the string arithmetic that keeps an included build's projects out of the scope
   * ([CrossModuleArtifacts]' local-project filter and the desktop scope's graph walk).
   *
   * `ProjectBuilder` cannot construct a composite build, which is why the arithmetic is a separate function.
   */
  @Test
  fun `the build prefix is derived from the two paths, or refused`() {
    assertEquals("root build — prefix empty, walk unchanged", "", buildPrefixOf(":app", ":app"))
    assertEquals("nested project in the root build", "", buildPrefixOf(":core:ui", ":core:ui"))
    assertEquals("app inside included build `foo`", ":foo", buildPrefixOf(":foo:app", ":app"))
    assertEquals("nested project inside `foo`", ":foo", buildPrefixOf(":foo:core:ui", ":core:ui"))
    assertEquals("root project of the root build", "", buildPrefixOf(":", ":"))
    assertNull(
      "an included build's OWN root project — `:foo` does not end with `:`, so the subtraction is " +
        "refused and the caller degrades to the root-build walk rather than inventing a prefix",
      buildPrefixOf(":foo", ":"),
    )
    assertNull("unrelated paths yield no prefix", buildPrefixOf(":foo:app", ":other"))
  }

  /**
   * The kill switch `-Photswan.crossModuleScope=all` turns scoping off: every project in the build is asked for its
   * mirror, so `:test-utils` is a dependency of the reload again.
   */
  @Test
  fun `the kill switch restores the aggregate-everything scope`() {
    val (_, children) = build("app", "feature", "test-utils", properties = "$PROP_CROSS_MODULE_SCOPE=all\n")
    val (app, feature, testUtils) = children
    app.dependsOnProject("implementation", ":feature")
    evaluate(app, feature, testUtils)
    feature.contribute()
    testUtils.contribute()

    val task = app.hotReloadTask("hotReloadDevDebug")
    wire(app, task)
    val dependencies = task.dependencyTasks()
    assertTrue("got $dependencies", ":feature:extractInterpClassesMain" in dependencies)
    assertTrue(
      "with the switch on, an out-of-closure module is aggregated as in the unscoped wiring — got $dependencies",
      ":test-utils:extractInterpClassesMain" in dependencies,
    )
  }
}
