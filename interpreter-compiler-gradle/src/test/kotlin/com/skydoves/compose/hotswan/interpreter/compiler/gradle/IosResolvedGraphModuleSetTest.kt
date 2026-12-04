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
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The iOS silent-stale gate's module set comes from the compile's resolved dependency graph, never from a
 * configuration-time walk over other projects (which isolated projects forbids, and which could not expand through a
 * sibling Gradle had not evaluated yet: `:app → :ui → :design` stopped at `:ui`). An omitted module is fail-open for
 * the gate: its declarations are in neither `current` nor the baseline, so an edit to one is allowed vacuously and the
 * host reports a success the screen contradicts.
 *
 * The plugin reads the dependency modules' manifests as artifacts they publish, resolved from the entry's compile
 * classpath ([thePublishedManifestsOfEveryTransitiveDependencyArriveThroughTheCompileClasspath]); the task's own
 * graph walk ([projectPathsFromResolvedGraphs]) is checked on a real three-project build too.
 */
class IosResolvedGraphModuleSetTest {

  // ---- 1. the traversal itself (cycles / diamonds / depth / external modules) ----

  /** A toy resolved-graph node: [path] is null for an external module (a Maven coordinate). */
  private class Node(val id: String, val path: String?, val children: MutableList<Node> = mutableListOf())

  private fun walk(vararg roots: Node): Set<String> =
    collectProjectPaths(
      roots = roots.toList(),
      childrenOf = { it.children },
      projectPathOf = { it.path },
      identityOf = { it.id },
    )

  @Test
  fun `the walk reaches an arbitrarily deep chain`() {
    // :app → :ui → :design → :tokens: depth 3, a level the config-time walk cannot reach.
    val tokens = Node("d", ":tokens")
    val design = Node("c", ":design", mutableListOf(tokens))
    val ui = Node("b", ":ui", mutableListOf(design))
    val app = Node("a", ":app", mutableListOf(ui))
    assertEquals(setOf(":app", ":ui", ":design", ":tokens"), walk(app))
  }

  @Test
  fun `external modules contribute nothing and do not break the walk`() {
    val external = Node("m", null) // e.g. org.jetbrains.compose:runtime
    val ui = Node("b", ":ui", mutableListOf(external))
    val app = Node("a", ":app", mutableListOf(ui, external))
    assertEquals(setOf(":app", ":ui"), walk(app))
  }

  @Test
  fun `a diamond is visited once and a cycle terminates`() {
    // A real graph is a DAG with shared nodes; dependency substitution can even present a cycle. A naive walk
    // would revisit (or never terminate); the identity-keyed visited set is what makes it safe.
    val shared = Node("s", ":shared")
    val left = Node("l", ":left", mutableListOf(shared))
    val right = Node("r", ":right", mutableListOf(shared))
    val app = Node("a", ":app", mutableListOf(left, right))
    shared.children.add(app) // cycle back to the root
    assertEquals(setOf(":app", ":left", ":right", ":shared"), walk(app))
  }

  @Test
  fun `several roots are unioned (two iOS-simulator targets)`() {
    val armDep = Node("x", ":ui")
    val x64Dep = Node("y", ":ui-x64")
    assertEquals(
      setOf(":app", ":ui", ":app-x64", ":ui-x64"),
      walk(
        Node("a", ":app", mutableListOf(armDep)),
        Node("b", ":app-x64", mutableListOf(x64Dep)),
      ),
    )
  }

  @Test
  fun `no roots yields nothing (the task then keeps the previous direct-dependency wiring)`() {
    assertEquals(emptySet<String>(), walk())
  }

  // ---- 2. the depth-2 case, on a real Gradle build with a real resolution ----

