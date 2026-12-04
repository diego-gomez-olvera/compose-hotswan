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

import org.gradle.api.Describable
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The CLI's half of the baseline seed.**
 *
 * The seed admits two candidates ([iosBaselineSeedSource]): the live manifest when it predates the
 * install, and otherwise the pre-build snapshot. For every module a reload did not recompile the first
 * is enough, but the edited module's manifest has just been overwritten by this reload's own compile, so
 * the snapshot is its only candidate. Without a CLI-side snapshot a terminal user has no seeded baseline:
 * the gate flags every declaration, refuses, and pays a full leg, which (being a warm restart) then
 * latches `delta-superseded` for the rest of the app process's life.
 *
 * These pin the three pieces: when a snapshot may be taken, what is written, and that what is written
 * is admitted by the reader the IDE's snapshots already go through.
 */
class IosPreBuildSnapshotTest {

  // ── 1. When: only a reload invocation may take a snapshot ───────────────────────────────────────────

  @Test
  fun aPlainBuildInvocationTakesNoSnapshot() {
    assertFalse(
      "a snapshot taken by a plain build describes the build BEFORE the installed one — refused by the " +
        "clocks, but then sitting there blocking the useful one, because the writer never replaces",
      iosPreBuildSnapshotRequested(listOf("build", "assemble", "installDebug"), FAST, FULL),
    )
  }

  @Test
  fun bothLegsCountAndBothSpellingsMatch() {
    for (requested in listOf(FAST, ":app:shared:$FAST", FULL, ":app:shared:$FULL")) {
      assertTrue(
        "the IDE asks for a fully qualified path and a terminal user may not; the FULL leg's compile " +
          "destroys the manifest exactly as the fast leg's does — requested: $requested",
        iosPreBuildSnapshotRequested(listOf(requested), FAST, FULL),
      )
    }
  }

  @Test
  fun aHyphenatedProjectPathStillMatches() {
    // The trap `iosDeltaAutoDerivationRequested` records in its own KDoc: a Gradle path may contain a
    // hyphen, and truncating at it switches the feature off for every project in the build.
    assertTrue(
      "a hyphenated project path must not be truncated",
      iosPreBuildSnapshotRequested(listOf(":app:ui-components:$FAST"), FAST, FULL),
    )
  }

  @Test
  fun theResidentReloadAsksForItsOwnSnapshotAndNoOtherLegDoes() {
    // A resident save's merge rewrites the live manifest as a module compile does, so its leg asks for the same
    // snapshot; the resident compile run on its own does not.
    val resident = "hotswanReloadIosSimulatorArm64Resident"
    assertTrue(iosPreBuildSnapshotRequested(listOf(":app:shared:$resident"), resident))
    assertFalse(iosPreBuildSnapshotRequested(listOf(":app:shared:hotswanIosResidentCompileIosSimulatorArm64"), resident))
    assertFalse("the Fast leg's request is not the resident leg's", iosPreBuildSnapshotRequested(listOf(FAST), resident))
  }

  @Test
  fun aTaskThatMerelyContainsTheNameDoesNotCount() {
    assertFalse(
      "suffix-matched on a path SEGMENT — a task called `xhotswanReloadIosSimulatorArm64Fast` is not this",
      iosPreBuildSnapshotRequested(listOf("x$FAST"), FAST, FULL),
    )
  }

  // ── 2. What: the protocol, byte-identical to the IDE's writer ───────────────────────────────────────

  @Test
  fun theSnapshotCarriesTheManifestAndTheSourceMtimeAsItsStamp() {
    val dir = tempDir()
    val manifest = manifestAt(dir, millis = 100_000L, text = "{\"schemaVersion\":4}")

    assertTrue("the snapshot is taken", writeIosPreBuildManifestSnapshot(manifest))

    assertEquals(
      "the copy is the manifest as it stood before the compile",
      "{\"schemaVersion\":4}",
      snapshotOf(manifest).readText(),
    )
    assertEquals(
      "the stamp is the SOURCE manifest's mtime — the clock `iosBaselineSeedSource` compares to the " +
        "install; the copy's own mtime has to stay free to carry the other one",
      "100000",
      stampOf(manifest).readText().trim(),
    )
  }

