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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A delta the running app can no longer load (it has warm-restarted onto a delivered framework) is not
 * built at all, so the save does not pay for a build the device would refuse.
 *
 * [HotSwanIosReloadDeltaTask] runs upstream of [HotReloadIosTask] and knows nothing about a simulator or
 * container, so this avoids a cross-task latch that cannot be invalidated soundly:
 *
 *  - what crosses the build boundary is a path ([keepIosDeltaTargetDocuments]), never a verdict;
 *  - the verdict is re-derived live by the consumer, from the same port-file fact the ship-time refusal uses;
 *  - the token is consumed on read, so a stale path misleads at most one build;
 *  - every uncertainty answers "build": a wasted build is recoverable, silently never producing a delta
 *    again is not.
 */
class IosDeltaSupersessionSuppressionTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  @Before fun coldDaemon() {
    resetHotReloadDaemonStateForTesting()
  }

  @After fun cleanDaemon() {
    resetHotReloadDaemonStateForTesting()
  }

  // ── 1. the decision: every uncertainty answers build ─────────────────────────────────────────

  @Test fun `a delta the running app cannot load is not built, and the reason names the remedy`() {
    val refusal = iosDeltaSupersededRefusal(setOf(DOCS_A)) { DELIVERED }
    assertNotNull("a superseded app must stop the delta build it cannot load", refusal)
    assertTrue("it must name the image that is in front: $refusal", refusal!!.contains(DELIVERED))
    assertTrue(
      "…and the remedy, which is a relaunch and not a flag — the same one the warm-restart refusal prescribes: $refusal",
      refusal.contains("Restart the app"),
    )
    assertTrue(
      "…and it must say the reload still applies the change, or it reads as a lost edit: $refusal",
      refusal.contains("full leg"),
    )
  }

  @Test fun `THE DIRECTION — nothing remembered is BUILD, not skip`() {
    // The first build in a daemon, a reload task that never reached a container, a second daemon, `-x`:
    // each is "I do not know", and "I do not know" may never turn the tier off.
    assertNull(iosDeltaSupersededRefusal(emptySet()) { DELIVERED })
  }

  @Test fun `THE DIRECTION — a relaunched app builds again, with no invalidation rule anywhere`() {
    // The remedy the refusal prescribes: the app's own base image rewrites the port file,
    // `iosWarmRestartedImageOrNull` stops matching, and the tier comes back. This is why a path crosses the
    // build boundary rather than a verdict.
    assertNull(iosDeltaSupersededRefusal(setOf(DOCS_A)) { null })
  }

  @Test fun `THE DIRECTION — one live simulator among superseded ones keeps building`() {
    // The IDE passes every selected simulator as one comma-separated `-PhotswanIosUdid`, and the ship-time
    // refusal decides per simulator. A single remembered slot would let the last container decide for all,
    // so a live simulator would silently lose the tier because a sibling had warm-restarted.
    val refusal = iosDeltaSupersededRefusal(setOf(DOCS_A, DOCS_B)) { documents ->
      DELIVERED.takeIf { documents == DOCS_A }
    }
    assertNull("one app that can still load a delta is enough to build one", refusal)
    assertNotNull(
      "…and with BOTH superseded there is nothing left to build for",
      iosDeltaSupersededRefusal(setOf(DOCS_A, DOCS_B)) { DELIVERED },
    )
  }

  @Test fun `THE DIRECTION — a reader that THROWS builds, the opposite of the freshness witness, which fails closed`() {
    // Unlike `iosDeltaStaleInputOrNull`, where a throw must refuse (reading it as "nothing is newer" would
    // ship a stale image), here a throw costs only one delta build that the ship-time refusal then rejects.
    // The two fail in opposite directions on purpose.
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_A)
    assertNull(
      iosDeltaSupersededRefusalFor(TASK_PATH) { error("the port file could not be read") },
    )
  }

  // ── 2. the token: consumed on read, keyed like the record it mirrors ─────────────────────────

  @Test fun `CONSUMED ON READ — a remembered container can mislead at most one build`() {
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_A)
    assertEquals(setOf(DOCS_A), takeIosDeltaTargetDocuments(TASK_PATH))
    assertEquals(
      "a second read must see nothing — the daemon outlives the build, and the next one may target " +
        "another simulator entirely",
      emptySet<String>(),
      takeIosDeltaTargetDocuments(TASK_PATH),
    )
  }

  @Test fun `the token is keyed by the delta task's own path, so two modules cannot cross-attribute`() {
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_A)
    keepIosDeltaTargetDocuments(OTHER_TASK_PATH, DOCS_B)
    assertEquals(setOf(DOCS_A), takeIosDeltaTargetDocuments(TASK_PATH))
    assertEquals(setOf(DOCS_B), takeIosDeltaTargetDocuments(OTHER_TASK_PATH))
  }

  @Test fun `one reload of two simulators remembers BOTH`() {
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_A)
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_B)
    assertEquals(setOf(DOCS_A, DOCS_B), takeIosDeltaTargetDocuments(TASK_PATH))
  }

  @Test fun `FLAG OFF — an unset delta-stage key records nothing at all`() {
    // `deltaStageKey` is set only inside the `-PhotswanIosDynamicCache` gate, and the full leg never gets
    // the edge. Recording under a blank key would grow a map behind a flag that is off.
    keepIosDeltaTargetDocuments(null, DOCS_A)
    keepIosDeltaTargetDocuments("", DOCS_A)
    keepIosDeltaTargetDocuments(TASK_PATH, "   ")
    assertEquals(emptySet<String>(), takeIosDeltaTargetDocuments(TASK_PATH))
    assertEquals(emptySet<String>(), takeIosDeltaTargetDocuments(""))
  }

  @Test fun `the token is consumed even when it does NOT refuse`() {
    // Otherwise the "at most one build" bound would depend on the caller's order of checks, and the delta
    // task has two cheaper refusals that can short-circuit this one.
    keepIosDeltaTargetDocuments(TASK_PATH, DOCS_A)
    assertNull(iosDeltaSupersededRefusalFor(TASK_PATH) { null })
    assertEquals(emptySet<String>(), takeIosDeltaTargetDocuments(TASK_PATH))
  }

  // ── 3. the whole chain, over the real daemon state and a real port file ──────────────────────

  @Test fun `END TO END — the host's own record plus the LIVE port file, and a relaunch clears it`() {
    val documents = tmp.newFolder("container", "Documents")
    // What the reload task leaves behind, and what the framework delivery taught the host.
    keepIosDeltaTargetDocuments(TASK_PATH, documents.absolutePath)
    keepIosWarmRestartedImage(documents.absolutePath, "hotswanreloadmsrd3l3s103")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=0x10b980d0@hotswanreloadmsrd3l3s103\n")

    val refusal = iosDeltaSupersededRefusalFor(TASK_PATH)
    assertNotNull("the app is answering FROM the delivered framework, so nothing can load a delta", refusal)
    assertTrue(refusal!!.contains("hotswanreloadmsrd3l3s103"))

    // A relaunch: the app's own base image rewrites the port file. Nothing is invalidated or cleared, and
    // the tier is back.
    keepIosDeltaTargetDocuments(TASK_PATH, documents.absolutePath)
    File(documents, HOTSWAN_PORT_FILE_NAME)
      .writeText("8601\nimage=0xf300098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib\n")
    assertNull(iosDeltaSupersededRefusalFor(TASK_PATH))
  }

  @Test fun `END TO END — an app that publishes no image cannot be asked, so it is built for`() {
    val documents = tmp.newFolder("container2", "Documents")
    keepIosDeltaTargetDocuments(TASK_PATH, documents.absolutePath)
    keepIosWarmRestartedImage(documents.absolutePath, "hotswanreloadmsrd3l3s103")
    // A runtime that publishes no `image=` line, and the reinstall case: no port file at all.
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\n")
    assertNull(iosDeltaSupersededRefusalFor(TASK_PATH))

    keepIosDeltaTargetDocuments(TASK_PATH, documents.absolutePath)
    File(documents, HOTSWAN_PORT_FILE_NAME).delete()
    assertNull(iosDeltaSupersededRefusalFor(TASK_PATH))
  }

  // ── 3b. the latch from the device: what a restarted daemon no longer remembers ────────────────

  /**
   * The device state the latch reads: the container marker (recreated by a cold launch, so its mtime is the
   * launch) and the delivery verdict. [ackAt] null writes no verdict. The delivered framework itself is not
   * written: the container deletes it right after loading it, so its presence cannot be the signal.
   */
  private fun container(name: String, launchedAt: Long, verdict: String?, ackAt: Long?): File {
    val documents = tmp.newFolder(name, "Documents")
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }.setLastModified(launchedAt)
    if (verdict != null && ackAt != null) {
      File(documents, HOTSWAN_CONTAINER_ACK_NAME).apply { writeText("$verdict $DELIVERED $ackAt") }.setLastModified(ackAt)
    }
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=$DELIVERED\n")
    return documents
  }

  @Test fun `with no daemon record, a consumed verdict from THIS launch is the witness`() {
    val documents = container("container-this-launch", launchedAt = 1_000_000L, verdict = "consumed", ackAt = 1_050_000L)
    assertEquals(DELIVERED, iosWarmRestartedImageOrNull(documents.absolutePath, DELIVERED))
    keepIosDeltaTargetDocuments(TASK_PATH, documents.absolutePath)
    val refusal = iosDeltaSupersededRefusalFor(TASK_PATH)
    assertNotNull("a restarted daemon must not build a delta the device will refuse", refusal)
    assertTrue(refusal!!.contains(DELIVERED))
  }

  @Test fun `a consumed verdict from an EARLIER launch is not a warm restart of this one`() {
    val documents = container("container-earlier-launch", launchedAt = 2_000_000L, verdict = "consumed", ackAt = 1_050_000L)
    assertNull("the relaunch recreated the marker after that verdict", iosWarmRestartedImageOrNull(documents.absolutePath, DELIVERED))
  }

  @Test fun `a delivery this launch refused is not a warm restart`() {
    val documents = container("container-refused-delivery", launchedAt = 1_000_000L, verdict = "stale-delivery", ackAt = 1_050_000L)
    assertNull(iosWarmRestartedImageOrNull(documents.absolutePath, DELIVERED))
  }

  @Test fun `no verdict, or no container marker, is nothing to go on`() {
    assertNull(iosWarmRestartedImageOrNull(container("container-no-verdict", 1_000_000L, null, null).absolutePath, DELIVERED))
    val noMarker = tmp.newFolder("container-no-marker", "Documents")
    File(noMarker, HOTSWAN_CONTAINER_ACK_NAME).writeText("consumed $DELIVERED 1050000")
    assertNull("the launch cannot be told, so the verdict cannot be placed in it", iosWarmRestartedImageOrNull(noMarker.absolutePath, DELIVERED))
  }

  @Test fun `the device-latch OFF arm reads the daemon record alone`() {
    val documents = container("container-latch-off", launchedAt = 1_000_000L, verdict = "consumed", ackAt = 1_050_000L)
    val prior = System.getProperty("hotswan.test.iosLatchFromDevice")
    System.setProperty("hotswan.test.iosLatchFromDevice", "false")
    try {
      assertNull(iosWarmRestartedImageOrNull(documents.absolutePath, DELIVERED))
    } finally {
      if (prior == null) System.clearProperty("hotswan.test.iosLatchFromDevice") else System.setProperty("hotswan.test.iosLatchFromDevice", prior)
    }
  }

  // ── 4. the task, observed by what it did, not by what it says ────────────────────────────────

  @Test fun `THE SECONDS THIS REMOVES — a superseded app stops the build BEFORE it starts, and prices itself`() {
    val task = deltaTask()
    val stale = task.outputDelta.get().asFile.apply {
      parentFile.mkdirs()
      writeBytes(byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte()))
    }
    supersede(task)

    task.buildDelta()

    assertFalse(
      "the build must not even be STARTED — the staging directory is the first thing it creates",
      stagingDir(task).exists(),
    )
    assertFalse(
      "…and the fail-closed half is unchanged: a reload that carries nothing discards the last delta",
      stale.exists(),
    )
    val record = takeIosReloadDeltaStage(task.path)
    assertNotNull("the decision still costs a task execution and must still be priced", record)
    assertNull("nothing was produced", record!!.producedBytes)
    assertEquals(
      "…and a record with no image may never name declarations",
      emptyList<String>(),
      record.installedDecls,
    )
  }

  @Test fun `CONTROL — the same task with nothing remembered really does start a build`() {
    // Positive control: without it the assertion above would pass for a task that never builds anything.
    // Nothing is remembered here, so the task gets as far as creating `.staging/`, where `konanc` fails in
    // this fixture and is reported as a named fall-back rather than a broken reload.
    val task = deltaTask()

    task.buildDelta()

    assertTrue(
      "the build path must have been entered — it is the ONLY thing the supersession check suppresses",
      stagingDir(task).exists(),
    )
    assertNull("…and a `konanc` that cannot run is still a fall-back, never a failed build", takeIosReloadDeltaStage(task.path)!!.producedBytes)
  }

  @Test fun `CONTROL — a relaunched app builds again on the very next save`() {
    val task = deltaTask()
    supersede(task)
    task.buildDelta()
    assertFalse(stagingDir(task).exists())

    // Same app, same container, relaunched: the base image rewrote the port file.
    keepIosDeltaTargetDocuments(task.path, documentsOf(task).absolutePath)
    File(documentsOf(task), HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=0xfeed@Example.debug.dylib\n")

    task.buildDelta()

    assertTrue("one relaunch and the tier is back, with nothing to reset", stagingDir(task).exists())
  }

  // ── 5. the arm, pinned in the one place a save of every shape passes through ─────────────────

  @Test fun `the reload task arms the token at the container, not in the delta arm`() {
    // Placement is the behaviour here. After a supersession an ordinary covered edit still applies over the
    // socket, and that arm returns before the delta routing runs, so arming from `routeAndShipIosReloadDelta`
    // would break the chain and the next save would build the delta again.
    val code = reloadTaskCode().replace(Regex("""\s+"""), " ")
    val armAt = code.indexOf("keepIosDeltaTargetDocuments(deltaStageKey.orNull, documents.absolutePath)")
    assertTrue("the arm must exist and take the key from the graph edge", armAt > 0)
    assertEquals(
      "exactly one writer",
      1,
      Regex(Regex.escape("keepIosDeltaTargetDocuments(")).findAll(code).count(),
    )
    val documentsAt = code.indexOf("val documents = File(containerPath, \"Documents\")")
    val fastPathAt = code.indexOf("stages.time(IosStage.FASTPATH)")
    val deltaArmAt = code.indexOf("if (deltaFile.orNull != null)")
    assertTrue("…as soon as the container is known", armAt > documentsAt)
    assertTrue(
      "…and BEFORE the socket attempt, which returns without ever reaching the delta routing",
      armAt < fastPathAt && armAt < deltaArmAt,
    )
  }

  @Test fun `the delta task consumes the token on EVERY run, before any refusal can win`() {
    // The reload leg builds the delta lazily and its ship-time refusal asks the same question against the
    // container it ships into. This suppression defends the path where the task is invoked by name, so the
    // token must still be consumed on every run.
    val body = deltaTaskBody()
    val consumeAt = body.indexOf("iosDeltaSupersededRefusalFor(path)")
    val handOverAt = body.indexOf("alreadyRefused = superseded,")
    assertTrue("the token must be consumed", consumeAt > 0)
    assertTrue(
      "…as the task's own first act, or a short-circuit leaves a path to outlive its reload",
      consumeAt < handOverAt,
    )
    val build = buildFunctionBody()
    val refusalAt = build.indexOf("iosReloadDeltaRefusal(")
    val stagingAt = build.indexOf("val staging =")
    assertTrue("…and the suppression must precede anything that builds", refusalAt in 1 until stagingAt)
    assertTrue(
      "the two must share ONE refusal path, so the discard and the named line cannot drift apart",
      build.contains("(iosReloadDeltaRefusal(decls, cacheNames, layout.deps.path, layout.app.path) ?: alreadyRefused)"),
    )
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  /** A real delta task with a real cache closure, so the production action runs for real. */
  private fun deltaTask(): HotSwanIosReloadDeltaTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks
      .register("hotswanIosReloadDeltaProbe", HotSwanIosReloadDeltaTask::class.java).get()
    val cacheRoot = tmp.newFolder("dyncache")
    // One cache dylib, or `iosReloadDeltaRefusal` declines for the app's mis-setup instead.
    File(cacheRoot, "deps/dep/bin").apply { mkdirs() }
      .let { File(it, "libstdlib-cache.dylib").writeBytes(ByteArray(8)) }
    task.cacheRoot.set(cacheRoot)
    task.targetName.set("iosSimulatorArm64")
    task.installDecls.set(listOf(SCREEN))
    task.outputDelta.set(File(cacheRoot, IOS_RELOAD_DELTA_RELATIVE_PATH))
    return task
  }

  /** The app container this task's delta would be loaded into, with the marker files it is judged by. */
  private fun documentsOf(task: HotSwanIosReloadDeltaTask): File =
    File(task.cacheRoot.get().asFile, "sim/Documents").apply { mkdirs() }

  /** The device state a warm restart leaves: the host knows the image, the port file confirms it. */
  private fun supersede(task: HotSwanIosReloadDeltaTask) {
    val documents = documentsOf(task)
    keepIosDeltaTargetDocuments(task.path, documents.absolutePath)
    keepIosWarmRestartedImage(documents.absolutePath, "hotswanreloadmsrd3l3s103")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=0x10b980d0@hotswanreloadmsrd3l3s103\n")
  }

  private fun stagingDir(task: HotSwanIosReloadDeltaTask): File =
    iosReloadDeltaStagingFile(task.outputDelta.get().asFile).parentFile

  private fun reloadTaskCode(): String = sourceOf(
    "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
      "gradle/HotReloadIosTask.kt",
  )

  /** The extracted build function's body, where the refusal ordering and the `.staging/` commit live. */
  private fun buildFunctionBody(): String {
    val code = sourceOf(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "gradle/HotSwanIosReloadDeltaTask.kt",
    )
    val from = code.indexOf("internal fun buildIosReloadDelta(")
    assertTrue("`buildIosReloadDelta` must still exist — did it get renamed?", from > 0)
    return code.substring(from, code.indexOf("\n}\n", from).takeIf { it > 0 } ?: code.length)
  }

  /** [HotSwanIosReloadDeltaTask.produceDelta]'s body, comments stripped and whitespace collapsed. */
  private fun deltaTaskBody(): String {
    val code = sourceOf(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "gradle/HotSwanIosReloadDeltaTask.kt",
    )
    val from = code.indexOf("private fun produceDelta(): Long?")
    assertTrue("`produceDelta` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + 20)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  /** A repo source file with comment lines removed, so a KDoc cannot stand in for the wiring. */
  private fun sourceOf(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, relative).takeIf { it.isFile }
        ?: File(dir, relative.substringAfter('/')).takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertNotNull("$relative not found", source)
    return buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }

  private companion object {
    const val TASK_PATH = ":app:shared:hotswanIosReloadDeltaIosSimulatorArm64"
    const val OTHER_TASK_PATH = ":app:ui-components:hotswanIosReloadDeltaIosSimulatorArm64"
    const val DOCS_A = "/Devices/SIM-A/data/Containers/Data/Application/AAAA/Documents"
    const val DOCS_B = "/Devices/SIM-B/data/Containers/Data/Application/BBBB/Documents"

    /** A token as the app writes it: `0x<identity hash>@<mach-o file name>` of a delivered reload framework. */
    const val DELIVERED = "0x10b980d0@hotswanreloadmsrd3l3s103"

    /** The dynamic cache answering, as an app's port file reads after a relaunch. */
    const val CACHE_IMAGE = "0xf300098@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib"
    const val SCREEN = "com.example.app.ScheduleScreen(androidx.compose.ui.Modifier)"
  }
}
