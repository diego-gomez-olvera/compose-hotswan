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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The IDE half of the baseline seed: offer the reload task a seed instead of forcing the session's
 * first save to a full leg.**
 *
 * A "first reload of this session" skip in the pre-gate is correct only while a full framework copy is
 * the only writer of a gate baseline. `HotReloadIosTask.seedBaselineFromInstalledBuild` adds another,
 * but it needs the manifest as the last completed build left it, and the task runs after its own compile
 * has already overwritten it. The IDE process is the only one that sees it, so it leaves the snapshot
 * the task consumes.
 *
 * Everything below is pinned with literals rather than by iterating what the code does, because the
 * failure mode of this feature is silent: with the snapshot missing, or the `seedOffered` term dropped,
 * every save still works; it is just slow again, and nothing else in the suite would notice.
 */
class IosBaselineSeedOfferTest {

  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val demoKey = "com.example.app.hotswandemo.HotSwanDemoScreen(kotlin.String)"

  private fun manifest(): String =
    """{"schemaVersion":4,"reloadableDecls":[{"key":"$demoKey","fp":"aa11","covered":true}]}"""

  private fun subjects(): String = """["$demoKey"]"""

  private val demoFileText = """
    package com.example.app.hotswandemo

    @Composable
    fun HotSwanDemoScreen(label: String) { Text(label) }
  """.trimIndent()

  // ── 1. the decision term itself ──