  @Test
  fun anExistingSnapshotIsNeverReplaced() {
    val dir = tempDir()
    val manifest = manifestAt(dir, millis = 100_000L, text = "installed-build")
    assertTrue(writeIosPreBuildManifestSnapshot(manifest))

    // …the compile runs, and something asks for a second snapshot within the same session.
    manifest.writeText("edited-build")
    assertTrue("still reports that a seed is on offer", writeIosPreBuildManifestSnapshot(manifest))

    assertEquals(
      "the witness taken EARLIER is strictly closer to the installed build, so it must survive; " +
        "overwriting it would leave the IDE's seed unable to fire",
      "installed-build",
      snapshotOf(manifest).readText(),
    )
  }

  @Test
  fun aMissingManifestOffersNothingRatherThanFailing() {
    val dir = tempDir()
    assertFalse(
      "a snapshot is an optimisation: failing to take one costs a full leg, which is the safe direction",
      writeIosPreBuildManifestSnapshot(File(dir, MANIFEST)),
    )
  }

  // ── 3. The round trip: what this writes is what the seed reader admits ──────────────────────────────

  @Test
  fun aSnapshotTakenBeforeTheReloadsCompileSeedsTheEditedModule() {
    val dir = tempDir()
    // The installed build's compile wrote the manifest at t=100; the app was linked at t=200.
    val manifest = manifestAt(dir, millis = 100_000L, text = "installed-build")

    // ── the doFirst, at the one instant the evidence still exists ──
    assertTrue(writeIosPreBuildManifestSnapshot(manifest))
    assertTrue(snapshotOf(manifest).setLastModified(250_000L)) // taken after the install, as it must be

    // ── the reload's own compile now destroys the manifest ──
    manifest.writeText("this-edit-is-not-in-the-installed-image")
    assertTrue(manifest.setLastModified(300_000L))

    val source = iosBaselineSeedSource(manifest, installedAtMillis = 200_000L)
    assertEquals(
      "the edited module's shard can be seeded from the snapshot, so a terminal session's first save " +
        "does not have to pay a full leg",
      snapshotOf(manifest),
      source,
    )
    assertEquals("and it is the INSTALLED build's manifest", "installed-build", source!!.readText())
  }

  @Test
  fun theLiveManifestStillWinsWhenTheCompileDidNotRun() {
    val dir = tempDir()
    val manifest = manifestAt(dir, millis = 100_000L, text = "installed-build")
    assertTrue(writeIosPreBuildManifestSnapshot(manifest))
    assertTrue(snapshotOf(manifest).setLastModified(250_000L))

    // An UP-TO-DATE compile leaves the manifest alone, so nothing needs the snapshot.
    assertSame(
      "candidate 1 — nothing can describe the installed image more accurately than the manifest that " +
        "build itself wrote, and the snapshot must not displace it",
      manifest,
      iosBaselineSeedSource(manifest, installedAtMillis = 200_000L),
    )
  }

  @Test
  fun aSnapshotThatOutlivedAReinstallIsStillRefused() {
    val dir = tempDir()
    val manifest = manifestAt(dir, millis = 100_000L, text = "installed-build")
    assertTrue(writeIosPreBuildManifestSnapshot(manifest))
    assertTrue(snapshotOf(manifest).setLastModified(150_000L)) // taken before the new install
    manifest.writeText("newer")
    assertTrue(manifest.setLastModified(300_000L))

    assertNull(
      "the second clock: a snapshot written before this image was linked describes a different build, " +
        "and this writer must not have weakened that — refusing costs a full leg, guessing costs a green " +
        "over a stale screen",
      iosBaselineSeedSource(manifest, installedAtMillis = 200_000L),
    )
  }

  // ── 4. the leftover, which is what would make the feature work exactly once per install ─────────────

