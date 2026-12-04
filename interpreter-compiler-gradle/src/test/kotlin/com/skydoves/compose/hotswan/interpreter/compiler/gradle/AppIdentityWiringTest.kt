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
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The wiring that carries an app's identity to the push.
 *
 * `AppIdentityGateTest` covers the rule ([mismatchedAppIdentity]) and the `@TaskAction` that applies
 * it, and every one of its cases sets `expectedApplicationIds` by hand. That leaves a gap: the rule can
 * be right and the task can honour it while the set handed to it is empty on every real Android build,
 * so the wrong-app gate never fires and one app's classes can be delivered into another.
 *
 * So this file drives the production wiring itself, both ends, with only AGP's provider substituted
 * for a plain one:
 *
 *  - [wireApplicationIdentity]: the producing end, called by [AndroidVariantWiring] for every
 *    `ApplicationVariant`. The test hands it a `Provider<String>` where AGP hands it
 *    `ApplicationVariant.applicationId`, which is the entire reason that function takes no AGP type.
 *  - [wireExpectedApplicationIds]: the consuming end, called by `applyToCompilation` for every
 *    module's `hotReload<Comp>` task.
 *
 * Together they are the channel. The source-policy tests at the bottom then guard the one thing
 * behaviour cannot see: that the live callback is the one calling them.
 *
 * Why not `GradleRunner`/TestKit: the only seam TestKit would add is "a real `ApplicationVariant`
 * fires `onVariants`, and AGP's own `applicationId` provider resolves at execution time", and buying it
 * means an Android SDK, an AGP resolution and a full nested build inside a suite that needs none of
 * the three. That seam is verified on a real multi-module AGP project instead.
 */
class AppIdentityWiringTest {

  @get:Rule val tmp = TemporaryFolder()