  @Test
  fun depth2ModuleIsInTheResolvedGraphWhateverTheEvaluationOrder() {
    // A real three-project build: :app → :ui → :design (`api`, so :design is on :app's compileClasspath). `:ui`'s
    // own dependency is declared during `:ui`'s evaluation, as a build script's `dependencies { }` block is.
    val root = ProjectBuilder.builder().withName("root").build()
    val design = ProjectBuilder.builder().withName("design").withParent(root).build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    listOf(design, ui, app).forEach { it.pluginManager.apply("java-library") }
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":ui")))
    ui.afterEvaluate { ui.dependencies.add("api", ui.dependencies.project(mapOf("path" to ":design"))) }

    listOf(design, ui, app).forEach { (it as ProjectInternal).evaluate() }
    val rootComponent = app.configurations.getByName("compileClasspath")
      .incoming.resolutionResult.rootComponent.get()
    val resolved = projectPathsFromResolvedGraphs(listOf(rootComponent))

    assertTrue("the direct dependency is in the resolved graph, got $resolved", ":ui" in resolved)
    assertTrue("the depth-2 module is in the resolved graph, got $resolved", ":design" in resolved)
  }

  /**
   * The plugin's path: every module publishes the manifests its iOS compile writes
   * ([CrossModuleArtifacts.publishIosManifests]) and the entry reads those on its compile classpath, transitive ones
   * included, while a module without HotSwan contributes nothing.
   */
  @Test
  fun thePublishedManifestsOfEveryTransitiveDependencyArriveThroughTheCompileClasspath() {
    val root = ProjectBuilder.builder().withName("root").build()
    val design = ProjectBuilder.builder().withName("design").withParent(root).build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val model = ProjectBuilder.builder().withName("model").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    listOf(design, ui, model, app).forEach { it.pluginManager.apply("java-library") }
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":ui")))
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":model")))
    ui.dependencies.add("api", ui.dependencies.project(mapOf("path" to ":design")))
    listOf(design, ui, model, app).forEach { (it as ProjectInternal).evaluate() }
    val published = listOf(ui, design).associate { module ->
      val compile = module.tasks.register("compileIos")
      val manifest = module.layout.buildDirectory.file("generated/hotswan-v2/op-stream-manifest.json")
      CrossModuleArtifacts.publishIosManifests(module, "ios", compile, listOf(manifest))
      module.path to manifest.get().asFile
    }

    val arrived = CrossModuleArtifacts.iosManifestsOnClasspath(app, app.configurations.getByName("compileClasspath")).files
    assertEquals("the direct and the depth-2 module's manifests, and nothing from :model", published.values.toSet(), arrived)
  }

  @Test
  fun theTaskResolvesADepth2DependencyManifestFromTheGraph() {
    // The execution-time half, end to end on a real task: resolved graph → project paths → manifest files,
    // including the depth-2 module the configuration-time walk cannot reach. This feeds
    // `pushOpStreamReloadOverSocket`'s gate and push.
    val root = ProjectBuilder.builder().withName("root").build()
    val design = ProjectBuilder.builder().withName("design").withParent(root).build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    listOf(design, ui, app).forEach { it.pluginManager.apply("java-library") }
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":ui")))
    ui.afterEvaluate { ui.dependencies.add("api", ui.dependencies.project(mapOf("path" to ":design"))) }
    listOf(design, ui, app).forEach { (it as ProjectInternal).evaluate() }

    val ownManifest = manifestFileIn(app)
    val uiManifest = manifestFileIn(ui)
    val designManifest = manifestFileIn(design)

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(ownManifest)
    task.manifestByProjectPath.put(":ui", uiManifest.absolutePath)
    task.manifestByProjectPath.put(":design", designManifest.absolutePath)
    task.resolvedCompileGraphs.add(
      app.configurations.getByName("compileClasspath").incoming.resolutionResult.rootComponent,
    )

    val resolved = task.resolvedDependencyManifests()
    assertTrue("the DIRECT dependency's manifest is included, got $resolved", uiManifest in resolved)
    assertTrue(
      "the DEPTH-2 dependency's manifest is included, got $resolved",
      designManifest in resolved,
    )
    assertFalse(
      "the OWN manifest must NOT be duplicated here (it arrives as `manifestFile`; a duplicate would make " +
        "every declaration a cross-manifest duplicate and refuse every reload), got $resolved",
      ownManifest in resolved,
    )
    assertEquals("deterministic, sorted by absolute path", resolved.sortedBy { it.absolutePath }, resolved)
  }

  @Test
  fun `an unwired graph leaves the previous direct-dependency wiring untouched`() {
    // With no resolved graph the task falls back to `dependencyManifestFiles` alone.
    val root = ProjectBuilder.builder().withName("root").build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    val uiManifest = manifestFileIn(ui)

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifestFileIn(app))
    task.dependencyManifestFiles.from(uiManifest)

    assertEquals(listOf(uiManifest), task.resolvedDependencyManifests())
  }

  /**
   * Create (and return) `<project>/build/generated/hotswan-v2/op-stream-manifest.json` carrying [decls]
   * (a comma-separated `reloadableDecls[]` body; empty = the stub the module-set tests use).
   */
  private fun manifestFileIn(project: Project, decls: String = ""): File {
    val file = project.layout.buildDirectory
      .file("generated/hotswan-v2/op-stream-manifest.json").get().asFile
    file.parentFile.mkdirs()
    // Carry a fresh `build` stamp over a real module source file, as a real compile does; the zero-update
    // instant success these tests assert is only legal for a provably current manifest.
    val stamp = ManifestStampTestSupport.stampJson(
      listOf(ManifestStampTestSupport.sourceFile(File(project.projectDir, "src"))),
      module = project.name,
    )
    file.writeText(
      """{"schemaVersion": 3, "count": 0, "build": $stamp, """ +
        """"composables": [], "reloadableDecls": [$decls]}""",
    )
    return file
  }

  // ---- 3. who owns the baseline: the delivery that refreshed the device promotes every shard ----

  /**
   * A dependency module's own reload task must be able to fast-path. The IDE routes a `:ui` edit to `:ui`'s
   * own task but never invokes that task's full leg for an entry-module reload, so a shard only `:ui`'s own
   * full task promoted would go stale and stay stale.
   *
   * A baseline shard mirrors one manifest, and the delivery that actually refreshed the device promotes
   * every shard in its manifest set. The entry module's framework copy relinks the whole dependency graph
   * into the delivered framework, so it genuinely refreshed `:ui` and must say so in `:ui`'s shard.
   */
  @Test
  fun theEntryModulesDeliveryPromotesTheDependencyModulesOwnBaselineShard() {
    val root = ProjectBuilder.builder().withName("root").build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    listOf(ui, app).forEach { it.pluginManager.apply("java-library") }
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":ui")))
    listOf(ui, app).forEach { (it as ProjectInternal).evaluate() }

    val ownManifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val uiManifest = manifestFileIn(ui, """{"key": "ui.Card()", "fp": "C1", "covered": true}""")
    val ownShard = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val uiShard = File(uiManifest.parentFile, BASELINE_SHARD_FILE_NAME)

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(ownManifest)
    task.baselineFingerprintFile.set(ownShard)
    task.manifestByProjectPath.put(":ui", uiManifest.absolutePath)
    task.resolvedCompileGraphs.add(
      app.configurations.getByName("compileClasspath").incoming.resolutionResult.rootComponent,
    )

    // The entry module delivers its framework to SIM-A and promotes. `consumed = true` models the container
    // marker being present at delivery time (the marker verdict is threaded through the promote).
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)

    assertTrue(
      "the entry module's delivery must seed the DEPENDENCY module's own shard — that is the " +
        "file `:ui`'s own reload task diffs against",
      uiShard.isFile,
    )
    assertEquals(
      "the dependency's shard holds exactly ITS OWN declarations",
      mapOf("ui.Card()" to "C1"),
      EmittedClassFingerprint.parse(uiShard.readText()),
    )
    assertEquals(
      "…and the entry's shard holds only its own (the union is assembled at READ time from the shards, " +
        "so a task that reads a subset of manifests reads the matching subset of baselines)",
      mapOf("app.Home()" to "H1"),
      EmittedClassFingerprint.parse(ownShard.readText()),
    )

    // Every shard carries this simulator's container record, and only it, against the content the promote
    // published, which is what makes the statement true per device.
    for (shard in listOf(ownShard, uiShard)) {
      val sidecar = File(shard.parentFile, "${shard.name}.container").readText()
      val digest = baselineShardDigest(shard.readText())
      assertTrue("SIM-A delivered it, so SIM-A trusts it", baselineTrustedForContainer(sidecar, "SIM-A", "CONTAINER-A", digest))
      assertFalse(
        "a simulator that never received this shard must not trust it",
        baselineTrustedForContainer(sidecar, "SIM-B", "CONTAINER-B", digest),
      )
    }

    // A second simulator's delivery merges into the record set instead of erasing the first's
    // (`consumed = true`: the marker-present promote).
    task.promoteBaselineFingerprint(containerId = "CONTAINER-B", udidValue = "SIM-B", consumed = true)
    for (shard in listOf(ownShard, uiShard)) {
      val sidecar = File(shard.parentFile, "${shard.name}.container").readText()
      val digest = baselineShardDigest(shard.readText())
      assertTrue(
        "SIM-A's record must survive SIM-B's delivery — otherwise both simulators fall back forever",
        baselineTrustedForContainer(sidecar, "SIM-A", "CONTAINER-A", digest),
      )
      assertTrue(baselineTrustedForContainer(sidecar, "SIM-B", "CONTAINER-B", digest))
    }
  }

  // ---- 4. promote with retry: "seed from delivered, retry until consumed" ----
  //
  // The full warm-restart task promotes the baseline after delivery, but a container-less app never loads
  // the payload (the `delivery NOT consumed` report). The promote cannot be suppressed (it is the gate's only
  // seeding point; without it the socket fast path jams on generated resource accessors), so it runs
  // unconditionally and records the delivery outcome per simulator in the shard's `.unconsumed` sidecar.
  // While the record stands, the nothing-changed instant success is refused ([IOS_UNCONSUMED_RETRY_REASON])
  // so the next full reload re-delivers the framework, and the delivery that finds the container marker
  // clears it. These tests drive the real task promote plus the real push entry, chained as in production.

  /**
   * A single-module task (`app.Home()`/`H1`, covered) plus a fake app data container
   * (`…/CONTAINER-A/Documents` carrying the port file the socket path requires; the port is never dialled,
   * every branch asserted here returns before any connect). Returns (task, ownManifest, documents); the
   * shard is the manifest's [BASELINE_SHARD_FILE_NAME] sibling.
   */
  private fun retryHarness(): Triple<HotReloadIosTask, File, File> {
    val root = ProjectBuilder.builder().withName("root").build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    app.pluginManager.apply("java-library")
    (app as ProjectInternal).evaluate()
    val ownManifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(ownManifest)
    task.baselineFingerprintFile.set(File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME))
    val documents = File(app.projectDir, "CONTAINER-A/Documents").apply { mkdirs() }
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("1")
    return Triple(task, ownManifest, documents)
  }

  @Test
  fun theUnconsumedDeliveryIsRetriedUntilAContainerConsumesIt() {
    val (task, ownManifest, documents) = retryHarness()
    val ownShard = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val retryRecord = File(ownShard.parentFile, "${ownShard.name}$BASELINE_UNCONSUMED_SUFFIX")
    fun push(): OpStreamPushResult = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = ownManifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = ownShard,
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      // The zero-update success requires proof the app is there; this harness has no simulator, so stand in a
      // live app that reports no image identity (contact proven, identity unknown ⇒ fail open).
      instantProbe = { IosInstantProbe(reachable = true, imageId = null) },
    )

    // 1. A full delivery with no container marker (`consumed = false`, the `delivery NOT consumed` case).
    //    The promote must still seed the shard (a suppressed promote jams the gate) and must record the
    //    simulator for retry.
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = false)
    assertEquals(
      "the seeding half must survive: an unconsumed delivery still advances the shard",
      mapOf("app.Home()" to "H1"),
      EmittedClassFingerprint.parse(ownShard.readText()),
    )
    assertTrue("the delivery outcome must be recorded for retry", retryRecord.isFile)

    // 2. The next reload with nothing changed must refuse rather than return a vacuous
    //    `Applied(0 update(s))` over a payload nothing ever loaded, routing the full task to the framework
    //    copy (the re-delivery) and the fast task to the phase-2 fall-back.
    val retry = push()
    assertEquals(OpStreamPushResult.NotApplicable(IOS_UNCONSUMED_RETRY_REASON), retry)
    assertEquals(
      "the FULL task must re-deliver the framework even though fingerprints say unchanged",
      FastDecision.COPY,
      fastPathDecision(retry, fastPathOnly = false),
    )
    assertEquals(
      "the FAST task must fall back to the full reload (it has nothing to copy itself)",
      FastDecision.FALLBACK,
      fastPathDecision(retry, fastPathOnly = true),
    )

    // 3. The container appears later (the user added the Swift-side root and relaunched): the re-delivery
    //    from step 2 now finds the marker, so its promote runs `consumed = true`, the pending retry is
    //    fulfilled and the record clears.
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)
    assertFalse("a consumed delivery must clear the retry record", retryRecord.exists())

    // 4. ...and the nothing-changed instant success is available again, byte-identical to a world whose
    //    deliveries were always consumed.
    assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = true), push())
  }

  /**
   * Cross-simulator baseline contamination, driven through the real task in the order production drives it.
   *
   * [HotReloadIosTask.deliverToSimulator] promotes at the end of each simulator's delivery, so with
   * `-PhotswanIosUdid=<A>,<B>` sim B's framework copy advances the very shard sim A is next gated against;
   * A must not then be told `reloaded … instantly (0 update(s), no rebuild needed)` when its `Documents`
   * never received the framework. The contamination is produced by the promote and consumed by the read,
   * and only the task owns the promote, so both halves are driven here.
   */
  @Test
  fun aSiblingsPromoteMustNotMakeThisSimulatorsGateReportNothingChanged() {
    val (task, ownManifest, documentsA) = retryHarness()
    val ownShard = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME)
    // The second simulator's own app data container: the gate reads the install identity from the
    // `…/<UUID>/Documents` path, so a two-simulator test needs two of them.
    val documentsB = File(documentsA.parentFile.parentFile, "CONTAINER-B/Documents").apply { mkdirs() }
    File(documentsB, HOTSWAN_PORT_FILE_NAME).writeText("1")
    fun push(udid: String): OpStreamPushResult = pushOpStreamReloadOverSocket(
      documents = if (udid == "SIM-A") documentsA else documentsB,
      manifestFile = ownManifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = ownShard,
      udid = udid,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      instantProbe = { IosInstantProbe(reachable = true, imageId = null) },
    )

    // 1. Reload n: SIM-A is delivered to and consumes it. Nothing has changed since ⇒ the legitimate,
    //    byte-identical zero-update instant success, which must keep working.
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)
    assertEquals(
      "an up-to-date simulator keeps its no-op instant success",
      OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = true),
      push("SIM-A"),
    )

    // 2. The user edits the composable, and reload n+1 reaches SIM-B first: its framework copy promotes the
    //    shared shard to the edited fingerprints. SIM-A has been given nothing.
    ownManifest.writeText(
      ownManifest.readText().replace(""""fp": "H1"""", """"fp": "H2""""),
    )
    task.promoteBaselineFingerprint(containerId = "CONTAINER-B", udidValue = "SIM-B", consumed = true)
    assertEquals(
      "the sibling's delivery did advance the shared shard",
      mapOf("app.Home()" to "H2"),
      EmittedClassFingerprint.parse(ownShard.readText()),
    )

    // 3. SIM-A's gate must not read `current == baseline` off SIM-B's promote and report the edit already
    //    live. It must refuse, so the full task copies the framework to SIM-A too.
    val stale = push("SIM-A")
    assertTrue(
      "SIM-A never received this shard — reporting `reloaded instantly` is a silent stale: $stale",
      stale is OpStreamPushResult.NotApplicable,
    )
    assertEquals(FastDecision.COPY, fastPathDecision(stale, fastPathOnly = false))

    // 4. ...and SIM-A's own delivery re-seeds it, so the state converges rather than latching.
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)
    assertEquals(
      OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = true),
      push("SIM-A"),
    )
    assertEquals(
      "and SIM-B, which is equally current, is unaffected throughout",
      OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = true),
      push("SIM-B"),
    )
  }

  /**
   * A relaunch returns the app to the installed build, so the gate must stop trusting the shard a full
   * reload promoted in the launch before. Through the real promote and the real gate: within the launch,
   * nothing changed is the zero-update success. After a relaunch (the cold launch recreates the container
   * marker, so its mtime moves) the shard is dropped, and the drop is reported once, instead of vouching for
   * declarations the relaunch reverted.
   */
  @Test
  fun aRelaunchDropsTheShardAFullPromotedInTheLaunchBefore() {
    val (task, ownManifest, documents) = retryHarness()
    val ownShard = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val notes = mutableListOf<String>()
    fun push(): OpStreamPushResult = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = ownManifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = ownShard,
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      note = { notes += it },
      instantProbe = { IosInstantProbe(reachable = true, imageId = null) },
    )
    val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply {
      writeText("")
      setLastModified(1_700_000_000_000L)
    }
    // The witness is on by default; set explicitly so this test states its arm.
    val prior = System.getProperty("hotswan.test.iosBaselineLaunchWitness")
    System.setProperty("hotswan.test.iosBaselineLaunchWitness", "true")
    try {
      task.promoteBaselineFingerprint(
        containerId = "CONTAINER-A",
        udidValue = "SIM-A",
        consumed = true,
        launchStamp = iosContainerLaunchStamp(documents),
      )
      assertEquals(
        "the same launch: nothing changed is the zero-update success",
        OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = true),
        push(),
      )
      assertTrue("…and nothing is said about a relaunch: $notes", notes.none { "relaunched" in it })

      marker.setLastModified(1_700_000_060_000L) // the next cold launch recreates the marker
      val afterRelaunch = push()
      assertTrue(
        "the app runs the installed build now, so the shard must not vouch for it: $afterRelaunch",
        afterRelaunch is OpStreamPushResult.NotApplicable,
      )
      assertEquals("…and the drop is said once: $notes", 1, notes.count { "relaunched" in it })

      System.setProperty("hotswan.test.iosBaselineLaunchWitness", "false")
      assertEquals(
        "the OFF arm: the earlier launch's shard is trusted again (a silent stale), and the zero-update proof does not " +
          "call that zero a no-op (`noOpProven = false`), so the IDE keeps its red outcome over it",
        OpStreamPushResult.Applied(installedCount = 0, port = 1, pushedCount = 0, noOpProven = false),
        push(),
      )
    } finally {
      if (prior == null) {
        System.clearProperty("hotswan.test.iosBaselineLaunchWitness")
      } else {
        System.setProperty("hotswan.test.iosBaselineLaunchWitness", prior)
      }
    }
  }

  @Test
  fun aConsumedDeliveryPromotesExactlyThePreRetryFiles() {
    // A promote that found the container marker must produce exactly the consumed-path artifacts (same file
    // set, same bytes), so a container-hosting app's reload loop is untouched by the retry machinery.
    val (task, ownManifest, _) = retryHarness()
    val dir = ownManifest.parentFile
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)
    assertEquals(
      "no retry artifact may appear on the consumed path",
      setOf(
        "op-stream-manifest.json",
        BASELINE_SHARD_FILE_NAME,
        "$BASELINE_SHARD_FILE_NAME.container",
        // The promote also copies the manifest as the delta derivation's comparison base, written under the
        // same lock as the shard so the two can never describe different instants (see
        // [FULL_BASELINE_MANIFEST_SUFFIX]). It belongs to the consumed path; this set refuses retry artifacts.
        "op-stream-manifest.json$FULL_BASELINE_MANIFEST_SUFFIX",
        // Which launch the shard's promote delivered into, so the gate can tell a relaunch. Consumed path too;
        // still no retry artifact.
        "$BASELINE_SHARD_FILE_NAME$BASELINE_LAUNCH_SUFFIX",
      ),
      dir.list()!!.toSet(),
    )
    assertEquals(
      "the shard bytes are the exact pre-change serialization",
      EmittedClassFingerprint.serialize(mapOf("app.Home()" to "H1")),
      File(dir, BASELINE_SHARD_FILE_NAME).readText(),
    )
    assertEquals(
      // Each record carries the shard-content digest; the invariant is that the promote writes exactly what
      // `mergeContainerRecord` produces for this delivery: no extra rows, no drift between the two.
      "the container-sidecar bytes are exactly what this delivery's merge produces",
      mergeContainerRecord(
        null,
        "SIM-A",
        "CONTAINER-A",
        baselineShardDigest(EmittedClassFingerprint.serialize(mapOf("app.Home()" to "H1"))),
      ),
      File(dir, "$BASELINE_SHARD_FILE_NAME.container").readText(),
    )
    assertEquals(
      "the launch-sidecar bytes are exactly what this promote's merge produces (no launch named here: `-`)",
      mergeLaunchRecord(
        null,
        "SIM-A",
        baselineShardDigest(EmittedClassFingerprint.serialize(mapOf("app.Home()" to "H1"))),
        launchStamp = null,
      ),
      File(dir, "$BASELINE_SHARD_FILE_NAME$BASELINE_LAUNCH_SUFFIX").readText(),
    )
  }

  @Test
  fun aConsumedDeliveryClearsOnlyItsOwnSimulatorsRetryRecord() {
    // Per-UDID discipline applied to retry state: SIM-B's pending re-delivery must survive SIM-A's consumed
    // delivery, or one container-hosting simulator would silently cancel the retry a container-less sibling
    // is still owed.
    val (task, ownManifest, _) = retryHarness()
    val record = File(ownManifest.parentFile, "$BASELINE_SHARD_FILE_NAME$BASELINE_UNCONSUMED_SUFFIX")
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = false)
    task.promoteBaselineFingerprint(containerId = "CONTAINER-B", udidValue = "SIM-B", consumed = false)
    assertTrue(deliveryUnconsumedForSim(record.readText(), "SIM-A"))
    assertTrue(deliveryUnconsumedForSim(record.readText(), "SIM-B"))
    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = true)
    assertTrue("the record must survive while another simulator is owed a re-delivery", record.isFile)
    assertFalse(deliveryUnconsumedForSim(record.readText(), "SIM-A"))
    assertTrue(deliveryUnconsumedForSim(record.readText(), "SIM-B"))
  }

  @Test
  fun anUnconsumedDeliveryRecordsTheRetryOnEveryShardItSeeds() {
    // The entry module's unconsumed delivery seeds the dependency module's shard too, so the retry record must
    // land next to both: the dependency's own reload task (the one the IDE routes a `:ui` edit to) must refuse
    // the vacuous instant success as well.
    val root = ProjectBuilder.builder().withName("root").build()
    val ui = ProjectBuilder.builder().withName("ui").withParent(root).build()
    val app = ProjectBuilder.builder().withName("app").withParent(root).build()
    listOf(ui, app).forEach { it.pluginManager.apply("java-library") }
    app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to ":ui")))
    listOf(ui, app).forEach { (it as ProjectInternal).evaluate() }

    val ownManifest = manifestFileIn(app, """{"key": "app.Home()", "fp": "H1", "covered": true}""")
    val uiManifest = manifestFileIn(ui, """{"key": "ui.Card()", "fp": "C1", "covered": true}""")
    val ownShard = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME)
    val uiShard = File(uiManifest.parentFile, BASELINE_SHARD_FILE_NAME)

    val task = app.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(ownManifest)
    task.baselineFingerprintFile.set(ownShard)
    task.manifestByProjectPath.put(":ui", uiManifest.absolutePath)
    task.resolvedCompileGraphs.add(
      app.configurations.getByName("compileClasspath").incoming.resolutionResult.rootComponent,
    )

    task.promoteBaselineFingerprint(containerId = "CONTAINER-A", udidValue = "SIM-A", consumed = false)
    // The seeding half is intact on both shards...
    assertEquals(mapOf("app.Home()" to "H1"), EmittedClassFingerprint.parse(ownShard.readText()))
    assertEquals(mapOf("ui.Card()" to "C1"), EmittedClassFingerprint.parse(uiShard.readText()))
    // ...and each carries the retry record for the delivering simulator.
    for (shard in listOf(ownShard, uiShard)) {
      val record = File(shard.parentFile, "${shard.name}$BASELINE_UNCONSUMED_SUFFIX")
      assertTrue("retry record missing next to $shard", record.isFile)
      assertTrue(deliveryUnconsumedForSim(record.readText(), "SIM-A"))
    }
  }

  @Test
  fun `the resolved graph reports the entry itself, which the task filters out`() {
    // The root component is the entry project, so its own path comes back. `resolvedDependencyManifests`
    // drops it (the own manifest arrives separately as `manifestFile`); feeding it twice would make every
    // declaration a cross-manifest duplicate and refuse every reload.
    val root = ProjectBuilder.builder().withName("root").build()
    val app: Project = ProjectBuilder.builder().withName("app").withParent(root).build()
    app.pluginManager.apply("java-library")
    (app as ProjectInternal).evaluate()
    val rootComponent = app.configurations.getByName("compileClasspath")
      .incoming.resolutionResult.rootComponent.get()
    assertEquals(setOf(":app"), projectPathsFromResolvedGraphs(listOf(rootComponent)))
  }

  /**
   * A module whose changes cannot reach the reload is named on its leg's note head: on screen under the IDE's `-q`
   * and in the CLI, and never taken for the reason a reload failed. Any other `hotswan-ios:` line could become that
   * reason and hide the real one.
   */
  @Test
  fun `every channel reports on its leg's note head`() {
    assertEquals(IOS_DIAGNOSTIC_NOTE_HEAD, CrossModuleArtifacts.reportingHead(CrossModuleArtifacts.Channel.IOS_MANIFESTS))
    // The other legs' note head: the IDE echoes `hotReload` lines and the CLI prints them; `hotswan-android:` and
    // `hotswan:` reached neither the IDE nor, on desktop, the CLI.
    for (channel in CrossModuleArtifacts.Channel.entries - CrossModuleArtifacts.Channel.IOS_MANIFESTS) {
      assertEquals(channel.name, "hotReload: note — ", CrossModuleArtifacts.reportingHead(channel))
    }
  }
}