  @Test
  fun aSnapshotWithNoJobLeftIsDropped() {
    val dir = tempDir()
    val manifest = manifestAt(dir, millis = 100_000L, text = "installed-build")
    assertTrue(writeIosPreBuildManifestSnapshot(manifest))

    dropIosPreBuildManifestSnapshot(manifest)

    assertFalse("the copy is gone", snapshotOf(manifest).exists())
    assertFalse("and so is its stamp — the pair is what the admission test reads", stampOf(manifest).exists())
    assertTrue(
      "so the NEXT install's first save can take one; without this the writer's never-replace rule " +
        "would hand it a stale witness the clocks refuse, and the seed would work once per session only",
      writeIosPreBuildManifestSnapshot(manifest),
    )
  }

  // ── 5. the action is on the compile in every invocation ──────────────────────────────────────────────

  @Test
  fun theActionIsTheSameInEveryInvocationAndOnlyAReloadWritesTheSnapshot() {
    val project = ProjectBuilder.builder().withProjectDir(tempDir()).build()
    val reload = project.tasks.register("reloadCompile").get()
    val plain = project.tasks.register("plainCompile").get()
    val reloadManifest = manifestAt(tempDir(), millis = 100_000L, text = "installed-build")
    val plainManifest = manifestAt(tempDir(), millis = 100_000L, text = "installed-build")

    attachIosPreBuildManifestSnapshot(reload, requested = true, manifestPath = reloadManifest.path)
    attachIosPreBuildManifestSnapshot(plain, requested = false, manifestPath = plainManifest.path)

    assertEquals(
      "a task's actions are part of its up-to-date check and build cache key, so they must be the same in every " +
        "invocation, or each module's compile flips between two keys across a reload and an Xcode build",
      actionNames(reload),
      actionNames(plain),
    )
    assertTrue("and the snapshot is that action", IOS_PRE_BUILD_SNAPSHOT_ACTION in actionNames(reload).single())
    reload.actions.forEach { it.execute(reload) }
    plain.actions.forEach { it.execute(plain) }
    assertTrue("a reload invocation takes the snapshot", snapshotOf(reloadManifest).isFile)
    assertFalse("any other invocation runs the action and writes nothing", snapshotOf(plainManifest).exists())
  }

  @Test
  fun theRegistrationAsksTheRequestInsideTheActionAndNeverBeforeIt() {
    val body = pluginStatements()
      .substringAfter("private fun registerIosPreBuildManifestSnapshot(", missingDelimiterValue = "")
      .substringBefore("\n  }\n")
    assertTrue("the registration is where it was", body.isNotEmpty())
    assertTrue("it attaches through the one helper", "attachIosPreBuildManifestSnapshot(" in body)
    assertFalse(
      "an early return on no request is what attached the action to reload invocations only",
      Regex("""\breturn\b""").containsMatchIn(body),
    )
  }

  // ── helpers ──

  private fun actionNames(task: org.gradle.api.Task): List<String> =
    task.actions.map { (it as? Describable)?.displayName ?: it.javaClass.name }

  /** The plugin's statements, comments stripped: its KDoc names what these scans look for. */
  private fun pluginStatements(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = listOf(File(dir, rel), File(dir, "interpreter-compiler-gradle/$rel")).firstOrNull { it.isFile }
      dir = dir.parentFile
    }
    val lines = requireNotNull(source) { "InterpreterCompilerGradlePlugin.kt not found from ${System.getProperty("user.dir")}" }
      .readLines()
    return lines.filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
      .joinToString("\n")
  }

  private fun tempDir(): File =
    java.nio.file.Files.createTempDirectory("hotswan-prebuild").toFile().also { it.deleteOnExit() }

  private fun manifestAt(dir: File, millis: Long, text: String): File =
    File(dir, MANIFEST).also {
      it.writeText(text)
      assertTrue(it.setLastModified(millis))
    }

  private fun snapshotOf(manifest: File): File =
    File(manifest.parentFile, manifest.name + PREBUILD_MANIFEST_SUFFIX)

  private fun stampOf(manifest: File): File =
    File(snapshotOf(manifest).parentFile, snapshotOf(manifest).name + PREBUILD_STAMP_SUFFIX)

  private companion object {
    const val MANIFEST: String = "op-stream-manifest.json"
    const val FAST: String = "hotswanReloadIosSimulatorArm64Fast"
    const val FULL: String = "hotswanReloadIosSimulatorArm64"
  }
}