  /** A root + N children, as the plugin sees a real multi-module build. */
  private fun build(vararg childNames: String): Pair<Project, List<Project>> {
    val root = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).withName("root").build()
    val children = childNames.map {
      ProjectBuilder.builder().withParent(root).withName(it).build()
    }
    return root to children
  }

  private fun Project.hotReloadTask(name: String): HotReloadTask =
    tasks.register(name, HotReloadTask::class.java).get()

  /**
   * Runs the id writers, which in a real build are dependencies of the push: the ids reach other modules as files
   * those tasks write ([CrossModuleArtifacts.publishApplicationId]), and nothing is readable before they run.
   */
  private fun runWriters(vararg projects: Project) = projects.forEach(::runIdWriters)

  private fun HotReloadTask.dependencyTasks(): Set<String> = taskDependencies.getDependencies(this).map { it.path }.toSet()

  // ── the channel, end to end ─────────────────────────────────────────────────────────────────────

  /**
   * One application module: its own `hotReload<Comp>` must end up with both halves, the addressing id
   * and a non-empty authorisation set. An empty set would leave [mismatchedAppIdentity]'s "nothing to
   * disagree with ⇒ deliver" branch as the only one that ever runs on Android.
   */
  @Test
  fun `an application variant's id reaches its own task as BOTH address and authorisation`() {
    val (root, children) = build("app")
    val app = children.single()
    val task = app.hotReloadTask("hotReloadDevDebug")
    wireExpectedApplicationIds(app, task)

    // Before the app names itself the gate is legitimately inert; a library-only build stays here.
    assertEquals(emptySet<String>(), task.expectedApplicationIds.get())

    wireApplicationIdentity(
      project = app,
      variantName = "devDebug",
      hotReloadTaskName = "hotReloadDevDebug",
      applicationId = root.provider { "com.example.app.dev" },
    )
    assertTrue(
      "the writer must be a dependency of the push, or the file it reads does not exist yet — got ${task.dependencyTasks()}",
      ":app:hotswanWriteDevDebugApplicationId" in task.dependencyTasks(),
    )
    runWriters(app)

    assertEquals(
      "addressing: the task must know which app's files/hotswan_v2_port to read",
      "com.example.app.dev",
      task.applicationId.orNull,
    )
    assertEquals(
      "AUTHORISATION: an empty set here disables the wrong-app gate — " +
        "it has nothing to compare the heartbeat against and delivers to anyone.",
      setOf("com.example.app.dev"),
      task.expectedApplicationIds.get(),
    )
    // ...and the two halves must agree, since they came from the same provider.
    assertFalse(
      "a push to this build's own app must never be refused",
      mismatchedAppIdentity(task.expectedApplicationIds.get(), task.applicationId.orNull) != null,
    )
  }

  /**
   * The gate is only worth anything if it refuses. Same wiring, a foreign peer: the rule the
   * `@TaskAction` applies must say no.
   */
  @Test
  fun `with the wiring live, a foreign peer is a proven mismatch`() {
    val (root, children) = build("app")
    val app = children.single()
    val task = app.hotReloadTask("hotReloadDevDebug")
    wireExpectedApplicationIds(app, task)
    val id = root.provider { "com.example.app.dev" }
    wireApplicationIdentity(app, "devDebug", "hotReloadDevDebug", id)
    runWriters(app)

    assertEquals(
      "a push from one app's build into a different app on the same device",
      "com.example.other",
      mismatchedAppIdentity(task.expectedApplicationIds.get(), "com.example.other"),
    )
  }

  /**
   * The cross-project half, which is the only reason the registry exists. A library module's task is
   * configured in its own project and cannot see the app's variants; it authorises against the
   * build-wide set. Also pins the ordering that motivated the lazy `convention`: the library is wired
   * first, before any app has named itself, and must still end up with the full set.
   */
  @Test
  fun `a library module's task authorises against every application module in the build`() {
    val (root, children) = build("app", "app-catalog", "feature-home")
    val (app, catalog, library) = children

    // Library configured first: the configure-on-demand / evaluation-order case.
    val libTask = library.hotReloadTask("hotReloadDebug")
    wireExpectedApplicationIds(library, libTask)

    wireApplicationIdentity(app, "demoDebug", "hotReloadDemoDebug", root.provider { "com.example.app.demo.debug" })
    wireApplicationIdentity(catalog, "debug", "hotReloadDebug", root.provider { "com.example.catalog" })
    assertTrue(
      "every app's writer is a dependency of a library's push — got ${libTask.dependencyTasks()}",
      libTask.dependencyTasks().containsAll(
        setOf(":app:hotswanWriteDemoDebugApplicationId", ":app-catalog:hotswanWriteDebugApplicationId"),
      ),
    )
    runWriters(app, catalog)

    assertEquals(
      "a library is shared by every app in the build, so any of them is a legitimate destination",
      setOf("com.example.app.demo.debug", "com.example.catalog"),
      libTask.expectedApplicationIds.get(),
    )
    // The addressing half must not leak across projects: `wireApplicationIdentity` name-matches
    // within its own project, so `:app-catalog`'s `hotReloadDebug` and `:feature-home`'s
    // `hotReloadDebug` share a name and must not share an applicationId.
    assertEquals("a library module addresses nobody", null, libTask.applicationId.orNull)
  }

  /**
   * Several variants of one app, and re-configuration, must not multiply or drop entries: the
   * registry's dedupe key is (project, variant). A flavoured app contributes one id per variant, and
   * `demoDebug`/`demoRelease` are genuinely different installed ids.
   */
  @Test
  fun `variants compose, duplicates do not`() {
    val (root, children) = build("app")
    val app = children.single()
    val task = app.hotReloadTask("hotReloadDemoDebug")
    wireExpectedApplicationIds(app, task)

    wireApplicationIdentity(app, "demoDebug", "hotReloadDemoDebug", root.provider { "com.x.demo.debug" })
    wireApplicationIdentity(app, "demoRelease", "hotReloadDemoRelease", root.provider { "com.x.demo" })
    // Re-configuration of the same variant (idempotency) must contribute nothing new.
    wireApplicationIdentity(app, "demoDebug", "hotReloadDemoDebug", root.provider { "SHOULD-BE-IGNORED" })
    runWriters(app)

    assertEquals(
      "AUTHORISATION keeps the first id per (project, variant): the re-record contributes nothing, so a " +
        "re-configured build cannot grow the set it authorises against",
      setOf("com.x.demo.debug", "com.x.demo"),
      task.expectedApplicationIds.get(),
    )
    // Addressing is last-write-wins (`Property.set`), where authorisation is first-write-wins (one writer
    // per variant). The difference is unreachable in production because AGP's `onVariants`
    // fires exactly once per variant, so it is documented here rather than asserted away.
    assertEquals(
      "documents the asymmetry rather than hiding it",
      "SHOULD-BE-IGNORED",
      task.applicationId.orNull,
    )
  }

  /**
   * An id AGP cannot resolve must leave the gate inert, never refuse: the channel degrades to ∅ on
   * purpose. Pinned because the degrade is silent; `HotReloadMarkers.unauthorised` reports the
   * resulting ∅ when a peer has named itself, so it cannot hide.
   */
  @Test
  fun `an unresolvable or blank id degrades to an inert gate, not to a refusal`() {
    val (root, children) = build("app")
    val app = children.single()
    val task = app.hotReloadTask("hotReloadDebug")
    wireExpectedApplicationIds(app, task)

    wireApplicationIdentity(app, "debug", "hotReloadDebug", root.provider { null })
    wireApplicationIdentity(app, "blank", "hotReloadBlank", root.provider { "   " })
    wireApplicationIdentity(app, "boom", "hotReloadBoom", root.provider { error("AGP said no") })
    runWriters(app)

    assertEquals(emptySet<String>(), task.expectedApplicationIds.get())
    assertEquals(
      "inert, not refusing",
      null,
      mismatchedAppIdentity(task.expectedApplicationIds.get(), "com.anyone"),
    )
  }

  /**
   * Under isolated projects without the settings plugin no project can list the others, and an application module must
   * still authorise its own ids: they need no other project. Returning early there left the push's identity gate empty.
   */
  @Test
  fun `an app module authorises its own ids when the build's projects cannot be listed`() {
    val (root, children) = build("app")
    val app = children.single()
    val task = app.hotReloadTask("hotReloadDebug")
    wireExpectedApplicationIds(app, task, discoveredPaths = null)
    wireApplicationIdentity(app, "debug", "hotReloadDebug", root.provider { "com.example.app" })
    runWriters(app)

    assertEquals(setOf("com.example.app"), task.expectedApplicationIds.get())
  }

  // ── the source policy: the live callback must be the one wired ───────────────────────────────────

  /**
   * [AndroidVariantWiring] exists because Gradle decorates a plugin class via
   * `Class.getDeclaredMethods()`, which eagerly resolves every declared descriptor, so an AGP type
   * anywhere in [InterpreterCompilerGradlePlugin]'s own members (including the synthetic `$lambda$N`
   * of an AGP-typed body) breaks plugin creation for a consumer without AGP. A leftover copy of the
   * callback in the plugin class would also be unreachable, so wiring added to it would never run.
   *
   * This scan fails if a second AGP variant callback ever appears in the plugin class. It is a
   * source-policy scan, like those in `HotReloadMarkerContractTest` and `AppIdentityGateTest`, because
   * the condition is a property of the source and no runtime assertion can observe code that never runs.
   */
  @Test
  fun `the plugin class declares no AGP variant callback of its own`() {
    val code = sourceOf("InterpreterCompilerGradlePlugin.kt")
    assertFalse(
      "`onVariants` must appear ONLY in AndroidVariantWiring.kt. A copy here is unreachable (the " +
        "two call sites go through `AndroidVariantWiring.`) AND a load-time hazard, and such a " +
        "copy can silently swallow the identity wiring:\n",
      code.contains("onVariants"),
    )
    assertFalse(
      "`wireClassTransform` must have exactly one definition, in AndroidVariantWiring.kt",
      code.contains("fun wireClassTransform"),
    )
    assertFalse(
      "no AGP variant type may be named in this file's statements",
      code.contains("ApplicationVariant") || code.contains("AndroidComponentsExtension"),
    )
  }

  /**
   * ...and the live callback must actually call the wiring. Behaviour cannot see this: every test
   * above calls [wireApplicationIdentity] directly, so an unreachable caller would look the same.
   *
   * Also pins that [AndroidVariantWiring] does not set `applicationId` on its own: that lone
   * statement, without its authorisation sibling, sets the address but leaves the gate empty.
   */
  @Test
  fun `the live variant callback wires BOTH halves through the one function`() {
    val code = sourceOf("AndroidVariantWiring.kt")

    val at = code.indexOf("as? ApplicationVariant")
    assertTrue("the ApplicationVariant branch was not found — did it get renamed?", at > 0)
    val branch = code.substring(at, minOf(code.length, at + 600))
    assertTrue(
      "the live callback must call `wireApplicationIdentity` — the function that performs the " +
        "addressing AND the authorisation halves together:\n$branch",
      branch.contains("wireApplicationIdentity("),
    )
    assertFalse(
      "`applicationId.set(` must NOT be spelled out here. One statement doing half the job, with " +
        "the other half in a file a refactor can leave behind, is exactly how a push reaches " +
        "the wrong app:\n$branch",
      code.contains("applicationId.set("),
    )

    // Guard the guard from both sides: the producing call must exist exactly once in production
    // source, and `publishApplicationId` must have exactly one caller, [wireApplicationIdentity].
    // `(?<!fun )` excludes the declaration, or this scan is vacuous: CrossModuleArtifacts.kt would
    // match its own `fun publishApplicationId(` and stay green with every call site deleted.
    val callers = mainSources()
      .filter { f -> Regex("(?<!fun )publishApplicationId\\(").containsMatchIn(sourceOf(f.name)) }
      .map { it.name }
      .sorted()
    assertEquals(
      "`publishApplicationId` must be called from exactly one place, and that place is the function " +
        "that also does the addressing. One caller is not enough when it is unreachable.",
      listOf("CrossModuleWiring.kt"),
      callers,
    )
    val invokers = mainSources()
      .filter { f -> Regex("(?<!fun )wireApplicationIdentity\\(").containsMatchIn(sourceOf(f.name)) }
      .map { it.name }
      .sorted()
    assertEquals(
      "`wireApplicationIdentity` must be invoked from exactly one production call site: the live " +
        "AGP variant callback. (`CrossModuleWiring.kt` only DEFINES it, so `fun ` is excluded.)",
      listOf("AndroidVariantWiring.kt"),
      invokers,
    )
  }

  /**
   * The consuming end has the same failure mode: a `hotReload<Comp>` whose `expectedApplicationIds`
   * is never pointed at the channel authorises against ∅ forever.
   */
  @Test
  fun `every hotReload task is pointed at the identity channel`() {
    val code = sourceOf("InterpreterCompilerGradlePlugin.kt")
    assertTrue(
      "`applyToCompilation` must call `wireExpectedApplicationIds(project, task)` for the task it " +
        "registers, or that module's push has no authorisation set at all",
      code.contains("wireExpectedApplicationIds(project, task)"),
    )
  }

  // ── source access ───────────────────────────────────────────────────────────────────────────────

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
   * One file's statements, comments stripped, because KDocs may name `onVariants`,
   * `ApplicationVariant` and `applicationId.set(` and would otherwise trip every scan above. Same
   * shape as `AppIdentityGateTest.hotReloadTaskCode`; fails hard when the file is missing, since a
   * skipped policy check is indistinguishable from a passing one.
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
