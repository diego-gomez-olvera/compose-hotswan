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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * After a relaunch, the delta is derived against the build the app runs again, the installed one, the same base the
 * gate re-seeds from. Otherwise it carries none of what the relaunch reverted and the app refuses it ("the delta
 * carried no install entry the app could resolve").
 */
class IosRelaunchDeltaBaseTest {

  @get:Rule val tmp = TemporaryFolder()

  private var priorWitness: String? = null

  @Before fun witnessOn() {
    priorWitness = System.getProperty(WITNESS)
    System.setProperty(WITNESS, "true")
  }

  @After fun restoreWitness() {
    if (priorWitness == null) System.clearProperty(WITNESS) else System.setProperty(WITNESS, priorWitness!!)
  }

  /** The device side: a Documents with the container marker at [launchedAt], and the installed image at [linkedAt]. */
  private fun device(launchedAt: Long, linkedAt: Long): Pair<File, File> {
    val documents = tmp.newFolder("Documents")
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).apply { writeText("") }.setLastModified(launchedAt)
    val image = File(tmp.newFolder("Example.app"), "Example").apply { writeText("macho") }
    image.setLastModified(linkedAt)
    return documents to image
  }

  /** The module side: a live manifest from a compile after the install, and the copy a seed kept for that install. */
  private fun module(installedAt: Long): File {
    val dir = tmp.newFolder("hotswan-v2")
    val live = File(dir, MANIFEST).apply { writeText("{\"live\":1}") }
    live.setLastModified(installedAt + 60_000)
    File(dir, MANIFEST + INSTALLED_BUILD_SUFFIX).writeText("{\"installed\":1}")
    File(dir, MANIFEST + INSTALLED_BUILD_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText(installedAt.toString())
    return live
  }

  private fun fullWroteBase(live: File, documents: File, launch: Long, image: File) {
    File(live.parentFile, live.name + FULL_BASELINE_MANIFEST_SUFFIX).writeText("{\"full\":1}")
    iosFullBaselineOriginFile(live).writeText(formatFullBaselineOrigin(FullBaselineOrigin(documents.path, launch, image.path)))
  }

  @Test fun `the origin record round-trips, and anything else is no record`() {
    val origin = FullBaselineOrigin("/sim/Documents", 1_790_000_000_000L, "/sim/App.app/App")
    assertEquals(origin, parseFullBaselineOrigin(formatFullBaselineOrigin(origin)))
    assertNull(parseFullBaselineOrigin(null))
    assertNull(parseFullBaselineOrigin("/sim/Documents\t1790000000000"))
    assertNull(parseFullBaselineOrigin("/sim/Documents\tnot-a-number\t/sim/App.app/App"))
    assertNull("no launch is not a launch", parseFullBaselineOrigin("/sim/Documents\t0\t/sim/App.app/App"))
  }

  @Test fun `after a relaunch the base is the installed build, the one the gate re-seeds from`() {
    val (documents, image) = device(launchedAt = 5_000_000L, linkedAt = 2_000_000L)
    val live = module(installedAt = 2_000_000L)
    fullWroteBase(live, documents, launch = 4_000_000L, image = image)
    val base = iosRelaunchDeltaBaseOrNull(live)
    assertEquals(File(live.parentFile, MANIFEST + INSTALLED_BUILD_SUFFIX), base)
    assertEquals("the gate's seed answers the same file", base, iosBaselineSeedSource(live, 2_000_000L))
  }

  @Test fun `within the FULL's own launch the base stays the FULL's`() {
    val (documents, image) = device(launchedAt = 4_000_000L, linkedAt = 2_000_000L)
    val live = module(installedAt = 2_000_000L)
    fullWroteBase(live, documents, launch = 4_000_000L, image = image)
    assertNull(iosRelaunchDeltaBaseOrNull(live))
  }

  @Test fun `whatever cannot be told keeps the existing base`() {
    val (documents, image) = device(launchedAt = 5_000_000L, linkedAt = 2_000_000L)
    val live = module(installedAt = 2_000_000L)
    assertNull("no origin: a seed wrote the base, which is the installed build already", iosRelaunchDeltaBaseOrNull(live))
    fullWroteBase(live, documents, launch = 4_000_000L, image = image)
    image.delete()
    assertNull("the image is gone: a reinstall, whose build nothing here describes", iosRelaunchDeltaBaseOrNull(live))
    image.writeText("macho")
    image.setLastModified(2_000_000L)
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).delete()
    assertNull("no marker: the launch cannot be told", iosRelaunchDeltaBaseOrNull(live))
  }

  @Test fun `with the witness off the base stays the FULL's, as the gate's does`() {
    System.setProperty(WITNESS, "false")
    val (documents, image) = device(launchedAt = 5_000_000L, linkedAt = 2_000_000L)
    val live = module(installedAt = 2_000_000L)
    fullWroteBase(live, documents, launch = 4_000_000L, image = image)
    assertNull(iosRelaunchDeltaBaseOrNull(live))
  }

  /**
   * The consequence, through the real value source the compile's arguments come from: a declaration the FULL
   * delivered and the relaunch reverted is carried, because the installed build does not have it.
   */
  @Test fun `after a relaunch the delta CARRIES what the relaunch reverted`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("app")).build()
    val dir = project.layout.buildDirectory.file(InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH).get().asFile.parentFile
    dir.mkdirs()
    val source = File(tmp.newFolder("src"), "Screen.kt").apply {
      writeText("package demo\n\nval Home = 1\n\nval Badge = 2\n")
    }

    // The installed build knows `Home`; the FULL delivered `Badge` on top. Both stamps are stale, so the file changed.
    fun manifest(vararg decls: String) =
      """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok",""" +
        """"sources":[{"path":"${source.path}","fp":"stale"}]},"composables":[],"reloadableDecls":[""" +
        decls.joinToString(",") { """{"key":"$it","fp":"f","covered":true}""" } + "]}"
    val live = File(dir, MANIFEST).apply { writeText(manifest("demo.Home", "demo.Badge")) }
    live.setLastModified(3_000_000L)
    File(dir, MANIFEST + INSTALLED_BUILD_SUFFIX).writeText(manifest("demo.Home"))
    File(dir, MANIFEST + INSTALLED_BUILD_SUFFIX + PREBUILD_STAMP_SUFFIX).writeText("2000000")
    val (documents, image) = device(launchedAt = 4_000_000L, linkedAt = 2_000_000L)
    File(dir, MANIFEST + FULL_BASELINE_MANIFEST_SUFFIX).writeText(manifest("demo.Home", "demo.Badge"))
    iosFullBaselineOriginFile(live).writeText(formatFullBaselineOrigin(FullBaselineOrigin(documents.path, 4_000_000L, image.path)))
    fun absent() = iosDeltaAbsentDeclsProvider(project, autoDerivationEnabled = true).get()

    assertFalse("in the FULL's launch the app has Badge, so the delta imports it", "demo.Badge" in absent())
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).setLastModified(5_000_000L) // the relaunch
    assertTrue("THE POINT: relaunched, the app lacks Badge, so the delta carries it: ${absent()}", "demo.Badge" in absent())
    assertFalse("…and never what the installed build has", "demo.Home" in absent())
  }

  /** The Xcode build's capture, as `captureIosXcodeBuildManifest` leaves it, taken at [takenAt]. */
  private fun xcodeCapture(live: File, text: String, takenAt: Long): File {
    val capture = File(live.parentFile, live.name + XCODE_BUILD_SUFFIX).apply { writeText(text) }
    File(capture.parentFile, capture.name + PREBUILD_STAMP_SUFFIX).writeText(takenAt.toString())
    return capture
  }

  @Test fun `an Xcode build after the base is the base, and one before it is not`() {
    val live = module(installedAt = 2_000_000L)
    val base = File(live.parentFile, live.name + FULL_BASELINE_MANIFEST_SUFFIX).apply { writeText("{\"seeded\":1}") }
    base.setLastModified(3_000_000L)
    assertNull("no capture", iosXcodeBuildNewerThanBase(live, base))
    val capture = xcodeCapture(live, "{\"xcode\":1}", takenAt = 2_500_000L)
    assertNull("built before the base was written: the base already describes a process on it", iosXcodeBuildNewerThanBase(live, base))
    File(capture.parentFile, capture.name + PREBUILD_STAMP_SUFFIX).writeText("4000000")
    assertEquals("built after: an install of it is a new process the base knows nothing of", capture, iosXcodeBuildNewerThanBase(live, base))
    System.setProperty(XCODE_BASE, "false")
    try {
      assertNull("the OFF arm", iosXcodeBuildNewerThanBase(live, base))
    } finally {
      System.clearProperty(XCODE_BASE)
    }
  }

  /**
   * The consequence, through the real value source: after an Xcode build and install, the first save's delta must
   * not carry what the new install already has.
   */
  @Test fun `the first save after an Xcode install imports what that install has`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("reinstall")).build()
    val dir = project.layout.buildDirectory.file(InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH).get().asFile.parentFile
    dir.mkdirs()
    val source = File(tmp.newFolder("src2"), "Screen.kt").apply {
      writeText("package demo\n\nval Home = 1\n\nval Badge = 2\n")
    }
    fun manifest(vararg decls: String) =
      """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok",""" +
        """"sources":[{"path":"${source.path}","fp":"stale"}]},"composables":[],"reloadableDecls":[""" +
        decls.joinToString(",") { """{"key":"$it","fp":"f","covered":true}""" } + "]}"
    val live = File(dir, MANIFEST).apply { writeText(manifest("demo.Home", "demo.Badge")) }
    // The seed of the install before wrote the base: that install had Home only. No origin, as a seed writes none.
    File(dir, MANIFEST + FULL_BASELINE_MANIFEST_SUFFIX).apply { writeText(manifest("demo.Home")) }.setLastModified(3_000_000L)
    fun absent() = iosDeltaAbsentDeclsProvider(project, autoDerivationEnabled = true).get()
    assertTrue("before any Xcode build the old base answers: Badge is new to it", "demo.Badge" in absent())

    xcodeCapture(live, manifest("demo.Home", "demo.Badge"), takenAt = 4_000_000L) // built and installed with Badge
    assertFalse("THE POINT: the new install has Badge, so the delta imports it: ${absent()}", "demo.Badge" in absent())
    System.setProperty(XCODE_BASE, "false")
    try {
      assertTrue("the OFF arm reads Badge as absent again, so the delta would carry a second copy of it", "demo.Badge" in absent())
    } finally {
      System.clearProperty(XCODE_BASE)
    }
  }

  /** The reload task's carried set reads the same base, or the delta and the routing that judges it disagree. */
  @Test fun `the reload task's carried set follows the same Xcode rule`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("carried")).build()
    val live = project.layout.buildDirectory.file(InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH).get().asFile
    live.parentFile.mkdirs()
    val source = File(tmp.newFolder("src3"), "Screen.kt").apply { writeText("package demo\n\nval Home = 1\n\nval Badge = 2\n") }
    fun manifest(vararg decls: String) =
      """{"schemaVersion":4,"count":0,"build":{"token":"t","module":"<m>","status":"ok",""" +
        """"sources":[{"path":"${source.path}","fp":"stale"}]},"composables":[],"reloadableDecls":[""" +
        decls.joinToString(",") { """{"key":"$it","fp":"f","covered":true}""" } + "]}"
    live.writeText(manifest("demo.Home", "demo.Badge"))
    File(live.parentFile, live.name + FULL_BASELINE_MANIFEST_SUFFIX).apply { writeText(manifest("demo.Home")) }.setLastModified(3_000_000L)
    xcodeCapture(live, manifest("demo.Home", "demo.Badge"), takenAt = 4_000_000L)
    val task = project.tasks.register("hotswanReloadCarried", HotReloadIosTask::class.java).get()
    task.manifestFile.set(live)
    assertFalse("the capture answers here too: ${task.carriedAbsentDeclsOrEmpty()}", "demo.Badge" in task.carriedAbsentDeclsOrEmpty())
    System.setProperty(XCODE_BASE, "false")
    try {
      assertTrue("and the OFF arm is the old base", "demo.Badge" in task.carriedAbsentDeclsOrEmpty())
    } finally {
      System.clearProperty(XCODE_BASE)
    }
  }

  /** The writers: a FULL records its origin beside the base it writes, and a seed clears it. */
  @Test fun `a FULL's promote records the origin and a seed's clears it`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("promote")).build()
    val manifestFile = project.layout.buildDirectory.file(InterpreterCompilerGradlePlugin.OP_STREAM_MANIFEST_RELATIVE_PATH).get().asFile
    manifestFile.parentFile.mkdirs()
    manifestFile.writeText(
      """{"schemaVersion": 3, "count": 1, "build": ${ManifestStampTestSupport.stampJson(listOf(ManifestStampTestSupport.sourceFile(File(project.projectDir, "src"))))}, """ +
        """"composables": [], "reloadableDecls": [{"key": "app.Home()", "fp": "H1", "covered": true}]}""",
    )
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    task.manifestFile.set(manifestFile)
    task.baselineFingerprintFile.set(File(manifestFile.parentFile, BASELINE_SHARD_FILE_NAME))
    val origin = FullBaselineOrigin("/sim/Documents", 4_000_000L, "/sim/App.app/App")
    task.promoteBaselineFingerprint("CONTAINER", "SIM", consumed = true, note = {}, launchStamp = 4_000_000L, origin = origin)
    assertEquals(origin, parseFullBaselineOrigin(iosFullBaselineOriginFile(manifestFile).readText()))
    task.promoteBaselineFingerprint("CONTAINER", "SIM", consumed = true, note = {}, launchStamp = null, origin = null)
    assertFalse("a seed's base is the installed build, true in every launch", iosFullBaselineOriginFile(manifestFile).exists())
  }

  private companion object {
    const val MANIFEST = "op-stream-manifest.json"
    const val WITNESS = "hotswan.test.iosBaselineLaunchWitness"
    const val XCODE_BASE = "hotswan.test.iosXcodeDeltaBase"
  }
}