  @Test fun `an empty baseline KEEPS phase 1 when a seed is on offer`() {
    // The mutation target. Delete `&& !seedOffered` in `iosPhase1PreGateForModule` and this goes red:
    // the session's first save is sent to the full leg again, which is also a warm restart and therefore
    // latches `delta-superseded` for the rest of the app process's life.
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = subjects(),
      baselineText = null,
      changedKtFileTexts = listOf(demoFileText),
      seedOffered = true,
    )
    assertFalse("a seeded-from-the-installed-build baseline is about to exist, got: ${d.reason}", d.skipPhase1)
  }

  @Test fun `an empty baseline with NO seed on offer still skips, with the same sentence as before`() {
    val d = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = subjects(),
      baselineText = null,
      changedKtFileTexts = listOf(demoFileText),
      seedOffered = false,
    )
    assertTrue(d.skipPhase1)
    assertEquals(
      "first reload of this session — a full reload prepares instant reload for the next edits",
      d.reason,
    )
  }

  @Test fun `a seed offer does NOT override the other two refusals`() {
    // `seedOffered` is about the baseline and nothing else: an offer must not smuggle a doomed fast leg
    // past "no instant-reloadable composable at all" or the spatial test.
    val noneReloadable = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = "[]",
      baselineText = null,
      changedKtFileTexts = listOf(demoFileText),
      seedOffered = true,
    )
    assertTrue("no adapter site ⇒ still skip", noneReloadable.skipPhase1)

    val spatiallyImpossible = iosPhase1PreGateForModule(
      manifestJson = manifest(),
      subjectsJson = subjects(),
      baselineText = null,
      changedKtFileTexts = listOf("package unrelated.pkg\nfun Whatever() {}"),
      seedOffered = true,
    )
    assertTrue("the changed file cannot declare a reloadable key ⇒ still skip", spatiallyImpossible.skipPhase1)
  }

  // ── 2. the snapshot writer ──

  @Test fun `the snapshot is a byte copy, and its TWO clocks are written where the task reads them`() {
    val gen = tmp.newFolder("gen")
    val source = File(gen, MANIFEST_FILE_NAME).apply { writeText(manifest()) }
    assertTrue(source.setLastModified(1_700_000_000_000L))
    val before = System.currentTimeMillis()

    assertTrue(writePreBuildManifestSnapshot(gen))

    val snapshot = File(gen, PREBUILD_MANIFEST_FILE_NAME)
    assertArrayEquals("byte-for-byte", source.readBytes(), snapshot.readBytes())
    assertEquals(
      "clock 1 (`sourceMillis`) — WHICH compile the copy describes. The task admits it only when this " +
        "predates the installed image's link; without it, nothing here can say which build it is",
      "1700000000000",
      File(gen, PREBUILD_STAMP_FILE_NAME).readText().trim(),
    )
    assertTrue(
      "clock 2 (`writtenMillis`) — WHEN the copy was taken, left as the file's natural mtime. Stamping " +
        "it with the source's mtime would let a snapshot survive a rebuild " +
        "AND a reinstall and still read as admissible on a real simulator",
      snapshot.lastModified() >= before,
    )
    assertFalse("no temp file is left behind", File(gen, "$PREBUILD_MANIFEST_FILE_NAME.tmp").exists())
  }

  @Test fun `no manifest means no offer and nothing written`() {
    val gen = tmp.newFolder("gen2")
    assertFalse(writePreBuildManifestSnapshot(gen))
    assertEquals("the directory is untouched", 0, gen.list()!!.size)
  }

  @Test fun `a later reload REPLACES both files rather than accumulating stale ones`() {
    val gen = tmp.newFolder("gen3")
    val source = File(gen, MANIFEST_FILE_NAME).apply { writeText("""{"reloadableDecls":[]}""") }
    assertTrue(source.setLastModified(1_000_000L))
    assertTrue(writePreBuildManifestSnapshot(gen))
    source.writeText(manifest())
    assertTrue(source.setLastModified(2_000_000L))
    assertTrue(writePreBuildManifestSnapshot(gen))

    assertArrayEquals(source.readBytes(), File(gen, PREBUILD_MANIFEST_FILE_NAME).readBytes())
    assertEquals(
      "the stamp always names the compile the CURRENT copy came from",
      "2000000",
      File(gen, PREBUILD_STAMP_FILE_NAME).readText().trim(),
    )
  }

  // ── 3. the tree shell: the offer is made exactly where it can change an outcome ──

  private fun iosModuleWith(root: File, baseline: String?): File {
    val module = File(root, "shared").apply { mkdirs() }
    File(module, "build.gradle.kts").writeText("kotlin {\n    iosSimulatorArm64()\n}")
    File(module, "build/generated/hotswan-v2").apply { mkdirs() }.let { gen ->
      File(gen, MANIFEST_FILE_NAME).writeText(manifest())
      File(gen, "op-stream-adapter-subjects.json").writeText(subjects())
      baseline?.let { File(gen, "op-stream-baseline.json").writeText(it) }
    }
    return module
  }

  /**
   * **The install clock must be load-bearing, not merely accepted.**
   *
   * An optional `installedAtMillis` that the production caller does not pass makes the whole gate inert:
   * the capability exists and nothing supplies the input. Registration is not reachability. These two
   * cases differ in exactly that one argument and must disagree, so a parameter that stops being
   * consulted turns them red.
   *
   * The scenario: a snapshot is on disk, so a clock-blind gate would offer it and keep phase 1, and the
   * reload task would then refuse it because the manifest it copied postdates the app image the
   * simulator runs, so the fast leg could never succeed.
   */
  @Test fun `an install clock proving the seed inadmissible SKIPS phase 1, and without it the gate keeps it`() {
    val root = tmp.newFolder("proj-clock")
    val module = iosModuleWith(root, baseline = null)
    val edited = File(module, "src/iosMain/kotlin/HotSwanDemo.kt").apply {
      parentFile.mkdirs()
      writeText(demoFileText)
    }
    val gen = File(module, "build/generated/hotswan-v2")
    // A snapshot whose source manifest was compiled after the app image was installed: the exact shape
    // the reload task refuses, because seeding from it would report un-shipped code as installed.
    File(gen, PREBUILD_MANIFEST_FILE_NAME).apply { writeText(manifest()); setLastModified(3_000_000L) }
    File(gen, PREBUILD_STAMP_FILE_NAME).writeText("5000000")

    val withoutClock = evaluateIosPhase1PreGate(root, listOf(edited.absolutePath))
    assertFalse(
      "with no clock nothing is provable, so the gate must behave exactly as before and keep phase 1: " +
        withoutClock.reason,
      withoutClock.skipPhase1,
    )

    val withClock = evaluateIosPhase1PreGate(
      root,
      listOf(edited.absolutePath),
      installedAtMillis = { 2_000_000L },
    )
    assertTrue(
      "the seed is PROVABLY inadmissible, so phase 1 is a fast leg that cannot succeed: " +
        withClock.reason,
      withClock.skipPhase1,
    )
  }

  /** An admissible seed must still keep phase 1: this gate may only remove doomed legs, never live ones. */
  @Test fun `an install clock proving the seed admissible still KEEPS phase 1`() {
    val root = tmp.newFolder("proj-clock-ok")
    val module = iosModuleWith(root, baseline = null)
    val edited = File(module, "src/iosMain/kotlin/HotSwanDemo.kt").apply {
      parentFile.mkdirs()
      writeText(demoFileText)
    }
    val gen = File(module, "build/generated/hotswan-v2")
    File(gen, PREBUILD_MANIFEST_FILE_NAME).apply { writeText(manifest()); setLastModified(3_000_000L) }
    File(gen, PREBUILD_STAMP_FILE_NAME).writeText("1000000")

    val decision = evaluateIosPhase1PreGate(
      root,
      listOf(edited.absolutePath),
      installedAtMillis = { 2_000_000L },
    )
    assertFalse("an admissible seed is worth a fast leg: ${decision.reason}", decision.skipPhase1)
  }

  @Test fun `the shell writes the snapshot and KEEPS phase 1 on a first-of-session save`() {
    val root = tmp.newFolder("proj")
    val module = iosModuleWith(root, baseline = null)
    val edited = File(module, "src/iosMain/kotlin/HotSwanDemo.kt").apply {
      parentFile.mkdirs()
      writeText(demoFileText)
    }

    val decision = evaluateIosPhase1PreGate(root, listOf(edited.absolutePath))

    assertTrue(
      "the snapshot must be on disk BEFORE Gradle is invoked — it is the only surviving witness of the " +
        "build the app is running once this reload's compile overwrites the manifest",
      File(module, "build/generated/hotswan-v2/$PREBUILD_MANIFEST_FILE_NAME").isFile,
    )
    assertFalse(
      "and with the seed on offer the fast leg runs instead of the full one, got: ${decision.reason}",
      decision.skipPhase1,
    )
  }

  @Test fun `the shell writes NO snapshot when the baseline is already seeded`() {
    val root = tmp.newFolder("proj2")
    val module = iosModuleWith(root, baseline = "# head\n$demoKey\taa11\n")
    val edited = File(module, "src/iosMain/kotlin/HotSwanDemo.kt").apply {
      parentFile.mkdirs()
      writeText(demoFileText)
    }

    evaluateIosPhase1PreGate(root, listOf(edited.absolutePath))

    assertFalse(
      "a live baseline is never re-seeded (the settled promote-with-retry rule: only a FULL promote may " +
        "advance one), so offering a seed here would be dead weight on every save of the session",
      File(module, "build/generated/hotswan-v2/$PREBUILD_MANIFEST_FILE_NAME").exists(),
    )
  }

  // ── 4. the cross-build literals ──

  @Test fun `the manifest and snapshot names are frozen cross-build contracts`() {
    // `:interpreter-compiler-gradle` (a separate Gradle build) spells these as
    // `MANIFEST_FILE_NAME` + `PREBUILD_MANIFEST_SUFFIX` = ".prebuild" and pins them there too. Renaming on
    // one side alone makes the seed unreachable, and the symptom is only "the first save got slow again".
    assertEquals("op-stream-manifest.json", MANIFEST_FILE_NAME)
    assertEquals("op-stream-manifest.json.prebuild", PREBUILD_MANIFEST_FILE_NAME)
    assertEquals("op-stream-manifest.json.prebuild.stamp", PREBUILD_STAMP_FILE_NAME)
  }
}
